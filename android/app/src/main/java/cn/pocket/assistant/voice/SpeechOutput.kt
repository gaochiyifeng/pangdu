package cn.pocket.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import cn.pocket.assistant.PersonalizationPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

/** All engine/focus/utterance mutations are serialized on the main looper. */
object SpeechOutput {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ready = false
    private var queued: String? = null
    private var appContext: Context? = null
    private var engineGeneration = 0L
    private var activeId: String? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusGeneration = 0L
    private var initTimeout: Runnable? = null
    private var utteranceTimeout: Runnable? = null
    private val playback = MutableStateFlow(false)
    private val outputStatus = MutableStateFlow("尚未播报")
    private val outputError = MutableStateFlow<String?>(null)
    val playing = playback.asStateFlow()
    val status = outputStatus.asStateFlow()
    val lastError = outputError.asStateFlow()
    @Volatile private var speaking = false
    @Volatile private var endedAt = 0L
    @Volatile var onPlaybackStarted: (() -> Unit)? = null
    @Volatile var onPlaybackFailed: ((String) -> Unit)? = null
    val suppressRecognition get() = speaking || SystemClock.elapsedRealtime() - endedAt < 900

    fun speak(context: Context, text: String) = onMain {
        appContext = context.applicationContext
        val cleaned = text.replace(Regex("[*#`>]"), "").take(3000)
        if (cleaned.isBlank()) return@onMain
        outputError.value = null
        if (tts == null) { queued = cleaned; initialize() }
        else if (ready) emit(cleaned)
        else { queued = cleaned; outputStatus.value = "正在准备系统语音…" }
    }

