package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun TaskCenterScreen(vm: AssistantViewModel, openConversation: (String) -> Unit) {
    val runs = vm.runningTasks
    val localWork by BackgroundWorkRegistry.state.collectAsState()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (localWork.isEmpty()) "运行中 ${runs.size} / 4" else "会话 ${runs.size} / 4 · 本机 ${localWork.size}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (runs.isNotEmpty() || localWork.isNotEmpty()) TextButton(onClick = vm::stopAll) { Text("全部停止", color = MaterialTheme.colorScheme.error) }
            }
            Text("不同会话可同时处理；手机操作按顺序使用控制通道。暂停、停止只影响所选任务。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (runs.isEmpty() && localWork.isEmpty()) item { Text("当前没有运行任务。可以在不同会话分别发送任务。", fontSize = 13.sp) }
        items(localWork, key = { "local:${it.id}" }) { task ->
            OutlinedCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(task.title, style = MaterialTheme.typography.titleSmall)
                        Text("本机后台任务", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { BackgroundWorkRegistry.cancel(task.id) }) { Icon(Icons.Outlined.Stop, "停止本机任务", tint = MaterialTheme.colorScheme.error) }
                }
            }
        }
        items(runs, key = { it.id }) { task ->
            OutlinedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(ConversationState.title(vm.data.sessions[task.conversationId].orEmpty()), style = MaterialTheme.typography.titleSmall, maxLines = 2)
                Text(task.modelName, fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                Text(task.status, fontSize = 12.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { openConversation(task.conversationId) }, modifier = Modifier.weight(1f)) { Text("查看会话") }
                    IconButton(onClick = { vm.togglePauseTask(task.id) }) { Icon(if (task.pauseRequested) Icons.Outlined.PlayArrow else Icons.Outlined.Pause, if (task.pauseRequested) "继续这个任务" else "暂停这个任务") }
                    IconButton(onClick = { vm.stopTask(task.id) }) { Icon(Icons.Outlined.Stop, "停止这个任务", tint = MaterialTheme.colorScheme.error) }
                }
            } }
        }
    }
}
