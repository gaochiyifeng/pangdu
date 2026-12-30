package cn.pocket.assistant.voice

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.*
import androidx.compose.runtime.*
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import cn.pocket.assistant.*
import cn.pocket.assistant.device.PhoneAccessibilityService
import kotlinx.coroutines.*
import org.json.JSONObject
import org.vosk.Model
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

object VoiceState {
    var recognizerReady by mutableStateOf(false)
    var calibrating by mutableStateOf(false)
    var calibrationText by mutableStateOf("")
    var calibrationResult by mutableStateOf("")
    var lastHeardAt by mutableStateOf(0L)
    var active by mutableStateOf(false)
    var callActive by mutableStateOf(false)
    var awaitingCommand by mutableStateOf(false)
    var listeningPaused by mutableStateOf(false)
    var speaker by mutableStateOf(true)
    var audioRoute by mutableStateOf("系统默认音频设备")
    var echoCancellation by mutableStateOf(false)
    var text by mutableStateOf("")
    var status by mutableStateOf("语音未开启")
}

/** Local STT + the selected text model + system speech. Each service instance owns only its tasks. */
class VoiceService : Service() {
    private val sessionId = UUID.randomUUID().toString()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val epoch = VoiceRecognitionEpoch()
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private var audio: VoiceAudioLoop? = null
    private var initializing = false
    private var request: VoiceRequest? = null
    private val continuous get() = request?.continuous == true
    @Volatile private var shuttingDown = false
    @Volatile private var foregroundStarted = false
    @Volatile private var paused = false
    @Volatile private var focusBlocked = false
    @Volatile private var focusHeld = false
    private var focusRequest: AudioFocusRequest? = null
    private var focusGeneration = 0L
    private var ownsAudioMode = false
    private var previousAudioMode: Int? = null
    private var previousCommunicationDevice: AudioDeviceInfo? = null
    private var modeListenerRegistered = false
    private var routeListenerRegistered = false
    private var awaitingUntil = 0L
    private var calibrationUntil = 0L
    private var partialInterrupt: String? = null
    private var partialInterruptCount = 0
    private var lastInterruptAt = 0L
    private var lastReceivedEpoch = -1L
    private var observedApproval: String? = null
    private var observedBusy = false
    private var voiceNotice: String? = null
    private var terminalStatus: String? = null
    private lateinit var preferences: AppPreferences
    private lateinit var wake: WakeDetector
    private val engine get() = (application as PangduApplication).assistant
    private val playbackStarted: () -> Unit = {
        // This atomic fence is immediate, even if a future TTS implementation calls off-main.
        invalidateRecognition()
        main.post { if (!shuttingDown) { voiceNotice = null; updateStatus(listeningStatus()) } }
    }
    private val playbackFailed: (String) -> Unit = { message ->
        invalidateRecognition()
        main.post { if (!shuttingDown) { voiceNotice = message; updateStatus(listeningStatus()) } }
    }
    private val modeChanged = AudioManager.OnModeChangedListener { mode ->
        if (!shuttingDown && mode != AudioManager.MODE_NORMAL && !(ownsAudioMode && mode == AudioManager.MODE_IN_COMMUNICATION))
            closeSession("系统电话或其他通话正在使用音频，本次语音已关闭")
    }
    private val routeChanged = AudioManager.OnCommunicationDeviceChangedListener { device ->
        if (!shuttingDown && VoiceState.callActive) { updateActualRoute(device); updateStatus(listeningStatus()) }
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate(); preferences = AppPreferences(this)
        wake = WakeDetector({ preferences.wakeName }, aliases = { PersonalizationPreferences(this).wakeAliases })
        instance = this
        SpeechOutput.onPlaybackStarted = playbackStarted
        SpeechOutput.onPlaybackFailed = playbackFailed
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "语音通话与唤醒", NotificationManager.IMPORTANCE_LOW))
        runCatching { audioManager.addOnModeChangedListener(mainExecutor, modeChanged); modeListenerRegistered = true }
        runCatching { audioManager.addOnCommunicationDeviceChangedListener(mainExecutor, routeChanged); routeListenerRegistered = true }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { closeSession("语音已关闭"); return START_NOT_STICKY }
        if (intent?.action == INTERRUPT) {
            interrupt()
            if (!foregroundStarted) stopSelf()
            return START_NOT_STICKY
        }
        if (shuttingDown) return START_NOT_STICKY
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            closeSession("请先授权麦克风"); return START_NOT_STICKY
        }
        if (systemAudioBusy()) { closeSession("系统电话或其他通话占用音频，请先结束通话"); return START_NOT_STICKY }
        val mode = when (intent?.action) {
            CALL -> VoiceMode.CALL
            WAKE -> VoiceMode.WAKE
            LISTEN -> VoiceMode.LISTEN
            CALIBRATE -> VoiceMode.CALIBRATE
            else -> { if (!foregroundStarted) stopSelf(); return START_NOT_STICKY }
        }
        if (request?.canSwitchTo(mode, engine.voiceBusy(sessionId)) == false) {
            voiceNotice = "当前通话、校准或语音任务尚未结束，请结束后再切换模式"
            updateStatus(listeningStatus())
            return START_NOT_STICKY
        }
        invalidateRecognition()
        if (request != null) abandonFocus(clearBlock = true)
        if (mode != VoiceMode.WAKE || request != null) SpeechOutput.stop()
        request = VoiceRequest(mode, engine.inputTarget(), preferences.autoSendVoice)
        paused = false; focusBlocked = false; voiceNotice = null
        VoiceState.text = ""
        VoiceState.calibrating = mode == VoiceMode.CALIBRATE
        VoiceState.callActive = mode == VoiceMode.CALL
        VoiceState.awaitingCommand = mode == VoiceMode.LISTEN
        awaitingUntil = if (VoiceState.awaitingCommand) SystemClock.elapsedRealtime() + 30_000 else 0L
        if (VoiceState.calibrating) {
            VoiceState.calibrationText = ""; VoiceState.calibrationResult = "请连续叫两声唤醒词；校准期间不会提交任务。"
            calibrationUntil = SystemClock.elapsedRealtime() + 25_000
        }
        try {
            startForeground(ID, notification("正在准备本地中文语音…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            foregroundStarted = true
        } catch (_: Exception) { closeSession("请从应用界面开启语音服务"); return START_NOT_STICKY }
        VoiceState.active = true
        if ((VoiceState.callActive || VoiceState.awaitingCommand || VoiceState.calibrating) && !requestFocus()) {
            closeSession("系统未授予语音音频焦点，请稍后重新开启"); return START_NOT_STICKY
        }
        if (VoiceState.callActive && !applySpeaker(VoiceState.speaker)) {
            // A route rejection is displayed truthfully; a valid system-selected route may still work.
            if (systemAudioBusy()) { closeSession("系统电话占用音频，请先结束电话"); return START_NOT_STICKY }
        }
        VoiceState.listeningPaused = paused || focusBlocked
        if (audio == null && !initializing) initialize() else updateStatus(listeningStatus())
        return START_NOT_STICKY
    }

    private fun currentMode(): VoiceAudioLoop.Mode = when {
        paused || focusBlocked || shuttingDown -> VoiceAudioLoop.Mode.PAUSED
        SpeechOutput.suppressRecognition -> if (preferences.voiceInterruption) VoiceAudioLoop.Mode.INTERRUPT_ONLY else VoiceAudioLoop.Mode.PAUSED
        else -> VoiceAudioLoop.Mode.NORMAL
    }
    private fun listeningStatus(): String {
        val base = when {
            focusBlocked -> "其他应用正在使用音频，聆听已暂停"
            paused -> "聆听已暂停"
            VoiceState.calibrating -> "正在校准唤醒词 · 只识别，不执行"
            VoiceState.callActive -> if (SpeechOutput.playing.value) "正在说话，可说“停一下”" else if (engine.voiceBusy(sessionId)) "正在处理，可说“停止任务”" else "通话中，请说话"
            continuous && !VoiceState.awaitingCommand -> "双呼 ${preferences.wakeName} 唤醒"
            else -> "请说出你的指令"
        }
        return listOfNotNull(base, if (VoiceState.callActive) VoiceState.audioRoute else null, voiceNotice).joinToString(" · ")
    }

    private fun initialize() {
        initializing = true; updateStatus("首次正在准备离线中文模型…")
        scope.launch {
            var pendingLoop: VoiceAudioLoop? = null
            var pendingModel: Model? = null
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val base = File(noBackupFilesDir, "voice-model")
                    val root = File(base, "vosk-model-small-cn-0.22")
                    val complete = File(base, ".ready")
                    if (!complete.exists()) {
                        base.mkdirs()
                        val bundled: InputStream? = runCatching { assets.open("voice/vosk-model-small-cn-0.22.zip") }.getOrNull()
                        val downloadedZip: File? = if (bundled == null) {
                            updateStatus("正在按需下载离线中文语音包（41MB，仅首次）…")
                            val tmp = File(base, "vosk-model-download.zip.tmp")
                            val conn = (URL("https://portal.example.com/models/vosk-model-small-cn-0.22.zip").openConnection() as HttpURLConnection).apply {
                                connectTimeout = 15_000
                                readTimeout = 60_000
                                setRequestProperty("User-Agent", "PangduAndroid/0.014")
                            }
                            try {
                                require(conn.responseCode == 200) { "下载离线语音包失败（HTTP ${conn.responseCode}）" }
                                val md = MessageDigest.getInstance("SHA-256")
                                val totalLen = conn.contentLengthLong.coerceAtLeast(1L)
                                var readSum = 0L
                                var lastPct = -1
                                conn.inputStream.use { inp ->
                                    FileOutputStream(tmp).use { out ->
                                        val buf = ByteArray(32768)
                                        var r = inp.read(buf)
                                        while (r > 0) {
                                            ensureActive()
                                            md.update(buf, 0, r)
                                            out.write(buf, 0, r)
                                            readSum += r
                                            val pct = ((readSum * 100) / totalLen).toInt().coerceIn(0, 100)
                                            if (pct != lastPct && pct % 10 == 0) {
                                                lastPct = pct
                                                updateStatus("正在下载离线中文语音包 $pct%…")
                                            }
                                            r = inp.read(buf)
                                        }
                                    }
                                }
                                val actualSha = md.digest().joinToString("") { "%02x".format(it) }
                                require(actualSha == "3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba") {
                                    "离线语音包校验失败，请重试"
                                }
                            } catch (e: Exception) {
                                tmp.delete()
                                throw e
                            } finally {
                                conn.disconnect()
                            }
                            updateStatus("正在解压离线中文语音包…")
                            tmp
                        } else null
                        try {
                            ZipInputStream(bundled ?: FileInputStream(checkNotNull(downloadedZip))).use { zip ->
                                var entry = zip.nextEntry; var total = 0L
                                while (entry != null) {
                                    ensureActive()
                                    val out = File(base, entry.name).canonicalFile
                                    require(out.path.startsWith(base.canonicalPath + File.separator))
                                    if (entry.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { stream ->
                                        val buffer = ByteArray(16384); var n = zip.read(buffer)
                                        while (n > 0) { ensureActive(); total += n; require(total < 250_000_000); stream.write(buffer, 0, n); n = zip.read(buffer) }
                                    } }
                                    zip.closeEntry(); entry = zip.nextEntry
                                }
                            }
                        } finally {
                            downloadedZip?.delete()
                        }
                        require(File(root, "am/final.mdl").isFile); complete.writeText("cn-0.22")
                    }
                    val model = Model(root.path).also { pendingModel = it }
                    VoiceAudioLoop(model, epoch, mode = ::currentMode,
                        result = { recognition -> main.post { receive(recognition) } },
                        failure = { main.post { if (!shuttingDown) closeSession("麦克风录音中断，请检查权限后重新开启") } })
                        .also { pendingLoop = it; pendingModel = null }
                }
                ensureActive()
                if (shuttingDown) return@launch
                audio = loaded; pendingLoop = null; VoiceState.echoCancellation = loaded.hasEchoCancellation
                loaded.start()
                VoiceState.recognizerReady = true
                if (VoiceState.calibrating) calibrationUntil = SystemClock.elapsedRealtime() + 25_000
                if (VoiceState.awaitingCommand) awaitingUntil = SystemClock.elapsedRealtime() + 30_000
                updateStatus(listeningStatus())
                scope.launch {
                    while (isActive) {
                        delay(250)
                        if (shuttingDown || syncInputTarget()) continue
                        syncApprovalEpoch()
                        if (VoiceState.calibrating && SystemClock.elapsedRealtime() > calibrationUntil) {
                            VoiceState.calibrationResult = if (VoiceState.calibrationText.isBlank()) "未听到完整语音，请检查麦克风、环境声音后重试。" else "听到了语音，但未识别出双呼。可将识别出来的同音词添加为别名后重试。"
                            closeSession("唤醒校准结束"); continue
                        }
                        if (observedBusy != engine.voiceBusy(sessionId)) { observedBusy = engine.voiceBusy(sessionId); invalidateRecognition() }
                        if (VoiceState.awaitingCommand && SystemClock.elapsedRealtime() > awaitingUntil) finishListening()
                        if (!continuous && !VoiceState.calibrating && !VoiceState.awaitingCommand && !engine.voiceBusy(sessionId) && !SpeechOutput.playing.value) closeSession("语音已关闭")
                        else if (!initializing && !shuttingDown) {
                            if (continuous && !VoiceState.callActive && !VoiceState.awaitingCommand && !engine.voiceBusy(sessionId) && !SpeechOutput.suppressRecognition && focusHeld)
                                abandonFocus(clearBlock = true)
                            updateStatus(listeningStatus())
                        }
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { if (!shuttingDown) closeSession("离线语音启动失败，请检查麦克风占用或使用系统语音") }
            finally {
                pendingLoop?.close()
                val unownedModel = pendingModel
                if (unownedModel != null) withContext(NonCancellable + Dispatchers.IO) { runCatching { unownedModel.close() } }
                initializing = false
            }
        }
    }

    private fun receive(recognition: VoiceRecognition) {
        if (shuttingDown || paused || focusBlocked || !epoch.matches(recognition.epoch) || recognition.mode != currentMode()) return
        if (syncInputTarget() || syncApprovalEpoch()) return
        if (lastReceivedEpoch != recognition.epoch) { partialInterrupt = null; partialInterruptCount = 0; lastReceivedEpoch = recognition.epoch }
        val text = runCatching { JSONObject(recognition.json).optString(if (recognition.partial) "partial" else "text").replace(" ", "").trim() }.getOrDefault("")
        if (text.isBlank()) { partialInterrupt = null; partialInterruptCount = 0; return }
        VoiceState.lastHeardAt = System.currentTimeMillis()
        if (VoiceState.calibrating) {
            if (!recognition.partial) {
                VoiceState.calibrationText = (VoiceState.calibrationText + " " + text).trim().takeLast(200)
                if (wake.accept(text, SystemClock.elapsedRealtime()) != null) {
                    VoiceState.calibrationResult = "双呼已识别成功。测试没有发送任务；可开启双呼唤醒开始使用。"
                    closeSession("唤醒校准通过")
                }
            }
            return
        }
        val interruption = (listOf(preferences.wakeName, PersonalizationPreferences(this).name) + PersonalizationPreferences(this).wakeAliases)
            .firstNotNullOfOrNull { VoiceCommands.recognizedInterrupt(text, it, recognition.partial) }
        if (interruption != null) {
            if (partialInterrupt == text) partialInterruptCount++ else { partialInterrupt = text; partialInterruptCount = 1 }
            val now = SystemClock.elapsedRealtime()
            if ((!recognition.partial || partialInterruptCount >= 2) && now - lastInterruptAt > 1200) {
                lastInterruptAt = now; invalidateRecognition()
                if (interruption == VoiceInterrupt.TASK) engine.stopVoiceTask(sessionId)
                SpeechOutput.stop(); VoiceState.text = ""; updateStatus(if (VoiceState.callActive) "已打断本次语音任务或播报，可以继续说" else listeningStatus())
            }
            return
        }
        partialInterrupt = null; partialInterruptCount = 0
        if (recognition.mode != VoiceAudioLoop.Mode.NORMAL || SpeechOutput.suppressRecognition) return
        if (recognition.partial) { if (VoiceState.awaitingCommand || VoiceState.callActive && !engine.voiceBusy(sessionId)) VoiceState.text = text; return }
        val service = PhoneAccessibilityService.instance
        if (engine.voiceOwnsControl(sessionId) && service?.pendingApprovalText != null) {
            if (text in setOf("允许本次", "同意本次")) { invalidateRecognition(); service.answerPendingApproval(true); return }
            if (text in setOf("取消", "稍后", "不允许", "拒绝")) { invalidateRecognition(); service.answerPendingApproval(false); return }
        }
        if (text in setOf("允许本次", "同意本次")) { invalidateRecognition(); updateStatus("当前没有等待你确认的操作"); return }
        val now = SystemClock.elapsedRealtime()
        if (VoiceState.callActive || VoiceState.awaitingCommand && now < awaitingUntil) { command(text); return }
        if (!continuous) return
        val tail = wake.accept(text, now) ?: return
        if (!requestFocus()) { updateStatus(listeningStatus()); return }
        invalidateRecognition()
        if (tail.isNotBlank()) command(tail) else {
            VoiceState.awaitingCommand = true; awaitingUntil = now + 20_000; VoiceState.text = ""; updateStatus("我在，请说出你的指令")
            SpeechOutput.speak(this, "我在")
        }
    }

    private fun command(text: String) {
        invalidateRecognition(); VoiceState.text = text; VoiceState.awaitingCommand = false
        if (engine.voiceBusy(sessionId)) { updateStatus("任务进行中，可以先打断再说"); return }
        if (!focusHeld && !requestFocus()) { updateStatus(listeningStatus()); return }
        val capture = request ?: return
        when (capture.delivery(engine.inputTarget(), preferences.autoSendVoice)) {
            VoiceDelivery.IGNORE -> { syncInputTarget(); return }
            VoiceDelivery.SUBMIT -> {
                if (!engine.submitVoice(text, sessionId)) { updateStatus("未提交语音任务，请查看聊天中的提示后重试"); return }
                // The first successful send may have created a brand new conversation.
                if (capture.target.conversation == null) request = capture.copy(target = engine.inputTarget())
            }
            VoiceDelivery.DRAFT -> {
                val added = engine.appendDictation(capture.target, text)
                engine.notify(if (added) "已识别语音，可修改后发送。" else "原输入会话已变化，语音没有写入其他会话。")
            }
        }
        observedBusy = engine.voiceBusy(sessionId)
        finishListening()
    }
    private fun finishListening() {
        invalidateRecognition(); VoiceState.awaitingCommand = false
        if (continuous || engine.voiceBusy(sessionId) || SpeechOutput.playing.value) updateStatus(listeningStatus()) else closeSession("语音已关闭")
    }
    private fun invalidateRecognition() {
        epoch.invalidate()
        val reset = { partialInterrupt = null; partialInterruptCount = 0; if (::wake.isInitialized) wake.reset() }
        if (Looper.myLooper() == main.looper) reset() else main.post { if (!shuttingDown) reset() }
    }
    /** Drop queued audio and a partially heard wake word before accepting input for another
     * conversation. A live call or pending action cannot be handed over to a different route. */
    private fun syncInputTarget(): Boolean {
        val capture = request ?: return false
        val current = engine.inputTarget()
        when (capture.targetChange(current, engine.voiceBusy(sessionId))) {
            VoiceTargetChange.NONE -> return false
            VoiceTargetChange.END -> closeSession("会话、模型或控制模式已变化，语音已关闭。请在当前会话重新开启。")
            VoiceTargetChange.REARM_WAKE -> {
                invalidateRecognition()
                VoiceState.text = ""; VoiceState.awaitingCommand = false; awaitingUntil = 0L
                request = capture.copy(target = current)
                if (focusHeld) abandonFocus(clearBlock = true)
                updateStatus("会话或模型已变化，请重新双呼唤醒")
            }
        }
        return true
    }
    private fun syncApprovalEpoch(): Boolean {
        val current = PhoneAccessibilityService.instance?.pendingApprovalText?.takeIf { engine.voiceOwnsControl(sessionId) }
        if (current == observedApproval) return false
        observedApproval = current; invalidateRecognition(); return true
    }

    private fun systemAudioBusy(): Boolean = audioManager.mode != AudioManager.MODE_NORMAL && !(ownsAudioMode && audioManager.mode == AudioManager.MODE_IN_COMMUNICATION)
    private fun requestFocus(): Boolean {
        if (focusHeld) return true
        if (systemAudioBusy()) { focusBlocked = true; VoiceState.listeningPaused = true; voiceNotice = "系统电话或其他通话占用音频"; invalidateRecognition(); return false }
        abandonFocus(clearBlock = false)
        val generation = ++focusGeneration
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(if (VoiceState.callActive) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAcceptsDelayedFocusGain(false).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (generation != focusGeneration || shuttingDown) return@setOnAudioFocusChangeListener
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> { focusHeld = true; focusBlocked = false; VoiceState.listeningPaused = paused; invalidateRecognition(); updateStatus(listeningStatus()) }
                    AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        focusHeld = false; focusBlocked = true; VoiceState.listeningPaused = true
                        invalidateRecognition(); SpeechOutput.stop(); VoiceState.text = ""
                        if (change == AudioManager.AUDIOFOCUS_LOSS) abandonFocus(clearBlock = false)
                        updateStatus(listeningStatus())
                    }
                }
            }, main).build()
        focusRequest = request
        val granted = runCatching { audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }.getOrDefault(false)
        focusHeld = granted; focusBlocked = !granted; VoiceState.listeningPaused = paused || focusBlocked
        if (granted) voiceNotice = null
        invalidateRecognition()
        if (!granted) abandonFocus(clearBlock = false)
        return granted
    }
    private fun abandonFocus(clearBlock: Boolean) {
        focusGeneration++; focusHeld = false
        val previous = focusRequest; focusRequest = null
        if (previous != null) runCatching { audioManager.abandonAudioFocusRequest(previous) }
        if (clearBlock) { focusBlocked = false; VoiceState.listeningPaused = paused }
        invalidateRecognition()
    }
    private fun applySpeaker(wantsSpeaker: Boolean): Boolean {
        if (systemAudioBusy()) { voiceNotice = "系统电话占用音频，未切换设备"; return false }
        return try {
            if (!ownsAudioMode) {
                previousAudioMode = audioManager.mode; previousCommunicationDevice = audioManager.communicationDevice
                ownsAudioMode = true; audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            val kind = if (wantsSpeaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            val device = audioManager.availableCommunicationDevices.firstOrNull { it.type == kind }
            val accepted = device != null && audioManager.setCommunicationDevice(device)
            if (!accepted) voiceNotice = if (device == null) "没有可用的${if (wantsSpeaker) "扬声器" else "听筒"}路由，保留系统设备" else "系统拒绝切换音频设备，保留当前路由"
            else voiceNotice = null
            updateActualRoute(audioManager.communicationDevice)
            invalidateRecognition(); updateStatus(listeningStatus()); accepted
        } catch (_: Exception) { voiceNotice = "音频路由切换失败，使用系统当前设备"; updateActualRoute(audioManager.communicationDevice); updateStatus(listeningStatus()); false }
    }
    private fun updateActualRoute(device: AudioDeviceInfo?) {
        VoiceState.speaker = device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        VoiceState.audioRoute = when (device?.type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "扬声器"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙耳机"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> "有线 / USB 耳机"
            null -> "系统默认音频设备"
            else -> "系统选择的音频设备"
        }
    }
    private fun setPaused(value: Boolean) {
        paused = value; invalidateRecognition(); VoiceState.text = ""
        if (!value && (VoiceState.callActive || VoiceState.awaitingCommand || focusBlocked)) requestFocus()
        VoiceState.listeningPaused = paused || focusBlocked; updateStatus(listeningStatus())
    }
    private fun interrupt() {
        invalidateRecognition(); engine.stopVoiceTask(sessionId); SpeechOutput.stop(); VoiceState.text = ""
        if (!shuttingDown) updateStatus("已打断本次语音任务或播报，可以继续说")
    }
    private fun closeSession(message: String) {
        terminalStatus = message; shuttingDown = true; invalidateRecognition()
        engine.stopVoiceTask(sessionId); SpeechOutput.stop(); VoiceState.status = message
        stopSelf()
    }
    private fun updateStatus(text: String) {
        if (shuttingDown || VoiceState.status == text) return
        VoiceState.status = text
        if (foregroundStarted) getSystemService(NotificationManager::class.java).notify(ID, notification(text))
    }
    private fun notification(text: String): Notification {
        val name = preferences.wakeName
        val open = PendingIntent.getActivity(this, 40, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 41, Intent(this, VoiceService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val interrupt = PendingIntent.getService(this, 42, Intent(this, VoiceService::class.java).setAction(INTERRUPT), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle(if (VoiceState.callActive) "$name · 语音通话" else "$name · 语音")
            .setContentText(text).setContentIntent(open).setOngoing(true).addAction(android.R.drawable.ic_media_pause, "打断", interrupt)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, if (VoiceState.callActive) "挂断" else "关闭麦克风", stop).build()
    }

    override fun onDestroy() {
        shuttingDown = true; invalidateRecognition(); if (instance === this) instance = null
        if (SpeechOutput.onPlaybackStarted === playbackStarted) SpeechOutput.onPlaybackStarted = null
        if (SpeechOutput.onPlaybackFailed === playbackFailed) SpeechOutput.onPlaybackFailed = null
        scope.cancel(); main.removeCallbacksAndMessages(null); audio?.close(); audio = null
        engine.stopVoiceTask(sessionId); SpeechOutput.stop(); abandonFocus(clearBlock = false)
        if (modeListenerRegistered) runCatching { audioManager.removeOnModeChangedListener(modeChanged) }
        if (routeListenerRegistered) runCatching { audioManager.removeOnCommunicationDeviceChangedListener(routeChanged) }
        if (ownsAudioMode) {
            runCatching {
                audioManager.clearCommunicationDevice()
                previousCommunicationDevice?.let { previous -> audioManager.availableCommunicationDevices.firstOrNull { it.id == previous.id }?.let(audioManager::setCommunicationDevice) }
                if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) audioManager.mode = previousAudioMode ?: AudioManager.MODE_NORMAL
            }
            ownsAudioMode = false
        }
        VoiceState.active = false; VoiceState.recognizerReady = false; VoiceState.calibrating = false; VoiceState.callActive = false; VoiceState.awaitingCommand = false; VoiceState.listeningPaused = false; VoiceState.text = ""; VoiceState.echoCancellation = false
        VoiceState.status = terminalStatus ?: "语音已关闭"
        foregroundStarted = false; stopForeground(STOP_FOREGROUND_REMOVE); super.onDestroy()
    }

    companion object {
        @Volatile private var instance: VoiceService? = null
        const val LISTEN = "cn.pocket.assistant.LISTEN"
        const val WAKE = "cn.pocket.assistant.WAKE"
        const val CALL = "cn.pocket.assistant.CALL"
        private const val CALIBRATE = "cn.pocket.assistant.CALIBRATE"
        private const val STOP = "cn.pocket.assistant.STOP_VOICE"
        private const val INTERRUPT = "cn.pocket.assistant.INTERRUPT"
        private const val CHANNEL = "pangdu_voice"
        private const val ID = 2002
        fun canHostTask(voiceSessionId: String?): Boolean = instance?.let { voiceSessionId != null && voiceSessionId == it.sessionId && it.foregroundStarted && !it.shuttingDown } == true
        internal fun acceptsTask(session: String, state: StoredState, target: DictationTarget): Boolean {
            val service = instance ?: return false
            val capture = service.request ?: return false
            return canHostTask(session) && !service.paused && !service.focusBlocked &&
                capture.delivery(target, service.preferences.autoSendVoice) == VoiceDelivery.SUBMIT &&
                capture.acceptsRoute(state, target)
        }
        fun hasAudioFocus(): Boolean = instance?.let { it.focusHeld && !it.shuttingDown } == true
        fun blocksPlayback(): Boolean = instance?.let { it.focusBlocked || it.shuttingDown } == true
        fun onTaskStateChanged(voiceSessionId: String?) { instance?.takeIf { it.sessionId == voiceSessionId && !it.shuttingDown }?.let { service ->
            service.invalidateRecognition(); service.main.post { if (!service.shuttingDown) service.observedBusy = service.engine.voiceBusy(service.sessionId) }
        } }
        fun onApprovalRequested() { instance?.takeUnless { it.shuttingDown }?.let { service ->
            service.invalidateRecognition(); service.main.post { if (!service.shuttingDown) service.observedApproval =
                PhoneAccessibilityService.instance?.pendingApprovalText?.takeIf { service.engine.voiceOwnsControl(service.sessionId) } }
        } }
        fun start(context: Context, wake: Boolean): Boolean = launch(context, if (wake) WAKE else LISTEN)
        fun startCall(context: Context): Boolean = launch(context, CALL)
        fun calibrate(context: Context): Boolean = launch(context, CALIBRATE)
        fun refreshWakeSettings() { instance?.let { service -> service.invalidateRecognition(); service.main.post { if (!service.shuttingDown) service.updateStatus(service.listeningStatus()) } } }
        private fun launch(context: Context, action: String): Boolean {
            // Starting a foreground service commits us to promoting it. Without RECORD_AUDIO
            // Android can forbid that promotion and then kill the process for missing the deadline.
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                VoiceState.status = "请先授权麦克风"
                return false
            }
            return try {
                ContextCompat.startForegroundService(context, Intent(context, VoiceService::class.java).setAction(action))
                true
            } catch (_: Exception) { VoiceState.status = "请打开应用并授权麦克风后重试"; false }
        }
        fun pauseListening(paused: Boolean) { instance?.let { service -> service.invalidateRecognition(); service.main.post { if (!service.shuttingDown) service.setPaused(paused) } } }
        fun setSpeaker(enabled: Boolean) { instance?.let { service -> service.invalidateRecognition(); service.main.post { if (!service.shuttingDown) service.applySpeaker(enabled) } } }
        fun interruptNow() { instance?.let { service -> service.invalidateRecognition(); service.main.post { if (!service.shuttingDown) service.interrupt() } } ?: SpeechOutput.stop() }
        fun stop(context: Context) {
            instance?.let { service -> service.shuttingDown = true; service.invalidateRecognition(); service.main.post { service.closeSession("语音已关闭") } }
            context.stopService(Intent(context, VoiceService::class.java))
        }
    }
}
