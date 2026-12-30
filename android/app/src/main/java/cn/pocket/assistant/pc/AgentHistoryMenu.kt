package cn.pocket.assistant.pc

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@Composable
internal fun AgentHistoryMenu(vm: ComputerSession, pcId: String) {
    AgentHistoryMenuContent(
        pcId = pcId, history = vm.agentHistory, currentId = vm.activeVisit,
        connected = vm.connected, hosted = vm.hosted,
        busy = vm.starting || vm.proposal != null || vm.permission != null || vm.connected && !vm.ready,
        onUse = vm::useVisit, onRemove = vm::removeVisit
    )
}

@Composable
internal fun AgentHistoryMenuContent(
    pcId: String,
    history: List<AgentVisit>,
    currentId: String?,
    connected: Boolean,
    hosted: Boolean,
    busy: Boolean,
    onUse: (String, String) -> Unit,
    onRemove: (String, String) -> Unit
) {
    var open by remember(pcId, busy, currentId) { mutableStateOf(false) }
    var selection by remember(pcId, busy, currentId) { mutableStateOf<AgentVisit?>(null) }
    var removing by remember(pcId, busy, currentId) { mutableStateOf(false) }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    TextButton(onClick = { open = true }, enabled = !busy,
        modifier = Modifier.testTag("agent-history")) {
        Text(if (connected) "切换会话" else "最近会话")
    }
    if (!open || busy) return
    val target = selection
    if (target != null) {
        AlertDialog(onDismissRequest = { selection = null }, title = {
            Text(when {
                removing -> "移除这条记录？"
                connected -> "断开并切换会话？"
                else -> "使用这次连接配置？"
            })
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(target.agent.label + " · " + format.format(Date(target.at)))
                if (removing) Text("仅移除手机上的记录，电脑上的任务不受影响。")
                else {
                    if (connected) Text(if (hosted) "将断开当前连接，未发送的内容会丢失。电脑托管的任务可继续运行。"
                        else "当前直连任务可能中止，未发送的内容会丢失。")
                    Text(if (target.hosted) "只有电脑仍在托管同一智能体和目录时，才能接回原会话。"
                        else "直连将新建会话，之前的对话不会恢复。")
                    Text("下一步请核对目录并手动连接。")
                }
            }
        }, confirmButton = {
            TextButton(onClick = {
                if (removing) onRemove(pcId, target.id)
                else { onUse(pcId, target.id); open = false }
                selection = null
            }) { Text(if (removing) "移除" else if (connected) "断开并切换" else "使用配置") }
        }, dismissButton = { TextButton({ selection = null }) { Text("返回") } })
        return
    }
    AlertDialog(onDismissRequest = { open = false }, title = { Text("最近的智能体会话") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("保留最近 20 次连接和上次托管的核对标记。不保存目录、密码或对话。",
                    style = MaterialTheme.typography.bodySmall)
                if (history.isEmpty()) Text("还没有连接过智能体")
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                    items(history, key = { it.id }) { item ->
                        val current = currentId == item.id
                        HorizontalDivider()
                        Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                            Text(item.agent.label + (if (item.hosted) " · 电脑托管" else " · 直连"),
                                style = MaterialTheme.typography.titleSmall)
                            Text(format.format(Date(item.at)), style = MaterialTheme.typography.bodySmall)
                            if (item.directory.isNotEmpty()) Text(agentDisplayText(item.directory),
                                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (current) Text("当前会话", Modifier.padding(vertical = 8.dp),
                                color = MaterialTheme.colorScheme.primary)
                            else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                TextButton({ removing = false; selection = item }) {
                                    Text(if (item.hosted) "选择托管配置" else "用此配置新建")
                                }
                                TextButton({ removing = true; selection = item }) { Text("移除") }
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton({ open = false }) { Text("关闭") } })
}
