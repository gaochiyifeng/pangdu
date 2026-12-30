package cn.pocket.assistant

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.integrations.IntegrationCatalog
import cn.pocket.assistant.integrations.IntegrationConnection
import cn.pocket.assistant.integrations.IntegrationCredentialState
import cn.pocket.assistant.integrations.IntegrationCredentialVerifier
import cn.pocket.assistant.integrations.IntegrationException
import cn.pocket.assistant.integrations.IntegrationFieldKind
import cn.pocket.assistant.integrations.IntegrationPlatform
import cn.pocket.assistant.integrations.IntegrationStore
import cn.pocket.assistant.integrations.IntegrationValidation
import cn.pocket.assistant.integrations.feishu.FeishuGatewayController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Platform configuration UI; each phone-side gateway requires the user's explicit start and binding. */
@Composable
fun IntegrationScreen(busy: Boolean = false) {
    val context = LocalContext.current.applicationContext
    val focus = LocalFocusManager.current
    val store = remember(context) { IntegrationStore(context) }
    val scope = rememberCoroutineScope()
    val feishuStatus by FeishuGatewayController.state.collectAsState()
    var connections by remember { mutableStateOf<List<IntegrationConnection>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<IntegrationConnection?>(null) }
    suspend fun load() {
        loading = true; loadError = ""
        try { connections = withContext(Dispatchers.IO) { store.load() } }
        catch (e: CancellationException) { throw e }
        catch (e: IntegrationException) { loadError = e.message.orEmpty() }
        catch (_: Exception) { loadError = "接入配置读取失败，原文件已保留。" }
        finally { loading = false }
    }
    LaunchedEffect(store) { load() }
    fun returnToList() { selected = null; scope.launch { load() } }
    val choice = selected
    if (choice?.platformId == "weixin") {
        BackHandler { returnToList() }
        WeixinConnectionScreen(connectionId = "weixin-local", onBack = { returnToList() })
        return
    }
    if (choice?.platformId == "telegram") {
        BackHandler { returnToList() }
        Column(Modifier.fillMaxSize()) {
            TextButton(onClick = { returnToList() }, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) { Text("‹ 平台列表") }
            cn.pocket.assistant.integrations.telegram.TelegramSettingsScreen()
        }
        return
    }
    if (choice != null) {
        BackHandler { returnToList() }
        IntegrationEditor(choice, connections.firstOrNull { it.id == choice.id }, busy,
            onBack = { returnToList() },
            persist = { config ->
                val next = connections.filterNot { it.id == config.id } + config
                if (next.size > IntegrationValidation.MAX_CONNECTIONS) throw IntegrationException("最多保存 ${IntegrationValidation.MAX_CONNECTIONS} 条接入配置。")
                val previous = connections.firstOrNull { it.id == config.id }
                if (previous?.fingerprint() != config.fingerprint() || previous?.credentialState() != config.credentialState())
                    FeishuGatewayController.configurationChanged(config.id)
                withContext(Dispatchers.IO) { ensureActive(); store.save(next) }
                connections = next
            },
            remove = {
                FeishuGatewayController.configurationChanged(choice.id)
                val next = connections.filterNot { it.id == choice.id }
                withContext(Dispatchers.IO) { ensureActive(); store.save(next) }
                connections = next
                selected = null
            })
        return
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("连接中心", style = MaterialTheme.typography.titleLarge)
                Text("在飞书或微信私聊机器人，由这台手机调用所选模型，回复原会话。", style = MaterialTheme.typography.bodySmall)
                Text("验证凭据或扫码绑定后，还要开启收信。飞书机器人主动发信需另行授权收件人。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (loading) item { CircularProgressIndicator(Modifier.padding(12.dp)) }
        if (loadError.isNotEmpty()) item {
            Text(loadError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { scope.launch { load() } }, enabled = !loading) { Text("重新读取") }
        }
        if (!loading && loadError.isEmpty()) {
            if (connections.isNotEmpty()) {
                item { Text("本机保存的配置 · ${connections.size}", style = MaterialTheme.typography.titleSmall) }
                items(connections, key = { "saved-${it.id}" }) { connection ->
                    OutlinedCard(onClick = { focus.clearFocus(); selected = connection }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(connection.label, style = MaterialTheme.typography.titleSmall)
                            Text("${IntegrationCatalog.find(connection.platformId)?.name} · ${connection.credentialState().label}", style = MaterialTheme.typography.bodySmall)
                            Text(when {
                                connection.platformId != "feishu" -> "点开查看消息通道状态"
                                feishuStatus.connectionId == connection.id -> feishuReception(feishuStatus)
                                else -> "收信未开启"
                            }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            item {
                Text("选择平台", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(query, { query = it }, label = { Text("搜索微信、飞书、Telegram…") }, singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).testTag("integration-search"))
            }
            val platforms = IntegrationCatalog.search(query)
            if (platforms.isEmpty()) item { Text("没有匹配平台。", style = MaterialTheme.typography.bodySmall) }
            items(platforms, key = { "platform-${it.id}" }) { platform ->
                OutlinedCard(onClick = { focus.clearFocus(); selected = IntegrationConnection(platformId = platform.id, label = platform.name) }, enabled = !busy && connections.size < IntegrationValidation.MAX_CONNECTIONS, modifier = Modifier.fillMaxWidth().testTag("integration-platform-${platform.id}")) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(platform.name, style = MaterialTheme.typography.titleSmall)
                            Text(platform.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(if (platform.id == "weixin") "›" else "＋", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            item { Text("平台凭据独立保存在本机加密区，不会作为聊天内容发送给模型。", modifier = Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun IntegrationEditor(
    initial: IntegrationConnection,
    saved: IntegrationConnection?,
    busy: Boolean,
    onBack: () -> Unit,
    persist: suspend (IntegrationConnection) -> Unit,
    remove: suspend () -> Unit
) {
    val platform = IntegrationCatalog.find(initial.platformId) ?: return
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val focus = LocalFocusManager.current
    val verifier = remember { IntegrationCredentialVerifier() }
    var label by remember(initial.id) { mutableStateOf(initial.label) }
    var fields by remember(initial.id) { mutableStateOf(initial.fields) }
    var visibleSecrets by remember(initial.id) { mutableStateOf(emptySet<String>()) }
    var working by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var output by remember { mutableStateOf("") }
    var showGuide by remember { mutableStateOf(saved == null) }
    var confirmRemoval by remember { mutableStateOf(false) }
    val draft = initial.edited(label, fields)
    val sameAsSaved = saved != null && saved.fingerprint() == draft.fingerprint()
    val current = if (sameAsSaved) saved!! else draft
    val disabled = busy || working

    fun run(action: suspend () -> Unit) {
        if (disabled) return
        focus.clearFocus()
        working = true; output = ""
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { output = "已取消本次操作；已完成的本地保存会保留。"; throw e }
            catch (e: IntegrationException) { output = e.message.orEmpty() }
            catch (_: Exception) { output = "本次操作未完成，请重试。" }
            finally { working = false; testing = false }
        }
    }
    DisposableEffect(initial.id) { onDispose { job?.cancel() } }
    Column(Modifier.fillMaxSize()) {
        // Keep feedback in view even when credential validation changes the form height.
        if (output.isNotEmpty()) {
            Text(output, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("integration-feedback").semantics { liveRegion = LiveRegionMode.Polite })
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("‹ 平台列表") }
                Text(platform.name, style = MaterialTheme.typography.titleMedium)
            }
            Text(platform.authentication, style = MaterialTheme.typography.bodySmall)
            Text(if (saved == null) "尚未保存" else if (!sameAsSaved) "配置已修改 · 尚未保存，验证状态已清除" else current.credentialState().label,
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            if (platform.id != "feishu") Text("配置模板 · 消息通道状态见下方接入说明", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (current.credentialState() == IntegrationCredentialState.VERIFIED) {
                Text("验证时间：${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(current.verifiedAt))}", style = MaterialTheme.typography.labelSmall)
                Text(current.verifiedDetail, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(label, { label = it; output = "" }, label = { Text("连接名称") }, singleLine = true, enabled = !disabled,
                textStyle = MaterialTheme.typography.bodyMedium, modifier = Modifier.fillMaxWidth())
            platform.fields.filter { platform.id != "feishu" || it.key in setOf("app_id", "app_secret") }.forEach { field ->
                val secret = field.kind == IntegrationFieldKind.SECRET
                OutlinedTextField(fields[field.key].orEmpty(), { fields = fields + (field.key to it); output = "" },
                    label = { Text(field.label + if (field.required) "" else "（选填）") },
                    supportingText = if (field.hint.isEmpty()) null else ({ Text(field.hint, style = MaterialTheme.typography.labelSmall) }),
                    singleLine = true, enabled = !disabled, textStyle = MaterialTheme.typography.bodyMedium,
                    visualTransformation = if (secret && field.key !in visibleSecrets) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(keyboardType = when (field.kind) {
                        IntegrationFieldKind.SECRET -> KeyboardType.Password
                        IntegrationFieldKind.HTTPS_URL -> KeyboardType.Uri
                        else -> KeyboardType.Ascii
                    }),
                    trailingIcon = if (!secret) null else ({ TextButton(onClick = { visibleSecrets = if (field.key in visibleSecrets) visibleSecrets - field.key else visibleSecrets + field.key }) { Text(if (field.key in visibleSecrets) "隐藏" else "显示", style = MaterialTheme.typography.labelSmall) } }),
                    modifier = Modifier.fillMaxWidth().testTag("integration-field-${field.key}"))
            }
            if (platform.id == "feishu") {
                Text("“测试凭据”会先保存配置，只核对应用身份，不发消息。重新测试会停止这条连接的收信和当前任务。", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("feishu-credential-scope"))
                if (saved != null && !sameAsSaved) Text("未保存的改动不会影响正在运行的连接。保存后需要重新验证、绑定并核对发信授权。", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { run {
                    val normalized = IntegrationValidation.normalize(current)
                    persist(normalized)
                    label = normalized.label; fields = normalized.fields
                    output = "已加密保存到本机。保存不会开启收信或发送消息。"
                } }, enabled = !disabled) { Text("保存配置") }
                if (platform.credentialTestAvailable) {
                    OutlinedButton(onClick = { run {
                        val candidate = IntegrationValidation.normalize(draft, requireComplete = true).withoutVerification()
                        persist(candidate)
                        label = candidate.label; fields = candidate.fields
                        testing = true
                        output = "配置已保存，正在向官方接口验证凭据…"
                        val result = verifier.verify(candidate)
                        testing = false
                        persist(candidate.verified(result))
                        output = result.summary
                    } }, enabled = !disabled, modifier = Modifier.testTag("integration-test-credentials")) { Text("测试凭据") }
                }
            }
            if (working) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (testing) TextButton(onClick = { job?.cancel() }) { Text("取消验证") }
            }
            if (platform.id == "feishu") FeishuConnectionPanel(current, sameAsSaved, !disabled)
            if (platform.id == "feishu") FeishuSendPanel(current, sameAsSaved && current.credentialState() == IntegrationCredentialState.VERIFIED && !disabled)
            if (platform.id != "feishu") Text(if (platform.credentialTestAvailable) "测试只向平台官方 HTTPS 接口校验身份，不发送测试消息；实际消息能力另行显示。" else "当前为配置模板，尚未实现此平台的凭据校验、扫码／OAuth 登录或消息收发。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider()
            Text("可接入的能力", style = MaterialTheme.typography.titleSmall)
            Text(platform.capability, style = MaterialTheme.typography.bodySmall)
            Text(platform.limitation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { showGuide = !showGuide }) { Text(if (showGuide) "收起接入步骤" else "查看接入步骤") }
                TextButton(onClick = {
                    try { uriHandler.openUri(platform.tutorialUrl) }
                    catch (_: Exception) { output = "无法打开浏览器，请稍后重试。" }
                }) { Text("官方教程 ↗") }
            }
            if (showGuide) IntegrationGuide(platform)
            if (saved != null) TextButton(onClick = { confirmRemoval = true }, enabled = !disabled) { Text("移除本机配置", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (confirmRemoval) AlertDialog(onDismissRequest = { confirmRemoval = false },
        title = { Text("移除这条配置？") }, text = { Text("只删除胖嘟本机保存的凭据；平台上的应用及授权不会被撤销。") },
        confirmButton = { TextButton(onClick = { confirmRemoval = false; run { remove() } }) { Text("移除") } },
        dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("取消") } })
}

@Composable
private fun IntegrationGuide(platform: IntegrationPlatform) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        platform.steps.forEachIndexed { index, step -> Text("${index + 1}. $step", style = MaterialTheme.typography.bodySmall) }
    }
}
