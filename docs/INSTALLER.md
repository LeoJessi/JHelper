# 本地应用安装

JHelper 提供 `Files.install(...)` 和 `AppInstaller.install(...)`，用于安装本地 APK 及部分包含 APK 的压缩包。支持 Android 5.0（API 21）及以上；具体安装结果由系统返回。

## 接入前准备

普通应用需要在宿主应用的 `AndroidManifest.xml` 中声明：

```xml
<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
```

Android 8.0（API 26）及以上，普通安装还需要用户在系统设置中允许当前应用安装未知来源应用。收到 `PERMISSION_REQUIRED` 后，宿主可使用 `AppInstaller.unknownSourcesSettingsIntent(context)` 引导用户前往设置，用户返回后需重新调用安装方法。Android 8.0 以下该方法返回系统安全设置页，页面和选项因设备而异。

安装结果接收器已在 JHelper 的 Manifest 中声明，会随库合并到宿主 Manifest，不需要额外注册。系统设置页及安装确认界面的启动、异常处理和用户提示由宿主负责。

安装、监听、确认返回和状态查询必须在安装结果接收器所在的同一进程调用；默认是宿主主进程。文件锁只保护临时目录，不代表会话存储或回调支持跨进程。多进程宿主应通过 IPC 将这些操作转交给接收器所在进程；当前模块不自动检测或阻止跨进程调用。

安装方法接收本地 `File` 或文件路径，调用方需确保文件存在且应用具有读取权限；当前接口不直接接收 `content://` URI，也不负责下载文件。压缩包解压和会话写入都在后台线程执行，回调在主线程执行。

安装前会将输入复制到应用私有缓存，再使用该副本。最多并行处理 2 个任务，另有 16 个排队位置；队列已满时回调 `FAILURE`。默认限制输入文件及解压出的 APK 总量分别不超过 1 GiB；如有更大安装包，可按业务需要显式设置 `maxBytes`。复制前会根据已知输入大小和缓存目录可用空间进行初步检查；可用空间随时可能变化，复制、解压和系统会话可能同时占用空间，检查通过也不保证安装不会因空间不足失败。各任务独立限额，不是全局磁盘配额。

对来源和身份有要求时，应从可信渠道获取完整输入文件的 SHA-256，并指定预期包名及适合业务的大小限制：

```kotlin
val options = AppInstaller.Options(
    maxBytes = 512L * 1024 * 1024,
    expectedSha256 = trustedSha256,
    expectedPackageName = "com.example.app"
)
Files.install(context, file, options = options) { result ->
    // 根据 result.status 处理状态。
}
```

摘要针对传入的整个文件；对压缩包而言不是其中某一个 APK。包名检查仅检查基础 APK 声明的身份，不等于验证发布者；可信摘要必须独立于不可信安装包获得。系统仍负责 APK 签名和安装兼容性验证。没有提供这些选项时，模块不会验证安装包是否来自预期发布者。

如果服务端只能提供 MD5，可以通过 `Options` 配置（接受 32 位十六进制字符串，大小写均可）：

```kotlin
val options = AppInstaller.Options(expectedMd5 = serverMd5)
Files.install(context, file, options = options) { result ->
    // 根据 result.status 处理状态。
}
```

MD5 同样针对完整输入文件，在复制私有副本时计算，格式错误或校验失败会返回 `FAILURE`，不会提交安装会话。需要限制大小、校验包名或同时校验 SHA-256 时，可在同一个 `Options` 中配置；同时提供两种摘要时，两项都必须匹配。`AppInstaller.installWithHandle` 也可以接收该 `Options`。

MD5 仅用于兼容现有服务端和发现意外损坏，不能可靠证明文件未被恶意替换。需要验证安装来源时，应优先使用从可信渠道获取的 SHA-256。

如需在排队、复制或解压阶段释放页面回调，可以使用立即返回的监听句柄：

```kotlin
val observation = AppInstaller.installWithHandle(context, file, options = options) { result ->
    // 处理安装状态。
}
// 页面不再需要回调时调用：
observation.stop()
```

`stop()` 会释放回调引用并移除该句柄关联的内部监听，不取消安装或系统会话，也不阻止状态持久化；已派发或正在执行的回调可能继续执行。即使在系统会话创建前调用，也不会在之后重新注册该句柄的监听。收到最终结果或 `RESULT_UNKNOWN` 后句柄也会释放回调。取得 sessionId 后，可以使用 `observe()` 注册新的监听；若之前通过 `stopObserving(sessionId)` 停止句柄关联的监听，该句柄也会释放回调引用。

> Google Play 对 `REQUEST_INSTALL_PACKAGES` 及安装用途有政策限制；准备上架时，应由宿主应用结合当时的政策检查权限、实际用途和提交材料。

## 普通安装

`silent` 默认为 `false`。下面是 `AppCompatActivity` 内的调用片段，同一时间只处理一个安装确认；具体的界面展示和状态保存由宿主实现。

