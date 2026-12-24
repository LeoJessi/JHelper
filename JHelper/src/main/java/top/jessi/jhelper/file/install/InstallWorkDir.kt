package top.jessi.jhelper.file.install

import android.content.Context
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.UUID

/** 通过跨进程文件锁保护仍在使用的临时目录。 */
internal class InstallWorkDir private constructor(
    val directory: File,
    private val lockFile: RandomAccessFile,
    private val lock: FileLock
) : Closeable {
    override fun close() {
        synchronized(guard) {
            try {
                if (!directory.deleteRecursively()) Log.w(TAG, "无法清理安装临时目录：$directory")
            } finally {
                try { lock.release() } finally {
                    try { lockFile.close() } finally { active.remove(directory.name) }
                }
            }
        }
    }

    companion object {
        private const val TAG = "AppInstaller"
        private const val LOCK_NAME = ".lock"
        private const val MIN_AGE_MS = 24L * 60 * 60 * 1000
        private val guard = Any()
        private val active = HashSet<String>()

        fun create(context: Context): InstallWorkDir = synchronized(guard) {
            val root = File(context.cacheDir, "jhelper-install")
            if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
                throw IllegalStateException("无法创建安装临时目录")
            }
            val directory = File(root, UUID.randomUUID().toString())
            if (!directory.mkdir()) throw IllegalStateException("无法创建安装临时目录")
            try {
                val file = RandomAccessFile(File(directory, LOCK_NAME), "rw")
                try {
                    val lock = file.channel.lock()
                    active.add(directory.name)
                    InstallWorkDir(directory, file, lock)
                } catch (e: Exception) {
                    file.close()
                    throw e
                }
            } catch (e: Exception) {
                directory.deleteRecursively()
                throw e
            }
        }

        /** 只处理足够旧、名称有效、未被任何安装任务持锁的目录。 */
        fun cleanStale(context: Context) = synchronized(guard) {
            val root = File(context.cacheDir, "jhelper-install")
            val cutoff = System.currentTimeMillis() - MIN_AGE_MS
            val children = root.listFiles() ?: return@synchronized
            for (directory in children) {
                try {
                    if (directory.name in active || !directory.isDirectory || directory.canonicalFile.parentFile != root.canonicalFile ||
                        UUID.fromString(directory.name).toString() != directory.name ||
                        directory.lastModified() <= 0 || directory.lastModified() > cutoff) continue
                    RandomAccessFile(File(directory, LOCK_NAME), "rw").use { file ->
                        val lock = try { file.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
                        if (lock != null) {
                            try {
                                if (!directory.deleteRecursively()) Log.w(TAG, "无法清理安装临时目录：$directory")
                            } finally {
                                lock.release()
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "跳过无法清理的安装临时目录：$directory", e)
                }
            }
        }
    }
}
