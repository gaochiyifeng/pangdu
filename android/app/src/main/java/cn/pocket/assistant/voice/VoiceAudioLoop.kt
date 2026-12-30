package cn.pocket.assistant.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import org.vosk.Model
import org.vosk.Recognizer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A result is valid only within the exact recognition epoch that produced its audio. */
class VoiceRecognitionEpoch {
    private val sequence = AtomicLong(0)
    private val lastMode = AtomicReference<VoiceAudioLoop.Mode?>(null)
    fun invalidate(): Long = sequence.incrementAndGet()
    fun current(): Long = sequence.get()
    fun matches(epoch: Long): Boolean = sequence.get() == epoch
    fun enter(mode: VoiceAudioLoop.Mode): Long {
        if (lastMode.getAndSet(mode) != mode) invalidate()
        return current()
    }
}

data class VoiceRecognition(val json: String, val partial: Boolean, val mode: VoiceAudioLoop.Mode, val epoch: Long)

/** One audio owner. Only this recording thread resets/feeds/closes native recognizers. */
@SuppressLint("MissingPermission")
class VoiceAudioLoop(
    private val model: Model,
    private val epoch: VoiceRecognitionEpoch,
    private val mode: () -> Mode,
    private val result: (VoiceRecognition) -> Unit,
    private val failure: () -> Unit
) : AutoCloseable {
    enum class Mode { NORMAL, INTERRUPT_ONLY, PAUSED }
    private val normal: Recognizer
    private val interruption: Recognizer
    private val recorder: AudioRecord
    private var echo: AcousticEchoCanceler? = null
    private val released = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    @Volatile private var running = false
    @Volatile private var started = false
    private val thread = Thread({ record() }, "pangdu-voice")
    val hasEchoCancellation get() = runCatching { echo?.enabled == true }.getOrDefault(false)

    init {
        var openedNormal: Recognizer? = null
        var openedInterruption: Recognizer? = null
        var openedRecorder: AudioRecord? = null
        var openedEcho: AcousticEchoCanceler? = null
        try {
            openedNormal = Recognizer(model, RATE.toFloat())
            openedInterruption = Recognizer(model, RATE.toFloat())
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(minimum > 0) { "Unsupported microphone format" }
            openedRecorder = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(minimum * 2, RATE / 2)).build()
            require(openedRecorder.state == AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
            if (AcousticEchoCanceler.isAvailable()) {
                val sessionId = openedRecorder.audioSessionId
                openedEcho = runCatching { AcousticEchoCanceler.create(sessionId) }.getOrNull()
                openedEcho?.let { runCatching { it.enabled = true } }
            }
            normal = openedNormal; interruption = openedInterruption; recorder = openedRecorder; echo = openedEcho
        } catch (error: Throwable) {
            runCatching { openedEcho?.release() }; runCatching { openedRecorder?.release() }
            runCatching { openedInterruption?.close() }; runCatching { openedNormal?.close() }
            // The caller still owns Model if construction did not complete.
            throw error
        }
    }

    @Synchronized fun start() {
        check(!started && !closing.get() && !released.get())
        started = true; running = true; thread.start()
    }

    private fun record() {
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val buffer = ShortArray(1600)
            var decoderEpoch = -1L
            while (running && !closing.get()) {
                val currentMode = mode()
                val capturedEpoch = epoch.enter(currentMode)
                if (decoderEpoch != capturedEpoch) {
                    normal.reset(); interruption.reset(); decoderEpoch = capturedEpoch
                    // An epoch change can happen while AudioRecord already has old samples queued.
                    // Drain that small bounded buffer before accepting audio for the new epoch.
                    for (attempt in 0 until 8) {
                        val discarded = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                        check(discarded >= 0) { "Microphone read failed" }
                        if (discarded == 0) break
                    }
                    continue
                }
                // Nonblocking reads make close() a flag change, never a main-thread join/stop.
                val read = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (!running || closing.get()) break
                check(read >= 0) { "Microphone read failed" }
                if (read == 0) { Thread.sleep(10); continue }
                val afterReadMode = mode()
                if (afterReadMode != currentMode) { epoch.enter(afterReadMode); continue }
                if (!epoch.matches(capturedEpoch) || currentMode == Mode.PAUSED) continue
                val recognizer = if (currentMode == Mode.INTERRUPT_ONLY) interruption else normal
                val complete = recognizer.acceptWaveForm(buffer, read)
                val json = if (complete) recognizer.result else recognizer.partialResult
                if (running && epoch.matches(capturedEpoch) && mode() == currentMode)
                    result(VoiceRecognition(json, !complete, currentMode, capturedEpoch))
            }
        } catch (_: InterruptedException) { if (running && !closing.get()) failure() }
        catch (_: Exception) { if (running && !closing.get()) failure() }
        finally { running = false; release() }
    }

    @Synchronized override fun close() {
        if (!closing.compareAndSet(false, true)) return
        epoch.invalidate(); running = false
        if (started) thread.interrupt()
        else Thread({ release() }, "pangdu-voice-cleanup").start()
        // A native decoder still unwinding retains ownership of its Model until finally.
    }

    private fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { recorder.stop() }; runCatching { recorder.release() }
        runCatching { echo?.release() }; echo = null
        runCatching { normal.close() }; runCatching { interruption.close() }; runCatching { model.close() }
    }
    companion object { private const val RATE = 16000 }
}