```kotlin
import androidx.activity.result.contract.ActivityResultContracts
import top.jessi.jhelper.file.Files
import top.jessi.jhelper.file.install.AppInstaller
import java.io.File

// 以下成员及方法位于 Activity 内。
private var confirmationSessionId: Int? = null

private val installConfirmation = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
) {
    // 这只表示确认界面已返回，不表示安装成功。
    val sessionId = confirmationSessionId
    confirmationSessionId = null
    if (sessionId != null) {
        Thread { AppInstaller.onConfirmationFinished(sessionId) }.start()
    }
}

private fun installFile(file: File) {
    Files.install(this, file) { result ->
        if (result.sessionId >= 0) {
            // 持久保存 sessionId，供界面重建或进程重启后查询。
        }
        when (result.status) {
            AppInstaller.Status.PREPARING -> { /* 正在写入安装会话 */ }
            AppInstaller.Status.INSTALLING -> { /* 等待系统安装结果 */ }
            AppInstaller.Status.USER_ACTION_REQUIRED -> {
                val intent = result.confirmationIntent
                if (intent != null) {
                    confirmationSessionId = result.sessionId
                    installConfirmation.launch(intent)
                } else {
                    // 确认界面已不可恢复；先核实会话状态。
                }
            }
            AppInstaller.Status.SUCCESS -> { /* 系统报告安装成功 */ }
            AppInstaller.Status.PERMISSION_REQUIRED -> {
                startActivity(AppInstaller.unknownSourcesSettingsIntent(this))
            }
            AppInstaller.Status.FAILURE,
            AppInstaller.Status.SILENT_UNAVAILABLE,
            AppInstaller.Status.RESULT_UNKNOWN -> {
                // 根据 result.message 和 result.systemStatus 提示用户。
            }
        }
    }
}
```

示例中的 `confirmationSessionId` 需要由宿主在 Activity 重建时保存和恢复；并发安装时，每个会话的确认界面和 ID 需要分别关联。宿主应避免让安装回调长期持有已销毁的 Activity，并在重新创建界面后按需重新监听。

收到 `USER_ACTION_REQUIRED` 后，如果应用正处于后台，应由宿主通过通知等方式引导用户返回应用，再由用户启动确认界面；库不会主动弹出界面。启动确认界面或设置页失败时，由宿主处理设备上不存在对应 Activity 等异常。

## 静默安装

调用时显式设置 `silent = true`：

```kotlin
Files.install(context, file, silent = true) { result ->
    // 根据 result.status 处理进度、成功或失败。
}
```

静默模式是严格模式：先检查系统实际授予的安装权限或设备管理身份，条件不满足时返回 `SILENT_UNAVAILABLE`。即使通过检查，系统仍可能要求用户确认；此时库会尝试放弃会话并返回 `SILENT_UNAVAILABLE`，不会自动改为普通安装。放弃会话失败时返回 `RESULT_UNKNOWN`。声明权限或具有设备管理身份本身不能保证静默安装成功，具体以设备和系统结果为准。

## 状态与超时

同一次请求可能产生多个回调；中间状态可能因处理速度较快而被跳过。`Result` 中的 `message` 和 `systemStatus` 可能为空；`sessionId` 为负数表示未创建安装会话。

收到安装中、待确认或最终结果时，如果状态保存失败，当前监听者的 `message` 会提示重启后可能无法恢复；没有监听者时只能通过日志发现，不能保证进程重启后恢复该结果。

| 状态 | 含义 |
| --- | --- |
| `PREPARING` | 已创建会话，正在向系统会话写入 APK；在此之前可能已经完成压缩包解析和解压。 |
| `INSTALLING` | 已提交系统安装，或确认界面已经结束并在等待系统结果；不代表安装成功。 |
| `USER_ACTION_REQUIRED` | 系统要求用户操作。确认 Intent 可用时，宿主应引导用户启动；Intent 为空时按下方恢复说明处理。 |
| `SUCCESS` | 系统报告安装成功。 |
| `FAILURE` | 处理或安装失败；可结合 `message` 和 `systemStatus` 排查。 |
| `PERMISSION_REQUIRED` | Android 8.0 及以上，普通安装缺少未知来源安装授权。 |
| `SILENT_UNAVAILABLE` | 不满足静默安装条件，或系统要求用户确认且会话已被放弃。 |
| `RESULT_UNKNOWN` | 暂时无法确定最终结果；不代表安装失败或已取消。 |

静默安装在提交前启动 5 分钟的结果等待计时。普通安装等待用户确认时不计时；宿主在系统确认 Activity 返回后，于工作线程调用 `onConfirmationFinished(sessionId)`，才启动 5 分钟的结果等待计时。如果最终结果已经先到达，该方法返回 `false`，不影响最终结果。

Android 没有通用的“用户刚点击确认、系统开始安装”独立回调；确认 Activity 返回可能晚于实际安装开始，甚至晚于最终结果。因此，上述超时是等待结果的时间，不是精确的安装耗时。解析压缩包和向会话写入 APK 不计入该超时。如果宿主未通知确认 Activity 已返回，普通安装不会启动此超时。

