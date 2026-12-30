package cn.pocket.assistant.stream

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.OverScroller
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import cn.pocket.assistant.ui.PocketTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Clean-room pure-Kotlin + Android SDK (`MediaCodec` / `SurfaceView` / `AudioTrack` / `PixelCopy` / Jetpack Compose)
 * 60FPS remote desktop viewer for PangduStream v1 (`PDS1`).
 *
 * Full UX parity:
 * - Direct-Touch & Trackpad modes + 3-level cursor sensitivity (`慢 / 中 / 快`)
 * - Smooth 50%–400% focal pinch zoom + inertial pan + Spot-Zoom Pick + real-time 2.6× `PixelCopy` Magnifier Loupe
 * - Draggable floating orb + compact top live status capsule (`局域网直连 / Mesh直连 / 加密中继 · Xms · Y FPS · Z Mbps`)
 * - 4-tier quality pills (`极速抗卡 / 省流30F / 均衡60F / 原画60F`)
 * - Full PC virtual keyboard overlay (`Esc`, `Tab`, `Ctrl`, `Alt`, `Win`, `Shift`, `F1..F12`, arrows, nav, combos)
 *   + live Chinese IME text input bar sending Unicode `txt` events
 * - Bidirectional clipboard (`读剪贴板` / `秒贴电脑`), multi-monitor switcher, `PixelCopy` PNG screenshot,
 *   instant audio mute toggle, and clean lifecycle teardown.
 */
class PangduStreamActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var transport: PangduStreamTransport? = null
    private var decoder: H264HardwareDecoder? = null
    private var audioPlayer: LowLatencyAudioPlayer? = null
    private var viewport by mutableStateOf<StreamSurfaceViewport?>(null)

    private var connectionState by mutableStateOf<StreamConnectionState>(StreamConnectionState.Idle)
    private var telemetry by mutableStateOf(StreamTelemetry())
    private var renderedFps by mutableIntStateOf(0)
    private var hasRenderedFrame by mutableStateOf(false)
    private var sessionActive by mutableStateOf(false)
    private var closing by mutableStateOf(false)

    // Viewer controls & UX state
    private enum class PointerInputMode { DIRECT_TOUCH, TRACKPAD }

    private var landscape by mutableStateOf(true)
    private var fillScreen by mutableStateOf(true)
    private var zoomPercent by mutableIntStateOf(100)
    private var spotZoomPick by mutableStateOf(false)
    private var loupeOn by mutableStateOf(false)
    private var pointerMode by mutableStateOf(PointerInputMode.DIRECT_TOUCH)
    private val trackpadMode: Boolean get() = pointerMode == PointerInputMode.TRACKPAD
    private var sensitivityLevel by mutableIntStateOf(1) // 0=慢, 1=中, 2=快
    private var dragLocked by mutableStateOf(false)
    private var audioMuted by mutableStateOf(false)

    // Overlays
    private var statsHudOpen by mutableStateOf(false)
    private var orbMenuOpen by mutableStateOf(false)
    private var orbMoreOpen by mutableStateOf(false)
    private var quickDockVisible by mutableStateOf(true)
    private var imeInputOpen by mutableStateOf(false)
    private var imeFieldValue by mutableStateOf(TextFieldValue(IME_SENTINEL, TextRange(1)))
    private var imeComposingPreview by mutableStateOf("")
    private var vkbOpen by mutableStateOf(false)
    private var vkbPage by mutableIntStateOf(0) // 0=QWERTY, 1=Symbols, 2=F1-F12 & Nav
    private var modCtrl by mutableStateOf(false)
    private var modAlt by mutableStateOf(false)
    private var modShift by mutableStateOf(false)
    private var modWin by mutableStateOf(false)

    // Launch parameters
    private var pcId: String = ""
    private var targetName: String = ""
    private var deviceCode: String = ""
    private var targetPassword: String = ""
    private var targetLanIp: String = ""
    private var targetMeshIp: String = ""
    private var streamPort: Int = PangduStreamProtocol.DEFAULT_STREAM_PORT
    private var signalServer: String = ""
    private var relayServer: String = ""
    private var autoConnect: Boolean = false
    private var lastForceRelay: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cn.pocket.assistant.updates.PortalRelayTicketManager.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Extend canvas seamlessly into display cutout / punch-hole area (zero notch black bar!)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        enableEdgeToEdge()

        pcId = intent.getStringExtra(EXTRA_PC_ID)?.trim().orEmpty()
        targetName = intent.getStringExtra(EXTRA_TARGET_NAME)?.trim().orEmpty()
        deviceCode = (intent.getStringExtra(EXTRA_DEVICE_CODE)
            ?: intent.getStringExtra("target_id"))?.filter(Char::isDigit).orEmpty()
        targetPassword = intent.getStringExtra(EXTRA_TARGET_PASSWORD).orEmpty()
        targetLanIp = intent.getStringExtra(EXTRA_TARGET_LAN_IP)?.trim().orEmpty()
        targetMeshIp = intent.getStringExtra(EXTRA_TARGET_MESH_IP)?.trim().orEmpty()
        streamPort = intent.getIntExtra(EXTRA_STREAM_PORT, PangduStreamProtocol.DEFAULT_STREAM_PORT)
            .takeIf { it in 1..65535 } ?: PangduStreamProtocol.DEFAULT_STREAM_PORT
        signalServer = intent.getStringExtra(EXTRA_SIGNAL_SERVER)?.trim().orEmpty()
        relayServer = intent.getStringExtra(EXTRA_RELAY_SERVER)?.trim().orEmpty()
        autoConnect = intent.getBooleanExtra(EXTRA_AUTO_CONNECT, false)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sensitivityLevel = prefs.getInt(KEY_SENSITIVITY, 1).coerceIn(0, 2)
        fillScreen = prefs.getBoolean(KEY_FILL_SCREEN, true)
        pointerMode = if (prefs.getBoolean(KEY_TRACKPAD_MODE, false)) {
            PointerInputMode.TRACKPAD
        } else {
            PointerInputMode.DIRECT_TOUCH
        }

        setContent {
            PocketTheme(dark = sessionActive || isSystemInDarkTheme()) {
                BackHandler {
                    when {
                        spotZoomPick -> {
                            spotZoomPick = false
                            viewport?.spotZoomPickMode = false
                        }
                        statsHudOpen -> statsHudOpen = false
                        vkbOpen -> vkbOpen = false
                        imeInputOpen -> imeInputOpen = false
                        orbMenuOpen -> orbMenuOpen = false
                        else -> finishCleanly()
                    }
                }

                LaunchedEffect(Unit) {
                    if (autoConnect && !sessionActive && hasConnectableTarget()) {
                        startStreamSession(forceRelay = false)
                    }
                }

                LaunchedEffect(sessionActive, hasRenderedFrame) {
                    applyImmersiveFullscreen(sessionActive && hasRenderedFrame)
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = if (sessionActive) Color.Black else MaterialTheme.colorScheme.background
                ) {
                    val activeViewport = viewport
                    if (!sessionActive || activeViewport == null) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            StreamConnectionForm()
                        }
                    } else {
                        StreamDesktopView(activeViewport)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (sessionActive && hasRenderedFrame) {
            applyImmersiveFullscreen(true)
        }
    }

    override fun onPause() {
        audioPlayer?.setMuted(true)
        super.onPause()
    }

    override fun onRestart() {
        super.onRestart()
        if (!audioMuted) {
            audioPlayer?.setMuted(false)
        }
    }

    override fun onDestroy() {
        teardownSession()
        super.onDestroy()
    }

    private fun hasConnectableTarget(): Boolean =
        targetLanIp.isNotBlank() || targetMeshIp.isNotBlank() ||
            (deviceCode.isNotBlank() && (
                signalServer.isNotBlank() ||
                cn.pocket.assistant.updates.PortalAccountStore(this).load().isSignedIn
            ))

    private fun applyImmersiveFullscreen(enable: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enable) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun toggleLandscape() {
        landscape = !landscape
        requestedOrientation = if (landscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun sensitivityMultiplier(level: Int): Float = when (level) {
        0 -> 0.75f
        2 -> 1.70f
        else -> 1.15f
    }

    private fun cycleCursorSensitivity(view: StreamSurfaceViewport) {
        sensitivityLevel = (sensitivityLevel + 1) % 3
        view.cursorSensitivity = sensitivityMultiplier(sensitivityLevel)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt(KEY_SENSITIVITY, sensitivityLevel).apply()
        val label = when (sensitivityLevel) {
            0 -> "慢速精细"
            2 -> "快速灵敏"
            else -> "标准中速"
        }
        Toast.makeText(this, "指针灵敏度已切为：$label", Toast.LENGTH_SHORT).show()
    }

    private fun togglePointerInputMode(view: StreamSurfaceViewport, showToast: Boolean = false) {
        val next = if (pointerMode == PointerInputMode.DIRECT_TOUCH) {
            PointerInputMode.TRACKPAD
        } else {
            PointerInputMode.DIRECT_TOUCH
        }
        pointerMode = next
        val isTrackpad = next == PointerInputMode.TRACKPAD
        view.trackpadMode = isTrackpad
        dragLocked = false
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TRACKPAD_MODE, isTrackpad).apply()
        if (showToast) {
            Toast.makeText(
                this,
                if (isTrackpad) "触控板模式：单指滑光标·轻点左键·长按/双指右键"
                else "直点触控模式：点哪按哪·长按震动右键·双指滚轮/捏合缩放",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun startStreamSession(forceRelay: Boolean = false) {
        if (closing) return
        teardownSession()
        lastForceRelay = forceRelay
        sessionActive = true
        hasRenderedFrame = false
        renderedFps = 0
        zoomPercent = 100
        dragLocked = false
        orbMenuOpen = false
        orbMoreOpen = false
        statsHudOpen = false
        vkbOpen = false
        imeInputOpen = false

        val audio = LowLatencyAudioPlayer(initialMuted = audioMuted)
        audioPlayer = audio

        val videoDecoder = H264HardwareDecoder(
            onVideoSizeChanged = { w, h ->
                mainHandler.post {
                    viewport?.setVideoSize(w, h)
                }
            },
            onFrameRendered = { fps ->
                mainHandler.post {
                    renderedFps = fps
                    if (!hasRenderedFrame) hasRenderedFrame = true
                }
            },
            onRequestIdr = {
                transport?.sendRequestIdr()
            },
            onDecoderError = { /* decoder auto-recovers via IDR */ }
        )
        decoder = videoDecoder

        val surfaceViewport = StreamSurfaceViewport(this).apply {
            trackpadMode = this@PangduStreamActivity.trackpadMode
            fillScreen = this@PangduStreamActivity.fillScreen
            cursorSensitivity = sensitivityMultiplier(sensitivityLevel)
            loupeEnabled = loupeOn
            onSurfaceReady = { surface ->
                videoDecoder.attachSurface(surface)
            }
            onSurfaceDestroyed = {
                videoDecoder.detachSurface()
            }
            onZoomChanged = { pct -> zoomPercent = pct }
            onSpotZoomPickChanged = { active -> spotZoomPick = active }
            onMouseMoveAbs = { nx, ny -> transport?.sendMouseMoveAbs(nx, ny) }
            onMouseMoveRel = { dx, dy -> transport?.sendMouseMoveRel(dx, dy) }
            onMouseButtonAbs = { btn, down, nx, ny -> transport?.sendMouseButton(btn, down, nx, ny) }
            onMouseButtonRel = { btn, down -> transport?.sendMouseButtonRelative(btn, down) }
            onMouseWheel = { dx, dy -> transport?.sendMouseWheel(dx, dy) }
        }
        viewport = surfaceViewport

        val streamTransport = PangduStreamTransport(object : PangduStreamListener {
            override fun onVideoFrame(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
                if (!hasRenderedFrame) {
                    mainHandler.post { hasRenderedFrame = true }
                }
                videoDecoder.submitFrame(annexB, timestampUs, isKeyframe)
            }

            override fun onAudioPacket(payload: ByteArray, timestampUs: Long) {
                audio.submitPacket(payload)
            }

            override fun onControlEvent(event: StreamControlEvent) {
                mainHandler.post { handleControlEvent(event) }
            }

            override fun onStateChanged(state: StreamConnectionState) {
                mainHandler.post {
                    connectionState = state
                    if (state is StreamConnectionState.Connected) {
                        if (state.width > 0 && state.height > 0) {
                            surfaceViewport.setVideoSize(state.width, state.height)
                        }
                        if (targetName.isBlank() && state.hostName.isNotBlank()) {
                            targetName = state.hostName
                        }
                    }
                }
            }
        })
        transport = streamTransport

        lifecycleScope.launch {
            streamTransport.telemetry.collect { next ->
                telemetry = next
            }
        }

        val modelName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android-Phone"
        val fallbackSignals = cn.pocket.assistant.pc.RelayPoolStore.orderedSignalServers(this, signalServer)
        streamTransport.connect(
            StreamConnectConfig(
                deviceCode = deviceCode,
                warmKey = pcId,
                password = targetPassword,
                targetLanIp = targetLanIp,
                targetMeshIp = targetMeshIp,
                streamPort = streamPort,
                signalServer = signalServer,
                fallbackSignalServers = fallbackSignals,
                relayServer = relayServer,
                clientName = modelName,
                wantAudio = true,
                forceRelay = forceRelay
            )
        )
    }

    private fun handleControlEvent(event: StreamControlEvent) {
        when (event) {
            is StreamControlEvent.VideoMeta -> {
                if (event.width > 0 && event.height > 0) {
                    viewport?.setVideoSize(event.width, event.height)
                }
            }
            is StreamControlEvent.ClipboardData -> {
                val text = event.text
                if (text.isEmpty()) {
                    Toast.makeText(this, "电脑剪贴板当前为空", Toast.LENGTH_SHORT).show()
                } else {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("胖嘟电脑剪贴板", text))
                    val preview = text.replace('\n', ' ').take(36)
                    Toast.makeText(this, "✓ 已复制到手机：$preview", Toast.LENGTH_SHORT).show()
                }
            }
            is StreamControlEvent.HostError -> {
                if (event.message.isNotBlank()) {
                    Toast.makeText(this, event.message, Toast.LENGTH_LONG).show()
                }
            }
            else -> Unit
        }
    }

    private fun teardownSession() {
        val t = transport
        transport = null
        t?.disconnect(reason = "teardown", notify = false)

        val d = decoder
        decoder = null
        d?.release()

        val a = audioPlayer
        audioPlayer = null
        a?.release()

        viewport?.release()
        viewport = null
    }

    private fun finishCleanly() {
        if (closing) return
        closing = true
        teardownSession()
        applyImmersiveFullscreen(false)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (!isFinishing && !isDestroyed) finish()
    }

    private fun sendVirtualKey(
        code: String,
        forceCtrl: Boolean = false,
        forceAlt: Boolean = false,
        forceShift: Boolean = false,
        forceWin: Boolean = false
    ) {
        val t = transport ?: return
        if (!t.isConnected) return
        val useCtrl = forceCtrl || modCtrl
        val useAlt = forceAlt || modAlt
        val useShift = forceShift || modShift
        val useWin = forceWin || modWin
        t.sendVirtualKeyTap(code, ctrl = useCtrl, alt = useAlt, shift = useShift, win = useWin)
        if (modCtrl || modAlt || modShift || modWin) {
            modCtrl = false
            modAlt = false
            modShift = false
            modWin = false
        }
    }

    private fun sendUnicodeInput(text: String) {
        val t = transport ?: return
        if (!t.isConnected || text.isEmpty()) return
        t.sendUnicodeText(text)
    }

    private fun selectQualityPreset(preset: QualityPreset) {
        transport?.sendSetQuality(preset)
        Toast.makeText(
            this,
            "画质已切换：${preset.label}（${preset.targetBitrateKbps} kbps / ${preset.targetFps} FPS）",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun toggleAudioMute() {
        val nextMuted = !audioMuted
        audioMuted = nextMuted
        audioPlayer?.setMuted(nextMuted)
        transport?.sendAudioMute(nextMuted)
        Toast.makeText(this, if (nextMuted) "🔇 已静音远程声音" else "🔊 已开启远程声音", Toast.LENGTH_SHORT).show()
    }

    private fun pullPcClipboard() {
        val t = transport
        if (t == null || !t.isConnected) {
            Toast.makeText(this, "尚未连接到电脑", Toast.LENGTH_SHORT).show()
            return
        }
        t.sendClipboardGet()
    }

    private fun pastePhoneClipboardToPc() {
        val t = transport
        if (t == null || !t.isConnected) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val txt = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (txt.isEmpty()) {
            Toast.makeText(this, "手机剪贴板为空", Toast.LENGTH_SHORT).show()
            return
        }
        t.sendClipboardSet(txt)
        lifecycleScope.launch {
            delay(60L)
            sendVirtualKey("v", forceCtrl = true)
            Toast.makeText(this@PangduStreamActivity, "✓ 已同步并粘贴到电脑（${txt.length} 字）", Toast.LENGTH_SHORT).show()
        }
    }

    private fun switchMonitor(index: Int) {
        val t = transport ?: return
        if (!t.isConnected) return
        decoder?.reset()
        t.sendSelectMonitor(index)
        Toast.makeText(this, "正在切换至显示器 ${index + 1}…", Toast.LENGTH_SHORT).show()
    }

    private fun captureAndSaveScreenshot(view: StreamSurfaceViewport) {
        view.captureScreenshot { bitmap ->
            mainHandler.post {
                if (bitmap == null) {
                    Toast.makeText(this, "当前暂无可截取的远程画面", Toast.LENGTH_SHORT).show()
                    return@post
                }
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "Pangdu_Stream_$stamp.png"
                val saved = runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Pangdu")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: return@runCatching false
                    contentResolver.openOutputStream(uri)?.use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    true
                }.getOrDefault(false)
                bitmap.recycle()
                Toast.makeText(
                    this,
                    if (saved) "已保存远程高清截图到相册/Pictures/Pangdu" else "保存截图失败，请重试",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // =========================================================================
    // Connection Form (shown when auto_connect = false or manual launch)
    // =========================================================================

    @Composable
    private fun StreamConnectionForm() {
        var code by remember { mutableStateOf(deviceCode) }
        var lan by remember { mutableStateOf(targetLanIp) }
        var mesh by remember { mutableStateOf(targetMeshIp) }
        var pw by remember { mutableStateOf(targetPassword) }
        val sigIsBuiltIn = remember(signalServer) {
            cn.pocket.assistant.pc.RelayPoolStore.isBuiltInEndpoint(this, signalServer)
        }
        val relIsBuiltIn = remember(relayServer) {
            cn.pocket.assistant.pc.RelayPoolStore.isBuiltInEndpoint(this, relayServer)
        }
        var sig by remember { mutableStateOf(if (sigIsBuiltIn) "" else signalServer) }
        var rel by remember { mutableStateOf(if (relIsBuiltIn) "" else relayServer) }
        var forceRelayOnly by remember { mutableStateOf(false) }
        val focus = LocalFocusManager.current
        val colors = MaterialTheme.colorScheme
        val type = MaterialTheme.typography

        val canConnect = lan.isNotBlank() || mesh.isNotBlank() || (code.isNotBlank() && (sig.isNotBlank() || signalServer.isNotBlank()))

        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { finishCleanly() }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回")
                }
                Text(
                    targetName.ifBlank { "PangduStream 60FPS 远控" },
                    style = type.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Surface(color = colors.primaryContainer, shape = RoundedCornerShape(999.dp)) {
                    Text(
                        "纯原生 MediaCodec · E2EE",
                        color = colors.primary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Column(
                Modifier
                    .widthIn(max = 520.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(11.dp)
            ) {
                Text(
                    "四层智能路由：局域网 IPv4 直连 → Tailscale/Headscale Mesh 直连 → 自建信令与盲中继（全程 X25519 + AES-256-GCM 端到端加密）。",
                    style = type.bodySmall,
                    color = colors.onSurfaceVariant
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter(Char::isDigit).take(12) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("电脑 9 位设备码") },
                    leadingIcon = { Icon(Icons.Outlined.DesktopWindows, null) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )
                OutlinedTextField(
                    value = pw,
                    onValueChange = { if (it.length <= 64) pw = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("访问密码") },
                    leadingIcon = { Icon(Icons.Outlined.Lock, null) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = lan,
                        onValueChange = { lan = it.trim() },
                        modifier = Modifier.weight(1f),
                        label = { Text("局域网 IP（可选）") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp)
                    )
                    OutlinedTextField(
                        value = mesh,
                        onValueChange = { mesh = it.trim() },
                        modifier = Modifier.weight(1f),
                        label = { Text("Mesh IP 100.64.x.x") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp)
                    )
                }
                OutlinedTextField(
                    value = sig,
                    onValueChange = { sig = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (sigIsBuiltIn) "信令服务器（已自动启用官方中转，填自建地址可覆盖）" else "信令服务器（host:21126，可选）") },
                    leadingIcon = { Icon(Icons.Outlined.Router, null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )
                OutlinedTextField(
                    value = rel,
                    onValueChange = { rel = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(if (relIsBuiltIn) "加密中继（已自动启用官方中转，留空默认）" else "加密中继服务器（host:21127，留空自动）") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !forceRelayOnly,
                        onClick = { forceRelayOnly = false },
                        label = { Text("智能直连优先", fontSize = 12.sp) }
                    )
                    FilterChip(
                        selected = forceRelayOnly,
                        onClick = { forceRelayOnly = true },
                        label = { Text("强制加密中继", fontSize = 12.sp) }
                    )
                }
                Button(
                    onClick = {
                        focus.clearFocus()
                        deviceCode = code.trim()
                        targetLanIp = lan.trim()
                        targetMeshIp = mesh.trim()
                        targetPassword = pw
                        if (sig.isNotBlank() || !sigIsBuiltIn) signalServer = sig.trim()
                        if (rel.isNotBlank() || !relIsBuiltIn) relayServer = rel.trim()
                        startStreamSession(forceRelay = forceRelayOnly)
                    },
                    enabled = canConnect,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("立即全屏连接（60FPS + 声音）", fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    // =========================================================================
    // Full-Screen Immersive Desktop Canvas & Overlays
    // =========================================================================

    @Composable
    private fun StreamDesktopView(view: StreamSurfaceViewport) {
        val density = LocalDensity.current
        val imeBottomPx = WindowInsets.ime.getBottom(density)
        val vkbHeightPx = with(density) { 224.dp.roundToPx() }
        LaunchedEffect(imeInputOpen, vkbOpen, imeBottomPx) {
            val liftPx = when {
                vkbOpen -> vkbHeightPx
                imeInputOpen -> (imeBottomPx + with(density) { 52.dp.roundToPx() })
                    .coerceAtLeast(with(density) { 52.dp.roundToPx() })
                else -> 0
            }
            view.setKeyboardInset(liftPx)
        }

        var orbX by remember { mutableFloatStateOf(with(density) { 18.dp.toPx() }) }
        var orbY by remember { mutableFloatStateOf(with(density) { 20.dp.toPx() }) }

        val state = connectionState
        val isConnected = state is StreamConnectionState.Connected
        val effFps = renderedFps.takeIf { it > 0 }
            ?: telemetry.receiveFps.takeIf { it > 0 }
            ?: telemetry.hostFps.roundToInt().takeIf { it > 0 } ?: 0

        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
            val maxW = with(density) { maxWidth.toPx() }
            val maxH = with(density) { maxHeight.toPx() }
            val orbPx = with(density) { 46.dp.toPx() }

            // 1. Hardware-decoded zero-copy SurfaceView + Gesture/Cursor/PixelCopy-Loupe overlay
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())

            // 2. Connecting / Auth Failure / Disconnected In-Place Overlay
            if (!isConnected || !hasRenderedFrame) {
                ConnectionStatusOverlay(
                    state = state,
                    hasRenderedFrame = hasRenderedFrame,
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            // 3. Compact Top Live Status Capsule + Expandable Telemetry HUD & 4-Tier Quality Pills
            if (isConnected && !orbMenuOpen) {
                TopTelemetryCapsule(
                    view = view,
                    effFps = effFps,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
                )
            }

            // 4. Draggable Floating Control Orb
            if (isConnected) {
                Box(
                    modifier = Modifier
                        .offset {
                            IntOffset(
                                orbX.coerceIn(8f, (maxW - orbPx - 8f).coerceAtLeast(8f)).roundToInt(),
                                orbY.coerceIn(8f, (maxH - orbPx - 8f).coerceAtLeast(8f)).roundToInt()
                            )
                        }
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(if (orbMenuOpen) Color(0xEE6846EF) else Color(0xCC1E1B30))
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                orbX = (orbX + dragAmount.x).coerceIn(8f, (maxW - orbPx - 8f).coerceAtLeast(8f))
                                orbY = (orbY + dragAmount.y).coerceIn(8f, (maxH - orbPx - 8f).coerceAtLeast(8f))
                            }
                        }
                        .clickable {
                            orbMenuOpen = !orbMenuOpen
                            if (orbMenuOpen) statsHudOpen = false
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            if (orbMenuOpen) Icons.Outlined.Close else Icons.Outlined.Tune,
                            contentDescription = "远控悬浮球",
                            tint = Color.White,
                            modifier = Modifier.size(19.dp)
                        )
                        if (!orbMenuOpen && effFps > 0) {
                            Text(
                                "${effFps}F",
                                color = Color(0xFF7BF5C2),
                                fontSize = 8.5.sp,
                                lineHeight = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            // 5. Floating Orb 2-Tier Command Card
            AnimatedVisibility(
                visible = isConnected && orbMenuOpen,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center)
            ) {
                OrbControlCard(view = view, effFps = effFps, maxW = maxW, maxH = maxH)
            }

            // 6. Bottom-Right Quick Action Dock + Virtual Mouse 3-Button Bar (Trackpad mode)
            if (isConnected && !orbMenuOpen && !imeInputOpen && !vkbOpen) {
                QuickActionDock(
                    view = view,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 12.dp)
                )
            }

            // 7. Live Chinese IME Input Strip (streams Unicode `txt`, Backspace, Enter + PC Modifiers)
            if (isConnected && imeInputOpen) {
                ChineseImeInputBar(modifier = Modifier.align(Alignment.BottomCenter))
            }

            // 8. Full Touch PC Virtual Keyboard Overlay
            if (isConnected && vkbOpen) {
                Surface(
                    color = Color(0xE0111020),
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                ) {
                    VirtualKeyboardPanel()
                }
            }
        }
    }

    @Composable
    private fun ConnectionStatusOverlay(
        state: StreamConnectionState,
        hasRenderedFrame: Boolean,
        modifier: Modifier = Modifier
    ) {
        when (state) {
            is StreamConnectionState.AuthFailed -> {
                var retryPw by remember { mutableStateOf(targetPassword) }
                Surface(
                    color = Color(0xF2181628),
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(0.9.dp, Color(0x55A78BFA)),
                    modifier = modifier.widthIn(max = 360.dp).padding(16.dp)
                ) {
                    Column(
                        Modifier.padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("密码认证失败", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.Bold)
                        Text(state.message, color = Color(0xFFFCA5A5), fontSize = 12.5.sp)
                        OutlinedTextField(
                            value = retryPw,
                            onValueChange = { if (it.length <= 64) retryPw = it },
                            label = { Text("重新输入电脑访问密码", color = Color(0xFFCBD5E1)) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    targetPassword = retryPw
                                    startStreamSession(forceRelay = lastForceRelay)
                                },
                                modifier = Modifier.weight(1f).height(38.dp),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6846EF))
                            ) { Text("重试认证", color = Color.White, fontSize = 12.5.sp) }
                            OutlinedButton(
                                onClick = { finishCleanly() },
                                modifier = Modifier.weight(0.8f).height(38.dp),
                                shape = RoundedCornerShape(10.dp)
                            ) { Text("返回", color = Color.White, fontSize = 12.5.sp) }
                        }
                    }
                }
            }
            is StreamConnectionState.Disconnected -> {
                Surface(
                    color = Color(0xF2181628),
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(0.9.dp, Color(0x55A78BFA)),
                    modifier = modifier.widthIn(max = 360.dp).padding(16.dp)
                ) {
                    Column(
                        Modifier.padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("连接已中断", color = Color.White, fontSize = 15.5.sp, fontWeight = FontWeight.Bold)
                        Text(state.reason, color = Color(0xFFCBD5E1), fontSize = 12.5.sp, lineHeight = 18.sp)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { startStreamSession(forceRelay = false) },
                                modifier = Modifier.weight(1f).height(38.dp),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6846EF))
                            ) { Text("立即重连", color = Color.White, fontSize = 12.5.sp) }
                            if (deviceCode.isNotBlank() && signalServer.isNotBlank()) {
                                OutlinedButton(
                                    onClick = { startStreamSession(forceRelay = true) },
                                    modifier = Modifier.weight(1f).height(38.dp),
                                    shape = RoundedCornerShape(10.dp)
                                ) { Text("中继重连", color = Color.White, fontSize = 12.sp) }
                            }
                        }
                        TextButton(onClick = { finishCleanly() }) {
                            Text("断开并返回", color = Color(0xFF94A3B8), fontSize = 12.sp)
                        }
                    }
                }
            }
            else -> {
                val msg = when (state) {
                    is StreamConnectionState.Connecting -> state.stage
                    is StreamConnectionState.Connected -> if (!hasRenderedFrame) "加密通道就绪，正在解码首帧 H.264 画面…" else ""
                    else -> "正在初始化连接…"
                }
                Column(
                    modifier = modifier.padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(Modifier.size(30.dp), color = Color(0xFF9E84FF))
                    Text(msg, color = Color.White, fontSize = 13.sp)
                    OutlinedButton(onClick = { finishCleanly() }, shape = RoundedCornerShape(10.dp)) {
                        Text("取消返回", color = Color.White, fontSize = 12.sp)
                    }
                }
            }
        }
    }

    @Composable
    private fun TopTelemetryCapsule(
        view: StreamSurfaceViewport,
        effFps: Int,
        modifier: Modifier = Modifier
    ) {
        val routeLabel = telemetry.route.displayLabel
        val rttText = if (telemetry.rttMs >= 0) "${telemetry.rttMs}ms" else "--ms"
        val fpsText = "${effFps} FPS"
        val mbpsText = String.format(Locale.US, "%.1f Mbps", telemetry.receiveMbps)
        val capsuleSummary = listOfNotNull(
            routeLabel,
            rttText,
            fpsText,
            mbpsText,
            zoomPercent.takeIf { it != 100 }?.let { "$it%" }
        ).joinToString(" · ")

        Column(
            modifier = modifier,
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                onClick = { statsHudOpen = !statsHudOpen },
                color = if (statsHudOpen) Color(0xCC241D44) else Color(0x88161426),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.7.dp, if (statsHudOpen) Color(0x88A78BFA) else Color(0x28FFFFFF))
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 3.5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (telemetry.route.isDirect) Color(0xFF4ADE80) else Color(0xFFC4B5FD))
                    )
                    Text(
                        capsuleSummary,
                        color = Color(0xFFE2E8F0),
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        if (statsHudOpen) "▴" else "▾",
                        color = Color(0xFFA5B4FC),
                        fontSize = 9.5.sp
                    )
                }
            }

            AnimatedVisibility(visible = statsHudOpen, enter = fadeIn(), exit = fadeOut()) {
                val rttColor = when {
                    telemetry.rttMs in 0..35 -> Color(0xFF4ADE80)
                    telemetry.rttMs in 36..100 -> Color(0xFF60A5FA)
                    telemetry.rttMs > 100 -> Color(0xFFFBBF24)
                    else -> Color(0xFFCBD5E1)
                }
                Surface(
                    color = Color(0xEB151326),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.8.dp, Color(0x55A78BFA)),
                    modifier = Modifier
                        .widthIn(min = 285.dp, max = 370.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {}
                ) {
                    Column(Modifier.padding(11.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "实时串流监控",
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f)
                            )
                            SmallDarkPill("刷新关键帧") { transport?.sendRequestIdr() }
                            Spacer(Modifier.width(5.dp))
                            SmallDarkPill("✕") { statsHudOpen = false }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            MetricBox("端到端延迟", rttText, rttColor, Modifier.weight(1f))
                            MetricBox("实时帧率", fpsText, Color(0xFF7BF5C2), Modifier.weight(1f))
                            MetricBox("接收码率", mbpsText, Color(0xFFC4B5FD), Modifier.weight(1f))
                        }
                        val detail = listOfNotNull(
                            telemetry.route.displayLabel,
                            telemetry.endpoint.takeIf { it.isNotBlank() },
                            if (telemetry.videoWidth > 0) "${telemetry.videoWidth}×${telemetry.videoHeight}" else null,
                            telemetry.encoder.takeIf { it.isNotBlank() },
                            if (telemetry.hostBitrateKbps > 0) "目标 ${telemetry.hostBitrateKbps} kbps" else null
                        ).joinToString(" · ")
                        Text(
                            detail,
                            color = Color(0xFFCBD5E1),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 14.sp
                        )
                        // 4-Tier Quality Pills (极速抗卡 / 省流30F / 均衡60F / 原画60F)
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            QualityPreset.entries.forEach { preset ->
                                SmallDarkPill(
                                    label = preset.label,
                                    active = telemetry.preset == preset
                                ) { selectQualityPreset(preset) }
                            }
                        }
                    }
                }
            }

            // Spot-Zoom Pick Hint Pill
            AnimatedVisibility(visible = spotZoomPick, enter = fadeIn(), exit = fadeOut()) {
                Surface(
                    color = Color(0xEE5B3FD9),
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(0.8.dp, Color(0x88FFFFFF))
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "🎯 轻点画面任意位置即可 2.4× 定点放大",
                            color = Color.White,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "取消",
                            color = Color(0xFFE0E7FF),
                            fontSize = 11.sp,
                            modifier = Modifier.clickable {
                                spotZoomPick = false
                                view.spotZoomPickMode = false
                            }
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun MetricBox(title: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
        Surface(color = Color(0xFF221F3B), shape = RoundedCornerShape(9.dp), modifier = modifier) {
            Column(
                Modifier.padding(vertical = 6.dp, horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(title, color = Color(0xFF94A3B8), fontSize = 9.5.sp)
                Text(
                    value,
                    color = valueColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }

    @Composable
    private fun OrbControlCard(view: StreamSurfaceViewport, effFps: Int, maxW: Float, maxH: Float) {
        Surface(
            color = Color(0xF2181628),
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(0.9.dp, Color(0x44A78BFA)),
            modifier = Modifier.widthIn(max = 430.dp).padding(16.dp)
        ) {
            Column(
                Modifier
                    .padding(14.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                // Header: Target Name + Telemetry + Disconnect
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            targetName.ifBlank { "PangduStream 60FPS" },
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val summary = listOfNotNull(
                            telemetry.route.displayLabel,
                            telemetry.rttMs.takeIf { it >= 0 }?.let { "${it}ms" },
                            "${effFps} FPS",
                            String.format(Locale.US, "%.1f Mbps", telemetry.receiveMbps),
                            "缩放 $zoomPercent%"
                        ).joinToString(" · ")
                        Text(summary, color = Color(0xFF7BF5C2), fontSize = 10.5.sp, fontFamily = FontFamily.Monospace)
                    }
                    SmallDarkPill("断开返回", danger = true) { finishCleanly() }
                }

                // 4-Tier Quality Pills directly accessible in Orb Menu
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    QualityPreset.entries.forEach { preset ->
                        SmallDarkPill(
                            label = preset.label,
                            active = telemetry.preset == preset
                        ) { selectQualityPreset(preset) }
                    }
                }

                // Tier 1: High-frequency controls
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OrbMenuTile("📱 输入法", Modifier.weight(1f), active = imeInputOpen) {
                        orbMenuOpen = false
                        vkbOpen = false
                        imeInputOpen = true
                    }
                    OrbMenuTile("⌨ 全键盘", Modifier.weight(1f), active = vkbOpen) {
                        orbMenuOpen = false
                        imeInputOpen = false
                        vkbOpen = true
                    }
                    OrbMenuTile(
                        if (audioMuted) "🔇 已静音" else "🔊 声音开",
                        Modifier.weight(1f),
                        active = !audioMuted
                    ) { toggleAudioMute() }
                    OrbMenuTile("📸 截图", Modifier.weight(0.85f)) {
                        orbMenuOpen = false
                        captureAndSaveScreenshot(view)
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OrbMenuTile(
                        if (pointerMode == PointerInputMode.TRACKPAD) "🖱 鼠标模式" else "👆 直点触控",
                        Modifier.weight(1.05f),
                        active = pointerMode == PointerInputMode.DIRECT_TOUCH
                    ) {
                        togglePointerInputMode(view, showToast = true)
                    }
                    OrbMenuTile("📥 读剪贴板", Modifier.weight(1f)) {
                        orbMenuOpen = false
                        pullPcClipboard()
                    }
                    OrbMenuTile("📤 秒贴电脑", Modifier.weight(1f)) {
                        orbMenuOpen = false
                        pastePhoneClipboardToPc()
                    }
                    OrbMenuTile(
                        if (orbMoreOpen) "收起 ▴" else "更多 ▾",
                        Modifier.weight(0.75f),
                        active = orbMoreOpen
                    ) { orbMoreOpen = !orbMoreOpen }
                }

                // Multi-Monitor Switcher Strip (whenever host exposes monitors)
                if (telemetry.monitors.size > 1) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text("显示器：", color = Color(0xFFA5B4FC), fontSize = 11.sp)
                        telemetry.monitors.forEach { mon ->
                            SmallDarkPill(
                                label = "屏${mon.index + 1} (${mon.width}×${mon.height})",
                                active = telemetry.activeMonitorIndex == mon.index
                            ) {
                                orbMenuOpen = false
                                switchMonitor(mon.index)
                            }
                        }
                    }
                }

                // Tier 2: Precision Pointer, Zoom Presets, Loupe, Orientation & Hotkey Combos
                AnimatedVisibility(visible = orbMoreOpen) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OrbMenuTile(
                                when (sensitivityLevel) {
                                    0 -> "灵敏:慢"
                                    2 -> "灵敏:快"
                                    else -> "灵敏:中"
                                },
                                Modifier.weight(1f)
                            ) { cycleCursorSensitivity(view) }
                            OrbMenuTile("双击", Modifier.weight(0.75f)) {
                                orbMenuOpen = false
                                view.sendDoubleClick()
                            }
                            OrbMenuTile("右键", Modifier.weight(0.75f)) {
                                orbMenuOpen = false
                                view.sendRightClickAtCursor()
                            }
                            OrbMenuTile(
                                if (dragLocked) "🔒拖住" else "✋拖拽",
                                Modifier.weight(0.8f),
                                active = dragLocked
                            ) {
                                dragLocked = view.toggleDragLock()
                                orbMenuOpen = false
                            }
                            OrbMenuTile(if (fillScreen) "铺满无黑边" else "原比例16:9", Modifier.weight(0.95f), active = fillScreen) {
                                fillScreen = !fillScreen
                                view.fillScreen = fillScreen
                                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                    .edit().putBoolean(KEY_FILL_SCREEN, fillScreen).apply()
                                Toast.makeText(
                                    this@PangduStreamActivity,
                                    if (fillScreen) "已切为「铺满无黑边」全屏显示" else "已切为「16:9 原比例」显示",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            OrbMenuTile(if (landscape) "竖屏" else "横屏", Modifier.weight(0.7f)) {
                                orbMenuOpen = false
                                toggleLandscape()
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            SmallDarkPill("50%缩屏", active = zoomPercent in 48..55) {
                                view.animateZoomAround(0.50f, maxW * 0.5f, maxH * 0.5f); orbMenuOpen = false
                            }
                            SmallDarkPill("80%缩边", active = zoomPercent in 76..84) {
                                view.animateZoomAround(0.80f, maxW * 0.5f, maxH * 0.5f); orbMenuOpen = false
                            }
                            SmallDarkPill("100%满屏", active = zoomPercent in 97..103) {
                                view.resetFit(); orbMenuOpen = false
                            }
                            SmallDarkPill("200%", active = zoomPercent in 190..210) {
                                view.animateZoomAround(2.0f, maxW * 0.5f, maxH * 0.5f); orbMenuOpen = false
                            }
                            SmallDarkPill("400%", active = zoomPercent >= 390) {
                                view.animateZoomAround(4.0f, maxW * 0.5f, maxH * 0.5f); orbMenuOpen = false
                            }
                            SmallDarkPill("🎯点哪放大", active = spotZoomPick) {
                                orbMenuOpen = false
                                spotZoomPick = true
                                view.spotZoomPickMode = true
                            }
                            SmallDarkPill("🔎放大镜", active = loupeOn) {
                                loupeOn = !loupeOn
                                view.loupeEnabled = loupeOn
                                orbMenuOpen = false
                            }
                        }

                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OrbMenuTile("缩小 −", Modifier.weight(1f)) { view.zoomBy(-0.25f) }
                            OrbMenuTile(
                                if (zoomPercent == 100) "自适应" else "$zoomPercent%",
                                Modifier.weight(1f),
                                active = zoomPercent != 100
                            ) { view.resetFit() }
                            OrbMenuTile("放大 ＋", Modifier.weight(1f)) { view.zoomBy(0.35f) }
                            OrbMenuTile("刷新显示器", Modifier.weight(1.1f)) {
                                transport?.sendListMonitors()
                                Toast.makeText(this@PangduStreamActivity, "已刷新显示器列表", Toast.LENGTH_SHORT).show()
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SmallDarkPill("Ctrl+C") { sendVirtualKey("c", forceCtrl = true); orbMenuOpen = false }
                            SmallDarkPill("Ctrl+V") { sendVirtualKey("v", forceCtrl = true); orbMenuOpen = false }
                            SmallDarkPill("Ctrl+A") { sendVirtualKey("a", forceCtrl = true); orbMenuOpen = false }
                            SmallDarkPill("Ctrl+Z") { sendVirtualKey("z", forceCtrl = true); orbMenuOpen = false }
                            SmallDarkPill("Alt+Tab") { sendVirtualKey("VK_TAB", forceAlt = true); orbMenuOpen = false }
                            SmallDarkPill("Win+D") { sendVirtualKey("d", forceWin = true); orbMenuOpen = false }
                            SmallDarkPill("任务管理器") {
                                sendVirtualKey("VK_ESCAPE", forceCtrl = true, forceShift = true); orbMenuOpen = false
                            }
                            SmallDarkPill("锁屏 Win+L") { sendVirtualKey("l", forceWin = true); orbMenuOpen = false }
                            SmallDarkPill("Esc") { sendVirtualKey("VK_ESCAPE"); orbMenuOpen = false }
                            SmallDarkPill("回车 ↵") { sendVirtualKey("VK_RETURN"); orbMenuOpen = false }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun QuickActionDock(view: StreamSurfaceViewport, modifier: Modifier = Modifier) {
        val hostView = LocalView.current
        if (!quickDockVisible) {
            Surface(
                onClick = { quickDockVisible = true },
                color = Color(0xB8181628),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.7.dp, Color(0x44A78BFA)),
                modifier = modifier
            ) {
                Text(
                    if (trackpadMode) "🖱 鼠/键" else "👆 控/键",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }
            return
        }

        Column(
            modifier = modifier,
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (trackpadMode) {
                var leftPressed by remember { mutableStateOf(false) }
                Surface(
                    color = Color(0xCC161426),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.8.dp, Color(0x44A78BFA))
                ) {
                    Row(
                        Modifier.padding(horizontal = 5.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .width(64.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (leftPressed) Color(0xFF6846EF) else Color(0xFF282542))
                                .pointerInput(view) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        leftPressed = true
                                        hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        view.setVirtualLeftHold(true)
                                        waitForUpOrCancellation()
                                        leftPressed = false
                                        view.setVirtualLeftHold(false)
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (leftPressed) "拖住中" else "左键",
                                color = Color.White,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .width(52.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Color(0xFF22203A))
                                .pointerInput(view) {
                                    detectVerticalDragGestures { change, dragAmount ->
                                        change.consume()
                                        view.sendWheelDelta(dragAmount)
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("↕滚轮", color = Color(0xFF7BF5C2), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Box(
                            modifier = Modifier
                                .height(34.dp)
                                .width(54.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Color(0xFF282542))
                                .clickable {
                                    hostView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    view.sendRightClickAtCursor()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("右键", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            Surface(
                color = Color(0xCC161426),
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(0.8.dp, Color(0x38FFFFFF)),
                modifier = Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {}
            ) {
                Row(
                    Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    SmallDarkPill(
                        if (pointerMode == PointerInputMode.TRACKPAD) "🖱 鼠标" else "👆 直点",
                        active = pointerMode == PointerInputMode.TRACKPAD
                    ) {
                        togglePointerInputMode(view, showToast = false)
                        hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                    SmallDarkPill("⌨ 键盘") {
                        vkbOpen = false
                        imeFieldValue = TextFieldValue(IME_SENTINEL, TextRange(1))
                        imeComposingPreview = ""
                        imeInputOpen = true
                    }
                    SmallDarkPill(
                        label = when {
                            spotZoomPick -> "🎯点画面"
                            zoomPercent > 105 -> "↩100%"
                            else -> "🎯放大点"
                        },
                        active = spotZoomPick || zoomPercent > 105
                    ) {
                        hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        if (zoomPercent > 105 && !spotZoomPick) {
                            view.resetFit()
                        } else {
                            val next = !spotZoomPick
                            spotZoomPick = next
                            view.spotZoomPickMode = next
                        }
                    }
                    SmallDarkPill(
                        label = if (zoomPercent < 95) "${zoomPercent}%" else "⊟缩屏",
                        active = zoomPercent < 95
                    ) {
                        hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        spotZoomPick = false
                        view.spotZoomPickMode = false
                        view.cycleShrinkPreset()
                    }
                    SmallDarkPill("🔎镜", active = loupeOn) {
                        hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        loupeOn = !loupeOn
                        view.loupeEnabled = loupeOn
                    }
                    SmallDarkPill("—") { quickDockVisible = false }
                }
            }
        }
    }

    /**
     * Live Chinese IME text input bar: streams committed Chinese/English characters via `txt` Unicode events,
     * sends `VK_BACK` on Backspace, `VK_RETURN` on Enter, and provides sticky PC modifiers right above the keyboard.
     */
    @Composable
    private fun ChineseImeInputBar(modifier: Modifier = Modifier) {
        val focusRequester = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        val hostView = LocalView.current

        LaunchedEffect(Unit) {
            imeFieldValue = TextFieldValue(IME_SENTINEL, TextRange(1))
            imeComposingPreview = ""
            delay(70L)
            runCatching { focusRequester.requestFocus() }
            keyboard?.show()
        }

        Surface(
            color = Color(0xEB161426),
            border = BorderStroke(0.6.dp, Color(0x33A78BFA)),
            modifier = modifier.fillMaxWidth().imePadding()
        ) {
            Box(Modifier.fillMaxWidth()) {
                BasicTextField(
                    value = imeFieldValue,
                    onValueChange = { incoming ->
                        val raw = incoming.text
                        if (raw.isEmpty()) {
                            sendVirtualKey("VK_BACK")
                            imeComposingPreview = ""
                            imeFieldValue = TextFieldValue(IME_SENTINEL, TextRange(1))
                            return@BasicTextField
                        }
                        val payload = if (raw.startsWith(IME_SENTINEL)) raw.substring(1) else raw
                        if (incoming.composition != null && payload.isNotEmpty()) {
                            imeComposingPreview = payload
                            imeFieldValue = incoming
                        } else if (payload.isNotEmpty()) {
                            imeComposingPreview = ""
                            val hasMod = modCtrl || modAlt || modShift || modWin
                            if (hasMod && payload.length == 1 && payload[0].code in 0x21..0x7E) {
                                sendVirtualKey(payload.lowercase())
                            } else {
                                sendUnicodeInput(payload.take(1024))
                            }
                            imeFieldValue = TextFieldValue(IME_SENTINEL, TextRange(1))
                        } else {
                            imeComposingPreview = ""
                            imeFieldValue = TextFieldValue(IME_SENTINEL, TextRange(1))
                        }
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        imeAction = ImeAction.Send,
                        autoCorrectEnabled = false
                    ),
                    keyboardActions = KeyboardActions(onSend = {
                        if (imeComposingPreview.isNotEmpty()) {
                            sendUnicodeInput(imeComposingPreview)
                            imeComposingPreview = ""
                            imeFieldValue = TextFieldValue(IME_SENTINEL, TextRange(1))
                        } else {
                            sendVirtualKey("VK_RETURN")
                        }
                    }),
                    modifier = Modifier.size(1.dp).alpha(0.01f).focusRequester(focusRequester)
                )

                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (imeComposingPreview.isNotEmpty()) {
                        Surface(color = Color(0xFF312E59), shape = RoundedCornerShape(7.dp)) {
                            Text(
                                imeComposingPreview,
                                color = Color(0xFF7BF5C2),
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Row(
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SmallDarkPill("Esc") {
                            hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            sendVirtualKey("VK_ESCAPE")
                        }
                        SmallDarkPill("Tab") {
                            hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            sendVirtualKey("VK_TAB")
                        }
                        SmallDarkPill("Ctrl", active = modCtrl) { modCtrl = !modCtrl }
                        SmallDarkPill("Alt", active = modAlt) { modAlt = !modAlt }
                        SmallDarkPill("Shift", active = modShift) { modShift = !modShift }
                        SmallDarkPill("Win", active = modWin) { modWin = !modWin }
                        SmallDarkPill("←") { sendVirtualKey("VK_LEFT") }
                        SmallDarkPill("↑") { sendVirtualKey("VK_UP") }
                        SmallDarkPill("↓") { sendVirtualKey("VK_DOWN") }
                        SmallDarkPill("→") { sendVirtualKey("VK_RIGHT") }
                        SmallDarkPill("Del") { sendVirtualKey("VK_DELETE") }
                        SmallDarkPill("Ctrl+C") { sendVirtualKey("c", forceCtrl = true) }
                        SmallDarkPill("Ctrl+V") { sendVirtualKey("v", forceCtrl = true) }
                        SmallDarkPill("Ctrl+A") { sendVirtualKey("a", forceCtrl = true) }
                        SmallDarkPill("Alt+Tab") { sendVirtualKey("VK_TAB", forceAlt = true) }
                    }
                    SmallDarkPill("⌨全键盘") {
                        keyboard?.hide()
                        imeInputOpen = false
                        vkbOpen = true
                    }
                    SmallDarkPill("收起") {
                        keyboard?.hide()
                        imeInputOpen = false
                    }
                }
            }
        }
    }

    @Composable
    private fun VirtualKeyboardPanel() {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 5.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    "PC 虚拟全键盘",
                    color = Color(0xFFA5B4FC),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                SmallDarkPill("📱 中文输入法") { vkbOpen = false; imeInputOpen = true }
                SmallDarkPill("主键盘", active = vkbPage == 0) { vkbPage = 0 }
                SmallDarkPill("符号", active = vkbPage == 1) { vkbPage = 1 }
                SmallDarkPill("F1-12", active = vkbPage == 2) { vkbPage = 2 }
                SmallDarkPill("收起") { vkbOpen = false }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                VkbKey("Esc", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_ESCAPE") }
                VkbKey("Tab", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_TAB") }
                VkbKey("Ctrl", Modifier.weight(1f), isMod = true, active = modCtrl) { modCtrl = !modCtrl }
                VkbKey("Alt", Modifier.weight(1f), isMod = true, active = modAlt) { modAlt = !modAlt }
                VkbKey("Shift", Modifier.weight(1.1f), isMod = true, active = modShift) { modShift = !modShift }
                VkbKey("Win", Modifier.weight(1f), isMod = true, active = modWin) { modWin = !modWin }
                VkbKey("Del", Modifier.weight(1f), isMod = true, repeatable = true) { sendVirtualKey("VK_DELETE") }
            }
            when (vkbPage) {
                0 -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0").forEach { k ->
                            VkbKey(k, Modifier.weight(1f)) { sendVirtualKey(k) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p").forEach { k ->
                            VkbKey(k.uppercase(), Modifier.weight(1f)) { sendVirtualKey(k) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l").forEach { k ->
                            VkbKey(k.uppercase(), Modifier.weight(1f)) { sendVirtualKey(k) }
                        }
                        VkbKey("⌫", Modifier.weight(1.35f), isMod = true, repeatable = true) {
                            sendVirtualKey("VK_BACK")
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("z", "x", "c", "v", "b", "n", "m", ",", ".").forEach { k ->
                            VkbKey(k.uppercase(), Modifier.weight(1f)) { sendVirtualKey(k) }
                        }
                        VkbKey("↵", Modifier.weight(1.45f), active = true) { sendVirtualKey("VK_RETURN") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        VkbKey("/", Modifier.weight(0.9f), isMod = true) { sendVirtualKey("/") }
                        VkbKey("-", Modifier.weight(0.9f), isMod = true) { sendVirtualKey("-") }
                        VkbKey("空格 Space", Modifier.weight(3.2f), repeatable = true) { sendVirtualKey("VK_SPACE") }
                        VkbKey("←", Modifier.weight(1f), isMod = true, repeatable = true) { sendVirtualKey("VK_LEFT") }
                        VkbKey("↑", Modifier.weight(1f), isMod = true, repeatable = true) { sendVirtualKey("VK_UP") }
                        VkbKey("↓", Modifier.weight(1f), isMod = true, repeatable = true) { sendVirtualKey("VK_DOWN") }
                        VkbKey("→", Modifier.weight(1f), isMod = true, repeatable = true) { sendVirtualKey("VK_RIGHT") }
                    }
                }
                1 -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")").forEach { k ->
                            VkbKey(k, Modifier.weight(1f)) { sendUnicodeInput(k) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("~", "`", "-", "_", "=", "+", "[", "]", "{", "}").forEach { k ->
                            VkbKey(k, Modifier.weight(1f)) { sendUnicodeInput(k) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        listOf("\\", "|", ";", ":", "'", "\"", "<", ">", "?", "/").forEach { k ->
                            VkbKey(k, Modifier.weight(1f)) { sendUnicodeInput(k) }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        VkbKey("⌫ 退格", Modifier.weight(1.4f), isMod = true, repeatable = true) {
                            sendVirtualKey("VK_BACK")
                        }
                        VkbKey("空格 Space", Modifier.weight(2.6f), repeatable = true) {
                            sendVirtualKey("VK_SPACE")
                        }
                        VkbKey("↵ 回车", Modifier.weight(1.4f), active = true) {
                            sendVirtualKey("VK_RETURN")
                        }
                    }
                }
                else -> {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        (1..6).forEach { n -> VkbKey("F$n", Modifier.weight(1f)) { sendVirtualKey("VK_F$n") } }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        (7..12).forEach { n -> VkbKey("F$n", Modifier.weight(1f)) { sendVirtualKey("VK_F$n") } }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        VkbKey("Home", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_HOME") }
                        VkbKey("End", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_END") }
                        VkbKey("PgUp", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_PRIOR") }
                        VkbKey("PgDn", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_NEXT") }
                        VkbKey("Ins", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_INSERT") }
                        VkbKey("PrtSc", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_SNAPSHOT") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        VkbKey("Ctrl+C", Modifier.weight(1f), isMod = true) { sendVirtualKey("c", forceCtrl = true) }
                        VkbKey("Ctrl+V", Modifier.weight(1f), isMod = true) { sendVirtualKey("v", forceCtrl = true) }
                        VkbKey("Ctrl+A", Modifier.weight(1f), isMod = true) { sendVirtualKey("a", forceCtrl = true) }
                        VkbKey("Alt+Tab", Modifier.weight(1f), isMod = true) { sendVirtualKey("VK_TAB", forceAlt = true) }
                        VkbKey("任务管理", Modifier.weight(1.1f), isMod = true) {
                            sendVirtualKey("VK_ESCAPE", forceCtrl = true, forceShift = true)
                        }
                        VkbKey("Win+L", Modifier.weight(1f), isMod = true) { sendVirtualKey("l", forceWin = true) }
                    }
                }
            }
        }
    }

    @Composable
    private fun OrbMenuTile(
        label: String,
        modifier: Modifier = Modifier,
        active: Boolean = false,
        onClick: () -> Unit
    ) {
        Surface(
            onClick = onClick,
            color = if (active) Color(0xFF6846EF) else Color(0xFF282542),
            shape = RoundedCornerShape(10.dp),
            modifier = modifier.height(36.dp)
        ) {
            Box(Modifier.fillMaxSize().padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                Text(
                    label,
                    color = Color.White,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    @Composable
    private fun VkbKey(
        label: String,
        modifier: Modifier = Modifier,
        isMod: Boolean = false,
        active: Boolean = false,
        repeatable: Boolean = false,
        onClick: () -> Unit
    ) {
        val hostView = LocalView.current
        val scope = rememberCoroutineScope()
        val latestClick by rememberUpdatedState(onClick)
        var pressed by remember { mutableStateOf(false) }
        val bg = when {
            pressed -> Color(0xFF8163FF)
            active -> Color(0xFF6846EF)
            isMod -> Color(0xFF272540)
            else -> Color(0xFF343252)
        }
        Box(
            modifier = modifier
                .height(33.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(bg)
                .pointerInput(repeatable) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        pressed = true
                        hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        latestClick()
                        val repeatJob = if (repeatable) {
                            scope.launch {
                                delay(320L)
                                while (true) {
                                    latestClick()
                                    delay(55L)
                                }
                            }
                        } else null
                        waitForUpOrCancellation()
                        repeatJob?.cancel()
                        pressed = false
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }

    @Composable
    private fun SmallDarkPill(
        label: String,
        active: Boolean = false,
        danger: Boolean = false,
        onClick: () -> Unit
    ) {
        Surface(
            onClick = onClick,
            color = when {
                danger -> Color(0xFFDC2626)
                active -> Color(0xFF6846EF)
                else -> Color(0xFF28253E)
            },
            shape = RoundedCornerShape(8.dp)
        ) {
            Text(
                label,
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                maxLines = 1
            )
        }
    }

    companion object {
        const val EXTRA_PC_ID: String = "pc_id"
        const val EXTRA_TARGET_NAME: String = "target_name"
        const val EXTRA_DEVICE_CODE: String = "device_code"
        const val EXTRA_TARGET_PASSWORD: String = "target_password"
        const val EXTRA_TARGET_LAN_IP: String = "target_lan_ip"
        const val EXTRA_TARGET_MESH_IP: String = "target_mesh_ip"
        const val EXTRA_STREAM_PORT: String = "stream_port"
        const val EXTRA_SIGNAL_SERVER: String = "signal_server"
        const val EXTRA_RELAY_SERVER: String = "relay_server"
        const val EXTRA_AUTO_CONNECT: String = "auto_connect"

        private const val PREFS_NAME = "pangdu_stream_viewer_prefs"
        private const val KEY_SENSITIVITY = "cursor_sensitivity_level"
        private const val KEY_TRACKPAD_MODE = "viewer_trackpad_mode"
        private const val KEY_FILL_SCREEN = "viewer_fill_screen"
        private const val IME_SENTINEL = "\u200B"

        fun createIntent(
            context: Context,
            pcId: String = "",
            targetName: String = "",
            deviceCode: String = "",
            targetPassword: String = "",
            targetLanIp: String = "",
            targetMeshIp: String = "",
            streamPort: Int = PangduStreamProtocol.DEFAULT_STREAM_PORT,
            signalServer: String = "",
            relayServer: String = "",
            autoConnect: Boolean = true
        ): Intent = Intent(context, PangduStreamActivity::class.java).apply {
            if (pcId.isNotBlank()) putExtra(EXTRA_PC_ID, pcId)
            if (targetName.isNotBlank()) putExtra(EXTRA_TARGET_NAME, targetName)
            if (deviceCode.isNotBlank()) putExtra(EXTRA_DEVICE_CODE, deviceCode)
            if (targetPassword.isNotBlank()) putExtra(EXTRA_TARGET_PASSWORD, targetPassword)
            if (targetLanIp.isNotBlank()) putExtra(EXTRA_TARGET_LAN_IP, targetLanIp)
            if (targetMeshIp.isNotBlank()) putExtra(EXTRA_TARGET_MESH_IP, targetMeshIp)
            putExtra(EXTRA_STREAM_PORT, streamPort)
            if (signalServer.isNotBlank()) putExtra(EXTRA_SIGNAL_SERVER, signalServer)
            if (relayServer.isNotBlank()) putExtra(EXTRA_RELAY_SERVER, relayServer)
            putExtra(EXTRA_AUTO_CONNECT, autoConnect)
        }
    }
}

// =============================================================================
// Pure-JVM Testable Viewport Transform & Coordinate Mapper
// =============================================================================

internal object StreamViewportMath {
    data class ViewportGeometry(
        val baseWidth: Int,
        val baseHeight: Int,
        val clampedPanX: Float,
        val clampedPanY: Float,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    fun computeGeometry(
        containerW: Int,
        containerH: Int,
        videoW: Int,
        videoH: Int,
        zoomFactor: Float,
        panX: Float,
        panY: Float,
        keyboardInsetPx: Int = 0,
        fillScreen: Boolean = true
    ): ViewportGeometry {
        val cw = containerW.coerceAtLeast(1)
        val ch = containerH.coerceAtLeast(1)
        val vw = videoW.coerceAtLeast(1)
        val vh = videoH.coerceAtLeast(1)
        val z = zoomFactor.coerceIn(0.50f, 4.0f)
        val baseW: Int
        val baseH: Int
        if (fillScreen) {
            baseW = cw
            baseH = ch
        } else {
            val fitScale = minOf(cw.toFloat() / vw, ch.toFloat() / vh)
            baseW = (vw * fitScale).roundToInt().coerceAtLeast(1)
            baseH = (vh * fitScale).roundToInt().coerceAtLeast(1)
        }
        val scaledW = baseW * z
        val scaledH = baseH * z
        val maxPanX = ((scaledW - cw) * 0.5f).coerceAtLeast(0f)
        val maxPanYDown = ((scaledH - ch) * 0.5f).coerceAtLeast(0f)
        val maxPanYUp = maxPanYDown + keyboardInsetPx.coerceAtLeast(0).toFloat()
        val cPanX = panX.coerceIn(-maxPanX, maxPanX)
        val cPanY = panY.coerceIn(-maxPanYUp, maxPanYDown)
        val left = (cw - scaledW) * 0.5f + cPanX
        val top = (ch - scaledH) * 0.5f + cPanY
        return ViewportGeometry(
            baseWidth = baseW,
            baseHeight = baseH,
            clampedPanX = cPanX,
            clampedPanY = cPanY,
            left = left,
            top = top,
            right = left + scaledW,
            bottom = top + scaledH
        )
    }

    fun screenToNormalized(geom: ViewportGeometry, sx: Float, sy: Float): Pair<Double, Double>? {
        if (geom.width <= 0f || geom.height <= 0f) return null
        if (sx < geom.left || sx > geom.right || sy < geom.top || sy > geom.bottom) return null
        val nx = ((sx - geom.left) / geom.width).toDouble().coerceIn(0.0, 1.0)
        val ny = ((sy - geom.top) / geom.height).toDouble().coerceIn(0.0, 1.0)
        return nx to ny
    }

    /**
     * Exact GPU matrix mapping TextureView normalized full-view space `[0..containerW, 0..containerH]`
     * directly onto `videoBounds` (`[geom.left..geom.right, geom.top..geom.bottom]`).
     * Guarantees algebraic 0-pixel identity between displayed video pixels and `screenToNormalized(sx, sy)`.
     */
    fun computeTextureTransformParams(
        containerW: Int,
        containerH: Int,
        geom: ViewportGeometry
    ): FloatArray {
        val cw = containerW.coerceAtLeast(1).toFloat()
        val ch = containerH.coerceAtLeast(1).toFloat()
        val sx = geom.width / cw
        val sy = geom.height / ch
        return floatArrayOf(sx, sy, geom.left, geom.top)
    }
}

// =============================================================================
// Hardware TextureView (100% GPU-scaled 50%..400% with 0px click alignment)
// + Gesture Controller + Real-Time 2.6× Spot-Zoom Magnifier Loupe Overlay
// =============================================================================

internal class StreamSurfaceViewport(context: Context) : FrameLayout(context) {
    var onSurfaceReady: (android.view.Surface) -> Unit = {}
    var onSurfaceDestroyed: () -> Unit = {}
    var onZoomChanged: (percent: Int) -> Unit = {}
    var onSpotZoomPickChanged: (active: Boolean) -> Unit = {}
    var onMouseMoveAbs: (nx: Double, ny: Double) -> Unit = { _, _ -> }
    var onMouseMoveRel: (dx: Int, dy: Int) -> Unit = { _, _ -> }
    var onMouseButtonAbs: (button: String, down: Boolean, nx: Double, ny: Double) -> Unit = { _, _, _, _ -> }
    var onMouseButtonRel: (button: String, down: Boolean) -> Unit = { _, _ -> }
    var onMouseWheel: (dx: Int, dy: Int) -> Unit = { _, _ -> }

    var trackpadMode: Boolean = false
        set(value) {
            if (field == value) return
            cancelTouch()
            field = value
            overlayView.invalidate()
        }

    var spotZoomPickMode: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            onSpotZoomPickChanged(value)
            overlayView.invalidate()
        }

    var loupeEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (!value) loupeTouchActive = false
            overlayView.invalidate()
        }

    var fillScreen: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            updateSurfaceLayout()
        }

    var cursorSensitivity: Float = 1.15f

    var dragLocked: Boolean = false
        private set

    var zoomFactor: Float = 1f
        private set

    private var videoWidth: Int = 1920
    private var videoHeight: Int = 1080
    private var baseWidth: Int = 0
    private var baseHeight: Int = 0
    private var panX: Float = 0f
    private var panY: Float = 0f
    private var keyboardInsetPx: Int = 0
    private val videoBounds = RectF()
    private val textureMatrix = Matrix()
    private var zoomAnimator: ValueAnimator? = null

    // Normalized local cursor (0..1) used for Trackpad rendering & ripple placement
    private var cursorNx: Float = 0.5f
    private var cursorNy: Float = 0.5f

    // Loupe bitmap state (sampled directly from GPU-backed TextureView — works at every zoom level!)
    private var lastLoupeCopyAt = 0L
    private var loupeBitmap: Bitmap? = null
    @Volatile
    private var surfaceReadyFlag = false
    private var activeSurface: Surface? = null

    private var loupeTouchActive = false
    private var loupeTouchX = -1f
    private var loupeTouchY = -1f

    // Ripple visual feedback
    private var rippleX = -1f
    private var rippleY = -1f
    private var rippleAt = 0L
    private var rippleRight = false

    // Touch / gesture state
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null
    private var lastFlingX = 0
    private var lastFlingY = 0

    private val viewConfig = ViewConfiguration.get(context)
    private val touchSlop = viewConfig.scaledTouchSlop.toFloat()
    private val minFlingVelocity = viewConfig.scaledMinimumFlingVelocity.toFloat()
    private val maxFlingVelocity = viewConfig.scaledMaximumFlingVelocity.toFloat()
    private val scrollStepPx = maxOf(touchSlop * 0.85f, 20f * resources.displayMetrics.density)

    private var activePointerId = -1
    private var pressedAt = 0L
    private var startX = 0f
    private var startY = 0f
    private var prevX = 0f
    private var prevY = 0f
    private var moved = false
    private var secondTap = false
    private var lastTapAt = -1L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var dragging = false
    private var virtualLeftHeld = false
    private var scrollAccumY = 0f
    private var wheelStripAccum = 0f
    private var relAccumX = 0f
    private var relAccumY = 0f

    private var longPressFired = false
    private val longPressRunnable = Runnable {
        if (activePointerId >= 0 && !moved && !pinching && !twoFingerActive && !virtualLeftHeld) {
            longPressFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            if (trackpadMode) {
                sendRightClickAtCursor()
            } else {
                val (nx, ny) = screenToNormalized(startX, startY) ?: return@Runnable
                onMouseButtonAbs("right", true, nx, ny)
                onMouseButtonAbs("right", false, nx, ny)
                triggerRipple(startX, startY, isRight = true)
            }
        }
    }

    private var pinching = false
    private var twoFingerActive = false
    private var twoFingerDownAt = 0L
    private var twoFingerMoved = false
    private var twoFingerPrevY = 0f
    private var twoFingerScrollAccum = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinching = true
            twoFingerMoved = true
            stopFling()
            cancelTouch()
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val sf = detector.scaleFactor
            if (abs(sf - 1f) > 0.004f) {
                setZoomAround(zoomFactor * sf, detector.focusX, detector.focusY)
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            pinching = false
        }
    })

    // Full-bleed MATCH_PARENT TextureView controlled purely via TextureView.setTransform(Matrix):
    // - isOpaque = false clears regions outside videoBounds cleanly to transparent (showing pure black bg).
    // - Zero View.scaleX/scaleY/pivotX/layoutParams async drift: GPU pixel (u,v) lands at the exact
    //   algebraic inverse of screenToNormalized(sx, sy) across 50%..400% zoom, shrink, pan, and fill!
    private val textureView = TextureView(context).apply {
        isOpaque = false
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                activeSurface?.release()
                val surface = Surface(st)
                activeSurface = surface
                surfaceReadyFlag = true
                onSurfaceReady(surface)
                post { applyTransform() }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                // Keep existing Surface bound without recreating decoder surface to avoid flicker,
                // and immediately re-apply exact GPU Matrix transform for the new size.
                post { applyTransform() }
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                surfaceReadyFlag = false
                onSurfaceDestroyed()
                activeSurface?.release()
                activeSurface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
        }
    }

    private val overlayView = object : View(context) {
        private val dp = resources.displayMetrics.density
        private val cursorArrow = Path().apply {
            moveTo(0f, 0f)
            lineTo(0f, 18.5f)
            lineTo(4.6f, 14.3f)
            lineTo(8.5f, 21.8f)
            lineTo(11.1f, 20.5f)
            lineTo(7.2f, 13.0f)
            lineTo(13.4f, 12.4f)
            close()
        }
        private val cursorHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.WHITE
            style = Paint.Style.FILL_AND_STROKE
            strokeWidth = 3.0f
            strokeJoin = Paint.Join.ROUND
        }
        private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.BLACK }
        private val rippleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.4f * dp
        }
        private val rippleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val loupeClipPath = Path()
        private val loupeDstRect = RectF()
        private val loupeBitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val loupeShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(175, 10, 10, 18)
            style = Paint.Style.FILL
        }
        private val loupeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(235, 167, 139, 250)
            style = Paint.Style.STROKE
            strokeWidth = 2.6f * dp
        }
        private val loupeCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(220, 123, 245, 194)
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * dp
        }

        override fun onDraw(canvas: Canvas) {
            if (videoBounds.isEmpty) return

            // 1. Crisp 0ms local arrow cursor in Trackpad mode
            if (trackpadMode) {
                val sx = videoBounds.left + cursorNx * videoBounds.width()
                val sy = videoBounds.top + cursorNy * videoBounds.height()
                val save = canvas.save()
                canvas.clipRect(videoBounds)
                canvas.translate(sx, sy)
                canvas.scale(if (sx + 16 * dp > videoBounds.right) -dp else dp, if (sy + 22 * dp > videoBounds.bottom) -dp else dp)
                canvas.drawPath(cursorArrow, cursorHalo)
                canvas.drawPath(cursorArrow, cursorFill)
                canvas.restoreToCount(save)
            }

            // 2. Tap visual ripple (210ms)
            if (rippleAt > 0L) {
                val elapsed = SystemClock.uptimeMillis() - rippleAt
                if (elapsed in 0L..210L) {
                    val p = elapsed / 210f
                    val radius = (7f + 21f * p) * dp
                    val alpha = ((1f - p) * 215f).toInt().coerceIn(0, 255)
                    val base = if (rippleRight) AndroidColor.rgb(255, 190, 72) else AndroidColor.rgb(168, 140, 255)
                    rippleStroke.color = AndroidColor.argb(alpha, AndroidColor.red(base), AndroidColor.green(base), AndroidColor.blue(base))
                    rippleFill.color = AndroidColor.argb((alpha * 0.24f).toInt(), AndroidColor.red(base), AndroidColor.green(base), AndroidColor.blue(base))
                    canvas.drawCircle(rippleX, rippleY, radius, rippleFill)
                    canvas.drawCircle(rippleX, rippleY, radius, rippleStroke)
                    postInvalidateOnAnimation()
                } else {
                    rippleAt = 0L
                }
            }

            // 3. Real-time 2.6× circular Spot-Zoom Magnifier Loupe (PixelCopy from hardware SurfaceView)
            if (loupeEnabled) {
                val targetSx: Float
                val targetSy: Float
                val showLoupe = if (trackpadMode) {
                    targetSx = videoBounds.left + cursorNx * videoBounds.width()
                    targetSy = videoBounds.top + cursorNy * videoBounds.height()
                    true
                } else if (loupeTouchActive && videoBounds.contains(loupeTouchX, loupeTouchY)) {
                    targetSx = loupeTouchX
                    targetSy = loupeTouchY
                    true
                } else {
                    targetSx = 0f; targetSy = 0f; false
                }
                if (showLoupe) {
                    requestLoupePixelCopy(targetSx, targetSy)
                    drawLoupe(canvas, targetSx, targetSy)
                }
            }
        }

        private fun drawLoupe(canvas: Canvas, sx: Float, sy: Float) {
            val radius = 56f * dp
            val margin = 12f * dp
            val preferAbove = sy - radius - 34f * dp >= margin
            val centerY = if (preferAbove) sy - radius - 28f * dp
            else (sy + radius + 28f * dp).coerceAtMost(height - radius - margin)
            val centerX = sx.coerceIn(radius + margin, (width - radius - margin).coerceAtLeast(radius + margin))

            loupeDstRect.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius)
            canvas.drawCircle(centerX, centerY + 3f * dp, radius + 2f * dp, loupeShadowPaint)

            val save = canvas.save()
            loupeClipPath.reset()
            loupeClipPath.addCircle(centerX, centerY, radius, Path.Direction.CW)
            canvas.clipPath(loupeClipPath)
            canvas.drawColor(AndroidColor.rgb(18, 16, 30))
            val bmp = loupeBitmap
            if (bmp != null && !bmp.isRecycled) {
                canvas.drawBitmap(bmp, null, loupeDstRect, loupeBitmapPaint)
            }
            val arm = 8f * dp
            canvas.drawLine(centerX - arm, centerY, centerX + arm, centerY, loupeCrossPaint)
            canvas.drawLine(centerX, centerY - arm, centerX, centerY + arm, loupeCrossPaint)
            canvas.restoreToCount(save)
            canvas.drawCircle(centerX, centerY, radius, loupeRingPaint)
        }
    }

    init {
        setBackgroundColor(AndroidColor.BLACK)
        clipChildren = true
        clipToPadding = true
        addView(textureView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        addView(overlayView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setVideoSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (videoWidth == w && videoHeight == h && baseWidth > 0) return
        videoWidth = w
        videoHeight = h
        updateSurfaceLayout()
    }

    fun setKeyboardInset(bottomInsetPx: Int) {
        val clamped = bottomInsetPx.coerceAtLeast(0)
        if (keyboardInsetPx == clamped) return
        keyboardInsetPx = clamped
        if (keyboardInsetPx == 0 && zoomFactor <= 1.01f) {
            panY = 0f
        } else if (keyboardInsetPx > 0) {
            val sy = videoBounds.top + cursorNy * videoBounds.height()
            val safeBottom = (height - keyboardInsetPx - 28f * resources.displayMetrics.density)
                .coerceAtLeast(height * 0.22f)
            if (sy > safeBottom) panY -= (sy - safeBottom)
        }
        applyTransform()
    }

    /** Focal-point zoom clamped strictly to 50%..400% (`0.50f..4.0f`). */
    fun setZoomAround(targetFactor: Float, focusX: Float, focusY: Float) {
        val clamped = targetFactor.coerceIn(0.50f, 4.0f)
        if (abs(clamped - zoomFactor) < 0.004f) return
        val ratio = clamped / zoomFactor
        val cx = width * 0.5f
        val cy = height * 0.5f
        if (clamped <= 1.01f && keyboardInsetPx <= 0) {
            panX = 0f
            panY = 0f
        } else {
            panX = (focusX - cx) - ((focusX - cx) - panX) * ratio
            panY = (focusY - cy) - ((focusY - cy) - panY) * ratio
        }
        zoomFactor = clamped
        applyTransform()
        onZoomChanged((zoomFactor * 100f).roundToInt())
    }

    fun animateZoomAround(targetFactor: Float, focusX: Float, focusY: Float, durationMs: Long = 210L) {
        val clamped = targetFactor.coerceIn(0.50f, 4.0f)
        stopFling()
        if (width <= 0 || height <= 0 || abs(clamped - zoomFactor) < 0.01f) {
            setZoomAround(clamped, focusX, focusY)
            return
        }
        val startZoom = zoomFactor
        val startPanX = panX
        val startPanY = panY
        val cx = width * 0.5f
        val cy = height * 0.5f
        val endPanX: Float
        val endPanY: Float
        if (clamped <= 1.01f && keyboardInsetPx <= 0) {
            endPanX = 0f
            endPanY = 0f
        } else {
            val ratio = clamped / startZoom
            val anchoredX = (focusX - cx) - ((focusX - cx) - startPanX) * ratio
            val anchoredY = (focusY - cy) - ((focusY - cy) - startPanY) * ratio
            endPanX = anchoredX + (cx - focusX) * 0.55f
            endPanY = anchoredY + (cy - focusY) * 0.55f
        }
        zoomAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                zoomFactor = startZoom + (clamped - startZoom) * t
                panX = startPanX + (endPanX - startPanX) * t
                panY = startPanY + (endPanY - startPanY) * t
                applyTransform()
                onZoomChanged((zoomFactor * 100f).roundToInt())
            }
            start()
        }
    }

    fun cycleShrinkPreset(): Int {
        val next = when {
            zoomFactor > 0.92f -> 0.80f
            zoomFactor > 0.70f -> 0.60f
            else -> 1.0f
        }
        animateZoomAround(next, width * 0.5f, height * 0.5f)
        return (next * 100f).roundToInt()
    }

    fun zoomBy(delta: Float) = animateZoomAround(zoomFactor + delta, width * 0.5f, height * 0.5f, 160L)

    fun resetFit() {
        stopFling()
        zoomFactor = 1f
        panX = 0f
        panY = 0f
        applyTransform()
        onZoomChanged(100)
    }

    fun sendRightClickAtCursor() {
        if (trackpadMode) {
            onMouseButtonRel("right", true)
            onMouseButtonRel("right", false)
        } else {
            onMouseButtonAbs("right", true, cursorNx.toDouble(), cursorNy.toDouble())
            onMouseButtonAbs("right", false, cursorNx.toDouble(), cursorNy.toDouble())
        }
        triggerRippleAtCursor(isRight = true)
    }

    fun sendDoubleClick() {
        fun clickOnce() {
            if (trackpadMode) {
                onMouseButtonRel("left", true)
                onMouseButtonRel("left", false)
            } else {
                onMouseButtonAbs("left", true, cursorNx.toDouble(), cursorNy.toDouble())
                onMouseButtonAbs("left", false, cursorNx.toDouble(), cursorNy.toDouble())
            }
            triggerRippleAtCursor(isRight = false)
        }
        clickOnce()
        postDelayed({ clickOnce() }, 65L)
    }

    fun setVirtualLeftHold(down: Boolean) {
        if (down && !virtualLeftHeld) {
            virtualLeftHeld = true
            onMouseButtonRel("left", true)
            triggerRippleAtCursor(isRight = false)
        } else if (!down && virtualLeftHeld) {
            virtualLeftHeld = false
            onMouseButtonRel("left", false)
        }
    }

    fun toggleDragLock(): Boolean {
        dragLocked = !dragLocked
        if (trackpadMode) {
            onMouseButtonRel("left", dragLocked)
        } else {
            onMouseButtonAbs("left", dragLocked, cursorNx.toDouble(), cursorNy.toDouble())
        }
        return dragLocked
    }

    fun sendWheelDelta(dyPx: Float) {
        wheelStripAccum += dyPx
        val step = 16f * resources.displayMetrics.density
        val ticks = (abs(wheelStripAccum) / step).toInt().coerceAtMost(4)
        if (ticks > 0) {
            val up = wheelStripAccum > 0f
            wheelStripAccum -= (if (up) 1f else -1f) * ticks * step
            onMouseWheel(0, if (up) 120 * ticks else -120 * ticks)
        }
    }

    /** Captures full-resolution PNG frame directly from the GPU-backed `TextureView`. */
    fun captureScreenshot(onResult: (Bitmap?) -> Unit) {
        if (!surfaceReadyFlag || !textureView.isAvailable || textureView.width <= 0 || textureView.height <= 0) {
            onResult(null)
            return
        }
        val capW = videoWidth.coerceIn(640, 1920)
        val capH = videoHeight.coerceIn(360, 1080)
        val bmp = try {
            textureView.getBitmap(capW, capH)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        }
        onResult(bmp)
    }

    fun release() {
        stopFling()
        cancelTouch()
        loupeBitmap?.recycle()
        loupeBitmap = null
        activeSurface?.release()
        activeSurface = null
    }

    private fun requestLoupePixelCopy(sx: Float, sy: Float) {
        val now = SystemClock.uptimeMillis()
        if (!surfaceReadyFlag || !textureView.isAvailable || now - lastLoupeCopyAt < 40L) return
        val tw = textureView.width
        val th = textureView.height
        if (tw < 16 || th < 16 || videoBounds.isEmpty) return
        lastLoupeCopyAt = now

        val nx = ((sx - videoBounds.left) / videoBounds.width()).coerceIn(0f, 1f)
        val ny = ((sy - videoBounds.top) / videoBounds.height()).coerceIn(0f, 1f)

        val sampleW = tw.coerceAtMost(960)
        val sampleH = th.coerceAtMost(540)
        val snap = try {
            textureView.getBitmap(sampleW, sampleH)
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val cx = (nx * snap.width).roundToInt()
            val cy = (ny * snap.height).roundToInt()
            val dp = resources.displayMetrics.density
            val loupeRadiusPx = 56f * dp
            val mag = 2.6f
            val srcHalfW = ((loupeRadiusPx / mag) * (snap.width / videoBounds.width())).roundToInt()
                .coerceIn(20, (snap.width / 2).coerceAtLeast(20))
            val srcHalfH = ((loupeRadiusPx / mag) * (snap.height / videoBounds.height())).roundToInt()
                .coerceIn(20, (snap.height / 2).coerceAtLeast(20))
            val left = (cx - srcHalfW).coerceIn(0, (snap.width - 2).coerceAtLeast(0))
            val top = (cy - srcHalfH).coerceIn(0, (snap.height - 2).coerceAtLeast(0))
            val cropW = (srcHalfW * 2).coerceAtMost(snap.width - left).coerceAtLeast(2)
            val cropH = (srcHalfH * 2).coerceAtMost(snap.height - top).coerceAtLeast(2)
            val cropped = Bitmap.createBitmap(snap, left, top, cropW, cropH)
            val old = loupeBitmap
            loupeBitmap = cropped
            old?.recycle()
        } catch (_: Throwable) {
            // Keep previous loupe frame on transient allocation failure.
        } finally {
            snap.recycle()
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) {
            updateSurfaceLayout()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        stopFling()
        cancelTouch()
        updateSurfaceLayout()
    }

    private fun updateSurfaceLayout() {
        if (width <= 0 || height <= 0 || videoWidth <= 0 || videoHeight <= 0) return
        val geom = StreamViewportMath.computeGeometry(
            containerW = width,
            containerH = height,
            videoW = videoWidth,
            videoH = videoHeight,
            zoomFactor = zoomFactor,
            panX = panX,
            panY = panY,
            keyboardInsetPx = keyboardInsetPx,
            fillScreen = fillScreen
        )
        baseWidth = geom.baseWidth
        baseHeight = geom.baseHeight
        applyTransform()
    }

    private fun applyTransform() {
        if (width <= 0 || height <= 0) return
        val geom = StreamViewportMath.computeGeometry(
            containerW = width,
            containerH = height,
            videoW = videoWidth,
            videoH = videoHeight,
            zoomFactor = zoomFactor,
            panX = panX,
            panY = panY,
            keyboardInsetPx = keyboardInsetPx,
            fillScreen = fillScreen
        )
        baseWidth = geom.baseWidth
        baseHeight = geom.baseHeight
        panX = geom.clampedPanX
        panY = geom.clampedPanY
        videoBounds.set(geom.left, geom.top, geom.right, geom.bottom)

        // Apply exact GPU texture transform onto the MATCH_PARENT TextureView:
        // Zero View.scaleX/scaleY/pivot/layoutParams drift!
        val params = StreamViewportMath.computeTextureTransformParams(width, height, geom)
        textureMatrix.reset()
        textureMatrix.setScale(params[0], params[1])
        textureMatrix.postTranslate(params[2], params[3])
        textureView.setTransform(textureMatrix)
        textureView.invalidate()
        overlayView.invalidate()
    }

    private fun autoPanForCursor() {
        if (zoomFactor <= 1.03f || width <= 0 || height <= 0 || videoBounds.isEmpty) return
        val sx = videoBounds.left + cursorNx * videoBounds.width()
        val sy = videoBounds.top + cursorNy * videoBounds.height()
        val marginX = width * 0.16f
        val visibleBottom = (height - keyboardInsetPx).coerceAtLeast(height / 3)
        val marginY = visibleBottom * 0.16f
        var changed = false
        if (sx < marginX) { panX += (marginX - sx); changed = true }
        else if (sx > width - marginX) { panX -= (sx - (width - marginX)); changed = true }
        if (sy < marginY) { panY += (marginY - sy); changed = true }
        else if (sy > visibleBottom - marginY) { panY -= (sy - (visibleBottom - marginY)); changed = true }
        if (changed) applyTransform()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val dx = scroller.currX - lastFlingX
            val dy = scroller.currY - lastFlingY
            lastFlingX = scroller.currX
            lastFlingY = scroller.currY
            panX += dx
            panY += dy
            applyTransform()
            postInvalidateOnAnimation()
        }
    }

    private fun screenToNormalized(sx: Float, sy: Float): Pair<Double, Double>? {
        if (videoBounds.isEmpty || !videoBounds.contains(sx, sy)) return null
        val nx = ((sx - videoBounds.left) / videoBounds.width()).toDouble().coerceIn(0.0, 1.0)
        val ny = ((sy - videoBounds.top) / videoBounds.height()).toDouble().coerceIn(0.0, 1.0)
        return nx to ny
    }

    private fun triggerRipple(sx: Float, sy: Float, isRight: Boolean) {
        rippleX = sx
        rippleY = sy
        rippleRight = isRight
        rippleAt = SystemClock.uptimeMillis()
        overlayView.postInvalidateOnAnimation()
    }

    private fun triggerRippleAtCursor(isRight: Boolean) {
        if (videoBounds.isEmpty) return
        val sx = videoBounds.left + cursorNx * videoBounds.width()
        val sy = videoBounds.top + cursorNy * videoBounds.height()
        triggerRipple(sx, sy, isRight)
    }

    private fun stopFling() {
        if (!scroller.isFinished) scroller.forceFinished(true)
        zoomAnimator?.cancel()
        zoomAnimator = null
    }

    private fun cancelTouch() {
        removeCallbacks(longPressRunnable)
        velocityTracker?.recycle()
        velocityTracker = null
        val releaseDrag = dragging
        dragging = false
        longPressFired = false
        activePointerId = -1
        loupeTouchActive = false
        if (releaseDrag) {
            if (trackpadMode) onMouseButtonRel("left", false)
            else onMouseButtonAbs("left", false, cursorNx.toDouble(), cursorNy.toDouble())
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (videoBounds.isEmpty) return false
        scaleDetector.onTouchEvent(event)

        if (event.pointerCount >= 2) {
            handleMultiTouch(event)
            return true
        }
        if (twoFingerActive) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                twoFingerActive = false
            }
            return true
        }
        if (pinching) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                val x = event.x
                val y = event.y
                if (spotZoomPickMode) {
                    spotZoomPickMode = false
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    animateZoomAround(2.4f, x, y, 220L)
                    return true
                }
                activePointerId = event.getPointerId(0)
                pressedAt = event.eventTime
                startX = x
                startY = y
                prevX = x
                prevY = y
                moved = false
                longPressFired = false
                scrollAccumY = 0f
                relAccumX = 0f
                relAccumY = 0f
                secondTap = lastTapAt > 0 && (event.eventTime - lastTapAt <= 280L) &&
                    hypot(x - lastTapX, y - lastTapY) <= touchSlop * 2.5f

                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }

                if (loupeEnabled && !trackpadMode) {
                    loupeTouchActive = true
                    loupeTouchX = x
                    loupeTouchY = y
                    overlayView.invalidate()
                }
                if (!secondTap) {
                    postDelayed(longPressRunnable, 360L)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return true
                val x = event.getX(idx)
                val y = event.getY(idx)
                val dx = x - prevX
                val dy = y - prevY
                prevX = x
                prevY = y
                velocityTracker?.addMovement(event)

                if (loupeEnabled && !trackpadMode) {
                    loupeTouchActive = true
                    loupeTouchX = x
                    loupeTouchY = y
                    overlayView.invalidate()
                }

                if (!moved && hypot(x - startX, y - startY) > touchSlop) {
                    moved = true
                    removeCallbacks(longPressRunnable)
                    if (secondTap && !trackpadMode) {
                        val pos = screenToNormalized(startX, startY)
                        if (pos != null) {
                            dragging = true
                            cursorNx = pos.first.toFloat()
                            cursorNy = pos.second.toFloat()
                            onMouseButtonAbs("left", true, pos.first, pos.second)
                        }
                    }
                }
                if (!moved || longPressFired) return true

                if (trackpadMode) {
                    // Relative trackpad delta mapped to remote pixels with sensitivity multiplier
                    val scaleX = videoWidth / videoBounds.width().coerceAtLeast(1f)
                    val scaleY = videoHeight / videoBounds.height().coerceAtLeast(1f)
                    relAccumX += dx * scaleX * cursorSensitivity
                    relAccumY += dy * scaleY * cursorSensitivity
                    val sendDx = relAccumX.toInt()
                    val sendDy = relAccumY.toInt()
                    if (sendDx != 0 || sendDy != 0) {
                        relAccumX -= sendDx
                        relAccumY -= sendDy
                        cursorNx = (cursorNx + sendDx.toFloat() / videoWidth.coerceAtLeast(1)).coerceIn(0f, 1f)
                        cursorNy = (cursorNy + sendDy.toFloat() / videoHeight.coerceAtLeast(1)).coerceIn(0f, 1f)
                        onMouseMoveRel(sendDx, sendDy)
                        autoPanForCursor()
                        overlayView.invalidate()
                    }
                } else if (dragging || dragLocked) {
                    val pos = screenToNormalized(x, y)
                    if (pos != null) {
                        cursorNx = pos.first.toFloat()
                        cursorNy = pos.second.toFloat()
                        onMouseMoveAbs(pos.first, pos.second)
                    }
                } else if (zoomFactor > 1.03f) {
                    panX += dx
                    panY += dy
                    applyTransform()
                } else {
                    scrollAccumY += dy
                    val steps = (abs(scrollAccumY) / scrollStepPx).toInt().coerceAtMost(4)
                    if (steps > 0) {
                        val up = scrollAccumY > 0f
                        scrollAccumY -= (if (up) 1f else -1f) * steps * scrollStepPx
                        onMouseWheel(0, if (up) 120 * steps else -120 * steps)
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                loupeTouchActive = false
                val idx = event.findPointerIndex(activePointerId)
                val x = if (idx >= 0) event.getX(idx) else prevX
                val y = if (idx >= 0) event.getY(idx) else prevY

                if (dragging) {
                    dragging = false
                    val pos = screenToNormalized(x, y)
                    val nx = pos?.first ?: cursorNx.toDouble()
                    val ny = pos?.second ?: cursorNy.toDouble()
                    onMouseButtonAbs("left", false, nx, ny)
                } else if (!moved && !longPressFired) {
                    if (trackpadMode) {
                        onMouseButtonRel("left", true)
                        onMouseButtonRel("left", false)
                        triggerRippleAtCursor(isRight = false)
                    } else {
                        val clickX = if (secondTap) lastTapX else x
                        val clickY = if (secondTap) lastTapY else y
                        val pos = screenToNormalized(clickX, clickY)
                        if (pos != null) {
                            cursorNx = pos.first.toFloat()
                            cursorNy = pos.second.toFloat()
                            onMouseMoveAbs(pos.first, pos.second)
                            onMouseButtonAbs("left", true, pos.first, pos.second)
                            onMouseButtonAbs("left", false, pos.first, pos.second)
                            triggerRipple(clickX, clickY, isRight = false)
                        }
                    }
                    lastTapAt = event.eventTime
                    lastTapX = x
                    lastTapY = y
                } else if (!trackpadMode && zoomFactor > 1.03f && moved && !dragLocked) {
                    velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    val vy = velocityTracker?.yVelocity ?: 0f
                    if (abs(vx) >= minFlingVelocity || abs(vy) >= minFlingVelocity) {
                        lastFlingX = 0
                        lastFlingY = 0
                        scroller.fling(0, 0, vx.roundToInt(), vy.roundToInt(), -4000, 4000, -4000, 4000)
                        postInvalidateOnAnimation()
                    }
                }

                velocityTracker?.recycle()
                velocityTracker = null
                activePointerId = -1
                overlayView.invalidate()
            }

            MotionEvent.ACTION_CANCEL -> cancelTouch()
        }
        return true
    }

    private fun handleMultiTouch(event: MotionEvent) {
        removeCallbacks(longPressRunnable)
        loupeTouchActive = false
        val midY = (event.getY(0) + event.getY(1)) * 0.5f
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!twoFingerActive) {
                    cancelTouch()
                    twoFingerActive = true
                    twoFingerDownAt = event.eventTime
                    twoFingerMoved = false
                    twoFingerPrevY = midY
                    twoFingerScrollAccum = 0f
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pinching && twoFingerActive) {
                    val dy = midY - twoFingerPrevY
                    twoFingerPrevY = midY
                    if (abs(dy) > 2f) twoFingerMoved = true
                    twoFingerScrollAccum += dy
                    val steps = (abs(twoFingerScrollAccum) / scrollStepPx).toInt().coerceAtMost(4)
                    if (steps > 0) {
                        val up = twoFingerScrollAccum > 0f
                        twoFingerScrollAccum -= (if (up) 1f else -1f) * steps * scrollStepPx
                        onMouseWheel(0, if (up) 120 * steps else -120 * steps)
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (twoFingerActive && !twoFingerMoved && !pinching && (event.eventTime - twoFingerDownAt) <= 280L) {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    if (trackpadMode) {
                        sendRightClickAtCursor()
                    } else {
                        val midX = (event.getX(0) + event.getX(1)) * 0.5f
                        val pos = screenToNormalized(midX, midY)
                        if (pos != null) {
                            onMouseButtonAbs("right", true, pos.first, pos.second)
                            onMouseButtonAbs("right", false, pos.first, pos.second)
                            triggerRipple(midX, midY, isRight = true)
                        }
                    }
                }
            }
        }
    }
}
