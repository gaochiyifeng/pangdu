package cn.pocket.assistant

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.SystemBarStyle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.pocket.assistant.core.*
import cn.pocket.assistant.device.LaunchableApp
import cn.pocket.assistant.ui.*
import cn.pocket.assistant.voice.ChatDictationAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

@Composable
internal fun LibraryPage(vm: AssistantViewModel, onOpen: () -> Unit, onSetup: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val currentId = vm.selected?.connection?.id
    val connected = remember(vm.data.connections, currentId) {
        vm.data.connections.filter { it.ready && it.connection.validEditorTarget() }
            .sortedByDescending { it.connection.id == currentId }
            .groupBy { it.connection.platformId }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (connected.isEmpty()) {
            item {
                Column(Modifier.fillMaxWidth().heightIn(min = 380.dp).padding(horizontal = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    AssistantCore()
                    Text("连接你的第一个模型", style = MaterialTheme.typography.headlineSmall)
                    Text("验证通过后，就能在同一对话切换模型。", style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp, bottom = 22.dp))
                    Button(onClick = onSetup, shape = RoundedCornerShape(16.dp), modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(Icons.Outlined.Add, null, Modifier.size(19.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("添加模型连接")
                    }
                }
            }
            return@LazyColumn
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${connected.size} 家平台 · ${connected.values.sumOf { it.size }} 个连接",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                OutlinedButton(
                    onClick = { vm.refreshModels() },
                    enabled = !vm.refreshingModels && !vm.busy,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Icon(Icons.Outlined.Refresh, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (vm.refreshingModels) "刷新中" else "更新模型")
                }
                FilledTonalButton(onClick = onSetup, shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)) {
                    Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("添加")
                }
            }
        }
        connected.forEach { (platform, records) ->
            val vendor = manufacturers.firstOrNull { it.id == platform }?.name ?: platform
            val names = records.groupingBy { it.connection.name }.eachCount()
            item(key = "platform:$platform") {
                Text(vendor, Modifier.padding(top = 10.dp, start = 3.dp), style = MaterialTheme.typography.titleMedium)
            }
            items(records, key = { "connection:${it.connection.id}" }) { record ->
                val connection = record.connection
                val active = currentId == connection.id
                val target = (if (active) vm.model else null) ?: record.models.first { it.id == record.verifiedModel }
                val sameName = names.getValue(connection.name) > 1
                val host = if (sameName) android.net.Uri.parse(connection.baseUrl).host else null
                Surface(shape = RoundedCornerShape(20.dp), color = colors.surface, border = BorderStroke(1.dp,
                    if (active) colors.primary.copy(alpha = .48f) else colors.outlineVariant)) {
                    val tint = if (active) Modifier.background(Brush.linearGradient(listOf(
                        colors.primaryContainer, colors.surface, colors.secondaryContainer.copy(alpha = .45f)
                    ))) else Modifier
                    Row(Modifier.fillMaxWidth().then(tint)
                        .selectable(selected = active, enabled = !vm.connectionBusy && !vm.busy, role = Role.RadioButton) {
                            ChatDictationAudio.cancelActive()
                            vm.select(connection.id, target.id)
                            onOpen()
                        }.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(connection.name.ifBlank { vendor }, fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (host != null) Text(host, style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${target.name.ifBlank { target.id }}  ·  ${record.models.size} 个型号",
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (active) Icon(Icons.Outlined.CheckCircle, "当前连接", tint = colors.primary)
                        else Icon(Icons.Outlined.ChevronRight, null, tint = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SettingsPage(vm: AssistantViewModel, onVendor: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { PageIntro("CONNECTIONS", "连接模型的入口", "每个厂家独立保存中转站与密钥。", Modifier.padding(bottom = 12.dp)) }
        items(manufacturers, key = { it.id }) { vendor ->
            val records = vm.data.connections.filter { it.connection.platformId == vendor.id && it.showInVendorEditor() }
            val ready = records.count { it.ready && it.connection.validEditorTarget() }
            OutlinedCard(onClick = { onVendor(vendor.id) }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                    Box(Modifier.size(38.dp).background(if (ready > 0) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.small), contentAlignment = Alignment.Center) {
                        Text(vendor.name.take(1), color = if (ready > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.SemiBold)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(vendor.name, style = MaterialTheme.typography.titleMedium)
                        Text(if (ready > 0) "$ready 个中转站已连接" else if (records.isNotEmpty()) "配置已保存 · 等待测试" else vendor.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

/** Legacy paste-only credentials can be cleared in Accounts. Never reuse an unverified code as an API key. */
internal fun SavedConnection.showInVendorEditor(): Boolean = ready || !connection.id.startsWith("ext_")

private val authorizationReplyPattern = Regex(
    """(?i)(?:^[a-z][a-z0-9+.-]*(?:://|%3a%2f%2f)|https?://|(?:^|[?&#]|%3f|%26|%23)(?:code|access_token|refresh_token|id_token|state)(?:=|%3d))"""
)

internal fun looksLikeAuthorizationReply(value: String): Boolean = authorizationReplyPattern.containsMatchIn(value.trim())

private const val AUTHORIZATION_REPLY_WARNING = "请填写 API Key，授权回调网址或参数不能用作密钥。"
private const val OPENROUTER_GRANT_URL = "https://openrouter.ai/api/v1"

/** Grant keys never enter an editable field, even on activity recreation or an account switch. */
internal fun Connection.validEditorTarget(): Boolean = !id.startsWith("or_grant_") ||
    (platformId == "openrouter" && protocol == Protocol.CHAT_COMPLETIONS && baseUrl == OPENROUTER_GRANT_URL && modelsPath == "models" &&
        apiKey.isNotBlank() && !looksLikeAuthorizationReply(apiKey))

@Composable
internal fun VendorEditor(vm: AssistantViewModel, vendor: Manufacturer, initialId: String? = null) {
    VendorEditorForm(vendor, initialId, vm.data.connections, vm.connectionBusy, vm.chatAvailable,
        vm.runningTasks.map { it.connectionId }.toSet(), vm.busy,
        onSelect = { vm.select(it) }, onSave = { vm.saveDraft(it) },
        onTest = { connection, model -> vm.saveAndSync(connection, model) },
        onStop = vm::stopConnectionTest, onError = { vm.notify(it) })
}

@Composable
internal fun VendorEditorForm(
    vendor: Manufacturer, initialId: String?, connections: List<SavedConnection>, checking: Boolean,
    available: Boolean, runningConnections: Set<String>, chatBusy: Boolean,
    onSelect: (String) -> Unit, onSave: (Connection) -> Unit, onTest: (Connection, String?) -> Unit,
    onStop: () -> Unit, onError: (String) -> Unit
) {
    val records = connections.filter { it.connection.platformId == vendor.id && it.showInVendorEditor() }
    if (initialId != null && records.none { it.connection.id == initialId }) {
        Text("找不到指定连接，请返回账号列表重新选择。", modifier = Modifier.padding(18.dp))
        return
    }
    var editingId by if (initialId == null) rememberSaveable(vendor.id) {
        mutableStateOf(records.firstOrNull()?.connection?.id ?: UUID.randomUUID().toString())
    } else remember(vendor.id, initialId) { mutableStateOf<String>(initialId) }
    androidx.compose.runtime.key(editingId) {
        val saved = records.firstOrNull { it.connection.id == editingId }
        val initial = saved?.connection
        val grant = editingId.startsWith("or_grant_")
        val grantInvalid = grant && initial?.validEditorTarget() != true
        val editable = available && !checking && editingId !in runningConnections && !grantInvalid
        var name by rememberSaveable(editingId) { mutableStateOf(initial?.name ?: vendor.name) }
        var url by rememberSaveable(editingId) { mutableStateOf(initial?.baseUrl ?: vendor.defaultBaseUrl) }
        // Credentials deliberately never go through savedInstanceState / rememberSaveable.
        // Restoring an edited URL must not restore the previous address's key into it.
        var key by remember(editingId) { mutableStateOf(initial?.takeIf { !grant && it.baseUrl == url }?.apiKey.orEmpty()) }
        var reveal by remember(editingId) { mutableStateOf(false) }
        var protocol by rememberSaveable(editingId) { mutableStateOf(initial?.protocol?.name ?: vendor.protocol.name) }
        var modelsPath by rememberSaveable(editingId) { mutableStateOf(initial?.modelsPath ?: "models") }
        var mapping by rememberSaveable(editingId) { mutableStateOf(initial?.effortMapping?.let { JSONObject(it).toString(2) } ?: "{}") }
        var maxTokens by rememberSaveable(editingId) { mutableStateOf((initial?.maxOutputTokens ?: 4096).toString()) }
        var chatTokenParameter by rememberSaveable(editingId) { mutableStateOf(initial?.chatTokenParameter ?: "max_tokens") }
        var streaming by rememberSaveable(editingId) { mutableStateOf(initial?.streaming ?: true) }
        var advanced by rememberSaveable { mutableStateOf(false) }
        var protocolMenu by remember { mutableStateOf(false) }
        var testModel by rememberSaveable(editingId) { mutableStateOf(saved?.verifiedModel ?: "") }
        var chooseTest by remember { mutableStateOf(false) }
        val duplicateUrl = hasDuplicateBaseUrl(url)
        val callbackInKey = looksLikeAuthorizationReply(key)
        val canSave = editable && !duplicateUrl && !callbackInKey
        val listed = !saved?.models.isNullOrEmpty()
        val selectedTest = testModel.takeIf { wanted -> wanted.isNotBlank() && saved?.models?.any { it.id == wanted } == true }
        fun config(): Connection? = try {
            require(!duplicateUrl) { DUPLICATE_URL_MESSAGE }
            require(!callbackInKey) { AUTHORIZATION_REPLY_WARNING }
            require(editable) { "当前连接暂时无法编辑。" }
            val parsed = ReasoningSettings.parseMapping(mapping)
            val limit = maxTokens.toInt(); require(limit in 128..131072) { "最大输出需在 128 到 131072 之间。" }
            if (grant) requireNotNull(initial).copy(name = name.trim(), effortMapping = parsed, maxOutputTokens = limit,
                chatTokenParameter = chatTokenParameter, streaming = streaming)
            else Connection(editingId, vendor.id, name.trim(), url.trim(), key.trim(), Protocol.valueOf(protocol), modelsPath.trim(), parsed, limit,
                anthropicVersion = initial?.anthropicVersion ?: "2023-06-01", chatTokenParameter = chatTokenParameter, streaming = streaming)
        } catch (e: Exception) { onError(e.message ?: "配置格式不正确。"); null }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PageIntro("API CONNECTION", "连接 ${vendor.name}",
                if (grant) "先获取型号列表，再选择一个型号测试。测试通过后可在聊天中使用。" else "保存配置，获取上游型号，再进行一次对话测试。", Modifier.padding(bottom = 8.dp))
            if (records.isNotEmpty()) {
                Text("已有中转站", style = MaterialTheme.typography.titleSmall)
                records.forEach { record -> OutlinedCard(onClick = { editingId = record.connection.id }, enabled = !checking,
                    modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(record.connection.name.ifBlank { "未命名中转站" })
                            val status = when {
                                !record.connection.validEditorTarget() -> "授权连接配置异常"
                                record.ready -> "已验证 ${record.verifiedModel}"
                                else -> record.error ?: "待测试"
                            }
                            Text((if (record.connection.id == editingId) "正在编辑 · " else "") + status, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
                        }
                        if (record.ready) TextButton(enabled = available && !checking && !chatBusy && record.connection.validEditorTarget(),
                            onClick = { onSelect(record.connection.id) }) { Text("使用") }
                    }
                } }
            }
            TextButton(enabled = available && !checking, onClick = { editingId = UUID.randomUUID().toString() }) { Icon(Icons.Outlined.Add, contentDescription = null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("添加中转站") }
            if (editingId in runningConnections) Text("此连接仍有任务运行，任务结束后可修改或测试。", style = MaterialTheme.typography.bodySmall)
            if (chatBusy) Text("当前聊天任务结束后可切换连接。", style = MaterialTheme.typography.bodySmall)
            if (grantInvalid) Text("授权连接配置与 OpenRouter 官方地址或路径不符，已停止使用。请返回账号页重新授权。", color = MaterialTheme.colorScheme.error)
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("中转站名称") }, enabled = editable, singleLine = true)
            OutlinedTextField(url, { changed ->
                if (changed != url) { key = ""; reveal = false }
                url = changed
            }, Modifier.fillMaxWidth(), label = { Text("API 基础地址") }, placeholder = { Text("https://api.example.com/v1") }, enabled = editable && !grant, singleLine = true,
                isError = duplicateUrl,
                supportingText = { Text(when {
                    duplicateUrl -> DUPLICATE_URL_MESSAGE
                    grant -> "授权密钥仅用于 OpenRouter 官方接口。如需使用其他地址，请添加中转站。"
                    else -> "更改地址后需重新填写密钥，避免把 Key 发给其他站点。"
                }) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            if (!grant) OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth().testTag("connection-key"), label = { Text("API Key") }, enabled = editable, singleLine = true,
                isError = callbackInKey,
                visualTransformation = if (reveal && !callbackInKey) VisualTransformation.None else PasswordVisualTransformation(), trailingIcon = { TextButton(onClick = { reveal = !reveal }, enabled = editable && !callbackInKey) { Text(if (reveal && !callbackInKey) "隐藏" else "显示") } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (callbackInKey) Text(AUTHORIZATION_REPLY_WARNING, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Box { OutlinedButton(onClick = { protocolMenu = true }, enabled = editable && !grant, modifier = Modifier.fillMaxWidth()) { Text(Protocol.valueOf(protocol).label + " ▾") }
                DropdownMenu(expanded = protocolMenu, onDismissRequest = { protocolMenu = false }) { Protocol.entries.forEach { p -> DropdownMenuItem(text = { Text(p.label) }, onClick = { protocol = p.name; protocolMenu = false }) } }
            }
            if (!grant) Text("按商家提供的接口选择协议，厂家名称不会自动改变请求格式。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val previewModel = saved?.models?.firstOrNull { it.id == testModel } ?: saved?.models?.firstOrNull()
            ReasoningConfiguration(editingId, Protocol.valueOf(protocol), previewModel, mapping, { mapping = it }, editable)
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "收起高级设置" else "高级接口设置") }
            if (advanced) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("流式输出", style = MaterialTheme.typography.titleSmall)
                        Text("逐步接收回答；中转站不支持时可关闭。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = streaming, onCheckedChange = { streaming = it }, enabled = editable)
                }
                OutlinedTextField(modelsPath, { modelsPath = it }, Modifier.fillMaxWidth(), label = { Text("模型列表路径") }, supportingText = { Text(if (grant) "OpenRouter 授权连接固定使用 models。" else "相对基础地址，例如 models；支持同站点的完整路径。") }, enabled = editable && !grant)
                OutlinedTextField(maxTokens, { maxTokens = it }, Modifier.fillMaxWidth(), label = { Text("最大输出 tokens") }, enabled = editable, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                if (protocol == Protocol.CHAT_COMPLETIONS.name) {
                    Text("输出上限参数（按中转站文档选择）", fontSize = 12.sp)
                    listOf("max_tokens", "max_completion_tokens").forEach { parameter ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = chatTokenParameter == parameter, onClick = { chatTokenParameter = parameter }, enabled = editable)
                            Text(parameter, fontSize = 12.sp)
                        }
                    }
                }
                OutlinedTextField(mapping, { mapping = it }, Modifier.fillMaxWidth(), label = { Text("推理档位映射（JSON）") }, minLines = 3, enabled = editable)
                Text("自动不额外发送参数。手动映射优先于上游声明和官方配置；例如 {\"ultra\":\"ultra\"}。Gemini 使用 level:high 或 budget:数字，Anthropic 可使用 budget:数字。", fontSize = 12.sp)
            }
            if (listed) {
                OutlinedButton(onClick = { chooseTest = true }, enabled = editable, modifier = Modifier.fillMaxWidth().testTag("connection-pick-model")) {
                    Text(if (grant && selectedTest == null) "选择测试型号" else "测试型号：${selectedTest ?: "列表首个模型"}", maxLines = 2)
                }
                Text(if (grant) "只有点击测试按钮后才会发送简短的测试消息，可能产生费用。" else "列表可见不代表一定能对话，可选择其他型号测试。", fontSize = 11.sp)
            }
            if (grant) {
                if (!listed) {
                    Button(onClick = { config()?.let { onTest(it, null) } }, enabled = canSave, modifier = Modifier.fillMaxWidth()) { Text("获取模型列表") }
                    Text("此步只读取可用型号，不发送对话测试。", fontSize = 11.sp)
                } else {
                    Button(onClick = { selectedTest?.let { model -> config()?.let { onTest(it, model) } } },
                        enabled = canSave && selectedTest != null, modifier = Modifier.fillMaxWidth()) { Text("测试所选型号（可能计费）") }
                }
            } else {
                Button(onClick = { config()?.let { onTest(it, selectedTest) } }, enabled = canSave && key.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("保存、获取模型并测试") }
                OutlinedButton(onClick = { config()?.let(onSave) }, enabled = canSave, modifier = Modifier.fillMaxWidth()) { Text("保存草稿") }
                Text("测试会向所选 API 发送一条简短消息并可能产生费用。密钥使用 Android Keystore 加密后保存在手机本地。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (checking) TextButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("停止检查") }
        }
        if (chooseTest) ModelPicker(saved?.models.orEmpty(), testModel, onDismiss = { chooseTest = false }, onSelect = { testModel = it.id; chooseTest = false }, onDetail = null)
    }
}

@Composable
private fun ReasoningConfiguration(
    connectionId: String,
    protocol: Protocol,
    model: ModelInfo?,
    mapping: String,
    onMapping: (String) -> Unit,
    enabled: Boolean
) {
    var expanded by rememberSaveable(connectionId) { mutableStateOf(false) }
    var level by rememberSaveable(connectionId, protocol.name) { mutableStateOf("high") }
    var wire by rememberSaveable(connectionId, protocol.name) { mutableStateOf(ReasoningSettings.defaultWire(protocol, "high")) }
    var levelMenu by remember { mutableStateOf(false) }
    val parsed = remember(mapping) { runCatching { ReasoningSettings.parseMapping(mapping) } }
    val overrides = parsed.getOrDefault(emptyMap())
    val preview = remember(protocol, model, mapping) {
        ModelCapabilitiesResolver.resolve(Connection(connectionId, "", "", "", "", protocol, effortMapping = overrides), model)
    }
    fun update(value: Map<String, String>) { onMapping(JSONObject(value).toString(2)) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("推理强度", style = MaterialTheme.typography.titleSmall)
                    Text(if (overrides.isEmpty()) "自动读取上游与官方模型配置" else "已设置 ${overrides.size} 个手动档位", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起" else "设置") }
            }
            if (model != null) {
                Text("${model.name}：${preview.reasoningOptions.joinToString(" / ") { it.label }}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("获取模型后显示可用档位，聊天中可随时切换强度。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (parsed.isFailure) Text("高级设置中的推理 JSON 格式有误，请修正或恢复自动配置。", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
            if (expanded) {
                Text("自动模式优先采用上游明确声明，缺少声明时使用已核实的具体模型配置。手动设置会应用到此中转站的所有模型，请按商家文档填写。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { update(emptyMap()) }, enabled = enabled, modifier = Modifier.weight(1f)) { Text("恢复自动", fontSize = 12.sp) }
                    OutlinedButton(onClick = { update(ReasoningSettings.commonPreset(protocol)) }, enabled = enabled, modifier = Modifier.weight(1f)) { Text("填入低 / 中 / 高", fontSize = 12.sp) }
                }
                ReasoningSettings.sortedIds(overrides.keys).forEach { id ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ReasoningSettings.label(id), fontSize = 12.sp)
                            Text("发送值：${overrides.getValue(id)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { level = id; wire = overrides.getValue(id) }, enabled = enabled) { Text("编辑", fontSize = 11.sp) }
                        TextButton(onClick = { update(overrides - id) }, enabled = enabled) { Text("移除", fontSize = 11.sp) }
                    }
                }
                Box {
                    OutlinedButton(onClick = { levelMenu = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("添加 / 编辑：${ReasoningSettings.label(level)} ▾") }
                    DropdownMenu(expanded = levelMenu, onDismissRequest = { levelMenu = false }) {
                        ReasoningSettings.levels.forEach { id ->
                            DropdownMenuItem(text = { Text(ReasoningSettings.label(id)) }, onClick = {
                                level = id; wire = overrides[id] ?: ReasoningSettings.defaultWire(protocol, id); levelMenu = false
                            })
                        }
                    }
                }
                OutlinedTextField(wire, { wire = it }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
                    label = { Text("接口实际接收的值") }, supportingText = { Text(when (protocol) {
                        Protocol.GEMINI -> "例如 level:high 或 budget:4096，按商家支持填写。"
                        Protocol.ANTHROPIC -> "例如 high；旧版 thinking 可填 budget:2048，须小于输出上限。"
                        else -> "例如 high、max、ultra；填入商家明确支持的值。"
                    }) })
                Button(onClick = { update(overrides + (level to wire.trim())) },
                    enabled = enabled && parsed.isSuccess && wire.isNotBlank() && wire.trim().length <= 128,
                    modifier = Modifier.fillMaxWidth()) { Text("保存这个档位") }
                Text("Ultra 可手动添加，或由上游声明后自动显示。不会把未声明的 Ultra 当作所有模型的通用能力。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelPicker(
    models: List<ModelInfo>, selected: String, onDismiss: () -> Unit,
    onSelect: (ModelInfo) -> Unit, onDetail: ((ModelInfo) -> Unit)?,
    refreshing: Boolean = false, onRefresh: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    val catalogue = remember(models, selected) {
        ModelSorting.sortNewestFirst(models, selected)
    }
    val matches = remember(catalogue, query) {
        val terms = query.trim().split(' ').filter { it.isNotBlank() }
        if (terms.isEmpty()) catalogue else catalogue.filter { model ->
            terms.all { model.name.contains(it, ignoreCase = true) || model.id.contains(it, ignoreCase = true) }
        }
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(query) { scroll.scrollToItem(0) }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.85f).padding(horizontal = 18.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (onDetail != null) "选择模型" else "选择测试型号", style = MaterialTheme.typography.titleLarge)
                Text("  ${matches.size} · 最新优先", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f))
                if (onRefresh != null) {
                    TextButton(onClick = onRefresh, enabled = !refreshing) {
                        Icon(Icons.Outlined.Refresh, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(3.dp))
                        Text(if (refreshing) "更新中" else "刷新", fontSize = 12.sp)
                    }
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, "关闭模型列表") }
            }
            if (refreshing) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 4.dp))
            OutlinedTextField(query, { query = it }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                shape = RoundedCornerShape(18.dp), placeholder = { Text("搜索名称或模型 ID") },
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                    Icon(Icons.Outlined.Clear, "清空搜索")
                } })
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll,
                verticalArrangement = Arrangement.spacedBy(4.dp), contentPadding = PaddingValues(bottom = 18.dp)) {
                if (matches.isEmpty()) item {
                    Text(if (catalogue.isEmpty()) "此连接尚未获取模型" else "没有匹配的模型，试试其它名称或 ID。",
                        modifier = Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant)
                }
                items(matches, key = { it.id }) { model ->
                    val active = selected == model.id
                    val name = model.name.ifBlank { model.id }
                    Surface(color = if (active) colors.primaryContainer else colors.surface, shape = RoundedCornerShape(16.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Row(Modifier.weight(1f).heightIn(min = 60.dp)
                                .selectable(selected = active, role = Role.RadioButton) { onSelect(model) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (active) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                                    null, tint = if (active) colors.primary else colors.outline, modifier = Modifier.size(20.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(name, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium, fontSize = 14.sp,
                                        color = if (active) colors.onPrimaryContainer else colors.onSurface)
                                    if (name != model.id) Text(model.id, style = MaterialTheme.typography.bodySmall,
                                        color = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (onDetail != null) IconButton(onClick = { onDetail(model) }) {
                                Icon(Icons.Outlined.Info, "查看 $name 详情", Modifier.size(20.dp),
                                    tint = if (active) colors.onPrimaryContainer else colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ModelDetails(model: ModelInfo, connection: Connection, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val capabilities = remember(model, connection) { ModelCapabilitiesResolver.resolve(connection, model) }
    val limits = remember(model) { ModelContextLimits.stored(model) }
    fun tokens(value: Int?) = value?.let { String.format(java.util.Locale.ROOT, "%,d", it) } ?: "未声明"
    fun support(value: Boolean?) = when (value) { true -> "支持"; false -> "不支持"; null -> "未声明" }
    AlertDialog(onDismissRequest = onDismiss, containerColor = colors.surface, shape = RoundedCornerShape(22.dp),
        title = { Text("模型详情", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                SelectionContainer {
                    Column {
                        Text(model.name.ifBlank { model.id }, style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                        if (model.name.isNotBlank() && model.name != model.id)
                            Text(model.id, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                ModelFact("来源连接", connection.name.ifBlank { connection.platformId })
                ModelFact("请求协议", connection.protocol.label)
                Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerLow) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("上游限制 · tokens", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                        ModelFact("上下文窗口", tokens(limits.total))
                        ModelFact("输入上限", tokens(limits.input))
                        ModelFact("输出上限", tokens(limits.output))
                    }
                }
                ModelFact("图片输入", support(capabilities.imageInput))
                ModelFact("工具调用", support(capabilities.toolUse))
                if (capabilities.thinkingModes.isNotEmpty()) {
                    ModelFact("思考模式", capabilities.thinkingModes.joinToString(" / ") { AnthropicThinking.label(it) })
                }
                HorizontalDivider(color = colors.outlineVariant)
                Text("推理强度", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                capabilities.reasoningOptions.forEach { option ->
                    ModelFact(option.label, if (option.id == "auto") "由上游决定" else option.source)
                }
            }
        }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}

@Composable
private fun ModelFact(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(.85f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(1.35f), textAlign = androidx.compose.ui.text.style.TextAlign.End,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
    }
}