超时只返回 `RESULT_UNKNOWN`，不会取消系统安装；后续系统返回的结果仍会尝试写入会话记录。计时器只在进程存活且正在监听时运行。静默安装在准备阶段更换监听后，会为提交时的有效监听启动计时；如果在提交过程中更换，则为新的有效监听重新计时。重新监听已提交的静默安装，或已记录确认界面结束的普通安装时，也会重新开始 5 分钟计时。

## 会话查询与恢复

创建会话后会发送 `PREPARING`，但中间状态可能被跳过，建议保存每次回调中大于等于 0 的 `sessionId`。如果准备阶段、参数或权限检查在创建会话之前失败，`sessionId` 为负数。

会话元数据保存在应用私有存储中。即使进程重启，只要系统随后仍投递结果广播且存储写入成功，最终状态也会被记录。以下方法需要在**工作线程**调用；`observe` 的结果回调仍在主线程执行。

| 方法 | 用途 |
| --- | --- |
| `getResult(context, sessionId)` | 查询指定会话；不存在时返回 `null`。 |
| `getResults(context)` | 查询尚未删除的所有记录。 |
| `checkSession(context, sessionId)` | 只读查询记录及当前系统会话是否存在；记录不存在或查询期间被替换时返回 `null`。 |
| `observe(context, sessionId, callback)` | 注册新的监听并发送当前状态；已有监听或记录不存在时返回 `false`。已结束会话只发送保存的最终状态。 |
| `clearResult(context, sessionId)` | 删除已结束的记录；进行中和结果未知的记录不能删除。 |
| `clearUnknownResult(context, sessionId)` | 删除结果未知、没有本进程监听且系统已无对应会话的记录。先核实实际安装状态；删除后迟到的结果会被忽略。 |
| `abandonPendingConfirmation(context, sessionId)` | 尝试放弃等待确认的系统会话；系统接受后返回 `true`，已有监听收到失败状态。 |

不再需要实时回调时，可调用 `AppInstaller.stopObserving(sessionId)` 释放当前监听。它不会取消系统安装，也不会阻止后续结果被保存；需要时可再通过 `observe` 注册新的监听。

系统确认 Intent 不写入磁盘。如果接收该广播的进程仍存活，查询待确认状态时可以取回 Intent；如果进程随后结束，查询可能返回 `USER_ACTION_REQUIRED`，但 `confirmationIntent` 为空。这时先核实系统安装界面或安装是否仍在进行；确需重新安装时，可在工作线程调用 `abandonPendingConfirmation` 放弃旧会话。该方法返回 `false` 时，可能是会话已结束或无法放弃，应先核实状态。

`checkSession` 的 `presence` 为 `PRESENT`、`ABSENT` 或 `UNAVAILABLE`。结果只反映查询时的系统会话存在性，不代表安装成功或失败；会话 ID 可能复用，`PRESENT` 也不能证明一定是原会话。系统状态可能在查询后立即变化，查询不会自动取消会话或修改保存的结果。

进程在提交前结束、系统强行停止应用、广播未投递或存储写入失败时，不能保证状态恢复。确认结果尚未写入时进程结束，也可能无法恢复计时阶段。会话 ID 由系统分配，设备重启后可能复用；新会话复用旧 ID 时会覆盖对应记录，因此不要将其当作永久唯一的业务 ID 或跨设备安装凭据。

## 格式范围与限制

| 格式 | 当前支持范围 |
| --- | --- |
| APK | 提交单个本地 APK，由系统检查其有效性、签名及设备兼容性。 |
| APKS | 支持可识别的 APK 集合；包含 `toc.pb` 的多 APK 变体暂不支持自动选择。 |
| APKM | 支持可识别的未加密 ZIP 结构；加密格式不支持。 |
| XAPK | 支持可识别的 APK 集合；包含 OBB 的包会返回失败，不会自动部署附加数据。 |
| ZIP | 支持包含可识别 APK 的压缩包；普通 ZIP 不一定是安装包。 |

多 APK 压缩包通过各 APK 的 Manifest 识别基础包、功能包和常见 ABI、密度、语言配置。实现会保留识别到的功能包和语言分包，并按模块选择设备支持的 ABI 和最接近的密度。未知配置、多基础包或无法识别的结构会返回失败；最终签名、依赖和设备兼容性仍由系统检查。当前未解析 bundletool 变体元数据，不能保证覆盖所有分包结构。

压缩包最多允许 4096 个条目、256 个 APK，提取出的 APK 合计默认最多 1 GiB；多 APK 解析时单个 Manifest 最多 4 MiB。安装需要足够空间保存临时文件和系统会话数据。压缩包完成解压后会尝试提前删除输入副本；工作目录在任务结束后清理。进程中途结束时，下次发起安装会尝试清理至少 24 小时前的残留目录，并通过文件锁跳过仍在使用的目录；系统也可能清理缓存。不会自动放弃未知状态的系统会话。

二进制 XML 解析器 `AndroidBinXmlParser.java` 基于 Android 开源项目 Apache License 2.0 代码，调整了包名和旧版 Android 的 Buffer 方法兼容性；许可证见项目根目录的 `LICENSE`。
