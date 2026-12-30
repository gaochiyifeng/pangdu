package cn.pocket.assistant

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.voice.*

@Composable
internal fun VoiceCallScreen(vm: AssistantViewModel, name: String, start: () -> Unit, hangUp: () -> Unit) {
    val speaking by SpeechOutput.playing.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Spacer(Modifier.height(24.dp))
        FilledTonalIconButton(onClick = {}, modifier = Modifier.size(96.dp)) { Icon(if (speaking) Icons.Outlined.GraphicEq else Icons.Outlined.HeadsetMic, null, Modifier.size(52.dp)) }
        Text(name, style = MaterialTheme.typography.headlineMedium)
        Text(VoiceState.status, color = MaterialTheme.colorScheme.primary, fontSize = 14.sp)
        Text(vm.model?.name ?: "请先连接并选择模型", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (VoiceState.text.isNotBlank()) Text(VoiceState.text, fontSize = 17.sp)
        vm.history.lastOrNull { it.role == "assistant" && it.toolCalls.isEmpty() }?.text?.let { Text(it.takeLast(700), fontSize = 14.sp) }
        if (VoiceState.callActive) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(VoiceState.speaker, { VoiceService.setSpeaker(!VoiceState.speaker) }, label = { Text(if (VoiceState.speaker) "扬声器" else "听筒 / 系统") }, leadingIcon = { Icon(Icons.Outlined.VolumeUp, null) })
                FilterChip(VoiceState.listeningPaused, { VoiceService.pauseListening(!VoiceState.listeningPaused) }, label = { Text(if (VoiceState.listeningPaused) "继续聆听" else "暂停聆听") }, leadingIcon = { Icon(if (VoiceState.listeningPaused) Icons.Outlined.MicOff else Icons.Outlined.Mic, null) })
            }
            OutlinedButton(onClick = { VoiceService.interruptNow() }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.StopCircle, null); Text("打断，现在听我说") }
            Button(onClick = hangUp, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.CallEnd, null); Text("挂断") }
        } else Button(onClick = start, modifier = Modifier.fillMaxWidth()) { Icon(Icons.Outlined.Call, null); Text("开始语音通话") }
        Text("说“停一下”停止播报；说“停止任务”取消执行。播报期间只识别打断口令，不能把扬声器的声音当作授权。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun TaskSettingsScreen(vm: AssistantViewModel) {
    var limit by remember { mutableIntStateOf(vm.preferences.taskTimeLimitMinutes) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("持续执行到完成或你停止", style = MaterialTheme.typography.titleLarge)
        Text("已移除固定 8 轮 / 16 次动作上限。长任务会折叠旧上下文；连续执行错误时停止无效重试，并告诉你原因。", fontSize = 13.sp)
        Text("可选最长执行时间", style = MaterialTheme.typography.titleMedium)
        listOf(0 to "不限时间，由我停止", 15 to "15 分钟", 30 to "30 分钟", 60 to "60 分钟").forEach { (minutes, label) ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(limit == minutes, { limit = minutes; vm.preferences.taskTimeLimitMinutes = minutes })
                Text(label)
            }
        }
        Text("任务运行时始终可用右上角停止键；停止不能撤销已执行的动作。权限在“权限与手机控制”中单独配置。", fontSize = 12.sp)
    }
}
