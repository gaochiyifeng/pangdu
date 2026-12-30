package cn.pocket.assistant.pc

import android.Manifest
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.pocket.assistant.ChatDictationUi
import cn.pocket.assistant.SystemDictationRecognizer
import cn.pocket.assistant.voice.*
import kotlinx.coroutines.delay

private fun ComputerSession.dictationTarget() = agentDictationTarget(
    selected?.id, activeVisit, mode?.name,
    ready && connected && !starting && !viewing && !desktop && !awaiting &&
        permission == null && proposal == null && review == null && !VoiceState.callActive && !VoiceState.active
)

@Composable
internal fun rememberAgentDictation(vm: ComputerSession, draft: MutableState<String>): ChatDictationUi {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val target = vm.dictationTarget()
    var state by remember(vm, draft) { mutableStateOf(DictationUiState()) }
    fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    val controller = remember(vm, context, draft, lifecycle) {
        agentDictationController(
            SystemDictationRecognizer(context),
            target = { vm.dictationTarget().takeIf { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) } },
            currentDraft = { draft.value }, replaceDraft = { draft.value = it },
            notice = ::notice, changed = { state = it }
        )
    }
    var requested by remember { mutableStateOf<DictationTarget?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val original = requested
        requested = null
        // Permission never starts recording. Require a fresh tap in the still-active session.
        if (original != null && original == vm.dictationTarget()) {
            notice(if (granted) "麦克风已授权，再点一次开始听写。" else "麦克风未授权，可以继续打字。")
        }
    }
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) controller.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); controller.dispose() }
    }
    LaunchedEffect(controller, target) { controller.checkTarget() }
    LaunchedEffect(controller, state.requestId, state.phase) {
        when (state.phase) {
            DictationPhase.LISTENING -> { delay(45_000); controller.finish() }
            DictationPhase.PROCESSING -> { delay(12_000); controller.timeout() }
            else -> Unit
        }
    }
    return ChatDictationUi(state, microphone = {
        val live = vm.dictationTarget()
        when {
            state.phase == DictationPhase.LISTENING -> controller.finish()
            VoiceState.callActive || VoiceState.active -> notice("语音通话或后台唤醒正在使用麦克风。")
            live == null || live != target || state.active || requested != null -> Unit
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED -> controller.start(permissionGranted = true)
            else -> {
                requested = live
                try { permission.launch(Manifest.permission.RECORD_AUDIO) }
                catch (_: Exception) { requested = null; notice("无法请求麦克风权限，可以继续打字。") }
            }
        }
    }, cancel = { controller.cancel(showNotice = true) })
}
