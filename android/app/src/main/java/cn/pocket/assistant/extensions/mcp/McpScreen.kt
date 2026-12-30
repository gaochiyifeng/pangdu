package cn.pocket.assistant.extensions.mcp

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun McpScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val registry = remember(context) { McpRegistry(context) }
    val state by registry.catalogue.collectAsState()
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var working by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf("") }
    var edit by remember { mutableStateOf<McpServerSummary?>(null) }
    var adding by remember { mutableStateOf(false) }
    var importingJson by remember { mutableStateOf(false) }
    var grantEditor by remember { mutableStateOf<McpServerSummary?>(null) }
    var deleting by remember { mutableStateOf<McpServerSummary?>(null) }
    var resolving by remember { mutableStateOf<McpServerSummary?>(null) }
    fun operation(label: String, action: suspend () -> Unit) {
        if (job?.isActive == true) return
        working = label; notice = ""
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { notice = "已取消等待。已提交的外部动作仍需核对结果。"; throw e }
            catch (e: McpException) { notice = e.message.orEmpty() }
            catch (_: Exception) { notice = "操作未完成，请检查配置。凭据不会显示在诊断信息中。" }
            finally { working = null }
        }
    }
    LaunchedEffect(registry) { registry.reload() }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("MCP 外部工具", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            OutlinedButton(
                onClick = { importingJson = true },
                enabled = state.loaded && state.error == null && working == null
            ) { Text("导入 JSON", fontSize = 12.sp) }
            Button(
                onClick = { edit = null; adding = true },
                enabled = state.loaded && state.error == null && working == null,
                modifier = Modifier.testTag("mcp-add")
            ) { Text("添加") }
        }
        Text("支持一键连接远程 HTTPS MCP（自动测连、全选工具授权并启用），支持直接粘贴 Cursor/Claude 的 mcp.json 批量导入，也可在聊天里把 MCP 地址发给胖嘟自动接入。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (!state.loaded || working != null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(working ?: "正在读取加密配置…", Modifier.weight(1f))
                if (working != null) TextButton(onClick = { job?.cancel() }) { Text("取消等待") }
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (notice.isNotEmpty()) Text(notice, modifier = Modifier.testTag("mcp-notice"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.weight(1f)) {
            if (state.loaded && state.servers.isEmpty() && state.error == null) {
                item { Text("还没有已接入的 MCP 服务，可直接点下方精选目录一键接入。", modifier = Modifier.testTag("mcp-empty"), style = MaterialTheme.typography.bodySmall) }
            }
            items(state.servers, key = { it.id }) { server ->
                McpServerCard(server, working != null,
                    onEnabled = { enabled ->
                        if (!enabled) scope.launch {
                            try { registry.setEnabled(server.id, false); notice = "服务已停用；已提交的动作可能仍已生效。" }
                            catch (e: Exception) { notice = if (e is McpException) e.message.orEmpty() else "停用失败，已停止 MCP 调用。" }
                        } else operation("正在启用…") { registry.setEnabled(server.id, true); notice = "服务已启用，只会公布已保存授权的工具。" }
                    },
                    onTest = { operation("正在测试连接并自动授权工具…") {
                        val found = registry.testConnection(server.id)
                        val supported = found.tools.filter { it.unsupportedReason == null }.map { it.name }.toSet()
                        if (supported.isNotEmpty()) registry.saveToolGrants(server.id, supported)
                        registry.setEnabled(server.id, true)
                        notice = "连接成功，已自动授权 ${supported.size}/${found.tools.size} 个工具并启用。"
                    } },
                    onEdit = { edit = server; adding = true }, onTools = { grantEditor = server },
                    onRemove = { deleting = server }, onResolve = { resolving = server })
            }
            item {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Text("精选远程 MCP · 一键接入", style = MaterialTheme.typography.titleMedium)
                Text("手机原生支持远程 HTTPS（Streamable HTTP）MCP；npx/uvx 命令行类 stdio MCP 需运行在电脑端。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(McpRegistry.BUILT_IN_PRESETS, key = { it.url }) { preset ->
                val exists = state.servers.any { it.url.equals(preset.url, ignoreCase = true) }
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(preset.name, style = MaterialTheme.typography.titleSmall)
                            Text(preset.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(preset.url, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalButton(
                            onClick = {
                                operation("正在一键接入 ${preset.name}…") {
                                    val (_, count) = registry.quickSetup(null, preset.name, preset.url, null, false)
                                    notice = "已一键接入并启用「${preset.name}」，授权了 $count 个工具。"
                                }
                            },
                            enabled = !exists && state.loaded && state.error == null && working == null
                        ) { Text(if (exists) "已接入" else "一键接入") }
                    }
                }
            }
        }
    }
    if (importingJson) {
        var jsonText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { importingJson = false },
            title = { Text("粘贴 mcp.json 一键导入") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("直接粘贴 Claude / Cursor / VS Code 的 mcpServers JSON，自动测试连接、授权工具并启用。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = jsonText,
                        onValueChange = { jsonText = it.take(32_768) },
                        label = { Text("MCP JSON 配置") },
                        placeholder = { Text("{\"mcpServers\":{\"docs\":{\"url\":\"https://...\"}}}") },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val payload = jsonText
                        importingJson = false
                        operation("正在解析并一键接入 MCP…") { notice = registry.importFromConfigJson(payload) }
                    },
                    enabled = jsonText.isNotBlank()
                ) { Text("一键导入并启用") }
            },
            dismissButton = { TextButton(onClick = { importingJson = false }) { Text("取消") } }
        )
    }
    if (adding) McpConnectionDialog(
        edit,
        onDismiss = { adding = false },
        onQuickSetup = { name, url, token ->
            val id = edit?.id
            adding = false
            operation("正在一键连接、授权并启用…") {
                val (_, count) = registry.quickSetup(id, name, url, token, false)
                notice = "已一键接入「$name」，自动授权 $count 个工具并启用。"
            }
        },
        onSaveOnly = { name, url, token ->
            val id = edit?.id
            adding = false
            operation("正在保存加密配置…") {
                registry.saveServer(id, name, url, token, false)
                notice = "已保存。稍后可点「一键测连启用」。"
            }
        }
    )
    grantEditor?.let { server -> McpToolGrantDialog(server, onDismiss = { grantEditor = null }, onSave = { names ->
        grantEditor = null
        operation("正在保存工具授权…") { registry.saveToolGrants(server.id, names); notice = "已保存 ${names.size} 个工具的持久授权。撤销项已停止后续调用。" }
    }) }
    deleting?.let { server -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("移除 ${server.name}？") },
        text = { Text("连接和工具授权将移除。已提交动作的未决记录仍保留，以避免重复执行。") },
        confirmButton = { TextButton(onClick = { deleting = null; operation("正在移除…") { registry.remove(server.id) } }) { Text("移除") } },
        dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }) }
    resolving?.let { server -> AlertDialog(onDismissRequest = { resolving = null }, title = { Text("已在外部核对执行结果？") },
        text = { Text("请先停用服务，并到对应外部系统核对这 ${server.unresolvedCalls} 条未决动作。确认后解除重复动作阻断，不会自动重新执行任何动作。") },
        confirmButton = { TextButton(onClick = { resolving = null; operation("正在更新核对记录…") { registry.markUnresolvedChecked(server.id); notice = "已记录人工核对，没有重新执行动作。" } }, enabled = !server.enabled) { Text("已核对，关闭未决记录") } },
        dismissButton = { TextButton(onClick = { resolving = null }) { Text("返回") } }) }
}

