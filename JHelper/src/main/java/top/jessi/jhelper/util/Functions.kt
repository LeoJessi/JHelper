package top.jessi.jhelper.util

import android.Manifest.permission
import android.annotation.SuppressLint
import android.app.Activity
import android.app.UiModeManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.WindowManager
import android.webkit.WebSettings
import androidx.annotation.RequiresPermission
import java.io.IOException
import java.net.ServerSocket
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Locale
import java.util.regex.Pattern
import kotlin.system.exitProcess

/**
 * Created by Jessi on 2024/10/31 10:49
 * Email：17324719944@189.cn
 * Describe：常用工具类
 */
object Functions {

    /**
     * 判断当前线程是否在主线程
     */
    @JvmStatic
    fun inMainThread() = Looper.getMainLooper().thread == Thread.currentThread()

    /**
     * 判断网络是否连接
     *
     * @param context 上下文
     * @return 0：未连接    1：有线    2：无线    3：其他
     */
    @JvmStatic
    @RequiresPermission(anyOf = [permission.ACCESS_NETWORK_STATE])
    fun getNetworkStatus(context: Context): Int {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT < 23) {
            val networkInfo = cm.activeNetworkInfo
            if (networkInfo != null) {
                when (networkInfo.type) {
                    ConnectivityManager.TYPE_ETHERNET -> return 1
                    ConnectivityManager.TYPE_WIFI -> return 2
                    ConnectivityManager.TYPE_MOBILE -> return 3
                }
            }
        } else {
            val network = cm.activeNetwork
            if (network != null) {
                val nc = cm.getNetworkCapabilities(network)
                if (nc != null) {
                    if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                        return 1
                    } else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        return 2
                    } else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        return 3
                    }
                }
            }
        }
        return 0
    }

    /**
     * 格式化文件大小
     *
     * @param size 字节大小
     * @return 格式化大小
     */
    @JvmStatic
    fun formatFileSize(size: Long): String {
        if (size <= 0) return "0 B"
        val fSize: Float
        val unit: String
        if (size < 1024) {
            fSize = size.toFloat()
            unit = " B"
        } else if (size < 1024 * 1024) {
            fSize = size / 1024F
            unit = " K"
        } else if (size < 1024 * 1024 * 1024) {
            fSize = size / (1024 * 1024F)
            unit = " M"
        } else {
            fSize = size / (1024 * 1024 * 1024F)
            unit = " G"
        }
        // 之所以不用Locale.getDefault()是因为有一些语言貌似没有 . 符号?  结果显示成了逗号,
        return String.format(Locale.ENGLISH, "%.2f", fSize) + unit
    }

    /**
     * 检查端口是否可用
     */
    @JvmStatic
    fun checkPortAvailable(port: Int): Boolean {
        // 尝试绑定到指定端口
        try {
            // 成功绑定，说明端口可用
            ServerSocket(port).use { return true }
        } catch (e: IOException) {
            // 绑定失败，端口可能被占用
            return false
        }
    }

    /**
     * 判断当前设备是否是TV设备
     */
    @JvmStatic
    fun isTv(context: Context): Boolean {
        // 1. 检查系统特性
        val pm = context.packageManager
        val isFeatureTv = pm.hasSystemFeature(PackageManager.FEATURE_TELEVISION)
        val isFeatureLeanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

        // 2. 检查 UI 模式
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
        val isTvMode = uiModeManager.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION

        // // 3. 检查输入设备
        // val hasTouchScreen = pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        // // 是否支持导航 如DPAD_UP
        // val hasDpad = context.resources.configuration.navigation == Configuration.NAVIGATION_DPAD
        // 判断逻辑
        // return (isFeatureTv || isFeatureLeanback || isTvMode) && (!hasTouchScreen && hasDpad)

        return (isFeatureTv || isFeatureLeanback || isTvMode)
    }

    /**
     * 根据包名打开apk
     */
    @JvmStatic
    fun openApp(context: Context, pkg: String): Boolean = try {
        val pm = context.packageManager
        var intent = pm.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            /*
             * 获取AndroidTV上Leanback的启动方式
             * 有的ATV软件只注册了 <category android:name="android.intent.category.LEANBACK_LAUNCHER" />
             * 所以上面 <category android:name="android.intent.category.LAUNCHER" /> 搜索不到
             * */
            intent = pm.getLeanbackLaunchIntentForPackage(pkg)
        }
        intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }


    /**
     * 打开具体包的具体类
     * <p>
     * 当从外部想要打开具体活动时，需要添加以下，包括同一个程序中使用工具类调用也一样
     * intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
     *
     * @param context 上下文
     * @param pkg     包名
     * @param clazz   类名
     */
    @JvmStatic
    fun openClass(context: Context, pkg: String, clazz: String): Boolean = try {
        val intent = Intent()
        val componentName = ComponentName(pkg, clazz)
        intent.component = componentName
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }

    /**
     * 重启APP
     */
    @JvmStatic
    @JvmOverloads
    fun restartApp(context: Context, needKillProcess: Boolean = true): Boolean = try {
        val pm = context.packageManager
        val pkg = context.packageName
        var launchIntent = pm.getLaunchIntentForPackage(pkg)
        if (launchIntent == null) {
            launchIntent = pm.getLeanbackLaunchIntentForPackage(pkg)
        }
        launchIntent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        context.startActivity(launchIntent)
        if (needKillProcess) closeApp()
        true
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }

    /**
     * 关闭APP
     * @param activity activity实例，用于关闭整个任务栈
     */
    @JvmStatic
    @JvmOverloads
    fun closeApp(activity: Activity? = null) {
        activity?.apply {
            finishAffinity()
            finishAndRemoveTask()
        }
        android.os.Process.killProcess(android.os.Process.myPid())
        exitProcess(0)
    }

    /**
     * 打开系统wifi设置
     */
    @JvmStatic
    fun openWifiSettings(context: Context) = try {
        val intent = Intent(Settings.ACTION_WIFI_SETTINGS)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }

    /**
     * 打开系统设置
     */
    @JvmStatic
    fun openSystemSettings(context: Context) = try {
        val intent = Intent(Settings.ACTION_SETTINGS)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }

    /**
     * 打开系统蓝牙设置
     */
    @JvmStatic
    fun openBluetoothSettings(context: Context) = try {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        e.printStackTrace()
        false
    }

    /**
     * 判断字符串是否是数字
     * @param str   要判断的字符串
     */
    @JvmStatic
    fun isNumber(str: String): Boolean {
        val regexInt = "^-?[1-9]\\d*$"
        val regexDouble = "^-?([1-9]\\d*\\.\\d*|0\\.\\d*[1-9]\\d*|0?\\.0+|0)$"
        val isInt = Pattern.compile(regexInt).matcher(str).find()
        val isDouble = Pattern.compile(regexDouble).matcher(str).find()
        return isInt || isDouble
    }

    /**
     * 字符串补零
     *
     * @param str     原有字符串
     * @param len  需要补齐长度
     * @param isFront 是否补在前面
     * @return 已补零字符串
     */
    @JvmStatic
    fun addZeros(str: String, len: Int, isFront: Boolean): String {
        val sb = StringBuilder()
        if (isFront) {
            for (i in 1..len - str.length) {
                sb.append("0")
            }
            sb.append(str)
        } else {
            sb.append(str)
            for (i in 1..len - str.length) {
                sb.append("0")
            }
        }
        return sb.toString()
    }

    /**
     * 校验 HTTP(S) URL 的 URI 格式、主机名及端口，不检查地址是否可访问。
     * 主机名需符合 URI 的服务器地址格式。
     */
    @JvmStatic
    fun checkUrl(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (e: URISyntaxException) {
            return false
        }
        return (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))
                && !uri.host.isNullOrEmpty()
                && uri.port <= 65535
    }

    /**
     * 提取 HTTP(S) URL 中的协议和原始 authority（包含主机名及可选的用户信息、端口）。
     * 协议匹配不区分大小写，返回内容保留原始大小写。
     */
    @JvmStatic
    fun extractHost(url: String): String {
        val urlPattern = "^(https?://[^/?#]+)"
        val pattern = Pattern.compile(urlPattern, Pattern.CASE_INSENSITIVE)
        val matcher = pattern.matcher(url)
        return if (matcher.find()) matcher.group() else ""
    }

    /**
     * 提取 HTTP(S) URL 的原始路径，保留已有的百分号编码，不自动编码其他字符。
     * 路径为空时返回 "/"，URL 无效时返回空字符串。
     * 使用 [URI] 解析，主机名需符合 URI 的服务器地址格式。
     */
    @JvmStatic
    fun extractApi(url: String): String {
        if (!checkUrl(url)) return ""
        val uri = URI(url)
        return uri.rawPath.ifEmpty { "/" }
    }

    /**
     * 提取 HTTP(S) URL 的查询参数，按 UTF-8 解码（包括将 '+' 转为空格）。
     * 无值参数按空字符串处理，同名参数保留最后一个值；无参数或 URL 无效时返回空 Map。
     * 使用 [URI] 解析，主机名需符合 URI 的服务器地址格式。
     */
    @JvmStatic
    fun extractQuery(url: String): Map<String, String> {
        if (!checkUrl(url)) return emptyMap()
        val uri = URI(url)
        val query = uri.rawQuery ?: return emptyMap()
        if (query.isEmpty()) return emptyMap()
        val queryMap = LinkedHashMap<String, String>()
        for (parameter in query.split('&')) {
            val separator = parameter.indexOf('=')
            val name = if (separator < 0) parameter else parameter.substring(0, separator)
            val value = if (separator < 0) "" else parameter.substring(separator + 1)
            queryMap[URLDecoder.decode(name, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
        }
        return queryMap
    }

    /**
     * 替换域名
     */
    @JvmStatic
    fun replaceHost(sourceUrl: String, replaceHost: String): String {
        val sourceHost = extractHost(sourceUrl)
        if (TextUtils.isEmpty(sourceHost)) return sourceUrl
        return sourceUrl.replace(sourceHost, replaceHost)
    }

    /**
     * 提取字符串中的数字
     */
    @JvmStatic
    fun extractNumber(str: String): String {
        val urlPattern = "-?\\d+(\\.\\d+)?"
        val pattern = Pattern.compile(urlPattern)
        val matcher = pattern.matcher(str)
        return if (matcher.find()) matcher.group() else ""
    }

    /**
     * 获取设备所有具有Activity可以启动的app
     */
    @JvmStatic
    fun getAllLaunchableApps(context: Context): List<ResolveInfo> {
        val pm = context.packageManager
        val result = mutableListOf<ResolveInfo>()
        val leanbackIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        }
        result.addAll(pm.queryIntentActivities(leanbackIntent, 0))
        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        result.addAll(pm.queryIntentActivities(launcherIntent, 0))
        return result.distinctBy { it.activityInfo.packageName }
    }

    /**
     * 判断是否是系统应用
     */
    @JvmStatic
    @JvmOverloads
    fun isSystemApp(context: Context, packageName: String = context.packageName): Boolean {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        return (appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0) ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
    }

    /**
     * 获取应用banner
     */
    @JvmStatic
    @JvmOverloads
    fun loadAppBanner(context: Context, packageName: String = context.packageName): Drawable? {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        return appInfo.loadBanner(pm)
    }

    /**
     * 获取应用Icon
     */
    @JvmStatic
    @JvmOverloads
    fun loadAppIcon(context: Context, packageName: String = context.packageName): Drawable? {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        return appInfo.loadIcon(pm)
    }

    /**
     * 获取应用RoundIcon
     *
     * @param context     上下文
     * @param packageName 包名
     * @return Drawable? 如果未设置 roundIcon 或 API < 25 则返回 null
     */
    @JvmStatic
    @JvmOverloads
    @SuppressLint("PrivateApi")
    fun loadAppRoundIcon(context: Context, packageName: String = context.packageName): Drawable? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return null
        val pm = context.packageManager
        return try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val roundIconRes = appInfo.javaClass.getDeclaredField("roundIconRes").apply {
                isAccessible = true
            }.getInt(appInfo)
            if (roundIconRes != 0) pm.getDrawable(packageName, roundIconRes, appInfo) else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 获取应用Label
     */
    @JvmStatic
    @JvmOverloads
    fun loadAppLabel(context: Context, packageName: String = context.packageName): String {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        return appInfo.loadLabel(pm).toString()
    }

    /**
     * 判断当前横竖屏状态
     */
    @JvmStatic
    fun isLandscape(context: Context?): Boolean {
        if (context == null) return false
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val point = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(point)
        return point.x > point.y
    }

    /**
     * 根据包名获取版本号
     *
     * @param context     上下文
     * @param packageName 包名，默认为当前应用
     * @return 版本号，获取失败返回-1
     */
    @JvmStatic
    @JvmOverloads
    fun getVersionCode(context: Context, packageName: String = context.packageName): Long {
        return try {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, 0).longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0).versionCode.toLong()
            }
        } catch (_: Exception) {
            -1L
        }
    }

    /**
     * 根据包名获取版本名
     *
     * @param context     上下文
     * @param packageName 包名，默认为当前应用
     * @return 版本名，获取失败返回null
     */
    @JvmStatic
    @JvmOverloads
    fun getVersionName(context: Context, packageName: String = context.packageName): String {
        return try {
            val pm = context.packageManager
            pm.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 检查intent是否可以打开
     */
    @JvmStatic
    fun isIntentAvailable(context: Context, intent: Intent) = (intent.resolveActivity(context.packageManager) != null)

    /**
     * 判断字符串是否为合法的邮箱地址
     *
     * 使用 Android 内置的 [android.util.Patterns.EMAIL_ADDRESS] 进行匹配，
     * 能够覆盖绝大多数常见邮箱格式（如 user@example.com、user.name+tag@domain.co.uk 等）。
     *
     * @param email 待校验的字符串，可为 null
     * @return 如果字符串非空且符合邮箱格式则返回 true，否则返回 false
     *
     * 使用示例：
     * ```kotlin
     * // 基本用法
     * if (FunctionUtils.isValidEmail(input)) {
     *     // 邮箱格式正确
     * } else {
     *     // 邮箱格式错误
     * }
     *
     * // 安全处理可空字符串
     * val email: String? = userInput.text?.toString()
     * if (FunctionUtils.isValidEmail(email)) {
     *     proceedWithEmail(email!!)
     * }
     * ```
     */
    @JvmStatic
    fun isValidEmail(email: String?): Boolean {
        return !email.isNullOrBlank() && android.util.Patterns.EMAIL_ADDRESS.matcher(email).matches()
    }

    /**
     * 获取设备 UserAgent
     * 对返回的数据进行过滤，非 ASCII 字符（控制字符、中文等）转为 \\uXXXX 格式
     *
     * @param context 上下文
     * @return UserAgent 字符串，获取失败返回空字符串
     */
    @JvmStatic
    fun getUserAgent(context: Context): String {
        val userAgent = try {
            WebSettings.getDefaultUserAgent(context)
        } catch (_: Exception) {
            System.getProperty("http.agent")
        } ?: return ""
        val sb = StringBuilder()
        for (c in userAgent) {
            if (c !in '\u0020' until '\u007f') {
                sb.append(String.format("\\u%04x", c.code))
            } else {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * 判断设备是否已完成设置向导
     *
     * @param context 上下文
     * @return true 表示设备已完成设置向导
     */
    @JvmStatic
    fun isUserSetupComplete(context: Context): Boolean {
        return try {
            val userSetupComplete = Settings.Secure.getInt(context.contentResolver, "user_setup_complete", 0)
            val deviceProvisioned =
                Settings.Global.getInt(context.contentResolver, Settings.Global.DEVICE_PROVISIONED, 0)
            userSetupComplete != 0 && deviceProvisioned != 0
        } catch (_: Exception) {
            false
        }
    }

}
