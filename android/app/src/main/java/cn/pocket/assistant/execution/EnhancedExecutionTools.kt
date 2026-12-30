package cn.pocket.assistant.execution

import android.content.Context
import cn.pocket.assistant.BackgroundWorkRegistry
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.core.ToolSpec
import cn.pocket.assistant.storage.ScopedFiles
import cn.pocket.assistant.storage.StorageAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class PrivilegedFileGrant(val id: String, val backend: String, val path: String, val write: Boolean, val delete: Boolean = false, val fileKey: String = "")
data class TerminalView(val id: String, val backend: String, val command: String, val output: String = "", val running: Boolean = true, val exitCode: Int? = null, val error: String? = null)

class EnhancedExecutionTools private constructor(context: Context) {
    private val app = context.applicationContext
    val storage = StorageAccess(app)
    val backends = ExecutionBackends(app)
    val adb = WirelessAdb(app, backends)
    private val prefs = app.getSharedPreferences("execution_permissions_v9", Context.MODE_PRIVATE)
    private val processes = ProcessJobs()
    private val lifetime = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manualJobs = ConcurrentHashMap<String, Job>()
    private val _terminal = MutableStateFlow<List<TerminalView>>(emptyList())
    val terminal = _terminal.asStateFlow()
    fun aiShellAllowed(backend: String) = prefs.getBoolean("shell_$backend", false)
    fun allowAiShell(backend: String, allowed: Boolean) { require(backend in BACKENDS); prefs.edit().putBoolean("shell_$backend", allowed).apply() }

    /**
     * 终端完全访问：开启后 CONFIRM 级命令不再逐条弹确认框，直接执行。
     * 默认关闭；REJECT 级（删系统目录、格式化、刷机等）任何情况下都不执行。
     */
    fun fullAccess(): Boolean = prefs.getBoolean("terminal_full_access", false)
    fun setFullAccess(enabled: Boolean) { prefs.edit().putBoolean("terminal_full_access", enabled).apply() }
    fun privilegedGrants(): List<PrivilegedFileGrant> = runCatching {
        val array = JSONArray(prefs.getString("paths", "[]"))
        List(array.length()) { val x = array.getJSONObject(it); PrivilegedFileGrant(x.getString("id"), x.getString("backend"), x.getString("path"), x.optBoolean("write"), x.optBoolean("delete"), x.optString("file_key")) }
    }.getOrDefault(emptyList())
    suspend fun addPrivilegedPath(backend: String, path: String, write: Boolean, delete: Boolean = false) {
        require(backend in setOf("adb", "shizuku", "root"))
        require(path.startsWith('/') && path.length < 2048 && path != "/" && '\u0000' !in path && path.split('/').none { it == ".." }) { "填写一个具体的绝对目录，不能授权整个根目录。" }
        val identity = withContext(Dispatchers.IO) { backends.call(backend, JSONObject().put("operation", "file_scope").put("scope_root", path)) }
        val canonical = identity.getString("path"); val key = identity.getString("file_key")
        require(key.isNotBlank() && key != "null") { "系统无法固定目录身份，本次未授权。" }
        val items = privilegedGrants().filterNot { it.backend == backend && it.path == canonical } + PrivilegedFileGrant(UUID.randomUUID().toString(), backend, canonical, write, delete, key)
        savePaths(items)
    }
    fun revokePrivilegedPath(id: String) = savePaths(privilegedGrants().filterNot { it.id == id })
    private fun savePaths(items: List<PrivilegedFileGrant>) = prefs.edit().putString("paths", JSONArray(items.map { JSONObject().put("id", it.id).put("backend", it.backend).put("path", it.path).put("write", it.write).put("delete", it.delete).put("file_key", it.fileKey) }).toString()).apply()

