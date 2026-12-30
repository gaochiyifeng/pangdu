package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.integrations.*
import cn.pocket.assistant.integrations.feishu.FeishuGatewayController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.Date
import java.text.DateFormat

@Composable
internal fun FeishuSendPanel(connection: IntegrationConnection, enabled: Boolean) {
    val context = LocalContext.current.applicationContext
    val store = remember { MessageAuthorizationStore(context) }
    val tools = remember { MessageTools(context) }
    val scope = rememberCoroutineScope()
    val gateway by FeishuGatewayController.state.collectAsState()
    var targets by remember(connection.id) { mutableStateOf<List<MessageTarget>>(emptyList()) }
    var label by remember(connection.id) { mutableStateOf("") }
    var recipient by remember(connection.id) { mutableStateOf("") }
    var kind by remember(connection.id) { mutableStateOf("open_id") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    var testText by remember { mutableStateOf("这是一条来自胖嘟的飞书机器人测试消息。") }
    var unresolved by remember { mutableStateOf<List<MessageLedger>>(emptyList()) }
    var resolving by remember { mutableStateOf<MessageLedger?>(null) }
    suspend fun reload() {
        val value = withContext(Dispatchers.IO) { store.load() }
        targets = value.targets.filter { it.connectionId == connection.id }
        unresolved = value.ledger.filter { it.state in setOf("PENDING", "UNKNOWN") && (it.appId == connection.fields["app_id"] || it.connectionId == connection.id || it.appId == null) }
    }
    fun change(action: () -> Unit) { scope.launch {
        try { withContext(Dispatchers.IO) { action() }; reload() }
        catch (e: Exception) { note = e.message ?: "对象设置未能保存。" }
    } }
    LaunchedEffect(connection.id, enabled) { try { reload() } catch (e: Exception) { note = e.message.orEmpty() } }
    OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("主动发信 · 飞书机器人", style = MaterialTheme.typography.titleSmall)
        Text("通过凭据验证后，可授权本机任务和下方测试以机器人身份向指定对象发送文字。用户需在应用可用范围内，群内需有此机器人。", style = MaterialTheme.typography.bodySmall)
        Text("收信绑定与发信授权分开管理。暂停收信或解除绑定不会撤销发信授权。要停止向某个对象发信，请关闭对应开关或移除对象。", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("feishu-send-scope"))
        targets.forEach { target ->
            val valid = target.fingerprint == connection.fingerprint()
            Row {
                TextButton(onClick = { selected = target.id }, enabled = !busy, modifier = Modifier.weight(1f)) {
                    Text((if (selected == target.id) "✓ " else "") + target.recipientSummary() + when {
                        !valid -> " · 需重新授权"
                        !target.enabled -> " · 已关闭"
                        else -> ""
                    })
                }
                Switch(target.enabled && valid, { allow -> change { store.update { v -> v.copy(targets = v.targets.map { if (it.id == target.id) it.copy(enabled = allow, fingerprint = connection.fingerprint()) else it }) } } }, enabled = enabled && !busy)
                TextButton(onClick = { change { store.update { v -> v.copy(targets = v.targets.filterNot { it.id == target.id }) } } }, enabled = !busy) { Text("移除") }
            }
        }
        OutlinedTextField(label, { label = it.take(60) }, label = { Text("对象名称，例如家人 / 工作群") }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled && !busy)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(kind == "open_id", { kind = "open_id" }, label = { Text("用户") }, enabled = !busy)
            FilterChip(kind == "chat_id", { kind = "chat_id" }, label = { Text("群") }, enabled = !busy)
            if (gateway.connectionId == connection.id && gateway.boundSenderOpenId != null) TextButton(onClick = { recipient = gateway.boundSenderOpenId.orEmpty(); label = "已绑定账号"; kind = "open_id" }, enabled = !busy) { Text("填入绑定账号") }
        }
        OutlinedTextField(recipient, { recipient = it.trim() }, label = { Text(if (kind == "open_id") "接收者 Open ID（ou_）" else "群 Chat ID（oc_）") }, modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = enabled && !busy)
        Button(onClick = {
            try {
                val target = MessageTarget(connectionId = connection.id, fingerprint = connection.fingerprint(), label = label.trim(), receiveIdType = kind, receiveId = recipient, enabled = true).validate()
                change { store.update { v -> require(v.targets.none { it.connectionId == target.connectionId && it.receiveId == target.receiveId }) { "该对象已添加。" }; v.copy(targets = v.targets + target) } }
                selected = target.id; note = "请在上方核对新对象及授权开关。添加对象不会发送消息。"
            } catch (e: Exception) { note = e.message.orEmpty() }
        }, enabled = enabled && !busy && label.isNotBlank() && recipient.isNotBlank()) { Text("添加并允许发送") }
        HorizontalDivider()
        Text("测试主动发信", style = MaterialTheme.typography.titleSmall)
        val target = targets.firstOrNull { it.id == selected && it.enabled && it.fingerprint == connection.fingerprint() }
        Text(if (target == null) "请在上方点选已授权的用户或群。" else "收件对象 · ${target.recipientSummary()}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("feishu-test-recipient"))
        OutlinedTextField(testText, { testText = it.take(2000) }, label = { Text("实际测试消息内容") }, modifier = Modifier.fillMaxWidth(), enabled = !busy)
        Text("点击后会以飞书机器人身份向选中的用户或群实际发送以上文字。$DELIVERY_LIMIT", style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("feishu-send-warning"))
        Button(onClick = { busy = true; scope.launch {
            try {
                val receipt = tools.send(requireNotNull(selected), testText, UUID.randomUUID().toString())
                note = "测试对象 · ${target?.recipientSummary().orEmpty()}\n${feishuTestReceipt(receipt)}"
            }
            catch (e: CancellationException) { note = "测试停止；若已提交，先到飞书核对后再决定是否发送。"; throw e }
            catch (e: Exception) { note = e.message ?: "测试未完成。" }
            finally { busy = false; try { reload() } catch (_: Exception) { note += " 授权记录读取失败，请重新进入本页。" } }
        } }, enabled = enabled && !busy && testText.isNotBlank() && target != null, modifier = Modifier.testTag("feishu-send-test")) { Text(if (busy) "正在发送…" else "发送真实测试消息") }
        if (note.isNotBlank() && !busy) Text(note, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("feishu-send-result"))
        if (unresolved.isNotEmpty()) {
            Text("有 ${unresolved.size} 条发送结果待核实", style = MaterialTheme.typography.titleSmall)
            unresolved.forEach { item ->
                Text("${item.targetLabel ?: "原接收对象"} · ${if (item.createdAt > 0) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.createdAt)) else "时间未记录"}", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { resolving = item }, enabled = !busy && enabled) { Text("已核对，允许再次发送") }
            }
            Text("请先到飞书核对原会话。核对前会拦截向同一对象重复发送相同文字。允许再次发送不会自动重发。", style = MaterialTheme.typography.labelSmall)
        }
    } }
    resolving?.let { entry -> AlertDialog(onDismissRequest = { resolving = null }, title = { Text("已核对飞书中的消息？") },
        text = { Text("请先在飞书核对与“${entry.targetLabel ?: "原接收对象"}”的会话。此操作只允许再次提交，无法确认送达或已读。再次发送可能产生重复消息。") },
        confirmButton = { TextButton(onClick = {
            resolving = null
            change { store.update { v -> v.copy(ledger = v.ledger.map { if (it.requestId == entry.requestId && it.state in setOf("PENDING", "UNKNOWN")) it.copy(state = "CHECKED") else it }) } }
            note = "已申请允许再次发送。此次没有发送新消息。"
        }) { Text("已核对，允许重发") } }, dismissButton = { TextButton(onClick = { resolving = null }) { Text("暂不允许") } }) }
}
