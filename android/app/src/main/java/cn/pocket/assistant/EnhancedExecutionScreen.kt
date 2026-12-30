package cn.pocket.assistant

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.execution.EnhancedExecutionTools
import cn.pocket.assistant.mika.HelperLifecycleLog
import cn.pocket.assistant.mika.PangduPhoneController
import cn.pocket.assistant.mika.recommendStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
fun EnhancedExecutionScreen(onHelp: () -> Unit = {}) {
    val context = LocalContext.current
    val tools = remember { EnhancedExecutionTools.get(context) }
    val backends by tools.backends.state.collectAsState()
    val phoneState by remember { cn.pocket.assistant.mika.PangduPhoneController.get(context) }.state.collectAsState()
    val terminals by tools.terminal.collectAsState()
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf("local") }
    var revision by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf("") }
    var technical by remember { mutableStateOf("") }
    var showTechnical by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var pairPort by remember { mutableStateOf("") }
    var pairCode by remember { mutableStateOf("") }
    var connectPort by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var writePath by remember { mutableStateOf(false) }
    var deletePath by remember { mutableStateOf(false) }
    var command by remember { mutableStateOf("id") }
    var advanced by remember { mutableStateOf(false) }
    val grants = remember(revision) { tools.storage.grants() }
    val enhancedGrants = remember(revision) { tools.privilegedGrants() }
    val aiAllowed = remember(selected, revision) { tools.aiShellAllowed(selected) }
    fun showStorageResult(raw: String) {
        technical = raw; showTechnical = false
        val result = JSONObject(raw)
        fun size(bytes: Long) = android.text.format.Formatter.formatFileSize(context, bytes)
        message = when {
            !result.optBoolean("ok") -> result.optString("error", "查询失败")
            result.has("apps") -> {
                val apps = result.getJSONArray("apps")
                val lines = (0 until minOf(apps.length(), 12)).map { i ->
                    val item = apps.getJSONObject(i)
                    val amount = if (item.has("data_bytes")) size(item.getLong("app_bytes") + item.getLong("data_bytes")) else "空间未知"
                    "${item.optString("name", item.getString("package"))}  $amount"
                }
                "最近30天 · ${apps.length()}个有使用记录的应用\n" + lines.joinToString("\n") + if (apps.length() > 12) "\n仅显示占用最多的12项" else ""
            }
            result.has("total_bytes") -> "剩余 ${size(result.getLong("available_bytes"))} / 总计 ${size(result.getLong("total_bytes"))}\n已授权 ${result.getJSONArray("scopes").length()} 个文件范围"
            else -> "查询完成"
        }
    }
    fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action(); revision++ } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "操作失败" }
            finally { busy = false }
        }
    }
    fun open(action: String, withPackage: Boolean = false) {
        runCatching { context.startActivity(Intent(action).apply { if (withPackage) data = Uri.parse("package:${context.packageName}") }) }
            .onFailure { message = "此系统未提供该入口，请在系统设置中搜索对应权限。" }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching { tools.storage.add(uri); revision++; message = "已添加目录；写入可单独开启。" }.onFailure { message = it.message.orEmpty() }
    }
    val cm = remember { context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager }
    val wifiConnected = remember(revision) {
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }
    val hasRoot = remember(revision, backends, phoneState.rootAvailable) {
        backends.any { it.id == "root" && it.connected } || phoneState.rootAvailable
    }
    val route = remember(hasRoot, wifiConnected, phoneState.ready) {
        recommendStart(root = hasRoot, wifi = wifiConnected, tcp = phoneState.ready)
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("增强控制", style = MaterialTheme.typography.titleMedium)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("推荐启动方式 · ${route.title}", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(route.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
        }
        Text("后台执行、文件与终端", style = MaterialTheme.typography.bodySmall)
        cn.pocket.assistant.mika.PhoneSetupPanel(onHelp)
        HorizontalDivider()
        Text("文件终端后端", style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            backends.forEach { route -> FilterChip(selected = selected == route.id, onClick = { selected = route.id }, label = { Text(when (route.id) { "local" -> "普通"; "adb" -> "ADB"; "shizuku" -> "Shizuku"; else -> "Root" }, style = MaterialTheme.typography.labelSmall) }) }
        }
        val backend = backends.first { it.id == selected }
        Text(backend.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        if (selected == "adb") {
            if (phoneState.helperConnected) {
                Text("复用上方胖嘟手机助手的连接，无需再次配对。", style = MaterialTheme.typography.bodySmall)
                Button(onClick = { run { tools.adb.activateFromMika(); message = "文件终端已连接；AI 使用终端仍由下方开关决定" } }, enabled = !busy && !backend.connected) { Text("连接文件终端") }
            } else {
            Text("在系统无线调试里选择“使用配对码配对”。配对端口和主页面连接端口不同。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { open(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) }) { Text("打开开发者选项") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(pairPort, { pairPort = it.filter(Char::isDigit).take(5) }, label = { Text("配对端口") }, modifier = Modifier.weight(1f), singleLine = true)
                OutlinedTextField(pairCode, { pairCode = it.filter(Char::isDigit).take(6) }, label = { Text("配对码") }, modifier = Modifier.weight(1f), singleLine = true, visualTransformation = PasswordVisualTransformation())
            }
            OutlinedButton(onClick = { run { try { tools.adb.pair(pairPort.toIntOrNull() ?: 0, pairCode); message = "配对成功" } finally { pairCode = "" } } }, enabled = !busy) { Text("配对胖嘟") }
            OutlinedTextField(connectPort, { connectPort = it.filter(Char::isDigit).take(5) }, label = { Text("连接端口") }, singleLine = true)
            Button(onClick = { run { tools.adb.activate(connectPort.toIntOrNull() ?: 0); message = "执行服务已连接" } }, enabled = !busy) { Text("连接并启动") }
            }
        }
        if (selected == "shizuku") {
            Text("需要已安装并启动Shizuku；胖嘟会请求一次授权。", style = MaterialTheme.typography.bodySmall)
            Row {
                Button(onClick = { run { tools.backends.connectShizuku() } }, enabled = !busy) { Text("授权并连接") }
                TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))) } }) { Text("安装指引") }
            }
        }
        if (selected == "root") {
            Text("仅连接设备已有Root，由Root管理器决定是否授权。", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { run { tools.backends.connectRoot() } }, enabled = !busy) { Text("请求已有Root") }
        }
        if (backend.connected && selected != "local") TextButton(onClick = { tools.backends.disconnect(selected); revision++ }) { Text("断开并停止此后端") }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("允许AI使用此后端终端", style = MaterialTheme.typography.bodyMedium)
            Switch(aiAllowed, onCheckedChange = { tools.allowAiShell(selected, it); revision++ })
        }
        Text("终端可使用该身份的实际权限，不受下方目录范围限制。关闭时AI仍可使用已授权文件工具。", style = MaterialTheme.typography.bodySmall)
        var fullAccess by remember(revision) { mutableStateOf(tools.fullAccess()) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("终端完全访问", style = MaterialTheme.typography.bodyMedium)
                Text(
                    if (fullAccess) "已开启：删除、卸载、改防火墙、强推等敏感命令不再逐条确认，AI 会直接执行。"
                    else "关闭时：敏感命令（rm、pm uninstall、iptables、git reset --hard 等）每次都要你在手机上确认。",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (fullAccess) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(fullAccess, onCheckedChange = { tools.setFullAccess(it); fullAccess = it; revision++ })
        }
        if (fullAccess) Text(
            "只建议在你完全信任当前对话与模型时开启。删系统目录、格式化、刷机类命令即使开启也会被拦截。",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error
        )
        HorizontalDivider()
        Text("文件与存储", style = MaterialTheme.typography.titleSmall)
        Text("胖嘟工作区已可读写；手机目录由你选择。", style = MaterialTheme.typography.bodySmall)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("允许工作区清理/删除", style = MaterialTheme.typography.bodySmall)
            Switch(remember(revision) { tools.storage.deleteAllowed("workspace") }, { tools.storage.allowDelete("workspace", it); revision++ })
        }
        Row {
            OutlinedButton(onClick = { picker.launch(null) }) { Text("添加目录") }
            TextButton(onClick = { open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, true) }) { Text("所有文件访问") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("允许写入共享存储", style = MaterialTheme.typography.bodySmall)
            Switch(remember(revision) { tools.storage.sharedWriteAllowed() }, { tools.storage.allowSharedWrite(it); revision++ })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("允许共享存储清理/删除", style = MaterialTheme.typography.bodySmall)
            Switch(remember(revision) { tools.storage.deleteAllowed("shared") }, { tools.storage.allowDelete("shared", it); revision++ })
        }
        TextButton(onClick = { open(Settings.ACTION_USAGE_ACCESS_SETTINGS) }) { Text("使用情况与应用占用授权") }
        grants.forEach { grant ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) { Text(grant.name, style = MaterialTheme.typography.bodyMedium); Text("允许写入", style = MaterialTheme.typography.labelSmall) }
                Switch(grant.write, { tools.storage.authorizeWrite(grant.id, it); revision++ })
                TextButton(onClick = { tools.storage.revoke(grant.id); revision++ }) { Text("撤销") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${grant.name} · 允许清理/删除", style = MaterialTheme.typography.bodySmall)
                Switch(grant.delete, { tools.storage.authorizeDelete(grant.id, it); revision++ })
            }
        }
        Row {
            TextButton(onClick = { run { showStorageResult(tools.execute(ToolCall("ui-storage", "storage_summary", "{}"))) } }) { Text("查看空间") }
            TextButton(onClick = { run { showStorageResult(tools.execute(ToolCall("ui-apps", "app_storage_stats", "{}"))) } }) { Text("应用占用") }
        }
        if (selected != "local") {
            Text("${backend.label}目录范围", style = MaterialTheme.typography.titleSmall)
            OutlinedTextField(path, { path = it }, label = { Text("具体绝对目录，如 /sdcard/Download") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(writePath, { writePath = !writePath }, label = { Text(if (writePath) "允许写入" else "只读") })
                FilterChip(deletePath, { deletePath = !deletePath }, label = { Text("允许删除") })
                TextButton(onClick = { run { tools.addPrivilegedPath(selected, path, writePath, deletePath); path = "" } }) { Text("添加") }
            }
            enhancedGrants.filter { it.backend == selected }.forEach { grant ->
                Row { Text(grant.path + (if (grant.write) " · 读写" else " · 只读") + (if (grant.delete) " · 可删除" else ""), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall); TextButton(onClick = { tools.revokePrivilegedPath(grant.id); revision++ }) { Text("撤销") } }
            }
        }
        HorizontalDivider()
        TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起终端" else "打开终端") }
        if (advanced) {
            OutlinedTextField(command, { command = it }, label = { Text("${backend.label}命令") }, modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 6)
            Button(onClick = { runCatching { tools.launchManual(selected, command) }.onFailure { message = it.message.orEmpty() } }, enabled = backend.connected && command.isNotBlank()) { Text("后台执行") }
            terminals.asReversed().forEach { row ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${row.backend} · ${if (row.running) "运行中" else "退出 ${row.exitCode ?: "—"}"}", style = MaterialTheme.typography.labelMedium)
                        Text(row.command.take(100), style = MaterialTheme.typography.bodySmall)
                        if (row.running) TextButton(onClick = { tools.stopManual(row.id) }) { Text("停止") }
                        Text(row.error ?: row.output.ifEmpty { "暂无输出" }, Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotBlank()) Text(message.take(6000), style = MaterialTheme.typography.bodySmall)
        if (technical.isNotBlank()) {
            TextButton(onClick = { showTechnical = !showTechnical }) { Text(if (showTechnical) "收起诊断详情" else "诊断详情") }
            if (showTechnical) Text(technical.take(12000), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
        val clipboard = LocalClipboardManager.current
        val phoneController = remember { PangduPhoneController.get(context) }
        val logs = remember(revision, phoneState.ready) { phoneController.helperLifecycleRows().takeLast(50) }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("助手连接记录（最近 50 条）", style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = {
                val full = logs.joinToString("\n")
                clipboard.setText(AnnotatedString(full))
                message = "已复制 ${logs.size} 条助手记录到剪贴板"
            }, enabled = logs.isNotEmpty()) { Text("复制记录") }
        }
        if (logs.isEmpty()) {
            Text("暂无助手生命周期事件记录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Card(Modifier.fillMaxWidth()) {
                Text(
                    logs.joinToString("\n"),
                    modifier = Modifier.padding(10.dp).heightIn(max = 200.dp).verticalScroll(rememberScrollState()),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
