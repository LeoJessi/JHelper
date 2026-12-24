package top.jessi.jhelper.file

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import top.jessi.jhelper.file.install.AppInstaller
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.Locale

/**
 * Created by Jessi on 2023/4/1 15:08
 * Email：17324719944@189.cn
 * Describe：操作文件工具类
 */
object Files {

    private const val TAG = "Files"

    /* M3U 查询相关常量 */
    private val M3U_URI = MediaStore.Files.getContentUri("external")
    private val M3U_PROJECTION = arrayOf(MediaStore.Files.FileColumns.DATA, MediaStore.Files.FileColumns.DISPLAY_NAME)
    private const val M3U_SELECTION = ("(${MediaStore.Files.FileColumns.MIME_TYPE} IN (?, ?, ?)"
            + " OR LOWER(${MediaStore.Files.FileColumns.DATA}) LIKE ?"
            + " OR LOWER(${MediaStore.Files.FileColumns.DATA}) LIKE ?)")
    private val M3U_SELECTION_ARGS =
        arrayOf("audio/x-mpegurl", "application/x-mpegurl", "audio/mpegurl", "%.m3u", "%.m3u8")

    /**
     * 判断文件是否存在
     *
     * @param file 文件
     * @return true表示文件存在，false表示文件不存在
     */
    @JvmStatic
    fun isExists(file: File): Boolean {
        return file.exists()
    }

    /**
     * 判断文件是否存在
     *
     * @param path 文件路径
     * @return true表示文件存在，false表示文件不存在
     */
    @JvmStatic
    fun isExists(path: String): Boolean {
        return !TextUtils.isEmpty(path) && File(path).exists()
    }

    /**
     * 获取文件类型
     *
     * @param file 文件
     * @return 文件类型
     */
    @JvmStatic
    fun getFileMimeType(file: File): String {
        if (!file.exists() || file.isDirectory) {
            return "vnd.android.document/directory"
        }
        var extension = MimeTypeMap.getFileExtensionFromUrl(file.absolutePath)
        if (TextUtils.isEmpty(extension)) {
            val fileName = file.name
            val lastDotIndex = fileName.lastIndexOf(".")
            if (lastDotIndex != -1 && lastDotIndex < fileName.length - 1) {
                extension = fileName.substring(lastDotIndex + 1).lowercase(Locale.getDefault())
            }
        }
        if (!TextUtils.isEmpty(extension)) {
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            if (!mimeType.isNullOrEmpty()) {
                return mimeType
            }
        }
        return "application/octet-stream"
    }

    /**
     * 获取文件大小
     *
     * @param file 文件
     * @return 文件大小（单位：字节）
     */
    @JvmStatic
    fun getSize(file: File): Long {
        return if (file.exists()) file.length() else 0
    }

    /**
     * 获取文件大小
     *
     * @param path 文件路径
     * @return 文件大小（单位：字节）
     */
    @JvmStatic
    fun getSize(path: String): Long {
        if (TextUtils.isEmpty(path)) return 0
        val file = File(path)
        return if (file.exists()) file.length() else 0
    }

    /**
     * 创建目录
     *
     * @param dir 目录
     * @return true：创建成功 false：创建失败
     */
    @JvmStatic
    fun createDir(dir: File): Boolean {
        var isSuccess = false
        if (!dir.exists()) isSuccess = dir.mkdirs()
        return isSuccess
    }

    /**
     * 创建目录
     *
     * @param dirPath 目录路径
     * @return true：创建成功 false：创建失败
     */
    @JvmStatic
    fun createDir(dirPath: String): Boolean {
        var isSuccess = false
        val file = File(dirPath)
        if (!file.exists()) isSuccess = file.mkdirs()
        return isSuccess
    }

    /**
     * 创建文件
     *
     * @param file 文件
     * @return true：创建成功 false：创建失败
     */
    @JvmStatic
    fun create(file: File): Boolean {
        if (file.exists()) return false
        try {
            val parentFile = file.parentFile
            if (parentFile != null && !parentFile.exists()) {
                if (!parentFile.mkdirs()) {
                    Log.w("Files", "create parent dir failed: ${parentFile.absolutePath}")
                    return false
                }
            }
            return file.createNewFile()
        } catch (e: IOException) {
            Log.w("Files", "create file failed: ${file.absolutePath}", e)
            return false
        }
    }