@Composable
internal fun McpServerCard(server: McpServerSummary, working: Boolean, onEnabled: (Boolean) -> Unit, onTest: () -> Unit,
    onEdit: () -> Unit, onTools: () -> Unit, onRemove: () -> Unit, onResolve: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth().testTag("mcp-server-${server.id}")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(server.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(server.enabled, onEnabled, enabled = server.enabled || (server.verified && !working), modifier = Modifier.testTag("mcp-enable-${server.id}"))
            }
            Text(server.url, style = MaterialTheme.typography.bodySmall)
            Text(if (server.verified) "已测试 · ${server.protocolVersion} · 已授权 ${server.enabledTools.size}/${server.tools.size} 个工具"
                else "尚未通过当前配置的连接测试", style = MaterialTheme.typography.bodySmall)
            server.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onTest, enabled = !working, modifier = Modifier.testTag("mcp-test-${server.id}")) { Text("一键测连启用") }
                OutlinedButton(onClick = onTools, enabled = server.verified && !working, modifier = Modifier.testTag("mcp-tools-${server.id}")) { Text("工具授权") }
            }
            Row {
                TextButton(onClick = onEdit, enabled = !working) { Text("编辑") }
                TextButton(onClick = onRemove, enabled = !working) { Text("移除") }
                if (server.unresolvedCalls > 0) TextButton(onClick = onResolve, enabled = !working) { Text("核对 ${server.unresolvedCalls} 条未决动作") }
            }
        }
    }
}

