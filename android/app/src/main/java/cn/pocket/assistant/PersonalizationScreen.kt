package cn.pocket.assistant

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pocket.assistant.ui.PocketCard
import cn.pocket.assistant.voice.SpeechOutput
import java.util.Locale

@Composable
internal fun PersonalizationScreen(vm: AssistantViewModel) {
    val context = LocalContext.current
    val speechError by SpeechOutput.lastError.collectAsState()
    val prefs = remember(context) { PersonalizationPreferences(context) }
    val revision by prefs.revision.collectAsState()
    val savedName = remember(revision) { prefs.name }
    val savedAccent = remember(revision) { prefs.accentHex }
    val selectedVoice = remember(revision) { prefs.ttsVoiceName }
    var name by rememberSaveable(savedName) { mutableStateOf(savedName) }
    var customHex by rememberSaveable(savedAccent) { mutableStateOf(savedAccent) }
    var rate by rememberSaveable { mutableFloatStateOf(prefs.speechRate) }
    var pitch by rememberSaveable { mutableFloatStateOf(prefs.speechPitch) }
    var voices by remember { mutableStateOf<List<Voice>>(emptyList()) }
    var voiceStatus by remember { mutableStateOf("正在读取手机的中文音色…") }
    var voiceReady by remember { mutableStateOf(false) }
    var voicePicker by remember { mutableStateOf(false) }
    var refreshVoices by remember { mutableIntStateOf(0) }
    DisposableEffect(context, refreshVoices) {
        var active = true
        var engine: TextToSpeech? = null
        val handler = Handler(Looper.getMainLooper())
        voiceReady = false
        voiceStatus = "正在读取手机的中文音色…"
        try {
            engine = TextToSpeech(context.applicationContext) { status ->
                handler.post {
                    if (active) {
                        if (status == TextToSpeech.SUCCESS) {
                            voices = runCatching { engine?.voices.orEmpty().filter { voice ->
                                voice.locale?.language in setOf("zh", "cmn", "yue") &&
                                    voice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
                            }.sortedWith(compareBy<Voice> { it.isNetworkConnectionRequired }.thenBy { it.locale.toLanguageTag() }.thenBy { it.name }) }.getOrDefault(emptyList())
                            voiceReady = true
                            voiceStatus = if (voices.isEmpty()) "当前系统语音引擎没有提供已安装的中文音色，请在系统语音设置中安装。" else "找到 ${voices.size} 个中文音色，列表来自当前系统语音引擎。"
                        } else {
                            voices = emptyList()
                            voiceStatus = "系统语音引擎未就绪，请先在系统语音设置中启用中文播报。"
                        }
                    }
                }
            }
        } catch (_: Exception) {
            voiceStatus = "无法读取系统音色，可进入系统语音设置后重试。"
        }
        onDispose { active = false; engine?.shutdown() }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("专属于你的助手", style = MaterialTheme.typography.titleLarge)
        Text("名字、声音和颜色都在这里调整。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        PocketCard {
            Text("助手显示名字", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(name, { name = it.take(12) }, Modifier.fillMaxWidth(), label = { Text("助手名字") }, singleLine = true,
                supportingText = { Text("用于界面和自我介绍；唤醒词与同音别名在语音设置单独调整。") })
            Text("当前唤醒词：${prefs.wakeName}。修改显示名字不会改变唤醒词。", fontSize = 12.sp)
            Button(onClick = { prefs.name = name; name = prefs.name; vm.notify("显示名字已保存。") }, enabled = name.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("保存名字") }
        }
        PocketCard {
            Text("声音与语气", style = MaterialTheme.typography.titleMedium)
            Text("音色用于手动朗读和语音通话，普通文字聊天不会因此自动朗读。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(voiceStatus, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            speechError?.let { Text(it, fontSize = 11.sp, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(onClick = { voicePicker = true }, modifier = Modifier.fillMaxWidth()) {
                Text(voices.firstOrNull { it.name == selectedVoice }?.let { "${voiceLabel(it)}\n${it.name}" } ?: if (selectedVoice == null) "音色 · 系统默认中文" else "音色 · 原选择暂不可用", fontSize = 12.sp)
            }
            if (selectedVoice != null && voiceReady && voices.none { it.name == selectedVoice }) Text("之前选择的音色已不可用，可选择系统默认或新的音色。", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
            Text("语速 · ${String.format(Locale.ROOT, "%.2f", rate)} 倍", fontSize = 12.sp)
            Slider(value = rate, onValueChange = { rate = it }, valueRange = .6f..1.6f, steps = 19, onValueChangeFinished = { prefs.speechRate = rate })
            Text("音调 · ${String.format(Locale.ROOT, "%.2f", pitch)} 倍", fontSize = 12.sp)
            Slider(value = pitch, onValueChange = { pitch = it }, valueRange = .7f..1.5f, steps = 15, onValueChangeFinished = { prefs.speechPitch = pitch })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { prefs.speechRate = rate; prefs.speechPitch = pitch; SpeechOutput.speak(context, "你好，我是${prefs.name}。今天也会陪着你。") }, enabled = voiceReady, modifier = Modifier.weight(1f)) { Text("听听我的声音") }
                OutlinedButton(onClick = SpeechOutput::stop, modifier = Modifier.weight(1f)) { Text("停止试听") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { refreshVoices++ }) { Text("刷新音色", fontSize = 12.sp) }
                TextButton(onClick = {
                    val opened = runCatching { context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
                    if (!opened) runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { vm.notify("请手动打开手机设置，搜索文字转语音。") }
                }) { Text("系统语音设置", fontSize = 12.sp) }
            }
            Text("音色由手机语音引擎提供；标记“需联网”的音色会使用该引擎的在线服务。", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        PocketCard {
            Text("主题颜色", style = MaterialTheme.typography.titleMedium)
            PersonalizationPreferences.accentPresets.entries.chunked(2).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { (label, hex) ->
                        FilterChip(selected = savedAccent == hex, onClick = { prefs.accentHex = hex }, modifier = Modifier.weight(1f),
                            label = { Text(label, fontSize = 12.sp) }, leadingIcon = { Box(Modifier.size(14.dp).background(hexColor(hex), CircleShape)) })
                    }
                }
            }
            OutlinedTextField(customHex, { customHex = it.take(7) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("自定义 HEX") }, placeholder = { Text("#49286B") },
                isError = customHex.isNotBlank() && PersonalizationPreferences.normalizeAccentHex(customHex) == null,
                supportingText = { Text("输入六位颜色值，浅色与深色界面会一起适配。") })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { prefs.accentHex = customHex }, enabled = PersonalizationPreferences.normalizeAccentHex(customHex) != null, modifier = Modifier.weight(1f)) { Text("应用颜色") }
                OutlinedButton(onClick = { prefs.accentHex = PersonalizationPreferences.DEFAULT_ACCENT_HEX }, modifier = Modifier.weight(1f)) { Text("恢复默认紫") }
            }
        }
    }
    if (voicePicker) {
        var query by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { voicePicker = false }, title = { Text("选择中文音色") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("搜索音色 / 地区") }, singleLine = true)
                Row(Modifier.fillMaxWidth().clickable { prefs.ttsVoiceName = null; voicePicker = false }.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = selectedVoice == null, onClick = { prefs.ttsVoiceName = null; voicePicker = false })
                    Text("系统默认中文", fontSize = 13.sp)
                }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(voices.filter { "${it.name} ${it.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE)} ${if (it.isNetworkConnectionRequired) "需联网" else "离线"}".contains(query, ignoreCase = true) }, key = { it.name }) { voice ->
                        Row(Modifier.fillMaxWidth().clickable { prefs.ttsVoiceName = voice.name; voicePicker = false }.padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = selectedVoice == voice.name, onClick = { prefs.ttsVoiceName = voice.name; voicePicker = false })
                            Column(Modifier.weight(1f)) {
                                Text(voiceLabel(voice), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                Text(voice.name, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { voicePicker = false }) { Text("关闭") } })
    }
}

private fun voiceLabel(voice: Voice) = "${voice.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE)} · ${if (voice.isNetworkConnectionRequired) "需联网" else "离线"}"
private fun hexColor(hex: String) = Color(0xFF000000L or hex.removePrefix("#").toLong(16))
