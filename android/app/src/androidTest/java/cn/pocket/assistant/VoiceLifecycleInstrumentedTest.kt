package cn.pocket.assistant

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.voice.SpeechOutput
import cn.pocket.assistant.voice.VoiceService
import cn.pocket.assistant.voice.VoiceState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Permission is granted by the emulator harness; real recognition/AEC requires a microphone. */
@RunWith(AndroidJUnit4::class)
class VoiceLifecycleInstrumentedTest {
    private fun main(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    private suspend fun awaitState(predicate: () -> Boolean) = withTimeout(90_000) {
        while (true) {
            var done = false
            main { done = predicate() }
            if (done) break
            delay(150)
        }
    }
    @Test fun continuousCallCanPauseInterruptHangUpAndRestart() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                scenario.onActivity { assertTrue(VoiceService.startCall(it)) }
                awaitState { VoiceState.active && VoiceState.callActive && VoiceState.status.contains("通话中") }
                main { VoiceService.pauseListening(true) }
                awaitState { VoiceState.listeningPaused }
                main { VoiceService.interruptNow(); VoiceService.pauseListening(false) }
                awaitState { !VoiceState.listeningPaused }
                main { VoiceService.stop(context) }
                awaitState { !VoiceState.active && !VoiceState.callActive }
                main { assertFalse(SpeechOutput.playing.value) }
                scenario.onActivity { assertTrue(VoiceService.startCall(it)) }
                awaitState { VoiceState.active && VoiceState.callActive && VoiceState.status.contains("通话中") }
            } finally {
                main { VoiceService.stop(context); SpeechOutput.stop() }
                awaitState { !VoiceState.active }
            }
        }
    }
}
