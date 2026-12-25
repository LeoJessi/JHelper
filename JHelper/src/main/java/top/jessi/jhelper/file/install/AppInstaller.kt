package top.jessi.jhelper.file.install

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.annotation.WorkerThread
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 本地安装器。宿主需要自行声明 REQUEST_INSTALL_PACKAGES；静默安装还依赖设备授权。
 * 回调在主线程执行，只在当前进程有效；会话状态可通过 getResult/getResults 查询。
 * 安装、监听和状态查询须与 InstallResultReceiver 运行在同一进程。
 */
object AppInstaller {
    enum class Status { PREPARING, INSTALLING, USER_ACTION_REQUIRED, SUCCESS, FAILURE, PERMISSION_REQUIRED, SILENT_UNAVAILABLE, RESULT_UNKNOWN }

    data class Result @JvmOverloads constructor(
        val status: Status,
        val message: String? = null,
        val sessionId: Int = -1,
        val confirmationIntent: Intent? = null,
        val systemStatus: Int? = null
    )

    /**
     * 摘要针对传入的完整文件；同时指定时均须匹配。SHA-256 应由可信渠道提供。
     * with 方法返回新的配置，不会修改当前对象。
     */
    data class Options @JvmOverloads constructor(
        val maxBytes: Long = 1024L * 1024 * 1024,
        val expectedSha256: String? = null,
        val expectedPackageName: String? = null,
        val expectedMd5: String? = null
    ) {
        fun withMaxBytes(maxBytes: Long): Options = copy(maxBytes = maxBytes)
        fun withExpectedSha256(expectedSha256: String?): Options = copy(expectedSha256 = expectedSha256)
        fun withExpectedPackageName(expectedPackageName: String?): Options = copy(expectedPackageName = expectedPackageName)
        fun withExpectedMd5(expectedMd5: String?): Options = copy(expectedMd5 = expectedMd5)
    }

    fun interface Callback {
        fun onResult(result: Result)
    }

    /** 可在取得会话 ID 前停止监听；不会取消安装或阻止状态保存。 */
    class Observation internal constructor(callback: Callback) {
        private val callback = AtomicReference<Callback?>(callback)

        /** 已派发或正在执行的回调可能继续执行。 */
        fun stop(): Boolean {
            val stopped = callback.getAndSet(null) != null
            synchronized(sessionLock) {
                val entries = requests.entries.iterator()
                while (entries.hasNext()) {
                    val entry = entries.next()
                    val observer = entry.value.callback as? ObservationCallback ?: continue
                    if (observer.observation === this) {
                        requests.remove(entry.key, entry.value)
                        cancelTimeout(entry.value)
                    }
                }
            }
            return stopped
        }

        internal fun isStopped(): Boolean = callback.get() == null

        internal fun clearCallback() { callback.getAndSet(null) }

        internal fun deliver(result: Result) {
            val current = callback.get() ?: return
            if (result.status == Status.SUCCESS || result.status == Status.FAILURE ||
                result.status == Status.PERMISSION_REQUIRED || result.status == Status.SILENT_UNAVAILABLE ||
                result.status == Status.RESULT_UNKNOWN) {
                if (!callback.compareAndSet(current, null)) return
            }
            current.onResult(result)
        }
    }

    private class ObservationCallback(val observation: Observation) : Callback {
        override fun onResult(result: Result) = observation.deliver(result)
    }

    private class Request(
        val context: Context, val token: String, val callback: Callback, val silent: Boolean
    ) {
        // 访问和修改时持有 sessionLock，防止确认返回与最终结果并发。
        var awaitingConfirmation = false
        var timeoutGeneration = 0L
        var timeout: Runnable? = null
    }

