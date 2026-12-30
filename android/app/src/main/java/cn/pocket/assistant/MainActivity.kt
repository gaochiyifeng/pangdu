package cn.pocket.assistant

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.core.view.doOnPreDraw
import cn.pocket.assistant.pet.PetController
import cn.pocket.assistant.pet.PetLaunchPolicy

class MainActivity : ComponentActivity() {
    private var requestedAction by mutableStateOf("")
    private var sharedTextPayload by mutableStateOf<String?>(null)
    private var actionNumber by mutableIntStateOf(0)
    private var chatFrameScheduled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        if (BuildConfig.STARTUP_TIMING) StartupStage.ACTIVITY_START.mark()
        super.onCreate(savedInstanceState)
        // Begin restoring on IO before the window attaches and Compose loads its first screen.
        // A background-only process still creates the assistant only when it actually needs it.
        val assistant = (application as PangduApplication).assistant
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        )
        takeIntent(intent, restored = savedInstanceState != null)
        if (BuildConfig.STARTUP_TIMING) timeFrame(StartupStage.FIRST_FRAME)
        setContent {
            PangduApp(
                vm = assistant,
                requestedAction = requestedAction,
                actionNumber = actionNumber,
                incomingShareText = sharedTextPayload,
                onShareConsumed = { sharedTextPayload = null }
            )
        }
        if (BuildConfig.STARTUP_TIMING) StartupStage.CONTENT_SET.mark()
    }

    internal fun onChatComposed() {
        if (!BuildConfig.STARTUP_TIMING || chatFrameScheduled) return
        chatFrameScheduled = true
        timeFrame(StartupStage.CHAT_READY)
    }

    private fun timeFrame(stage: StartupStage) {
        window.decorView.doOnPreDraw { view ->
            val completed = Runnable {
                if (!isDestroyed && !isFinishing) {
                    stage.mark()
                    if (stage == StartupStage.CHAT_READY) reportFullyDrawn()
                }
            }
            // A software-rendered emulator has no hardware frame commit callback.
            if (view.isHardwareAccelerated) view.viewTreeObserver.registerFrameCommitCallback(completed)
            else view.post(completed)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeIntent(intent)
    }

    private fun takeIntent(intent: Intent?, restored: Boolean = false) {
        val fromHistory = intent != null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)
        val shortcutPcId = if (!restored && !fromHistory) intent?.getStringExtra("shortcut_remote_pc_id")?.trim().orEmpty() else ""
        if (shortcutPcId.isNotEmpty()) {
            intent?.removeExtra("shortcut_remote_pc_id")
            val pc = cn.pocket.assistant.pc.PcDirectBridge.loadAllComputers(this)
                .firstOrNull { it.id == shortcutPcId }
            if (pc != null) {
                openNativeP2pViewer(this, pcId = pc.id, pcName = pc.name, lanIp = pc.host.trim())
            } else {
                openComputer(this)
            }
            return
        }
        if (intent?.action == Intent.ACTION_SEND) {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!shared.isNullOrBlank()) {
                sharedTextPayload = shared
            }
        }
        requestedAction = if (intent?.getStringExtra("pangdu_open_page") == "updates") {
            "open_updates"
        } else if (intent != null && PetLaunchPolicy.canOpenVoice(
                intent.component?.className, restored, intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0,
                intent.action == PetController.ACTION_OPEN_VOICE && intent.getBooleanExtra(PetController.EXTRA_OPEN_VOICE, false)
            )) {
            PetController.ACTION_OPEN_VOICE
        } else if (intent?.component?.className == PetLaunchPolicy.ENTRY && intent.action == PetController.ACTION_OPEN_SETTINGS) {
            PetController.ACTION_OPEN_SETTINGS
        } else ""
        actionNumber++
    }
}