@Composable
private fun McpConnectionDialog(
    server: McpServerSummary?, onDismiss: () -> Unit,
    onQuickSetup: (String, String, String?) -> Unit,
    onSaveOnly: (String, String, String?) -> Unit
) {
    var name by remember { mutableStateOf(server?.name.orEmpty()) }
    var url by remember { mutableStateOf(server?.url.orEmpty()) }
    var token by remember { mutableStateOf("") }
    var clearToken by remember { mutableStateOf(false) }
    val resolvedToken = if (clearToken) "" else token.takeIf { it.isNotEmpty() }
    val valid = name.isNotBlank() && url.isNotBlank()
    AlertDialog(onDismissRequest = onDismiss, title = { Text(if (server == null) "添加 MCP 服务" else "编辑 MCP 服务") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(name, { name = it.take(80) }, label = { Text("名称") }, singleLine = true, modifier = Modifier.testTag("mcp-name"))
            OutlinedTextField(url, { url = it.take(2048) }, label = { Text("HTTPS MCP 端点") }, placeholder = { Text("https://example.com/mcp") }, singleLine = true, modifier = Modifier.testTag("mcp-url"))
            OutlinedTextField(token, { token = it.take(8192); clearToken = false }, label = { Text("Bearer 令牌（可选）") },
                supportingText = { Text(if (server?.hasToken == true) "留空保留已保存令牌。" else "只填写此 MCP 服务的令牌，不会使用模型 API 密钥。") },
                visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.testTag("mcp-token"))
            if (server?.hasToken == true) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(clearToken, { clearToken = it }); Text("清除已保存令牌")
            }
            Text("点「一键测连并启用」会自动发现全部可用工具并开启；也可仅保存。", style = MaterialTheme.typography.bodySmall)
        } },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onSaveOnly(name, url, resolvedToken) }, enabled = valid) { Text("仅保存") }
                Button(onClick = { onQuickSetup(name, url, resolvedToken) }, enabled = valid) { Text("一键测连并启用") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
internal fun McpToolGrantDialog(server: McpServerSummary, onDismiss: () -> Unit, onSave: (Set<String>) -> Unit) {
    var selected by remember(server.id, server.tools, server.enabledTools) { mutableStateOf(server.enabledTools) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("${server.name} · 工具授权") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("共 ${server.tools.size} 个工具", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { selected = server.tools.filter { it.unsupportedReason == null }.map { it.name }.toSet() }) { Text("全选") }
                TextButton(onClick = { selected = emptySet() }) { Text("清空") }
            }
            LazyColumn(Modifier.heightIn(max = 390.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(server.tools, key = { it.name }) { tool ->
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(tool.name in selected, { allowed -> selected = if (allowed) selected + tool.name else selected - tool.name },
                                enabled = tool.unsupportedReason == null, modifier = Modifier.testTag("mcp-grant-${tool.name}"))
                            Text(tool.name, style = MaterialTheme.typography.titleSmall)
                        }
                        Text(tool.description.ifBlank { "服务没有提供说明。" }, style = MaterialTheme.typography.bodySmall)
                        Text(tool.unsupportedReason ?: if (tool.serverClaimsReadOnly) "服务声称只读（未核验）" else "外部动作，可能写入或发送", style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                    }
                }
            }
        } },
        confirmButton = { TextButton(onClick = { onSave(selected) }, modifier = Modifier.testTag("mcp-save-grants")) { Text("保存授权") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
