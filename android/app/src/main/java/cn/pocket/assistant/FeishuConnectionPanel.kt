package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cn.pocket.assistant.integrations.IntegrationConnection
import cn.pocket.assistant.integrations.IntegrationCredentialState
import cn.pocket.assistant.integrations.feishu.*

@Composable
internal fun FeishuConnectionPanel(connection: IntegrationConnection, savedUnchanged: Boolean, enabled: Boolean) {
    val context = LocalContext.current
    val current by FeishuGatewayController.state.collectAsState()
    val state = if (current.connectionId == connection.id) current else FeishuGatewayState()
    FeishuConnectionView(state, savedUnchanged && connection.credentialState() == IntegrationCredentialState.VERIFIED,
        enabled, onStart = { FeishuGatewayController.start(context, connection.id) },
        onStop = { FeishuGatewayController.stop(context) },
        onBind = { FeishuGatewayController.beginBinding(connection.id) },
        onControl = { FeishuGatewayController.setPhoneControlAllowed(connection.id, it) },
        onUnbind = { FeishuGatewayController.clearBinding(connection.id) })
}

@Composable
internal fun FeishuConnectionView(state: FeishuGatewayState, verified: Boolean, enabled: Boolean = true,
    onStart: () -> Unit, onStop: () -> Unit, onBind: () -> Unit, onControl: (Boolean) -> Unit, onUnbind: () -> Unit) {
    val running = state.phase in setOf(FeishuGatewayPhase.CONNECTING, FeishuGatewayPhase.ONLINE, FeishuGatewayPhase.RECONNECTING)
    OutlinedCard(Modifier.fillMaxWidth().testTag("feishu-direct-panel")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("收信与回复 · 飞书机器人", style = MaterialTheme.typography.titleSmall)
            Text(feishuReception(state), style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("feishu-status"))
            if (state.bindingCode == null && state.status.isNotBlank() && state.status != "消息接收未启动") {
                Text(state.status, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("feishu-task-notice"))
            }
            Text("仅接收绑定账号发给机器人的单聊文字。手机调用所选模型，机器人回复原会话。", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onStart, enabled = enabled && verified && !running, modifier = Modifier.testTag("feishu-start")) { Text("开启消息连接") }
                if (running) OutlinedButton(onClick = onStop, modifier = Modifier.testTag("feishu-stop")) { Text("停止连接") }
            }
            if (!verified) Text("先点“测试凭据”，通过后再开启消息连接。", style = MaterialTheme.typography.bodySmall)
            if (running) {
                if (state.boundSenderOpenId == null && state.bindingCode == null) {
                    Text("连接在线后，点下方按钮获取绑定码。绑定前无法发起任务。", style = MaterialTheme.typography.bodySmall)
                }
                if (state.boundSenderOpenId != null) {
                    Text("重新绑定会先解除原账号、关闭后台工具并取消当前飞书任务。", style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = onBind, enabled = state.phase == FeishuGatewayPhase.ONLINE, modifier = Modifier.testTag("feishu-bind")) {
                    Text(if (state.boundSenderOpenId == null) "绑定我的飞书" else "重新绑定账号")
                }
                state.bindingCode?.let { code ->
                    SelectionContainer { Text("在飞书机器人单聊发送：绑定 $code", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("feishu-binding-code")) }
                    Text("请在 5 分钟内用自己的账号发送，仅限一次。持码者可绑定账号，请勿转发。发送后回到这里核对绑定状态。", style = MaterialTheme.typography.bodySmall)
                }
                if (state.boundSenderOpenId != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("允许后台手机与家电工具", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        Switch(state.phoneControlAllowed, onControl, modifier = Modifier.testTag("feishu-phone-control"))
                    }
                    Text(REMOTE_TOOL_SCOPE, style = MaterialTheme.typography.bodySmall)
                    Text("关闭工具或解除绑定会取消当前飞书任务。停止连接会保留绑定和工具授权。", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = onUnbind) { Text("解除账号绑定") }
                    Text("测试收信与回复", style = MaterialTheme.typography.labelLarge)
                    Text(DIRECT_CHAT_TEST, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("feishu-reply-test"))
                    Text("在原单聊发送 /stop 可取消当前飞书任务，已经执行的操作不会撤回。", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("收不到消息时，请检查机器人权限、应用可用范围、长连接事件 im.message.receive_v1 和应用发布状态。", style = MaterialTheme.typography.bodySmall)
        }
    }
}
