package cn.pocket.assistant.storage

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Directory-descriptor traversal for shared/privileged files. Unsupported providers fail closed. */
object SecureScopedFiles {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    private val nofollow = LinkOption.NOFOLLOW_LINKS
    fun identity(root: File): JSONObject = openRoot(root).use { stream ->
        JSONObject().put("path", root.canonicalPath).put("file_key", stream.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey().toString())
    }
    fun execute(root: File, request: JSONObject, expectedRootKey: String? = null): JSONObject {
        val lock = locks.getOrPut(root.canonicalPath) { ReentrantLock() }
        lock.lockInterruptibly()
        try {
            val before = root.usableSpace
            val result = openRoot(root, expectedRootKey).use { base -> perform(base, request, root.canonicalFile) }
            if (request.getString("action") == "delete") result.put("free_bytes_before", before).put("free_bytes_after", root.usableSpace)
                .put("observed_free_delta", root.usableSpace - before).put("measurement_note", "实际可用空间变化可能包含系统同期活动。")
            return result
        } finally { lock.unlock() }
    }
    private fun openRoot(root: File, expectedRootKey: String? = null): SecureDirectoryStream<Path> {
        val canonical = root.canonicalFile.toPath()
        val expected = Files.readAttributes(canonical, BasicFileAttributes::class.java, nofollow)
        require(expected.isDirectory && expected.fileKey() != null) { "无法确认授权目录身份。" }
        if (expectedRootKey != null) {
            require(expectedRootKey.isNotBlank() && root.toPath().toAbsolutePath().normalize() == canonical && expected.fileKey().toString() == expectedRootKey) { "授权目录已被替换或重定向，请重新授权。" }
        }
        // Android grants traversal but not listing of ancestors such as /data. Open the
        // selected root directly, then compare the opened descriptor's inode identity.
        val initial = Files.newDirectoryStream(canonical)
        if (initial !is SecureDirectoryStream<Path>) { initial.close(); error("此系统文件提供方不支持安全目录句柄，增强文件操作未执行。") }
        try {
            val actual = initial.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey()
            require(expected.fileKey() == actual) { "授权目录身份已变化，请重新检查。" }
            return initial
        } catch (e: Exception) { initial.close(); throw e }
    }
    private fun parts(path: String): List<String> {
        require(!path.startsWith('/') && !path.startsWith('\\') && '\u0000' !in path && !Regex("^[A-Za-z]:").containsMatchIn(path)) { "需要授权目录内的相对路径。" }
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.none { it == ".." || '\\' in it }) { "无效路径。" }
        return parts
    }
    private fun directory(base: SecureDirectoryStream<Path>, path: String): SecureDirectoryStream<Path> {
        var current = base.newDirectoryStream(Paths.get("."), nofollow)
        try { parts(path).forEach { part -> val next = current.newDirectoryStream(Paths.get(part), nofollow); current.close(); current = next }; return current }
        catch (e: Exception) { current.close(); throw e }
    }
    private inline fun <T> parent(base: SecureDirectoryStream<Path>, path: String, action: (SecureDirectoryStream<Path>, Path) -> T): T {
        val pieces = parts(path); require(pieces.isNotEmpty()) { "操作必须指定具体文件。" }
        return directory(base, pieces.dropLast(1).joinToString("/")).use { action(it, Paths.get(pieces.last())) }
    }
    private fun attributes(dir: SecureDirectoryStream<Path>, name: Path) = dir.getFileAttributeView(name, BasicFileAttributeView::class.java, nofollow).readAttributes()
    private fun info(dir: SecureDirectoryStream<Path>, name: Path, path: String): JSONObject {
        val attr = attributes(dir, name)
        require(!attr.isSymbolicLink) { "不跟随符号链接。" }
        return JSONObject().put("path", path).put("name", name.toString()).put("directory", attr.isDirectory).put("bytes", attr.size())
            .put("modified", attr.lastModifiedTime().toMillis()).put("file_key", attr.fileKey()?.toString())
    }
    private fun open(dir: SecureDirectoryStream<Path>, name: Path, vararg options: StandardOpenOption): SeekableByteChannel {
        require(runCatching { attributes(dir, name).let { it.isRegularFile && !it.isSymbolicLink } }.getOrDefault(options.contains(StandardOpenOption.CREATE_NEW))) { "只操作普通文件，不跟随链接。" }
        val access = options.toSet<OpenOption>() + nofollow
        return if (StandardOpenOption.CREATE_NEW in options) dir.newByteChannel(name, access, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            else dir.newByteChannel(name, access)
    }
    private fun bytes(channel: SeekableByteChannel, max: Int = 65_536): ByteArray {
        channel.position(0)
        val output = ByteArrayOutputStream(); val buffer = ByteBuffer.allocate(8192)
        while (true) {
            interrupted(); buffer.clear(); val count = channel.read(buffer); if (count < 0) break
            require(output.size() + count <= max) { "文件超过读取上限。" }; output.write(buffer.array(), 0, count)
        }
        return output.toByteArray()
    }
    private fun digest(channel: SeekableByteChannel, max: Long = 64L * 1024 * 1024): String {
        channel.position(0); val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteBuffer.allocate(32768); var size = 0L
        while (true) { interrupted(); buffer.clear(); val n = channel.read(buffer); if (n < 0) break; size += n; require(size <= max) { "文件超过64MB校验上限。" }; hash.update(buffer.array(), 0, n) }
        return hex(hash.digest())
    }
    private fun hash(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun interrupted() { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
    private fun write(channel: SeekableByteChannel, data: ByteArray) {
        channel.position(0); val buffer = ByteBuffer.wrap(data)
        while (buffer.hasRemaining()) { interrupted(); channel.write(buffer) }
        channel.truncate(data.size.toLong()); if (channel is FileChannel) channel.force(true)
    }
    private fun verify(channel: SeekableByteChannel, request: JSONObject): String {
        val expected = request.optString("expected_sha256")
        require(expected.matches(Regex("[0-9a-f]{64}")) && digest(channel) == expected) { "文件摘要已变化，请重新检查。" }
        return expected
    }
    private fun perform(base: SecureDirectoryStream<Path>, request: JSONObject, root: File): JSONObject {
        val action = request.getString("action"); val path = request.optString("path")
        return when (action) {
            "list", "search", "scan" -> listing(base, path, request, action)
            "read", "inspect" -> parent(base, path) { dir, name ->
                val result = info(dir, name, path)
                if (!result.getBoolean("directory")) open(dir, name, StandardOpenOption.READ).use { channel ->
                    if (action == "read") { val data = bytes(channel); result.put("text", Utf8Text.decode(data)).put("sha256", hash(data)) }
                    else if (channel.size() <= 64L * 1024 * 1024) result.put("sha256", digest(channel))
                }
                result
            }
            "write", "append" -> parent(base, path) { dir, name ->
                require(Utf8Text.encode(request.getString("text")).size <= 65_536) { "写入最多64KB。" }
                val old = runCatching { attributes(dir, name) }.getOrNull()
                val options = if (old == null) arrayOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE) else arrayOf(StandardOpenOption.READ, StandardOpenOption.WRITE)
                open(dir, name, *options).use { channel ->
                    val before = if (old == null) ByteArray(0) else bytes(channel).also { require(hash(it) == request.optString("expected_sha256")) { "文件已变化，请重新读取。" } }
                    val data = Utf8Text.encode((if (action == "append") Utf8Text.decode(before) else "") + request.getString("text"))
                    require(data.size <= 65_536)
                    val backup = if (old == null) null else Paths.get(".pangdu-backup-${UUID.randomUUID()}")
                    if (backup != null) open(dir, backup, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { write(it, before) }
                    try {
                        write(channel, data)
                        check(digest(channel) == hash(data)) { "写后校验失败。" }
                        if (old != null) check(attributes(dir, name).fileKey() == old.fileKey()) { "路径在写入期间已被其他进程替换。" }
                    } catch (e: Exception) {
                        // Restore the opened inode, never reopen a potentially replaced pathname.
                        val wasInterrupted = Thread.interrupted()
                        try { if (old != null) runCatching { write(channel, before) }.onFailure { e.addSuppressed(it) } }
                        finally { if (wasInterrupted) Thread.currentThread().interrupt() }
                        throw e
                    }
                    info(dir, name, path).put("sha256", hash(data)).put("verified", true).put("atomic", false)
                        .put("backup_name", backup?.toString() ?: JSONObject.NULL).put("metadata", if (old == null) "新文件归当前执行身份所有，创建权限0600；不代表目标App可读取" else "已有文件保持原inode的所有者、权限及扩展属性")
                }
            }
            "copy", "move" -> parent(base, path) { sourceDir, sourceName ->
                parent(base, request.getString("destination")) { targetDir, targetName ->
                    open(sourceDir, sourceName, StandardOpenOption.READ).use { source ->
                        val expected = verify(source, request)
                        open(targetDir, targetName, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE).use { target ->
                            source.position(0); val buffer = ByteBuffer.allocate(32768); var copied = 0L
                            while (true) { interrupted(); buffer.clear(); val n = source.read(buffer); if (n < 0) break; copied += n; require(copied <= 64L * 1024 * 1024); buffer.flip(); while (buffer.hasRemaining()) target.write(buffer) }
                            if (target is FileChannel) target.force(true)
                            check(digest(target) == expected && digest(source) == expected) { "复制期间文件变化，源文件未删除。" }
                        }
                    }
                    if (action == "move") deleteOrTrash(base, request, false)
                    info(targetDir, targetName, request.getString("destination")).put("verified", true).put("atomic", false)
                }
            }
            "trash", "delete" -> deleteOrTrash(base, request, action == "trash")
            "restore" -> {
                val id = request.getString("trash_id"); require(id.matches(Regex("[a-f0-9-]{36}")))
                val metaName = Paths.get(".pangdu-trash-$id.json")
                val metadata = open(base, metaName, StandardOpenOption.READ).use { JSONObject(Utf8Text.decode(bytes(it))) }
                val source = ".pangdu-trash-$id.data"
                val destination = metadata.getString("path")
                val expected = metadata.getString("sha256")
                val sourceIdentity = attributes(base, Paths.get(source)).fileKey()
                open(base, Paths.get(source), StandardOpenOption.READ).use { check(digest(it) == expected) { "恢复副本摘要不匹配。" } }
                val rootKey = base.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey().toString()
                try {
                    AnchoredDirectoryOps.link(root, source, destination, rootKey)
                    val result = parent(base, destination) { dir, name ->
                        require(attributes(dir, name).fileKey() == sourceIdentity) { "恢复位置在操作期间已变化，原副本仍保留。" }
                        open(dir, name, StandardOpenOption.READ).use { check(digest(it) == expected) }
                        info(dir, name, destination)
                    }
                    require(attributes(base, Paths.get(source)).fileKey() == sourceIdentity)
                    base.deleteFile(Paths.get(source)); base.deleteFile(metaName)
                    result.put("restored", true).put("metadata_preserved", true)
                } catch (_: UnsupportedOperationException) {
                    // Filesystems or Android policy may reject hard links. The
                    // ordinary CREATE_NEW path still checks read/write permission.
                    // Preserve the original inode backup when only copying contents.
                    val restore = JSONObject().put("action", "copy").put("path", source).put("destination", destination).put("expected_sha256", expected)
                    perform(base, restore, root).put("restored", true).put("metadata_preserved", false).put("original_backup_retained", true)
                        .put("message", "内容已恢复；当前文件系统或执行权限不支持硬链接，原元数据副本仍保留。")
                }
            }
            "mkdir" -> AnchoredDirectoryOps.create(root, path, base.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey().toString())
            else -> error("不支持的安全文件操作。")
        }
    }
    private fun deleteOrTrash(base: SecureDirectoryStream<Path>, request: JSONObject, retain: Boolean): JSONObject = parent(base, request.getString("path")) { dir, name ->
        open(dir, name, StandardOpenOption.READ).use { verify(it, request) }
        val id = UUID.randomUUID().toString(); val quarantine = Paths.get(".pangdu-trash-$id.data")
        // renameat moves an entry inside anchored directories, never follows a substituted symlink.
        dir.move(name, base, quarantine)
        try { open(base, quarantine, StandardOpenOption.READ).use { verify(it, request) } }
        catch (e: Exception) { throw IllegalStateException("文件在操作期间变化，已隔离为${quarantine}，未永久删除。", e) }
        if (retain) {
            val metadata = JSONObject().put("path", request.getString("path")).put("sha256", request.getString("expected_sha256"))
            open(base, Paths.get(".pangdu-trash-$id.json"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { write(it, metadata.toString().toByteArray()) }
            JSONObject().put("trash_id", id).put("recoverable", true).put("released_bytes", 0)
        } else {
            val size = attributes(base, quarantine).size()
            base.deleteFile(quarantine)
            JSONObject().put("deleted", true).put("recoverable", false).put("removed_file_bytes", size).put("observed_free_delta", JSONObject.NULL)
        }
    }
    private fun listing(base: SecureDirectoryStream<Path>, start: String, request: JSONObject, action: String): JSONObject {
        val queue = ArrayDeque<String>(); queue.add(start)
        val rows = JSONArray(); val query = request.optString("query").lowercase(); var examined = 0
        val limit = if (action == "scan") 500 else request.optInt("limit", 100).coerceIn(1, 300)
        while (queue.isNotEmpty() && examined < 3000 && rows.length() < limit) {
            interrupted(); val path = queue.removeFirst()
            directory(base, path).use { dir ->
                for (entry in dir) {
                    interrupted(); if (++examined > 3000 || rows.length() >= limit) break
                    val name = entry.fileName; if (name.toString().startsWith(".pangdu-")) continue
                    val attr = attributes(dir, name); if (attr.isSymbolicLink) continue
                    val relative = listOf(path.trimEnd('/'), name.toString()).filter { it.isNotEmpty() }.joinToString("/")
                    if (query.isEmpty() || name.toString().lowercase().contains(query)) rows.put(info(dir, name, relative))
                    if (action != "list" && attr.isDirectory) queue.add(relative)
                }
            }
            if (action == "list") break
        }
        val result = JSONObject().put("files", rows).put("scanned", examined).put("truncated", queue.isNotEmpty() || rows.length() >= limit).put("secure_directory_handles", true)
        if (action == "scan") {
            val candidates = (0 until rows.length()).map { rows.getJSONObject(it) }.filter { !it.getBoolean("directory") }
            var budget = 128L * 1024 * 1024
            val hashes = mutableMapOf<String, MutableList<JSONObject>>()
            candidates.filter { it.optLong("bytes") in 1..64L * 1024 * 1024 }.groupBy { it.getLong("bytes") }.values.filter { it.size > 1 }.flatten().forEach { row ->
                interrupted(); val size = row.getLong("bytes")
                if (size <= budget) {
                    budget -= size
                    val digest = parent(base, row.getString("path")) { d, n -> open(d, n, StandardOpenOption.READ).use { digest(it) } }
                    hashes.getOrPut(digest) { mutableListOf() }.add(row)
                }
            }
            result.put("duplicates", JSONArray(hashes.filterValues { it.size > 1 }.map { (hash, files) -> JSONObject().put("sha256", hash).put("files", JSONArray(files)) }))
                .put("largest_files", JSONArray(candidates.sortedByDescending { it.getLong("bytes") }.take(30)))
                .put("format_check", "增强目录当前只检查元数据与重复摘要；格式校验未执行，不能判断文件损坏。")
        }
        return result
    }
}
