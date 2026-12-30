package cn.pocket.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.pocket.assistant.voice.*
import kotlinx.coroutines.delay

/** Uses the system recognizer only for text. Its callbacks cannot reach the AI send/task flow. */
internal class SystemDictationRecognizer(private val context: Context) : DictationRecognizer {
    private var recognizer: SpeechRecognizer? = null
    override fun available(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)
    @SuppressLint("MissingPermission") // The UI checks/grants RECORD_AUDIO; revocation is handled as an error.
    override fun start(listener: DictationRecognizer.Listener) {
        cancel()
        SpeechOutput.stop()
        val speech = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = speech
        speech.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = listener.ready()
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = listener.processing()
            override fun onError(error: Int) = listener.error(when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "麦克风未授权，可以继续编辑原草稿。"
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没有听清，请再试一次；原草稿未改变。"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_AUDIO -> "麦克风或系统语音正被占用，请结束其他录音后重试。"
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "系统语音暂不支持中文或缺少语言包，请在系统语音设置中检查。"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "系统语音网络连接失败，原草稿未改变。"
                else -> "系统语音识别未完成，原草稿未改变，请重试。"
            })
            override fun onResults(results: Bundle?) = listener.result(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
            override fun onPartialResults(partialResults: Bundle?) = listener.partial(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        speech.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
    }
    override fun finish() { recognizer?.stopListening() }
    override fun cancel() {
        val previous = recognizer; recognizer = null
        if (previous != null) { runCatching { previous.cancel() }; runCatching { previous.destroy() } }
    }
}

internal data class ChatDictationUi(val state: DictationUiState, val microphone: () -> Unit, val cancel: () -> Unit)

@Composable
internal fun rememberChatDictation(vm: AssistantViewModel): ChatDictationUi {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var state by remember { mutableStateOf(DictationUiState()) }
    var permissionRequestId by remember { mutableStateOf<Long?>(null) }
    val controller = remember(vm, context) {
        DictationController(SystemDictationRecognizer(context),
            target = { DictationTarget(vm.data.activeConversationKey, vm.data.selectedConnection, vm.data.selectedModel, vm.toolsEnabled) },
            blocked = {
                when {
                    vm.conversationReadOnly -> "当前是只读历史，请选择可用模型后继续语音输入。"
                    vm.busy -> "请等待当前任务完成或先停止任务，再语音输入。"
                    VoiceState.callActive -> "请先结束连续语音通话，再用麦克风输入草稿。"
                    VoiceState.active -> "后台语音或唤醒正在使用麦克风，请先在语音设置中关闭，再输入草稿。"
                    else -> null
                }
            },
            append = vm::appendDictation, notice = vm::notify, changed = { state = it })
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val requestId = permissionRequestId; permissionRequestId = null
        if (requestId != null) controller.permissionResult(requestId, granted)
    }
    val target = DictationTarget(vm.data.activeConversationKey, vm.data.selectedConnection, vm.data.selectedModel, vm.toolsEnabled)
    LaunchedEffect(target) { controller.checkTarget() }
    LaunchedEffect(VoiceState.active, VoiceState.callActive, vm.busy, vm.conversationReadOnly) {
        if (VoiceState.active || VoiceState.callActive || vm.busy || vm.conversationReadOnly) controller.cancel()
    }
    LaunchedEffect(state.requestId, state.phase) {
        when (state.phase) {
            DictationPhase.LISTENING -> { delay(45_000); controller.finish() }
            DictationPhase.PROCESSING -> { delay(12_000); controller.timeout() }
            else -> Unit
        }
    }
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) controller.cancel() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); controller.dispose() }
    }
    return ChatDictationUi(state, microphone = {
        if (state.phase == DictationPhase.LISTENING) controller.finish()
        else if (!state.active) {
            if (permissionRequestId != null) vm.notify("请先完成当前麦克风授权提示，再开始语音输入。")
            else if (controller.start(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)) {
                permissionRequestId = controller.state.requestId
                try { permission.launch(Manifest.permission.RECORD_AUDIO) }
                catch (_: Exception) { permissionRequestId = null; controller.cancel(); vm.notify("无法请求麦克风权限，原草稿未改变。") }
            }
        }
    }, cancel = { controller.cancel(showNotice = true) })
}

@Composable
internal fun ChatDictationButton(state: DictationUiState, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick, enabled = enabled && state.phase !in setOf(DictationPhase.PERMISSION, DictationPhase.PROCESSING),
        modifier = Modifier.size(48.dp).testTag("chat-dictation-mic")) {
        Icon(if (state.phase == DictationPhase.LISTENING) Icons.Outlined.Stop else Icons.Outlined.Mic,
            if (state.phase == DictationPhase.LISTENING) "停止录音并转写" else "语音输入到草稿",
            tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
    }
}

@Composable
internal fun ChatDictationStatus(state: DictationUiState, cancel: () -> Unit) {
    if (!state.active) return
    Row(Modifier.fillMaxWidth().heightIn(min = 28.dp).padding(start = 14.dp, end = 4.dp).testTag("chat-dictation-status"), verticalAlignment = Alignment.CenterVertically) {
        Text(when (state.phase) {
            DictationPhase.PERMISSION -> "等待麦克风授权…"
            DictationPhase.PROCESSING -> "正在转写，完成后填入草稿…"
            else -> state.partial.ifBlank { "正在听，点停止后可编辑发送…" }
        }, Modifier.weight(1f), fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = cancel, modifier = Modifier.size(28.dp).testTag("chat-dictation-cancel")) { Icon(Icons.Outlined.Close, "取消语音输入", Modifier.size(16.dp)) }
    }
}