    private fun initialize() {
        val context = appContext ?: return
        val generation = ++engineGeneration
        outputStatus.value = "正在准备系统语音…"
        try {
            // Always post initialization completion: even a synchronous failure callback cannot
            // race the assignment of the newly constructed TextToSpeech instance.
            tts = TextToSpeech(context) { result -> main.post {
                if (generation != engineGeneration) return@post
                if (result != TextToSpeech.SUCCESS) { fail("系统语音引擎启动失败，请安装或启用 TTS 后重试。"); return@post }
                val engine = tts ?: return@post
                initTimeout?.let(main::removeCallbacks); initTimeout = null
                val listener = object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { main.post { if (generation == engineGeneration && id != null && id == activeId) { speaking = true; playback.value = true; outputStatus.value = "正在播报" } } }
                    override fun onDone(id: String?) { main.post { finish(generation, id, "播报完成") } }
                    @Deprecated("Android legacy callback") override fun onError(id: String?) { reportError(generation, id) }
                    override fun onError(id: String?, errorCode: Int) { reportError(generation, id) }
                    override fun onStop(id: String?, interrupted: Boolean) { main.post { finish(generation, id, "播报已停止") } }
                }
                if (engine.setOnUtteranceProgressListener(listener) == TextToSpeech.ERROR) {
                    fail("系统语音无法提供播放状态，已释放；请更换 TTS 引擎后重试。"); return@post
                }
                ready = true
                val pending = queued; queued = null
                if (pending != null) emit(pending) else outputStatus.value = "系统语音已就绪"
            } }
            initTimeout = Runnable { if (generation == engineGeneration && !ready) fail("系统语音引擎启动超时，已释放；可再次点击重试。") }.also { main.postDelayed(it, 12_000) }
        } catch (_: Exception) { fail("系统语音引擎无法启动，已释放；请检查 TTS 设置后重试。") }
    }

    private fun emit(text: String) {
        val engine = tts ?: return
        val context = appContext ?: return
        if (VoiceService.blocksPlayback()) { fail("语音会话的音频已暂停，请恢复聆听后重试播报。"); return }
        try {
            val preferences = PersonalizationPreferences(context)
            val selected = engine.voices?.firstOrNull { it.name == preferences.ttsVoiceName }
            val languageResult = if (selected != null) engine.setVoice(selected) else engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
            if (languageResult < 0) { fail("系统语音缺少可用的中文声音，请在 TTS 设置安装语音数据后重试。"); return }
            if (engine.setSpeechRate(preferences.speechRate) == TextToSpeech.ERROR || engine.setPitch(preferences.speechPitch) == TextToSpeech.ERROR) {
                fail("系统语音不支持当前声音设置，请更换声音后重试。"); return
            }
            val attributes = AudioAttributes.Builder().setUsage(if (VoiceState.callActive) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            if (engine.setAudioAttributes(attributes) == TextToSpeech.ERROR) { fail("系统拒绝了播报音频配置，请重试。"); return }
            if (!ensureFocus(context, attributes)) { fail("其他应用正在使用音频，系统未允许播报；请稍后重试。"); return }
            val id = UUID.randomUUID().toString()
            activeId = id; speaking = true; playback.value = true; outputStatus.value = "正在播报"
            // Invalidate old recognition before the first playback sample can be produced.
            onPlaybackStarted?.invoke()
            if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR) { fail("系统语音拒绝了这次播报，已释放；可再次点击重试。"); return }
            utteranceTimeout?.let(main::removeCallbacks)
            val generation = engineGeneration
            utteranceTimeout = Runnable { if (generation == engineGeneration && id == activeId) fail("系统语音长时间没有完成回调，已停止；可再次点击重试。") }
                .also { main.postDelayed(it, (text.length * 700L + 15_000).coerceIn(20_000, 15 * 60_000L)) }
        } catch (_: Exception) { fail("语音播报失败，已释放引擎；请检查系统声音设置后重试。") }
    }

    private fun ensureFocus(context: Context, attributes: AudioAttributes): Boolean {
        if (VoiceService.hasAudioFocus()) { abandonFocus(); return true }
        if (focusRequest != null) return true
        val manager = context.getSystemService(AudioManager::class.java)
        val generation = ++focusGeneration
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setAcceptsDelayedFocusGain(false).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (generation == focusGeneration && change <= AudioManager.AUDIOFOCUS_LOSS) {
                    stopOnMain("音频焦点已交给其他应用，播报已停止")
                }
            }, main).build()
        focusRequest = request
        if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return true
        abandonFocus(); return false
    }
    private fun abandonFocus() {
        focusGeneration++
        val previous = focusRequest; focusRequest = null
        if (previous != null) runCatching { appContext?.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(previous) }
    }
    private fun reportError(generation: Long, id: String?) { main.post {
        if (generation == engineGeneration && id != null && id == activeId) fail("系统语音处理失败，已释放；请检查声音数据或网络后重试。")
    } }
    private fun finish(generation: Long, id: String?, message: String) {
        if (generation != engineGeneration || id == null || id != activeId) return
        activeId = null; endedAt = SystemClock.elapsedRealtime(); speaking = false; playback.value = false
        utteranceTimeout?.let(main::removeCallbacks); utteranceTimeout = null
        outputStatus.value = message; abandonFocus()
    }
    private fun fail(message: String) {
        stopOnMain(message)
        val engine = tts; tts = null; ready = false; engineGeneration++
        initTimeout?.let(main::removeCallbacks); initTimeout = null
        runCatching { engine?.shutdown() }
        outputError.value = message; outputStatus.value = message
        onPlaybackFailed?.invoke(message)
    }
    fun stop() = onMain { stopOnMain("播报已停止") }
    private fun stopOnMain(message: String) {
        queued = null; activeId = null
        endedAt = SystemClock.elapsedRealtime(); speaking = false; playback.value = false
        utteranceTimeout?.let(main::removeCallbacks); utteranceTimeout = null
        runCatching { tts?.stop() }; abandonFocus(); outputStatus.value = message
    }
    private fun onMain(action: () -> Unit) { if (Looper.myLooper() == main.looper) action() else main.post(action) }
}