    /**
     * 创建文件
     *
     * @param filePath 文件路径
     * @return true：创建成功 false：创建失败
     */
    @JvmStatic
    fun create(filePath: String): Boolean {
        return create(File(filePath))
    }

    /**
     * 创建文件
     *
     * @param fileDir 文件目录
     * @param fileName 文件名
     * @return true：创建成功 false：创建失败
     */
    @JvmStatic
    fun create(fileDir: String, fileName: String): Boolean {
        return create(File(fileDir, fileName))
    }

    /**
     * 关闭 Closeable 对象
     *
     * @param closeable Closeable 对象
     */
    @JvmStatic
    fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (e: IOException) {
            Log.w(TAG, "operation failed", e)
        }
    }

    /**
     * 复制文件
     *
     * @param sourceFile 资源文件
     * @param targetFile 目标文件
     * @return 是否复制成功
     */
    @JvmStatic
    fun copyFile(sourceFile: File, targetFile: File): Boolean {
        return copyFile(sourceFile.absolutePath, targetFile.absolutePath)
    }

    /**
     * 复制文件
     *
     * @param sourceFilePath 资源文件路径
     * @param targetFilePath 目标文件路径
     * @return 是否复制成功
     */
    @JvmStatic
    fun copyFile(sourceFilePath: String, targetFilePath: String): Boolean {
        var sourceChannel: FileChannel? = null
        var targetChannel: FileChannel? = null
        var isSuccess = false
        try {
            val sourceFile = File(sourceFilePath)
            val targetFile = File(targetFilePath)
            if (!sourceFile.exists()) return false
            if (!isExists(targetFilePath)) if (!create(targetFilePath)) return false
            sourceChannel = FileInputStream(sourceFile).channel
            targetChannel = FileOutputStream(targetFile).channel
            sourceChannel.transferTo(0, sourceChannel.size(), targetChannel)
            isSuccess = true
        } catch (e: Exception) {
            Log.w(TAG, "operation failed", e)
        } finally {
            closeQuietly(sourceChannel)
            closeQuietly(targetChannel)
        }
        return isSuccess
    }

    /**
     * 移动文件（支持跨分区移动）
     *
     * @param sourceFile 资源文件
     * @param targetFile 目标文件
     * @return 是否移动成功
     */
    @JvmStatic
    fun moveFile(sourceFile: File, targetFile: File): Boolean {
        return moveFile(sourceFile.absolutePath, targetFile.absolutePath)
    }

    /**
     * 移动文件（支持跨分区移动）
     *
     * @param sourceFilePath 资源文件路径
     * @param targetFilePath 目标文件路径
     * @return 是否移动成功
     */
    @JvmStatic
    fun moveFile(sourceFilePath: String, targetFilePath: String): Boolean {
        try {
            val sourceFile = File(sourceFilePath)
            if (!sourceFile.exists()) return false
            if (!isExists(targetFilePath)) if (!create(targetFilePath)) return false
            val targetFile = File(targetFilePath)
            // 优先使用 renameTo（同分区高效移动）
            if (sourceFile.renameTo(targetFile)) return true
            // renameTo 失败时（跨分区），回退到 copy + delete
            if (copyFile(sourceFilePath, targetFilePath)) {
                return delete(sourceFilePath)
            }
            return false
        } catch (e: Exception) {
            Log.w("Files", "move file failed: $sourceFilePath -> $targetFilePath", e)
            return false
        }
    }

    /**
     * 删除文件或目录（迭代方式，避免深层嵌套导致栈溢出）
     *
     * @param file 文件或目录
     * @return true：删除成功 false：删除失败
     */
    @JvmStatic
    fun delete(file: File): Boolean {
        return delete(file.absolutePath)
    }

    /**
     * 删除文件或目录（迭代方式，避免深层嵌套导致栈溢出）
     *
     * @param path 文件或目录的路径
     * @return true：删除成功 false：删除失败
     */
    @JvmStatic
    fun delete(path: String): Boolean {
        if (!isExists(path)) return false
        val root = File(path)
        if (root.isFile) return root.delete()
        // 使用栈迭代删除，避免递归栈溢出
        val fileStack: ArrayDeque<File> = ArrayDeque()
        fileStack.addLast(root)
        val dirsToDelete = mutableListOf<File>()
        while (fileStack.isNotEmpty()) {
            val current = fileStack.removeLast()
            val children = current.listFiles()
            if (children.isNullOrEmpty()) {
                if (!current.delete()) return false
            } else {
                dirsToDelete.add(current)
                for (child in children) {
                    if (child.isDirectory) {
                        fileStack.addLast(child)
                    } else {
                        if (!child.delete()) return false
                    }
                }
            }
        }
        // 从子到父依次删除目录
        for (dir in dirsToDelete.reversed()) {
            if (!dir.delete()) return false
        }
        return true
    }

    /**
     * 清空目录中的文件和子目录，保留该目录本身。
     * 目录符号链接只删除链接，不删除链接指向的内容。
     *
     * @param dir 要清空的目录
     * @return true：清空成功（包括空目录）；false：目录不存在、不是目录或清空失败，可能已删除部分内容
     */
    @JvmStatic
    fun clearDir(dir: File): Boolean {
        try {
            if (!dir.isDirectory) return false
            val children = dir.listFiles() ?: return false
            val fileStack: ArrayDeque<File> = ArrayDeque()
            children.forEach { fileStack.addLast(it) }
            val dirsToDelete = mutableListOf<File>()
            while (fileStack.isNotEmpty()) {
                val current = fileStack.removeLast()
                // 先规范化父目录，避免父路径中的链接影响对当前项的判断。
                val parent = current.parentFile ?: return false
                val normalized = File(parent.canonicalFile, current.name)
                val isSymbolicLink = normalized.absoluteFile != normalized.canonicalFile
                if (current.isDirectory && !isSymbolicLink) {
                    val nested = current.listFiles() ?: return false
                    dirsToDelete.add(current)
                    nested.forEach { fileStack.addLast(it) }
                } else if (!current.delete()) {
                    return false
                }
            }
            for (childDir in dirsToDelete.asReversed()) {
                if (!childDir.delete()) return false
            }
            return true
        } catch (e: IOException) {
            Log.w(TAG, "clear directory failed: ${dir.absolutePath}", e)
            return false
        } catch (e: SecurityException) {
            Log.w(TAG, "clear directory failed: ${dir.absolutePath}", e)
            return false
        }
    }

    /**
     * 清空目录中的文件和子目录，保留该目录本身。
     *
     * @param dirPath 要清空的目录路径
     * @return true：清空成功（包括空目录）；false：路径为空、目录不存在、不是目录或清空失败，可能已删除部分内容
     */
    @JvmStatic
    fun clearDir(dirPath: String): Boolean {
        if (dirPath.isEmpty()) return false
        return clearDir(File(dirPath))
    }

    /**
     * 获取目录下最后修改时间最新的文件，不递归搜索子目录。
     * 如果多个文件的修改时间相同，返回其中一个。
     *
     * @param dir 要搜索的目录
     * @return 最新文件；目录不存在、不是目录、无法读取或没有文件时返回 null
     */
    @JvmStatic
    fun getLatestFile(dir: File): File? {
        return try {
            if (!dir.isDirectory) return null
            dir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
        } catch (e: SecurityException) {
            Log.w(TAG, "get latest file failed: ${dir.absolutePath}", e)
            null
        }
    }

    /**
     * 获取目录下最后修改时间最新的文件，不递归搜索子目录。
     *
     * @param dirPath 要搜索的目录路径
     * @return 最新文件；路径为空、目录不存在、不是目录、无法读取或没有文件时返回 null
     */
    @JvmStatic
    fun getLatestFile(dirPath: String): File? {
        if (dirPath.isEmpty()) return null
        return getLatestFile(File(dirPath))
    }

    /**
     * 读取文件内容
     *
     * @param file 文件
     * @return 文件内容
     */
    @JvmStatic
    fun read(file: File): String {
        if (!file.exists() || file.length() <= 0) return ""
        try {
            FileInputStream(file).use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    return reader.lineSequence().joinToString("\n")
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "read file failed: ${file.absolutePath}", e)
            return ""
        }
    }

    /**
     * 读取文件内容
     *
     * @param filePath 文件路径
     * @return 文件内容
     */
    @JvmStatic
    fun read(filePath: String): String {
        if (!isExists(filePath) || File(filePath).length() <= 0) return ""
        try {
            val file = File(filePath)
            FileInputStream(file).use { inputStream ->
                BufferedReader(InputStreamReader(inputStream)).use { reader ->
                    return reader.lineSequence().joinToString("\n")
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "read file failed: $filePath", e)
            return ""
        }
    }

    /**
     * 将字符串写入指定文件（使用 UTF-8 编码）
     *
     * @param file   文件
     * @param content 内容
     * @param append  是否追加
     */
    @JvmStatic
    fun write(file: File, content: String, append: Boolean): Boolean {
        return write(file.absolutePath, content, append)
    }

    /**
     * 将字符串写入指定文件（使用 UTF-8 编码）
     *
     * @param filePath 文件路径
     * @param content  内容
     * @param append   是否追加
     */
    @JvmStatic
    fun write(filePath: String, content: String, append: Boolean): Boolean {
        var outputStream: FileOutputStream? = null
        var writer: java.io.OutputStreamWriter? = null
        try {
            outputStream = FileOutputStream(filePath, append)
            writer = java.io.OutputStreamWriter(outputStream, Charsets.UTF_8)
            writer.write(content)
            writer.flush()
            return true
        } catch (e: IOException) {
            Log.w("Files", "write file failed: $filePath", e)
            return false
        } finally {
            closeQuietly(writer)
            closeQuietly(outputStream)
        }
    }

    /**
     * 获取设备图片总数
     */
    @JvmStatic
    fun getImageTotal(context: Context): Int {
        return queryMediaCount(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
    }

    /**
     * 获取设备视频总数
     */
    @JvmStatic
    fun getVideoTotal(context: Context): Int {
        return queryMediaCount(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
    }

    /**
     * 获取设备音频总数
     */
    @JvmStatic
    fun getAudioTotal(context: Context): Int {
        return queryMediaCount(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
    }

    /**
     * 通用查询媒体数量，确保 Cursor 被正确关闭
     */
    private fun queryMediaCount(context: Context, uri: android.net.Uri): Int {
        val cursor = context.contentResolver.query(uri, null, null, null, null) ?: return 0
        return cursor.use { it.count }
    }

    /**
     * 获取设备M3U列表总数
     */
    @JvmStatic
    fun getM3UTotal(context: Context): Int {
        val cursor = context.contentResolver.query(
            M3U_URI, M3U_PROJECTION, M3U_SELECTION, M3U_SELECTION_ARGS, null
        ) ?: return 0
        return cursor.use { it.count }
    }

    /**
     * 获取设备图片列表
     *
     * @param pageSize 每页查询大小
     * @param curPage 当前查询页（从0开始）
     */
    @JvmStatic
    fun getImageList(context: Context, pageSize: Int, curPage: Int): MutableList<File> {
        val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC LIMIT $pageSize OFFSET ${pageSize * curPage}"
        return queryMediaFiles(
            context,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            null,
            null,
            null,
            sortOrder,
            MediaStore.Images.Media.DATA
        )
    }

    /**
     * 获取设备视频列表
     *
     * @param pageSize 每页查询大小
     * @param curPage 当前查询页（从0开始）
     */
    @JvmStatic
    fun getVideoList(context: Context, pageSize: Int, curPage: Int): MutableList<File> {
        val sortOrder = "${MediaStore.Video.Media.DATE_MODIFIED} DESC LIMIT $pageSize OFFSET ${pageSize * curPage}"
        return queryMediaFiles(
            context,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            null,
            null,
            null,
            sortOrder,
            MediaStore.Video.Media.DATA
        )
    }

    /**
     * 获取设备音频列表
     *
     * @param pageSize 每页查询大小
     * @param curPage 当前查询页（从0开始）
     */
    @JvmStatic
    fun getAudioList(context: Context, pageSize: Int, curPage: Int): MutableList<File> {
        val sortOrder = "${MediaStore.Audio.Media.DATE_MODIFIED} DESC LIMIT $pageSize OFFSET ${pageSize * curPage}"
        return queryMediaFiles(
            context,
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            null,
            null,
            null,
            sortOrder,
            MediaStore.Audio.Media.DATA
        )
    }

    /**
     * 获取设备M3U列表
     *
     * @param pageSize 每页查询大小
     * @param curPage 当前查询页（从0开始）
     */
    @JvmStatic
    fun getM3UList(context: Context, pageSize: Int, curPage: Int): MutableList<File> {
        val sortOrder =
            "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC LIMIT $pageSize OFFSET ${pageSize * curPage}"
        return queryMediaFiles(
            context, M3U_URI, M3U_PROJECTION, M3U_SELECTION, M3U_SELECTION_ARGS,
            sortOrder, MediaStore.Files.FileColumns.DATA
        )
    }

    // ==================== 通用私有方法 ====================

    /**
     * 通用查询媒体文件列表（完整参数版，使用 LIMIT/OFFSET 真分页）
     */
    @SuppressLint("Range")
    private fun queryMediaFiles(
        context: Context, uri: android.net.Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?, dataColumn: String
    ): MutableList<File> {
        val cursor = context.contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)
            ?: return ArrayList()
        return cursor.use {
            val fileList = ArrayList<File>()
            while (it.moveToNext()) {
                val filePath = it.getString(it.getColumnIndexOrThrow(dataColumn))
                fileList.add(File(filePath))
            }
            fileList
        }
    }

    /**
     * 获取文件的 MD5 值（通过文件路径）
     *
     * @param filePath 文件路径
     * @return 文件 MD5 字符串（小写），文件不存在或读取失败时返回空字符串
     */
    @JvmStatic
    fun getFileMd5(filePath: String): String {
        if (!isExists(filePath)) return ""
        return getFileDigest(File(filePath), "MD5")
    }

    /**
     * 获取文件的 MD5 值（通过 File 对象）
     *
     * @param file 文件对象
     * @return 文件 MD5 字符串（小写），文件不存在或读取失败时返回空字符串
     */
    @JvmStatic
    fun getFileMd5(file: File): String {
        if (!file.exists() || file.isDirectory) return ""
        return getFileDigest(file, "MD5")
    }

    /**
     * 通用文件摘要算法，支持 MD5 / SHA-1 / SHA-256 等
     *
     * @param file      文件对象
     * @param algorithm 算法名称，如 "MD5"、"SHA-1"、"SHA-256"
     * @return 摘要字符串（小写），失败时返回空字符串
     */
    @JvmStatic
    @JvmOverloads
    fun getFileDigest(file: File, algorithm: String = "MD5"): String {
        if (!file.exists() || file.isDirectory) return ""
        try {
            val digest = MessageDigest.getInstance(algorithm)
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(8192)
                var read: Int
                while (fis.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.w(TAG, "getFileDigest failed: ${file.absolutePath}, algorithm=$algorithm", e)
            return ""
        }
    }

    /**
     * 借助第三方软件打开文件
     * 需先在AndroidManifest.xml 注册 provider
     *
     * <provider
     *     android:name="androidx.core.content.FileProvider"
     *     android:authorities="${applicationId}.fileprovider"
     *     android:exported="false"
     *     android:grantUriPermissions="true">
     *     <meta-data
     *         android:name="android.support.FILE_PROVIDER_PATHS"
     *         android:resource="@xml/file_provider_paths" />
     * </provider>
     */
    @JvmStatic
    fun openToExternal(context: Context, file: File): Boolean {
        if (!file.exists()) return false
        val intent = Intent()
        intent.action = Intent.ACTION_VIEW
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        intent.setDataAndType(uri, getFileMimeType(file))
        // 用于检查是否存在一个Activity能够响应特定的Intent。如果返回值为null，表示没有找到匹配的Activity
        if (intent.resolveActivity(context.packageManager) == null) return false
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "open to external failure: ${file.absolutePath}", e)
            return false
        }
        return true
    }

    /** 默认普通安装；silent 为 true 时严格静默。 */
    @JvmStatic
    @JvmOverloads
    fun install(context: Context, path: String, silent: Boolean = false, callback: AppInstaller.Callback) {
        AppInstaller.install(context, path, silent, callback)
    }

    /** 可指定文件大小上限、可信摘要和预期包名。 */
    @JvmStatic
    @JvmOverloads
    fun install(context: Context, path: String, silent: Boolean = false, options: AppInstaller.Options, callback: AppInstaller.Callback) {
        AppInstaller.install(context, path, silent, options, callback)
    }

    /** 回调在主线程执行，用户确认 Intent 由调用方负责启动。 */
    @JvmStatic
    @JvmOverloads
    fun install(context: Context, file: File, silent: Boolean = false, callback: AppInstaller.Callback) {
        AppInstaller.install(context, file, silent, callback)
    }

    /** 可指定文件大小上限、可信摘要和预期包名。 */
    @JvmStatic
    @JvmOverloads
    fun install(context: Context, file: File, silent: Boolean = false, options: AppInstaller.Options, callback: AppInstaller.Callback) {
        AppInstaller.install(context, file, silent, options, callback)
    }

}
