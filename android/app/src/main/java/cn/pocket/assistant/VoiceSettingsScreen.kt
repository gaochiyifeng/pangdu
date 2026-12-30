package cn.pocket.assistant

import android.app.Activity
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import cn.pocket.assistant.voice.*

@Composable
internal fun VoiceSettings(vm: AssistantViewModel, start: (Boolean) -> Unit) {
    val context = LocalContext.current
    val personalization = remember { PersonalizationPreferences(context) }
    var wakeName by remember { mutableStateOf(vm.preferences.wakeName) }
    var aliases by remember { mutableStateOf(personalization.wakeAliases.joinToString("，")) }
    var note by remember { mutableStateOf("") }
    fun saveWake(): Boolean {
        if (wakeName.trim().length !in 2..12) { note = "唤醒词请使用 2–12 字，建议 2–4 字。"; return false }
        personalization.wakeName = wakeName
        personalization.wakeAliases = aliases.split('，', ',', '、', '\n', '|').map(String::trim).filter { it.length in 2..12 }
        VoiceService.refreshWakeSettings(); note = "唤醒词已保存，助手显示名字不受影响。"; return true
    }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) VoiceService.calibrate(context) else note = "未授权麦克风，无法校准。"
    }
    var speak by remember { mutableStateOf(vm.preferences.speakResults) }
    var auto by remember { mutableStateOf(vm.preferences.autoSendVoice) }
    var interruption by remember { mutableStateOf(vm.preferences.voiceInterruption) }
    val systemSpeech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let {
            vm.draft = it; if (vm.preferences.autoSendVoice) vm.send()
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text(VoiceState.status, color = MaterialTheme.colorScheme.primary)
        Text("内置中文离线识别。开启常驻后连续叫两次唤醒词，随后说指令。后台录音会显示系统麦克风提示与常驻通知。", fontSize = 13.sp)
        Text("显示名字：${personalization.name} · 唤醒词独立设置", fontSize = 12.sp)
        OutlinedTextField(wakeName, { wakeName = it.take(12) }, Modifier.fillMaxWidth(), label = { Text("唤醒词") }, singleLine = true, enabled = !VoiceState.calibrating)
        OutlinedTextField(aliases, { aliases = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("同音别名，用逗号分隔（最多 5 个）") }, supportingText = { Text("例如“胖都”。以校准实际识别结果为准；显示名字无需跟着改。") }, enabled = !VoiceState.calibrating)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { saveWake() }, enabled = !VoiceState.calibrating) { Text("保存唤醒词") }
            OutlinedButton(onClick = {
                if (saveWake()) {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) VoiceService.calibrate(context)
                    else microphone.launch(Manifest.permission.RECORD_AUDIO)
                }
            }, enabled = !VoiceState.active && !vm.busy) { Text("校准双呼识别") }
        }
        if (note.isNotBlank()) Text(note, fontSize = 12.sp)
        if (VoiceState.calibrationResult.isNotBlank()) Text(VoiceState.calibrationResult, fontSize = 12.sp)
        if (VoiceState.calibrationText.isNotBlank()) Text("实际听到：${VoiceState.calibrationText}", fontSize = 12.sp)
        Text(when { !VoiceState.active -> "麦克风服务未运行"; !VoiceState.recognizerReady -> "正在准备录音与离线识别"; VoiceState.listeningPaused -> "麦克风服务已开，当前暂停识别"; else -> "麦克风与识别已就绪 · ${if (VoiceState.echoCancellation) "系统回声抑制可用" else "系统未提供回声抑制"}" }, fontSize = 12.sp)
        val allowModeChange = !VoiceState.callActive && !VoiceState.calibrating
        Button(onClick = { if (saveWake()) start(true) }, modifier = Modifier.fillMaxWidth(), enabled = allowModeChange) { Text("开启双呼唤醒") }
        OutlinedButton(onClick = { start(false) }, modifier = Modifier.fillMaxWidth(), enabled = allowModeChange) { Text("只说这一次") }
        if (VoiceState.callActive) Text("请先挂断通话，再切换语音模式。", fontSize = 12.sp)
        else if (VoiceState.active && !VoiceState.calibrating)
            Text("选择“只说这一次”会结束常驻唤醒，单次语音结束后关闭麦克风。", fontSize = 12.sp)
        if (VoiceState.active) OutlinedButton(onClick = { VoiceService.stop(context) }, modifier = Modifier.fillMaxWidth()) { Text("关闭语音与麦克风") }
        Row(verticalAlignment = Alignment.CenterVertically) { Text("点按语音后自动发送", Modifier.weight(1f)); Switch(auto, { auto = it; vm.preferences.autoSendVoice = it }) }
        Row(verticalAlignment = Alignment.CenterVertically) { Text("普通聊天自动朗读", Modifier.weight(1f)); Switch(speak, { speak = it; vm.preferences.speakResults = it }) }
        Text("默认以文字回复。关闭自动朗读后，仍可点击回复旁的喇叭单独朗读；语音通话单独播报。", fontSize = 12.sp)
        Row(verticalAlignment = Alignment.CenterVertically) { Text("播报中接受语音打断", Modifier.weight(1f)); Switch(interruption, { interruption = it; vm.preferences.voiceInterruption = it }) }
        Text("“停一下”“停止播报”：停止声音；“停止任务”“取消任务”：停止执行。界面和通知也可随时打断。", fontSize = 12.sp)
        TextButton(onClick = SpeechOutput::stop) { Text("停止当前播报") }
        TextButton(onClick = {
            VoiceService.stop(context)
            try { systemSpeech.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN").putExtra(RecognizerIntent.EXTRA_PROMPT, "对胖嘟说话")) }
            catch (_: Exception) { vm.notify("系统没有可用语音服务，请使用内置语音或键盘语音。") }
        }) { Text("改用手机系统语音输入") }
        Text("双呼识别、回声抑制与待机耗电需在你的 iQOO 上验证；强制停止后不会自动重启。播报期间只接受打断口令，不接受新任务或语音授权。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

