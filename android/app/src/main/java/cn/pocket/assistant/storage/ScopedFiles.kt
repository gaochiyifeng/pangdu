package cn.pocket.assistant.storage

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** Paths are relative to a user-selected scope. Symlinks are never traversed. */
object ScopedFiles {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    fun resolve(root: File, path: String): File {
        require(!path.startsWith('/') && !path.startsWith('\\') && !Regex("^[A-Za-z]:").containsMatchIn(path) && !File(path).isAbsolute && '\u0000' !in path && path.split('/', '\\').none { it == ".." }) { "只能使用授权目录内的相对路径。" }
        val base = root.canonicalFile
        var cursor = base
        path.split('/').filter { it.isNotEmpty() && it != "." }.forEach {
            cursor = File(cursor, it)
            require(!Files.isSymbolicLink(cursor.toPath())) { "不跟随符号链接。" }
        }
        val target = cursor.canonicalFile
        require(target == base || target.path.startsWith(base.path + File.separator)) { "路径超出授权目录。" }
        return target
    }
    fun hash(file: File, maxBytes: Long = Long.MAX_VALUE): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(32 * 1024); var size = 0L
        while (true) { if (Thread.currentThread().isInterrupted) throw InterruptedException(); val n = input.read(buffer); if (n < 0) break; size += n; require(size <= maxBytes) { "文件超过校验上限。" }; digest.update(buffer, 0, n) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    fun execute(root: File, request: JSONObject): JSONObject {
        val lock = locks.getOrPut(root.canonicalPath) { ReentrantLock() }
        lock.lockInterruptibly()
        try { return executeLocked(root, request) } finally { lock.unlock() }
    }
    private fun executeLocked(root: File, request: JSONObject): JSONObject {
        require(root.isDirectory) { "授权目录不存在或当前身份不可访问。" }
        val path = request.optString("path")
        val file = resolve(root, path)
        val action = request.getString("action")
        return when (action) {
            "list", "search" -> {
                require(file.isDirectory) { "目标不是目录。" }
                val recursive = action == "search"
                val query = request.optString("query").lowercase()
                val limit = request.optInt("limit", 100).coerceIn(1, 500)
                val queue = ArrayDeque<File>(); queue.add(file)
                val results = JSONArray(); var scanned = 0; var truncated = false
                while (queue.isNotEmpty() && scanned < 5000 && results.length() < limit) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val dir = queue.removeFirst()
                    val entries = dir.listFiles() ?: continue
                    for (entry in entries.sortedBy { it.name }) {
                        if (++scanned > 5000 || results.length() >= limit) { truncated = true; break }
                        if (Files.isSymbolicLink(entry.toPath()) || entry.name == ".pangdu-trash") continue
                        if (query.isBlank() || entry.name.lowercase().contains(query)) results.put(info(root, entry))
                        if (recursive && entry.isDirectory) queue.add(entry)
                    }
                    if (!recursive) break
                }
                JSONObject().put("files", results).put("scanned", scanned).put("truncated", truncated || queue.isNotEmpty()).put("scope_only", true)
            }
            "read" -> {
                require(file.isFile && file.length() <= 65_536) { "仅直接读取64KB以内文件；大文件请先查看信息。" }
                val bytes = file.inputStream().use { it.readNBytesCompat(65_537) }; require(bytes.size <= 65_536) { "文件读取过程中增大。" }
                info(root, file).put("text", Utf8Text.decode(bytes)).put("sha256", sha(bytes))
            }
            "inspect" -> info(root, file).apply { if (file.isFile && file.length() <= 64L * 1024 * 1024) put("sha256", hash(file, 64L * 1024 * 1024)) }
            "append" -> {
                require(file.isFile && file.length() <= 65_536)
                verify(file, request)
                val original = file.inputStream().use { it.readNBytesCompat(65_537) }; require(original.size <= 65_536)
                val combined = Utf8Text.decode(original) + request.getString("text")
                execute(root, JSONObject(request.toString()).put("action", "write").put("text", combined))
            }
            "copy", "move" -> {
                require(file.isFile && file.length() <= 64L * 1024 * 1024) { "仅处理64MB内普通文件。" }
                verify(file, request)
                val target = resolve(root, request.getString("destination"))
                require(!target.exists() && target.parentFile?.isDirectory == true) { "目标已存在或父目录缺失。" }
                if (action == "move") Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                else {
                    val temp = File(target.parentFile, ".pangdu-copy-${UUID.randomUUID()}")
                    try { Files.copy(file.toPath(), temp.toPath()); check(hash(temp) == request.getString("expected_sha256")); verify(file, request); Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }
                    finally { temp.delete() }
                }
                check(hash(target) == request.getString("expected_sha256")) { "操作后摘要不匹配。" }
                info(root, target).put("sha256", hash(target)).put("verified", true)
            }
            "write" -> {
                require(file != root.canonicalFile && file.parentFile?.isDirectory == true) { "父目录不存在。" }
                val bytes = Utf8Text.encode(request.getString("text"))
                require(bytes.size <= 65_536) { "单次写入最多64KB。" }
                if (file.exists()) verify(file, request)
                val temporary = File(file.parentFile, ".pangdu-write-${UUID.randomUUID()}")
                try {
                    temporary.outputStream().use { it.write(bytes); it.fd.sync() }
                    if (file.exists()) {
                        // Preserve existing POSIX metadata when replacing on Android/Linux.
                        runCatching { Files.setPosixFilePermissions(temporary.toPath(), Files.getPosixFilePermissions(file.toPath())) }
                        runCatching { Files.setOwner(temporary.toPath(), Files.getOwner(file.toPath())) }
                        verify(file, request)
                    }
                    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally { temporary.delete() }
                check(hash(file) == sha(bytes)) { "写入后校验失败。" }
                info(root, file).put("sha256", sha(bytes)).put("verified", true)
            }
            "mkdir" -> { require(file != root.canonicalFile && !file.exists()); check(file.mkdir()) { "创建失败。" }; info(root, file) }
            "trash" -> {
                require(file.isFile && file != root.canonicalFile) { "清理仅接受具体文件，不递归删除目录。" }
                verify(file, request)
                val trash = resolve(root, ".pangdu-trash"); check(trash.isDirectory || trash.mkdir()) { "无法建立恢复目录。" }
                val id = UUID.randomUUID().toString()
                val target = File(trash, "$id.data"); val meta = File(trash, "$id.json")
                meta.writeText(JSONObject().put("path", path).put("sha256", request.getString("expected_sha256")).toString())
                try { Files.move(file.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) } catch (e: Exception) { meta.delete(); throw e }
                JSONObject().put("trash_id", id).put("recoverable", true).put("released_bytes", 0).put("message", "已移入恢复目录，尚未释放空间。")
            }
            "restore" -> {
                val id = request.getString("trash_id"); require(id.matches(Regex("[0-9a-f-]{36}")))
                val meta = resolve(root, ".pangdu-trash/$id.json"); val source = resolve(root, ".pangdu-trash/$id.data")
                val metadata = meta.inputStream().use { it.readNBytesCompat(8193) }; require(metadata.size <= 8192)
                val saved = JSONObject(metadata.toString(Charsets.UTF_8)); val target = resolve(root, saved.getString("path"))
                require(!target.exists()) { "原位置已有文件，不覆盖。" }
                check(hash(source) == saved.getString("sha256")) { "恢复副本校验失败。" }
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE); meta.delete()
                info(root, target).put("restored", true)
            }
            "delete" -> {
                require(file.isFile && file != root.canonicalFile) { "永久删除只接受具体普通文件。" }
                verify(file, request)
                val size = file.length(); val before = root.usableSpace
                check(file.delete() && !file.exists()) { "删除失败。" }
                val after = root.usableSpace
                JSONObject().put("deleted", true).put("recoverable", false).put("removed_file_bytes", size)
                    .put("free_bytes_before", before).put("free_bytes_after", after).put("observed_free_delta", after - before)
                    .put("measurement_note", "空间差值可能受系统同期活动影响。")
            }
            "scan" -> scan(root, file)
            else -> error("不支持的文件操作。")
        }
    }
    private fun verify(file: File, request: JSONObject) {
        require(file.isFile && file.length() <= 64L * 1024 * 1024) { "仅操作64MB内普通文件。" }
        val expected = request.optString("expected_sha256")
        require(expected.matches(Regex("[0-9a-f]{64}")) && hash(file, 64L * 1024 * 1024) == expected) { "先读取/检查文件取得SHA-256；文件变更后必须重新检查。" }
    }
    private fun info(root: File, file: File) = JSONObject().put("path", file.relativeTo(root.canonicalFile).invariantSeparatorsPath)
        .put("name", file.name).put("exists", file.exists()).put("directory", file.isDirectory).put("bytes", if (file.isFile) file.length() else JSONObject.NULL)
        .put("modified", file.lastModified()).put("readable", file.canRead()).put("writable", file.canWrite())
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun scan(root: File, start: File): JSONObject {
        require(start.isDirectory)
        val files = mutableListOf<File>(); val queue = ArrayDeque<File>(); queue.add(start)
        var unreadable = 0; var entries = 0
        while (queue.isNotEmpty() && entries < 5000) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val list = queue.removeFirst().listFiles()
            if (list == null) { unreadable++; continue }
            for (entry in list) {
                if (++entries > 5000) break
                if (Files.isSymbolicLink(entry.toPath()) || entry.name == ".pangdu-trash") continue
                if (entry.isDirectory) queue.add(entry) else if (entry.isFile) files.add(entry)
            }
        }
        var hashBudget = 128L * 1024 * 1024
        val duplicateGroups = JSONArray()
        files.filter { it.length() in 1..64L * 1024 * 1024 }.groupBy { it.length() }.values.filter { it.size > 1 }.forEach { group ->
            val hashes = mutableMapOf<String, MutableList<File>>()
            group.take(100).forEach { file -> if (file.length() <= hashBudget) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                hashBudget -= file.length()
                try { hashes.getOrPut(hash(file, 64L * 1024 * 1024)) { mutableListOf() }.add(file) } catch (e: InterruptedException) { throw e } catch (_: java.io.IOException) { }
            } }
            hashes.filterValues { it.size > 1 }.forEach { (digest, matches) -> duplicateGroups.put(JSONObject().put("sha256", digest).put("files", JSONArray(matches.map { info(root, it) }))) }
        }
        val invalid = JSONArray()
        files.filter { it.extension.equals("zip", true) && it.length() <= 16L * 1024 * 1024 }.take(20).forEach { zip ->
            runCatching { java.util.zip.ZipFile(zip).use { archive ->
                var expanded = 0L
                val members = archive.entries()
                while (members.hasMoreElements()) {
                    val member = members.nextElement(); if (member.isDirectory) continue
                    if (member.size < 0 || expanded + member.size > 32L * 1024 * 1024) error("超过格式检查展开限额，无法完整检查")
                    val crc = java.util.zip.CRC32()
                    archive.getInputStream(member).use { input -> val buffer = ByteArray(8192); while (true) {
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        val n = input.read(buffer); if (n < 0) break; expanded += n; require(expanded <= 32L * 1024 * 1024); crc.update(buffer, 0, n)
                    } }
                    require(member.crc == crc.value) { "CRC校验不一致" }
                }
            } }.onFailure {
                if (it is InterruptedException) throw it
                val reason = it.message.orEmpty()
                val damaged = (it is java.util.zip.ZipException && !reason.contains("encrypt", ignoreCase = true)) || reason.contains("CRC校验不一致")
                invalid.put(info(root, zip).put("status", if (damaged) "疑似损坏" else "无法完整检查").put("reason", reason))
            }
        }
        return JSONObject().put("files_scanned", files.size).put("unreadable_directories", unreadable).put("truncated", entries >= 5000 || queue.isNotEmpty())
            .put("largest_files", JSONArray(files.sortedByDescending { it.length() }.take(30).map { info(root, it) }))
            .put("duplicates", duplicateGroups).put("format_checks", invalid).put("hash_budget_remaining", hashBudget)
            .put("note", "仅授权范围；大、旧、重复或无法检查不自动判定为垃圾，未执行删除。格式检查当前限ZIP。")
    }
}
