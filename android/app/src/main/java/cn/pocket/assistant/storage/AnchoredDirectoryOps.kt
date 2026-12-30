package cn.pocket.assistant.storage

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

/** Public Android descriptor APIs cover mkdir/link, which SecureDirectoryStream omits. */
internal object AnchoredDirectoryOps {
    private fun openDirectory(path: String): ParcelFileDescriptor {
        // O_DIRECTORY is not exposed by Android's public SDK. Check the opened
        // descriptor, and use O_NONBLOCK so a substituted FIFO cannot block us.
        val descriptor = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        return try {
            require(OsConstants.S_ISDIR(Os.fstat(descriptor).st_mode)) { "路径不是目录。" }
            ParcelFileDescriptor.dup(descriptor)
        } finally { Os.close(descriptor) }
    }
    private fun parts(path: String): List<String> {
        val values = path.split('/').filter { it.isNotEmpty() && it != "." }
        require(values.isNotEmpty() && !path.startsWith('/') && '\u0000' !in path && values.none { it == ".." || '\\' in it })
        return values
    }
    private fun anchor(descriptor: ParcelFileDescriptor) = "/proc/self/fd/${descriptor.fd}"
    private fun parent(root: File, relative: String, rootKey: String): Pair<ParcelFileDescriptor, String> {
        val segments = parts(relative)
        require(root.absoluteFile.toPath().normalize() == root.canonicalFile.toPath()) { "授权根目录已重定向。" }
        var current = openDirectory(root.absolutePath)
        try {
            val identity = Files.readAttributes(Paths.get(anchor(current)), BasicFileAttributes::class.java).fileKey()?.toString()
            require(identity != null && identity == rootKey) { "授权根目录身份已变化。" }
            segments.dropLast(1).forEach { piece ->
                val next = openDirectory("${anchor(current)}/$piece")
                current.close(); current = next
            }
            return current to segments.last()
        } catch (e: Exception) { current.close(); throw e }
    }
    fun create(root: File, relative: String, rootKey: String): JSONObject {
        val (descriptor, name) = parent(root, relative, rootKey)
        descriptor.use {
            val path = "${anchor(it)}/$name"
            Os.mkdir(path, OsConstants.S_IRWXU)
            val stat = Os.lstat(path)
            check(OsConstants.S_ISDIR(stat.st_mode)) { "新目录在创建后被替换。" }
            return JSONObject().put("path", relative).put("directory", true).put("created", true).put("owner_uid", stat.st_uid).put("requested_mode", "0700")
        }
    }
    fun link(root: File, source: String, destination: String, rootKey: String) {
        val (sourceDescriptor, sourceName) = parent(root, source, rootKey)
        sourceDescriptor.use { from ->
            val (targetDescriptor, targetName) = parent(root, destination, rootKey)
            targetDescriptor.use { to ->
                try { Os.link("${anchor(from)}/$sourceName", "${anchor(to)}/$targetName") }
                catch (e: ErrnoException) {
                    if (e.errno in setOf(OsConstants.EOPNOTSUPP, OsConstants.EXDEV, OsConstants.EPERM, OsConstants.EACCES)) {
                        // Android SELinux may disallow link through /proc/self/fd even
                        // when descriptor-relative reads and a new file are allowed.
                        // The caller may attempt a scoped CREATE_NEW content copy;
                        // that path still applies filesystem permissions itself.
                        throw UnsupportedOperationException("文件系统或当前身份不支持硬链接恢复", e)
                    }
                    throw e
                }
            }
        }
    }
}