    fun handles(name: String) = name in NAMES
    fun specs(): List<ToolSpec> {
        val string = JSONObject().put("type", "string")
        fun schema(required: List<String>, vararg properties: Pair<String, JSONObject>) = JSONObject().put("type", "object")
            .put("properties", JSONObject().apply { properties.forEach { put(it.first, it.second) } }).put("required", JSONArray(required)).put("additionalProperties", false)
        val scope = arrayOf("scope_id" to string, "backend" to JSONObject().put("type", "string").put("enum", JSONArray(BACKENDS.toList())), "path" to string)
        return listOf(
            ToolSpec("execution_status", "读取普通/ADB/Shizuku/已有Root的真实身份、连接状态和已授权目录。授权缺失时引导设置，不自行提权。", schema(emptyList())),
            ToolSpec("storage_summary", "查询手机总空间与可用空间及已授权文件范围，不抢屏。", schema(emptyList())),
            ToolSpec("app_storage_stats", "查询系统返回的最近30天App使用及空间占用，需要使用情况访问；没记录不等于没用。", schema(emptyList())),
            ToolSpec("file_list", "列出授权目录内文件。先execution_status获取scope_id；path是相对路径。", schema(emptyList(), *scope)),
            ToolSpec("file_search", "在选定授权目录内递归搜索文件名，返回有界候选和是否截断。", schema(listOf("query"), *scope, "query" to string)),
            ToolSpec("file_read", "读取64KB以内授权文本文件并返回SHA-256。", schema(listOf("path"), *scope)),
            ToolSpec("file_inspect", "检查文件大小、时间与摘要；大或旧不等于垃圾。", schema(listOf("path"), *scope)),
            ToolSpec("file_write", "写入64KB内文本；覆盖已有文件必须先读取并传expected_sha256，写后回读验证。", schema(listOf("path", "text"), *scope, "text" to string, "expected_sha256" to string)),
            ToolSpec("file_mkdir", "在已有写权限的授权范围内建立单层目录。", schema(listOf("path"), *scope)),
            ToolSpec("file_append", "在授权文本文件末尾追加，必须传原摘要，合并后不超过64KB。", schema(listOf("path", "text", "expected_sha256"), *scope, "text" to string, "expected_sha256" to string)),
            ToolSpec("file_copy", "在同一授权目录内复制具体文件，目标不得已存在，操作后校验。原生限64MB、SAF限64KB。", schema(listOf("path", "destination", "expected_sha256"), *scope, "destination" to string, "expected_sha256" to string)),
            ToolSpec("file_move", "在同一授权目录内移动具体文件，需要独立删除授权，目标不得已存在。", schema(listOf("path", "destination", "expected_sha256"), *scope, "destination" to string, "expected_sha256" to string)),
            ToolSpec("file_scan", "扫描授权原生目录，列大文件/完整重复摘要及ZIP格式检查证据；有数量/内容预算，不自动删除。SAF暂用file_search。", schema(emptyList(), *scope)),
            ToolSpec("file_delete", "永久删除明确选择且独立获删除权限的具体文件，必须传最新摘要；不可恢复，返回删除结果与可取得的实际空间差。", schema(listOf("path", "expected_sha256"), *scope, "expected_sha256" to string)),
            ToolSpec("file_trash", "将明确要清理的文件移到范围内恢复目录；必须传检查获得的expected_sha256，不递归清空，不等于释放空间。SAF目录暂不支持。", schema(listOf("path", "expected_sha256"), *scope, "expected_sha256" to string)),
            ToolSpec("file_restore", "通过trash_id恢复清理文件，原路径已有文件时不覆盖。", schema(listOf("trash_id"), *scope, "trash_id" to string)),
            ToolSpec("terminal_run", "仅在用户于增强控制中持续允许对应后端AI终端后运行真实命令。优先文件/业务工具；终端拥有该身份实际权限，不是目录沙箱，不支付、不绕过主屏许可。返回输出/退出码，可被任务停止打断。", schema(listOf("command"), "command" to string, "backend" to JSONObject().put("type", "string").put("enum", JSONArray(BACKENDS.toList())), "timeout_ms" to JSONObject().put("type", "integer").put("minimum", 1000).put("maximum", 300000)))
        )
    }
    fun status(): JSONObject {
        val routes = JSONArray(backends.state.value.map { JSONObject().put("id", it.id).put("name", it.label).put("connected", it.connected).put("uid", it.uid ?: JSONObject.NULL).put("status", it.message).put("ai_shell_allowed", aiShellAllowed(it.id)) })
        val paths = JSONArray(privilegedGrants().map { JSONObject().put("scope_id", it.id).put("backend", it.backend).put("path", it.path).put("write", it.write).put("delete", it.delete).put("identity_pinned", it.fileKey.isNotBlank()) })
        return storage.summary().put("backends", routes).put("enhanced_scopes", paths)
    }
    suspend fun execute(call: ToolCall): String = try {
        val args = JSONObject(call.arguments)
        val result = when (call.name) {
            "execution_status" -> status()
            "storage_summary" -> runInterruptible(Dispatchers.IO) { storage.summary() }
            "app_storage_stats" -> runInterruptible(Dispatchers.IO) { storage.appStats() }
            "terminal_run" -> {
                val backend = args.optString("backend", "local")
                require(aiShellAllowed(backend)) { "请在设置→增强控制中允许AI使用该后端终端；当前不会执行命令。" }
                val cmd = args.getString("command")
                val eval = CommandRisk.evaluate(cmd)
                require(eval.level != RiskLevel.REJECT) { "命令已被高危安全策略拦截：${eval.reason}" }
                if (eval.level == RiskLevel.CONFIRM && !fullAccess()) {
                    // T30-03: a CONFIRM-level command (rm / pm uninstall / iptables / git reset --hard …)
                    // must be approved by the user on the phone before it runs. No approval channel means
                    // no execution — we never silently fall through to "just run it".
                    val service = cn.pocket.assistant.device.PhoneAccessibilityService.instance
                    require(service != null) { "这条命令需要你本人在手机上确认，但无障碍未连接，未执行：${eval.reason}" }
                    val approved = service.requestTaskApproval(
                        "终端命令需要你确认：\n\n$cmd\n\n原因：${eval.reason}\n\n允许后这条命令会在这台手机上执行；取消则不执行。",
                        "胖嘟 · 确认终端命令"
                    )
                    require(approved) { "已取消：敏感命令没有执行（${eval.reason}）。" }
                }
                val termRes = runTerminal(backend, cmd, args.optLong("timeout_ms", 60000), permissionCheck = { check(aiShellAllowed(backend)) { "终端授权已撤销。" } })
                if (termRes.has("stdout")) {
                    termRes.put("stdout", CommandRisk.truncateOutput(termRes.optString("stdout")))
                }
                if (termRes.has("stderr")) {
                    termRes.put("stderr", CommandRisk.truncateOutput(termRes.optString("stderr")))
                }
                termRes
            }
            else -> {
                require(call.name in NAMES && call.name.startsWith("file_")) { "未知执行工具。" }
                args.put("action", call.name.removePrefix("file_"))
                val backend = args.optString("backend", "local")
                if (backend == "local") runInterruptible(Dispatchers.IO) { storage.execute(args) }
                else {
                    val scope = privilegedGrants().firstOrNull { it.id == args.optString("scope_id") && it.backend == backend } ?: error("增强文件目录尚未授权。")
                    require(scope.fileKey.isNotBlank()) { "目录缺少身份信息，请在设置重新添加授权。" }
                    require(args.getString("action") in setOf("list", "search", "read", "inspect", "scan") || scope.write) { "此目录仅获读取权限。" }
                    require(args.getString("action") !in setOf("trash", "delete", "move") || scope.delete) { "此目录未单独允许清理/删除。" }
                    runPrivilegedFile(scope, args)
                }
            }
        }
        val ok = (if (result.has("ok")) result.optBoolean("ok") else true) && (call.name != "terminal_run" || (!result.optBoolean("timed_out") && !result.optBoolean("cancelled") && !result.isNull("exit_code") && result.optInt("exit_code", -1) == 0))
        result.put("ok", ok).put("outcome", if (ok) "completed" else "failed").put("background", true).toString()
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { JSONObject().put("ok", false).put("error", e.message ?: "执行失败").toString() }

    private suspend fun runPrivilegedFile(scope: PrivilegedFileGrant, request: JSONObject): JSONObject {
        var id: String? = null; var finished = false
        try {
            id = withContext(NonCancellable + Dispatchers.IO) {
                backends.call(scope.backend, JSONObject().put("operation", "file_start").put("scope_root", scope.path).put("expected_root_key", scope.fileKey).put("request", request)).getString("task_id")
            }
            while (true) {
                currentCoroutineContext().ensureActive()
                check(privilegedGrants().any { it == scope }) { "文件目录授权已改变或撤销。" }
                val status = withContext(Dispatchers.IO) { backends.call(scope.backend, JSONObject().put("operation", "file_status").put("task_id", id)) }
                if (!status.getBoolean("running")) {
                    finished = true
                    return status.optJSONObject("result") ?: JSONObject().put("ok", false).put("error", "文件任务已取消；已提交变更请重新检查。")
                }
                delay(100)
            }
        } finally {
            if (!finished && id != null) withContext(NonCancellable + Dispatchers.IO) {
                runCatching { backends.call(scope.backend, JSONObject().put("operation", "file_cancel").put("task_id", id)) }
            }
        }
    }

    suspend fun runTerminal(backend: String, command: String, timeoutMs: Long = 60000, permissionCheck: () -> Unit = {}, onProgress: (JSONObject) -> Unit = {}): JSONObject {
        require(backend in BACKENDS)
        var id: String? = null
        var finished = false
        try {
            // A start response must be captured even if cancellation arrives while Binder dispatches.
            val start = withContext(NonCancellable + Dispatchers.IO) {
                if (backend == "local") processes.start(command, storage.workspace, timeoutMs)
                else backends.call(backend, JSONObject().put("operation", "start").put("command", command).put("timeout_ms", timeoutMs).put("directory", "/data/local/tmp"))
            }
            id = start.getString("task_id")
            while (true) {
                currentCoroutineContext().ensureActive()
                permissionCheck()
                val result = withContext(Dispatchers.IO) {
                    if (backend == "local") processes.status(id) else backends.call(backend, JSONObject().put("operation", "status").put("task_id", id))
                }
                onProgress(result)
                if (!result.optBoolean("running")) { finished = true; return result.put("backend", backend) }
                delay(200)
            }
        } finally {
            if (!finished && id != null) withContext(NonCancellable + Dispatchers.IO) {
                runCatching { if (backend == "local") processes.cancel(id) else backends.call(backend, JSONObject().put("operation", "cancel").put("task_id", id)) }
            }
        }
    }
    fun launchManual(backend: String, command: String): String {
        val id = UUID.randomUUID().toString()
        updateTerminal(TerminalView(id, backend, command))
        val job = lifetime.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (!BackgroundWorkRegistry.start(app, id, "后台终端", { manualJobs[id]?.cancel() })) {
                updateTerminal(TerminalView(id, backend, command, running = false, error = "后台服务无法启动，请保持App可见后重试。")); return@launch
            }
            try {
                val result = runTerminal(backend, command, 120_000) { row ->
                    updateTerminal(TerminalView(id, backend, command, row.optString("stdout") + row.optString("stderr"), row.optBoolean("running"), if (row.isNull("exit_code")) null else row.getInt("exit_code")))
                }
                updateTerminal(TerminalView(id, backend, command, result.optString("stdout") + result.optString("stderr"), false, result.optInt("exit_code"), if (result.optBoolean("timed_out")) "已超时停止" else null))
            } catch (_: CancellationException) { updateTerminal(TerminalView(id, backend, command, running = false, error = "已停止")) }
            catch (e: Exception) { updateTerminal(TerminalView(id, backend, command, running = false, error = e.message)) }
            finally { BackgroundWorkRegistry.finish(id); manualJobs.remove(id) }
        }
        manualJobs[id] = job; job.start(); return id
    }
    fun stopManual(id: String) { manualJobs[id]?.cancel() }
    @Synchronized private fun updateTerminal(value: TerminalView) { _terminal.value = (_terminal.value.filterNot { it.id == value.id } + value).takeLast(12) }
    companion object {
        val BACKENDS = setOf("local", "adb", "shizuku", "root")
        private val NAMES = setOf("execution_status", "storage_summary", "app_storage_stats", "file_list", "file_search", "file_read", "file_inspect", "file_write", "file_mkdir", "file_append", "file_copy", "file_move", "file_scan", "file_delete", "file_trash", "file_restore", "terminal_run")
        @Volatile private var instance: EnhancedExecutionTools? = null
        fun get(context: Context): EnhancedExecutionTools = instance ?: synchronized(this) { instance ?: EnhancedExecutionTools(context).also { instance = it } }
    }
}