    private val requests = ConcurrentHashMap<Int, Request>()
    private val confirmations = HashMap<Int, Pair<String, Intent>>()
    private val preparing = HashMap<Int, String>()
    private val sessionLock = Any()
    private val executor = ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16))
    private val statusExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private const val TIMEOUT_MS = 5L * 60 * 1000
    private const val TAG = "AppInstaller"
    private const val ACTION_RESULT = "top.jessi.jhelper.INSTALL_RESULT"

    /**
     * Android 8.0 及以上打开本应用的未知来源安装授权页面；旧版本打开安全设置。
     * 调用方需要自行启动 Intent，并在修改设置后重新发起安装。
     */
    @SuppressLint("UseKtx")
    @JvmStatic
    fun unknownSourcesSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun install(context: Context, file: File, silent: Boolean = false, callback: Callback) {
        install(context, file, silent, Options(), callback)
    }

    /** 立即返回监听句柄，包含排队和准备阶段；停止监听不会取消安装。 */
    @JvmStatic
    @JvmOverloads
    fun installWithHandle(context: Context, file: File, silent: Boolean = false,
                          options: Options = Options(), callback: Callback): Observation {
        val observation = Observation(callback)
        install(context, file, silent, options, ObservationCallback(observation))
        return observation
    }

    /** 安装私有副本，并按需校验输入文件摘要和基础 APK 包名。 */
    @JvmStatic
    @JvmOverloads
    fun install(context: Context, file: File, silent: Boolean = false, options: Options, callback: Callback) {
        val app = context.applicationContext
        try { executor.execute {
            val installer = try {
                app.packageManager.packageInstaller
            } catch (e: Exception) {
                post(callback, Result(Status.FAILURE, e.message ?: "无法获取系统安装服务"))
                return@execute
            }
            var sessionId = -1
            var committed = false
            var commitAttempted = false
            var registered = false
            var token: String? = null
            var work: InstallWorkDir? = null
            try {
                if (silent && !hasSilentCapability(app)) {
                    post(callback, Result(Status.SILENT_UNAVAILABLE, "未获得静默安装所需的系统权限或设备管理身份"))
                    return@execute
                }
                if (!silent && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !app.packageManager.canRequestPackageInstalls() && !hasSilentCapability(app)
                ) {
                    post(callback, Result(Status.PERMISSION_REQUIRED, "未获得安装未知应用的授权"))
                    return@execute
                }
                InstallWorkDir.cleanStale(app)
                val currentWork = InstallWorkDir.create(app)
                work = currentWork
                val apks = ApkArchive.prepare(app, file, currentWork.directory, options)
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setSize(apks.sumOf { it.length() })
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    params.setRequireUserAction(
                        if (silent) PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED
                        else PackageInstaller.SessionParams.USER_ACTION_REQUIRED
                    )
                }
                sessionId = installer.createSession(params)
                val id = sessionId
                val requestToken = UUID.randomUUID().toString()
                token = requestToken
                val intent = resultIntent(app, id, requestToken)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag()
                val pending = PendingIntent.getBroadcast(app, id, intent, flags)
                val request = Request(app, requestToken, callback, silent)
                synchronized(sessionLock) {
                    val result = Result(Status.PREPARING, "正在写入安装会话", id)
                    if (!InstallSessionStore.put(app, InstallSessionStore.Entry(id, requestToken, silent, result))) {
                        pending.cancel()
                        InstallSessionStore.remove(app, id)
                        throw IllegalStateException("无法保存安装会话状态")
                    }
                    confirmations.remove(id)
                    preparing[id] = requestToken
                    if (callback !is ObservationCallback || !callback.observation.isStopped()) {
                        requests[id] = request
                    }
                }
                registered = true
                main.post {
                    if (requests[id] === request) callback.onResult(Result(Status.PREPARING, "正在写入安装会话", id))
                }
                installer.openSession(sessionId).use { session ->
                    apks.forEachIndexed { index, apk ->
                        apk.inputStream().buffered().use { input ->
                            session.openWrite("part_$index.apk", 0, apk.length()).use { output ->
                                input.copyTo(output)
                                session.fsync(output)
                            }
                        }
                    }
                    // 普通安装可能等待用户确认，不在提交时启动计时。
                    var timedRequest: Request? = null
                    synchronized(sessionLock) {
                        val active = requests[id]?.takeIf { it.token == requestToken && !it.awaitingConfirmation }
                        if (silent && active != null) {
                            scheduleTimeout(id, active)
                            timedRequest = active
                        }
                    }
                    commitAttempted = true
                    session.commit(pending.intentSender)
                    committed = true
                    val installing = Result(Status.INSTALLING, "已提交系统安装", id)
                    val observer = synchronized(sessionLock) {
                        val current = InstallSessionStore.get(app, id)
                        if (current != null && current.token == requestToken && current.result.status == Status.PREPARING) {
                            val saved = save(app, current.copy(result = installing))
                            val active = requests[id]?.takeIf { it.token == requestToken }
                            if (silent && active != null && active !== timedRequest && !active.awaitingConfirmation) {
                                scheduleTimeout(id, active)
                            }
                            active?.let { it to saved }
                        } else null
                    }
                    if (observer != null) main.post {
                        val active = synchronized(sessionLock) {
                            requests[id] === observer.first && !observer.first.awaitingConfirmation
                        }
                        if (active) {
                            observer.first.callback.onResult(if (observer.second) installing else withSaveWarning(installing))
                        }
                    }
                }
            } catch (e: Exception) {
                var abandoned = false
                if (!committed && sessionId >= 0) {
                    try {
                        installer.abandonSession(sessionId)
                        abandoned = true
                    } catch (_: Exception) {
                    }
                }
                val result = Result(if (committed || (commitAttempted && !abandoned)) Status.RESULT_UNKNOWN else Status.FAILURE,
                    e.message ?: e.javaClass.simpleName, sessionId)
                val currentToken = token
                if (registered && currentToken != null) finish(app, sessionId, currentToken, result)
                else post(callback, result)
            } finally {
                synchronized(sessionLock) {
                    if (token != null && preparing[sessionId] == token) preparing.remove(sessionId)
                }
                try { work?.close() } catch (e: Exception) { Log.w(TAG, "无法清理安装临时目录", e) }
            }
        } } catch (_: RejectedExecutionException) {
            post(callback, Result(Status.FAILURE, "安装任务过多，请稍后重试"))
        }
    }

    @JvmStatic
    @JvmOverloads
    fun install(context: Context, path: String, silent: Boolean = false, callback: Callback) =
        install(context, File(path), silent, callback)

    /** 使用指定的大小限制及可选身份校验安装本地文件路径。 */
    @JvmStatic
    @JvmOverloads
    fun install(context: Context, path: String, silent: Boolean = false, options: Options, callback: Callback) =
        install(context, File(path), silent, options, callback)

    enum class SessionPresence { PRESENT, ABSENT, UNAVAILABLE }

    /** 系统会话存在性仅供核查，不代表安装成功或失败。 */
    data class SessionCheck(val result: Result, val presence: SessionPresence)

    /**
     * 查询本地记录和系统会话存在性，不修改记录或会话；请在工作线程调用。
     * 会话 ID 可能复用，PRESENT 不能证明该系统会话就是原会话。
     * 没有记录或查询过程中记录被替换时返回 null。
     */
    @JvmStatic
    @WorkerThread
    fun checkSession(context: Context, sessionId: Int): SessionCheck? {
        val app = context.applicationContext
        val token = synchronized(sessionLock) {
            InstallSessionStore.get(app, sessionId)?.token
        } ?: return null
        val presence = try {
            if (app.packageManager.packageInstaller.getSessionInfo(sessionId) != null)
                SessionPresence.PRESENT else SessionPresence.ABSENT
        } catch (e: Exception) {
            Log.w(TAG, "无法核实安装会话：$sessionId", e)
            SessionPresence.UNAVAILABLE
        }
        return synchronized(sessionLock) {
            val current = InstallSessionStore.get(app, sessionId)
            if (current == null || current.token != token) null
            else SessionCheck(materialize(current), presence)
        }
    }

    /**
     * 宿主收到系统确认 Activity 的返回结果时调用，开始等待安装结果的超时计时。
     * 该返回事件不表示安装成功；最终结果仍以安装回调为准。
     * 请在工作线程调用，避免等待其他线程持有的会话锁时阻塞主线程。
     * @return 此次是否启动了计时；会话已结束或不在等待确认时返回 false。
     */
    @JvmStatic
    @WorkerThread
    fun onConfirmationFinished(sessionId: Int): Boolean {
        synchronized(sessionLock) {
            val request = requests[sessionId] ?: return false
            if (request.silent || !request.awaitingConfirmation) return false
            request.awaitingConfirmation = false
            scheduleTimeout(sessionId, request)
            val previousConfirmation = confirmations[sessionId]
            statusExecutor.execute {
                synchronized(sessionLock) {
                    val current = InstallSessionStore.get(request.context, sessionId)
                    if (current != null && current.token == request.token && current.result.status == Status.USER_ACTION_REQUIRED &&
                        confirmations[sessionId] === previousConfirmation) {
                        confirmations.remove(sessionId)
                        val installing = Result(Status.INSTALLING, "确认界面已结束，等待系统结果", sessionId)
                        val saved = save(request.context, current.copy(result = installing, confirmationFinished = true))
                        val observer = requests[sessionId]
                        if (observer != null && observer !== request && observer.token == request.token &&
                            observer.awaitingConfirmation) {
                            observer.awaitingConfirmation = false
                            scheduleTimeout(sessionId, observer)
                        }
                        if (!saved && observer != null && observer.token == request.token) main.post {
                            val active = synchronized(sessionLock) { requests[sessionId] === observer && !observer.awaitingConfirmation }
                            if (active) observer.callback.onResult(withSaveWarning(installing))
                        }
                    }
                }
            }
            return true
        }
    }

    /** 停止接收指定会话的结果；不会取消系统安装。 */
    @JvmStatic
    fun stopObserving(sessionId: Int): Boolean {
        synchronized(sessionLock) {
            val request = requests[sessionId] ?: return false
            requests.remove(sessionId)
            (request.callback as? ObservationCallback)?.observation?.clearCallback()
            cancelTimeout(request)
            // 保留系统回调 PendingIntent，以便最终状态仍可写入持久化记录。
            return true
        }
    }

    /** 查询持久化状态。确认 Intent 仅在收到广播的进程仍存活时可用；请在工作线程调用。 */
    @JvmStatic
    @WorkerThread
    fun getResult(context: Context, sessionId: Int): Result? = synchronized(sessionLock) {
        InstallSessionStore.get(context.applicationContext, sessionId)?.let(::materialize)
    }

    /** 查询尚未删除的全部会话状态；请在工作线程调用。 */
    @JvmStatic
    @WorkerThread
    fun getResults(context: Context): List<Result> = synchronized(sessionLock) {
        InstallSessionStore.list(context.applicationContext).map(::materialize)
    }

    /**
     * 为仍在进行的会话重新注册回调，并先发送当前状态。已有监听时返回 false。
     * 已结束会话只发送保存的最终状态；调用方应在不再需要时释放监听。
     * 请在工作线程调用，结果回调仍在主线程执行。
     */
    @JvmStatic
    @WorkerThread
    fun observe(context: Context, sessionId: Int, callback: Callback): Boolean {
        val app = context.applicationContext
        synchronized(sessionLock) {
            val entry = InstallSessionStore.get(app, sessionId) ?: return false
            if (requests.containsKey(sessionId)) return false
            val result = materialize(entry)
            val observedConfirmation = confirmations[sessionId]?.second
            if (isFinal(result.status)) {
                post(callback, result)
                return true
            }
            val token = entry.token
            val request = Request(app, token, callback, entry.silent)
            request.awaitingConfirmation = result.status == Status.USER_ACTION_REQUIRED
            requests[sessionId] = request
            if ((entry.silent || entry.confirmationFinished) && result.status == Status.INSTALLING) {
                scheduleTimeout(sessionId, request)
            }
            main.post {
                val active = synchronized(sessionLock) {
                    requests[sessionId] === request &&
                        (if (result.status == Status.USER_ACTION_REQUIRED) {
                            request.awaitingConfirmation && confirmations[sessionId]?.second === observedConfirmation
                        } else {
                            !request.awaitingConfirmation
                        })
                }
                if (active) callback.onResult(result)
            }
            return true
        }
    }

    /** 仅删除已结束的记录；进行中或结果未知的会话不能删除。请在工作线程调用。 */
    @JvmStatic
    @WorkerThread
    fun clearResult(context: Context, sessionId: Int): Boolean = synchronized(sessionLock) {
        val app = context.applicationContext
        val entry = InstallSessionStore.get(app, sessionId) ?: return false
        if (!isFinal(entry.result.status)) return false
        if (!InstallSessionStore.remove(app, sessionId)) return false
        confirmations.remove(sessionId)
        true
    }

    /** 删除结果未知且系统已无对应会话的记录；迟到的系统结果将被忽略。请先核实安装状态。 */
    @JvmStatic
    @WorkerThread
    fun clearUnknownResult(context: Context, sessionId: Int): Boolean = synchronized(sessionLock) {
        val app = context.applicationContext
        val entry = InstallSessionStore.get(app, sessionId) ?: return false
        if (materialize(entry).status != Status.RESULT_UNKNOWN || preparing.containsKey(sessionId) ||
            requests.containsKey(sessionId)) return false
        try {
            if (app.packageManager.packageInstaller.getSessionInfo(sessionId) != null) return false
        } catch (e: Exception) {
            Log.w(TAG, "无法核实安装会话：$sessionId", e)
            return false
        }
        if (!InstallSessionStore.remove(app, sessionId)) return false
        confirmations.remove(sessionId)
        try {
            PendingIntent.getBroadcast(app, sessionId, resultIntent(app, sessionId, entry.token),
                PendingIntent.FLAG_NO_CREATE or mutableFlag())?.cancel()
        } catch (e: Exception) {
            Log.w(TAG, "无法释放安装结果 PendingIntent：$sessionId", e)
        }
        true
    }

    /**
     * 放弃等待确认的系统安装会话。返回 true 表示系统已接受放弃；已有监听收到失败回调。
     * 请在工作线程调用；会话已结束或无法放弃时返回 false。
     */
    @JvmStatic
    @WorkerThread
    fun abandonPendingConfirmation(context: Context, sessionId: Int): Boolean = synchronized(sessionLock) {
        val app = context.applicationContext
        val entry = InstallSessionStore.get(app, sessionId) ?: return false
        if (entry.result.status != Status.USER_ACTION_REQUIRED) return false
        try {
            app.packageManager.packageInstaller.abandonSession(sessionId)
        } catch (e: Exception) {
            Log.w(TAG, "无法放弃等待确认的安装会话：$sessionId", e)
            return false
        }
        finish(app, sessionId, entry.token, Result(Status.FAILURE, "调用方已放弃安装会话", sessionId))
        true
    }

    private fun materialize(entry: InstallSessionStore.Entry): Result {
        if (entry.result.status == Status.PREPARING && preparing[entry.sessionId] != entry.token) {
            return entry.result.copy(status = Status.RESULT_UNKNOWN, message = "准备阶段已中断，会话状态未知")
        }
        if (entry.result.status != Status.USER_ACTION_REQUIRED) return entry.result
        val confirmation = confirmations[entry.sessionId]
        return if (confirmation != null && confirmation.first == entry.token) entry.result.copy(confirmationIntent = Intent(confirmation.second))
        else entry.result.copy(message = "确认界面已不可恢复，请先核实会话；需要重试时先放弃原会话")
    }

    private fun hasSilentCapability(context: Context): Boolean {
        if (ContextCompat.checkSelfPermission(
                context,
                "android.permission.INSTALL_PACKAGES"
            ) == PackageManager.PERMISSION_GRANTED
        ) return true
        val policy = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return policy.isDeviceOwnerApp(context.packageName) || policy.isProfileOwnerApp(context.packageName)
    }

    internal fun dispatchStatus(context: Context, intent: Intent, pending: BroadcastReceiver.PendingResult) {
        statusExecutor.execute {
            try {
                onStatus(context.applicationContext, intent)
            } catch (e: Exception) {
                Log.e(TAG, "处理安装结果失败", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun onStatus(context: Context, intent: Intent) {
        val uri = intent.data ?: return
        val segments = uri.pathSegments
        if (uri.scheme != "jhelper-install" || uri.authority != context.packageName ||
            segments.size != 2) return
        val id = segments[0].toIntOrNull() ?: return
        if (intent.hasExtra(PackageInstaller.EXTRA_SESSION_ID) &&
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != id) return
        val token = segments[1]
        val entry = synchronized(sessionLock) { InstallSessionStore.get(context, id) } ?: return
        if (entry.token != token || isFinal(entry.result.status)) return
        if (!intent.hasExtra(PackageInstaller.EXTRA_STATUS)) {
            finish(context, id, token, Result(Status.RESULT_UNKNOWN, "系统没有返回安装状态", id))
            return
        }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirmation = if (entry.silent) null else try {
                intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            } catch (e: Exception) {
                Log.w(TAG, "读取系统安装确认 Intent 失败", e)
                null
            }
            if (entry.silent || confirmation == null) {
                val reason = if (entry.silent) "系统要求用户确认，无法静默安装" else "系统未提供安装确认界面"
                try {
                    context.packageManager.packageInstaller.abandonSession(id)
                    finish(context, id, token, Result(if (entry.silent) Status.SILENT_UNAVAILABLE else Status.FAILURE,
                        reason, id, systemStatus = status))
                } catch (e: Exception) {
                    finish(context, id, token, Result(Status.RESULT_UNKNOWN,
                        "$reason，且无法取消安装会话：${e.message}", id, systemStatus = status))
                }
            } else {
                var result = Result(Status.USER_ACTION_REQUIRED, sessionId = id,
                    confirmationIntent = Intent(confirmation), systemStatus = status)
                val request = synchronized(sessionLock) {
                    val current = InstallSessionStore.get(context, id)
                    if (current == null || current.token != token || isFinal(current.result.status)) return
                    confirmations[id] = token to confirmation
                    if (!save(context, current.copy(result = result, confirmationFinished = false))) {
                        result = result.copy(message = "安装状态保存失败，重启后可能无法恢复")
                    }
                    requests[id]?.takeIf { it.token == token }?.also {
                        it.awaitingConfirmation = true
                        cancelTimeout(it)
                    }
                }
                if (request != null) main.post {
                    val active = synchronized(sessionLock) {
                        requests[id] === request && request.awaitingConfirmation &&
                            confirmations[id]?.second === confirmation
                    }
                    if (active) request.callback.onResult(result)
                }
            }
            return
        }
        val result = if (status == PackageInstaller.STATUS_SUCCESS) Result(Status.SUCCESS, sessionId = id, systemStatus = status)
        else Result(Status.FAILURE, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "系统安装失败",
            id, systemStatus = status)
        finish(context, id, token, result)
    }

    private fun finish(context: Context, id: Int, token: String, result: Result) {
        val request = synchronized(sessionLock) {
            val entry = InstallSessionStore.get(context, id) ?: return
            if (entry.token != token || isFinal(entry.result.status)) return
            val persisted = save(context, entry.copy(result = result))
            if (isFinal(result.status)) {
                confirmations.remove(id)
                // 若进程已重启，通过相同的 Intent 身份找回并释放系统 PendingIntent。
                try {
                    PendingIntent.getBroadcast(context, id, resultIntent(context, id, token),
                        PendingIntent.FLAG_NO_CREATE or mutableFlag())?.cancel()
                } catch (e: Exception) {
                    Log.w(TAG, "无法释放安装结果 PendingIntent：$id", e)
                }
            }
            val current = requests[id]?.takeIf { it.token == token }
            if (current != null) {
                requests.remove(id)
                cancelTimeout(current)
            }
            current to persisted
        }
        val observer = request.first
        if (observer != null) {
            val delivered = if (request.second) result else withSaveWarning(result)
            post(observer.callback, delivered)
        }
    }

    /** 调用方须持有 sessionLock。每次计时绑定独立代次，已排队任务也可失效。 */
    private fun scheduleTimeout(sessionId: Int, request: Request) {
        cancelTimeout(request)
        val generation = request.timeoutGeneration
        val task = Runnable {
            statusExecutor.execute {
                synchronized(sessionLock) {
                    if (requests[sessionId] === request && !request.awaitingConfirmation &&
                        request.timeoutGeneration == generation) {
                        finish(request.context, sessionId, request.token,
                            Result(Status.RESULT_UNKNOWN, "等待安装结果超时，安装可能仍在进行", sessionId))
                    }
                }
            }
        }
        request.timeout = task
        main.postDelayed(task, TIMEOUT_MS)
    }

    /** 调用方须持有 sessionLock。 */
    private fun cancelTimeout(request: Request) {
        request.timeoutGeneration++
        request.timeout?.let { main.removeCallbacks(it) }
        request.timeout = null
    }

    private fun save(context: Context, entry: InstallSessionStore.Entry): Boolean {
        val saved = InstallSessionStore.put(context, entry)
        if (!saved) Log.e(TAG, "无法保存安装会话状态：${entry.sessionId}")
        return saved
    }

    private fun withSaveWarning(result: Result): Result = result.copy(
        message = listOfNotNull(result.message, "安装状态保存失败，重启后可能无法恢复").joinToString("；"))

    private fun isFinal(status: Status): Boolean = status == Status.SUCCESS || status == Status.FAILURE ||
        status == Status.SILENT_UNAVAILABLE

    private fun resultIntent(context: Context, id: Int, token: String): Intent =
        Intent(context, InstallResultReceiver::class.java).setAction(ACTION_RESULT)
            .setData("jhelper-install://${context.packageName}/$id/$token".toUri())

    private fun mutableFlag(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0

    private fun post(callback: Callback, result: Result) {
        main.post { callback.onResult(result) }
    }
}

/** 通过显式 PendingIntent 接收系统结果；不对其他应用导出。 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppInstaller.dispatchStatus(context, intent, goAsync())
    }
}
