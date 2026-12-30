package cn.pocket.assistant.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.os.Environment
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.os.storage.StorageManager
import android.os.Process
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

data class FileGrant(val id: String, val name: String, val uri: String, val write: Boolean, val delete: Boolean = false)

class StorageAccess(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("execution_files_v9", Context.MODE_PRIVATE)
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    val workspace = File(app.filesDir, "workspace").apply { mkdirs() }
    fun sharedWriteAllowed() = prefs.getBoolean("shared_write", false)
    fun allowSharedWrite(allowed: Boolean) { prefs.edit().putBoolean("shared_write", allowed).apply() }
    fun deleteAllowed(scope: String) = prefs.getBoolean("delete_$scope", false)
    fun allowDelete(scope: String, allowed: Boolean) { prefs.edit().putBoolean("delete_$scope", allowed).apply() }
    fun grants(): List<FileGrant> = runCatching {
        val all = JSONArray(prefs.getString("trees", "[]"))
        List(all.length()) { val x = all.getJSONObject(it); FileGrant(x.getString("id"), x.getString("name"), x.getString("uri"), x.optBoolean("write"), x.optBoolean("delete")) }
    }.getOrDefault(emptyList())
    fun add(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try { app.contentResolver.takePersistableUriPermission(uri, flags) }
        catch (_: SecurityException) { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val doc = DocumentFile.fromTreeUri(app, uri) ?: error("目录不可用。")
        val next = grants().filterNot { it.uri == uri.toString() } + FileGrant(UUID.randomUUID().toString(), doc.name ?: "授权目录", uri.toString(), false)
        save(next)
    }
    fun authorizeWrite(id: String, write: Boolean) = save(grants().map { if (it.id == id) it.copy(write = write) else it })
    fun authorizeDelete(id: String, allowed: Boolean) = save(grants().map { if (it.id == id) it.copy(delete = allowed) else it })
    fun revoke(id: String) {
        grants().firstOrNull { it.id == id }?.let { grant ->
            runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(grant.uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        }
        save(grants().filterNot { it.id == id })
    }
    private fun save(list: List<FileGrant>) {
        prefs.edit().putString("trees", JSONArray(list.map { JSONObject().put("id", it.id).put("name", it.name).put("uri", it.uri).put("write", it.write).put("delete", it.delete) }).toString()).apply()
    }
    fun summary(): JSONObject {
        val stat = StatFs(app.filesDir.absolutePath)
        val scopes = JSONArray().put(JSONObject().put("scope_id", "workspace").put("name", "胖嘟工作区").put("read", true).put("write", true).put("delete", deleteAllowed("workspace")))
        if (Environment.isExternalStorageManager()) scopes.put(JSONObject().put("scope_id", "shared").put("name", "手机共享存储").put("read", true).put("write", sharedWriteAllowed()).put("delete", deleteAllowed("shared")))
        grants().forEach { g ->
            val permission = app.contentResolver.persistedUriPermissions.firstOrNull { it.uri.toString() == g.uri }
            val available = permission?.isReadPermission == true
            scopes.put(JSONObject().put("scope_id", g.id).put("name", g.name).put("read", available).put("write", permission?.isWritePermission == true && g.write).put("delete", permission?.isWritePermission == true && g.delete))
        }
        return JSONObject().put("total_bytes", stat.totalBytes).put("available_bytes", stat.availableBytes).put("scopes", scopes)
            .put("all_files_access", Environment.isExternalStorageManager()).put("usage_access", usageAllowed())
    }
    fun usageAllowed(): Boolean = app.getSystemService(AppOpsManager::class.java).unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName) == AppOpsManager.MODE_ALLOWED
    fun appStats(): JSONObject {
        require(usageAllowed()) { "请先在增强控制中打开使用情况访问。" }
        val now = System.currentTimeMillis()
        val stats = app.getSystemService(UsageStatsManager::class.java).queryAndAggregateUsageStats(now - 30L * 86400_000, now)
        val storage = app.getSystemService(StorageStatsManager::class.java)
        val rows = mutableListOf<JSONObject>()
        stats.entries.sortedByDescending { it.value.totalTimeInForeground }.take(100).forEach { (pkg, usage) ->
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val row = JSONObject().put("package", pkg).put("last_used", usage.lastTimeUsed).put("foreground_ms", usage.totalTimeInForeground)
            row.put("name", runCatching { app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg))
            runCatching {
                val item = storage.queryStatsForPackage(StorageManager.UUID_DEFAULT, pkg, Process.myUserHandle())
                row.put("app_bytes", item.appBytes).put("data_bytes", item.dataBytes).put("cache_bytes", item.cacheBytes)
            }.onFailure { row.put("space_status", "无法查询") }
            rows.add(row)
        }
        return JSONObject().put("apps", JSONArray(rows.sortedByDescending { it.optLong("data_bytes") + it.optLong("app_bytes") }))
            .put("days", 30).put("coverage", "系统返回的最近30天使用记录；无记录不等于未使用。")
    }
    fun execute(request: JSONObject): JSONObject {
        val lock = locks.getOrPut(request.optString("scope_id", "workspace")) { ReentrantLock() }
        lock.lockInterruptibly()
        try { return executeLocked(request) } finally { lock.unlock() }
    }
    private fun executeLocked(request: JSONObject): JSONObject {
        val scope = request.optString("scope_id", "workspace")
        val destructive = request.getString("action") in setOf("trash", "delete", "move")
        if (scope == "workspace") {
            require(!destructive || deleteAllowed("workspace")) { "请先在设置中允许工作区清理/删除。" }
            return ScopedFiles.execute(workspace, request)
        }
        if (scope == "shared") {
            require(Environment.isExternalStorageManager()) { "所有文件访问尚未授权或已撤销。" }
            require(request.getString("action") in setOf("list", "search", "read", "inspect", "scan") || sharedWriteAllowed()) { "共享存储尚未允许写入。" }
            require(!destructive || deleteAllowed("shared")) { "共享存储尚未允许清理/删除。" }
            val savedPath = prefs.getString("shared_root_path", null)
            val savedKey = prefs.getString("shared_root_key", null)
            val identity = if (savedPath != null && savedKey != null) JSONObject().put("path", savedPath).put("file_key", savedKey)
                else SecureScopedFiles.identity(Environment.getExternalStorageDirectory()).also {
                    prefs.edit().putString("shared_root_path", it.getString("path")).putString("shared_root_key", it.getString("file_key")).apply()
                }
            return SecureScopedFiles.execute(File(identity.getString("path")), request, identity.getString("file_key"))
        }
        val grant = grants().firstOrNull { it.id == scope } ?: error("目录未授权或已撤销。")
        val action = request.getString("action")
        require(action in setOf("list", "search", "read", "inspect", "write", "mkdir", "append", "copy", "move", "delete")) { "此目录提供方暂不支持回收恢复或内容扫描；可执行搜索、读写、复制移动和明确授权的永久删除。" }
        val modifying = action in setOf("write", "mkdir", "append", "copy", "move", "delete")
        require(!modifying || grant.write) { "请先在增强控制中允许此目录写入。" }
        require(!destructive || grant.delete) { "请先单独允许此目录清理/删除。" }
        val permission = app.contentResolver.persistedUriPermissions.firstOrNull { it.uri.toString() == grant.uri }
        require(permission?.isReadPermission == true && (!modifying || permission.isWritePermission)) { "系统目录授权已失效，请重新选择目录。" }
        val root = DocumentFile.fromTreeUri(app, Uri.parse(grant.uri)) ?: error("目录不存在。")
        val path = request.optString("path")
        val pieces = path.split('/').filter { it.isNotEmpty() && it != "." }
        require(!path.startsWith('/') && pieces.none { it == ".." || '\\' in it || '\u0000' in it }) { "无效的相对路径。" }
        var file = root
        val parentPieces = if (action in setOf("write", "mkdir")) pieces.dropLast(1) else pieces
        parentPieces.forEach { part -> file = file.findFile(part) ?: error("文件或父目录不存在：$part") }
        return when (action) {
            "list", "search" -> {
                require(file.isDirectory)
                val rows = JSONArray(); val queue = ArrayDeque<Pair<DocumentFile, String>>(); queue.add(file to path.trimEnd('/'))
                val limit = request.optInt("limit", 100).coerceIn(1, 500); var scanned = 0
                val query = request.optString("query").lowercase()
                while (queue.isNotEmpty() && scanned < 3000 && rows.length() < limit) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val (dir, prefix) = queue.removeFirst()
                    for (entry in dir.listFiles()) {
                        if (++scanned > 3000 || rows.length() >= limit) break
                        val relative = listOf(prefix, entry.name.orEmpty()).filter { it.isNotEmpty() }.joinToString("/")
                        if (query.isBlank() || entry.name.orEmpty().lowercase().contains(query)) rows.put(info(entry, relative))
                        if (action == "search" && entry.isDirectory) queue.add(entry to relative)
                    }
                    if (action == "list") break
                }
                JSONObject().put("files", rows).put("scanned", scanned).put("truncated", queue.isNotEmpty() || rows.length() >= limit).put("scope_only", true)
            }
            "inspect" -> info(file, path).apply { if (file.isFile && file.length() <= 65_536) put("sha256", hash(read(file))) }
            "read" -> { val bytes = read(file); info(file, path).put("text", Utf8Text.decode(bytes)).put("sha256", hash(bytes)) }
            "append" -> {
                val before = read(file); require(hash(before) == request.optString("expected_sha256")) { "文件已变更，请重新读取。" }
                execute(JSONObject(request.toString()).put("action", "write").put("text", Utf8Text.decode(before) + request.getString("text")))
            }
            "copy", "move" -> {
                val before = read(file); require(hash(before) == request.optString("expected_sha256")) { "文件已变更，请重新读取。" }
                val destination = request.getString("destination")
                val parts = destination.split('/').filter { it.isNotEmpty() && it != "." }
                require(parts.isNotEmpty() && !destination.startsWith('/') && parts.none { it == ".." || '\\' in it || '\u0000' in it })
                var parent = root; parts.dropLast(1).forEach { parent = parent.findFile(it) ?: error("目标父目录不存在。") }
                require(parent.findFile(parts.last()) == null) { "目标已存在。" }
                val target = parent.createFile(file.type ?: "application/octet-stream", parts.last()) ?: error("目标创建失败。")
                app.contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(before) } ?: error("复制写入失败。")
                check(hash(read(target)) == hash(before)) { "复制后校验失败，源文件未删除。" }
                if (action == "move") { check(hash(read(file)) == hash(before)) { "源文件变化，未删除。" }; check(file.delete()) { "已复制但源文件删除失败。" } }
                info(target, destination).put("verified", true).put("sha256", hash(before))
            }
            "delete" -> {
                val before = read(file); require(hash(before) == request.optString("expected_sha256")) { "文件已变更，请重新读取。" }
                check(file.delete()) { "提供方拒绝删除。" }
                JSONObject().put("deleted", true).put("recoverable", false).put("removed_file_bytes", before.size)
                    .put("observed_free_delta", JSONObject.NULL).put("measurement_note", "提供方未报告实际释放空间。")
            }
            "mkdir" -> { require(pieces.isNotEmpty()); val made = file.createDirectory(pieces.last()) ?: error("创建失败。"); info(made, path) }
            "write" -> {
                require(pieces.isNotEmpty())
                val bytes = Utf8Text.encode(request.getString("text")); require(bytes.size <= 65_536)
                val existing = file.findFile(pieces.last())
                val backup = existing?.let { read(it) }
                if (backup != null) require(request.optString("expected_sha256") == hash(backup)) { "文件已变更，请先读取最新版本。" }
                val target = existing ?: file.createFile("text/plain", pieces.last()) ?: error("创建文件失败。")
                try {
                    app.contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) } ?: error("无法打开写入通道。")
                    check(hash(read(target)) == hash(bytes)) { "写入后校验失败。" }
                } catch (e: Exception) {
                    if (backup != null) runCatching { app.contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(backup) } }
                    throw e
                }
                info(target, path).put("sha256", hash(bytes)).put("verified", true).put("atomic", false)
            }
            else -> error("不支持的操作。")
        }
    }
    private fun read(doc: DocumentFile): ByteArray {
        require(doc.isFile && doc.length() <= 65_536) { "只支持读取64KB以内普通文件。" }
        return app.contentResolver.openInputStream(doc.uri)?.use { stream ->
            val bytes = stream.readNBytesCompat(65_537); require(bytes.size <= 65_536) { "文件超过64KB。" }; bytes
        } ?: error("读取失败。")
    }
    private fun info(doc: DocumentFile, path: String) = JSONObject().put("path", path).put("name", doc.name).put("directory", doc.isDirectory).put("bytes", doc.length()).put("modified", doc.lastModified())
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
