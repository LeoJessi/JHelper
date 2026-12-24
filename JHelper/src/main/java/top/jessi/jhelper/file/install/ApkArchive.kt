package top.jessi.jhelper.file.install

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/** 解包到私有目录，并根据 APK 自身的 Manifest 而不是文件名识别分包。 */
internal object ApkArchive {
    private const val MAX_ENTRIES = 4096
    private const val MAX_APKS = 256
    private const val MAX_MANIFEST = 4 * 1024 * 1024
    private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    private val abiNames = setOf("armeabi", "armeabi_v7a", "arm64_v8a", "x86", "x86_64", "mips", "mips64")
    private val densities = mapOf("ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240,
        "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640)

    private data class Part(val file: File, val pkg: String, val version: String, val split: String?,
                            val feature: Boolean, val module: String?)

    fun prepare(context: Context, file: File, work: File, options: AppInstaller.Options): List<File> {
        require(file.isFile && file.canRead()) { "安装文件不存在或不可读取" }
        require(options.maxBytes > 0) { "安装包大小限制必须大于零" }
        val expectedDigest = options.expectedSha256?.lowercase(Locale.ROOT)
        require(expectedDigest == null || expectedDigest.matches(Regex("[0-9a-f]{64}"))) { "SHA-256 格式无效" }
        val expectedMd5Digest = options.expectedMd5?.lowercase(Locale.ROOT)
        require(expectedMd5Digest == null || expectedMd5Digest.matches(Regex("[0-9a-f]{32}"))) { "MD5 格式无效" }
        require(options.expectedPackageName == null || options.expectedPackageName.isNotBlank()) { "预期包名不能为空" }
        val ext = file.extension.lowercase(Locale.ROOT)
        require(ext in setOf("apk", "apks", "apkm", "xapk", "zip")) { "不支持的安装包格式" }
        require(file.length() <= options.maxBytes) { "安装文件大小超过限制" }
        // 仅检查已知的输入副本大小；解压和系统会话仍可能需要更多空间。
        val available = work.usableSpace
        if (available > 0 && file.length() > available) throw IOException("安装临时目录可用空间不足")
        val snapshot = File(work, "input.$ext")
        val digest = if (expectedDigest != null) MessageDigest.getInstance("SHA-256") else null
        val md5 = if (expectedMd5Digest != null) MessageDigest.getInstance("MD5") else null
        var inputSize = 0L
        file.inputStream().buffered().use { input ->
            snapshot.outputStream().buffered().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n.toLong() > options.maxBytes - inputSize) throw IOException("安装文件大小超过限制")
                    inputSize += n
                    digest?.update(buffer, 0, n)
                    md5?.update(buffer, 0, n)
                    output.write(buffer, 0, n)
                }
            }
        }
        if (digest != null) {
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(actual == expectedDigest) { "安装文件 SHA-256 校验失败" }
        }
        if (md5 != null) {
            val actual = md5.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(actual == expectedMd5Digest) { "安装文件 MD5 校验失败" }
        }
        if (ext == "apk") return verifyPackage(context, listOf(snapshot), options)
        val extracted = mutableListOf<File>()
        var total = 0L
        var count = 0
        var toc = false
        ZipFile(snapshot).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (++count > MAX_ENTRIES) throw IOException("压缩包条目过多")
                if (entry.isDirectory) continue
                val name = entry.name.lowercase(Locale.ROOT)
                if (name == "toc.pb") toc = true
                if (name.endsWith(".obb")) throw IOException("安装包包含 OBB 附加数据，暂不支持自动部署")
                if (!name.endsWith(".apk")) continue
                if (extracted.size >= MAX_APKS) throw IOException("APK 数量过多")
                val output = File(work, "${extracted.size}.apk")
                zip.getInputStream(entry).use { input ->
                    output.outputStream().buffered().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n.toLong() > options.maxBytes - total) throw IOException("安装包解压大小超过限制")
                            total += n
                            out.write(buffer, 0, n)
                        }
                    }
                }
                extracted.add(output)
            }
        }
        if (!snapshot.delete()) Log.w("AppInstaller", "无法提前清理安装包副本：$snapshot")
        require(extracted.isNotEmpty()) { "压缩包中没有 APK，或压缩包格式不受支持" }
        if (extracted.size == 1) return verifyPackage(context, extracted, options)
        // bundletool 的 toc.pb 决定变体和设备定向，不能只依据 Manifest 猜测。
        require(!toc) { "暂不支持自动选择带 toc.pb 的多 APK 变体" }
        val parts = extracted.map { readManifest(it) }
        require(parts.map { it.pkg }.distinct().size == 1 && parts.map { it.version }.distinct().size == 1) {
            "压缩包包含多个包名或版本"
        }
        val base = parts.filter { it.split == null }
        require(base.size == 1) { "压缩包必须包含且仅包含一个基础 APK" }
        val names = parts.mapNotNull { it.split }
        require(names.size == names.distinct().size) { "压缩包包含重复分包或多个设备变体" }
        val features = parts.filter { it.split != null && it.feature }
        val result = mutableListOf(base.single())
        result.addAll(features)
        val configs = parts.filter { it.split != null && !it.feature }
        val featureNames = features.mapNotNull { it.split }.toSet()
        val grouped = configs.groupBy { it.module ?: "" }
        for ((module, group) in grouped) {
            require(module.isEmpty() || module in featureNames) { "配置分包缺少所属功能模块：$module" }
            val abis = mutableListOf<Pair<Part, String>>()
            val dpi = mutableListOf<Pair<Part, Int>>()
            for (part in group) {
                val split = part.split!!
                val prefix = if (module.isEmpty()) "config." else "$module.config."
                require(split.startsWith(prefix)) { "无法识别分包：$split" }
                val qualifier = split.removePrefix(prefix)
                when {
                    qualifier in abiNames -> abis.add(part to qualifier)
                    qualifier in densities -> dpi.add(part to densities.getValue(qualifier))
                    qualifier.matches(Regex("[a-z]{2,3}(?:_r[A-Z]{2})?")) || qualifier.matches(Regex("b[+][a-zA-Z0-9+]+")) -> result.add(part)
                    else -> throw IOException("无法安全识别配置分包：$split")
                }
            }
            if (abis.isNotEmpty()) {
                val supported = Build.SUPPORTED_ABIS.map { it.replace('-', '_') }
                val best = abis.filter { it.second in supported }.minByOrNull { supported.indexOf(it.second) }
                    ?: throw IOException("没有与设备兼容的 ABI 分包：$module")
                result.add(best.first)
            }
            if (dpi.isNotEmpty()) {
                val deviceDpi = context.resources.displayMetrics.densityDpi
                result.add(dpi.minByOrNull { kotlin.math.abs(it.second - deviceDpi) }!!.first)
            }
        }
        return verifyPackage(context, result.map { it.file }, options)
    }

    private fun verifyPackage(context: Context, apks: List<File>, options: AppInstaller.Options): List<File> {
        val expected = options.expectedPackageName ?: return apks
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageArchiveInfo(apks.first().absolutePath, 0)
            ?: throw IOException("无法读取基础 APK 的包信息")
        require(info.packageName == expected) { "安装包包名与预期不符" }
        return apks
    }

    private fun readManifest(apk: File): Part {
        val bytes = ZipFile(apk).use { zip ->
            val entry = zip.getEntry("AndroidManifest.xml") ?: throw IOException("APK 缺少 Manifest")
            zip.getInputStream(entry).use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (output.size() + n > MAX_MANIFEST) throw IOException("Manifest 过大")
                    output.write(buffer, 0, n)
                }
                output.toByteArray()
            }
        }
        val parser = AndroidBinXmlParser(ByteBuffer.wrap(bytes))
        while (parser.eventType != AndroidBinXmlParser.EVENT_END_DOCUMENT) {
            if (parser.eventType == AndroidBinXmlParser.EVENT_START_ELEMENT && parser.depth == 1 && parser.name == "manifest") {
                val attrs = mutableMapOf<String, String>()
                for (i in 0 until parser.attributeCount) {
                    val ns = parser.getAttributeNamespace(i)
                    val name = parser.getAttributeName(i)
                    val key = if (ns.isEmpty()) name else "$ns:$name"
                    if (key in setOf("package", "split", "configForSplit", "$ANDROID_NS:versionCode",
                            "$ANDROID_NS:versionCodeMajor", "$ANDROID_NS:isFeatureSplit")) {
                        attrs[key] = parser.getAttributeStringValue(i)
                    }
                }
                val pkg = attrs["package"].orEmpty()
                val version = attrs["$ANDROID_NS:versionCode"].orEmpty() + ":" + attrs["$ANDROID_NS:versionCodeMajor"].orEmpty()
                require(pkg.isNotEmpty() && attrs.containsKey("$ANDROID_NS:versionCode")) { "APK Manifest 缺少包名或版本" }
                return Part(apk, pkg, version, attrs["split"]?.takeIf { it.isNotEmpty() },
                    attrs["$ANDROID_NS:isFeatureSplit"] == "true", attrs["configForSplit"]?.takeIf { it.isNotEmpty() })
            }
            parser.next()
        }
        throw IOException("APK Manifest 无效")
    }
}
