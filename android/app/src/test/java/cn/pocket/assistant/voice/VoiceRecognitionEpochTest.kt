package cn.pocket.assistant.voice

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch

class VoiceRecognitionEpochTest {
    @Test fun `queued normal result cannot survive a pause and resume`() {
        val fence = VoiceRecognitionEpoch()
        val oldAudio = fence.enter(VoiceAudioLoop.Mode.NORMAL)
        fence.invalidate() // user presses pause, before a queued main-thread callback runs
        fence.enter(VoiceAudioLoop.Mode.PAUSED)
        fence.invalidate() // user resumes
        val resumed = fence.enter(VoiceAudioLoop.Mode.NORMAL)
        assertFalse(fence.matches(oldAudio))
        assertTrue(fence.matches(resumed))
    }
    @Test fun `TTS start immediately invalidates normal audio before loop sees new mode`() {
        val fence = VoiceRecognitionEpoch()
        val oldApproval = fence.enter(VoiceAudioLoop.Mode.NORMAL)
        fence.invalidate() // SpeechOutput.onPlaybackStarted
        assertFalse(fence.matches(oldApproval))
        val cancellationOnly = fence.enter(VoiceAudioLoop.Mode.INTERRUPT_ONLY)
        assertTrue(fence.matches(cancellationOnly))
        fence.enter(VoiceAudioLoop.Mode.NORMAL)
        assertFalse(fence.matches(cancellationOnly))
    }
    @Test fun `new authorization prompt invalidates a previously queued yes`() {
        val fence = VoiceRecognitionEpoch()
        val yesBeforePrompt = fence.enter(VoiceAudioLoop.Mode.NORMAL)
        fence.invalidate()
        assertFalse(fence.matches(yesBeforePrompt))
        assertTrue(fence.matches(fence.enter(VoiceAudioLoop.Mode.NORMAL)))
    }
    @Test fun `multiple threads cannot lose epoch invalidations`() {
        val fence = VoiceRecognitionEpoch()
        val before = fence.current()
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        repeat(4) { Thread { start.await(); repeat(1000) { fence.invalidate() }; done.countDown() }.start() }
        start.countDown(); done.await()
        assertEquals(before + 4000, fence.current())
    }
    @Test fun `stable mode does not constantly discard new speech`() {
        val fence = VoiceRecognitionEpoch()
        val current = fence.enter(VoiceAudioLoop.Mode.NORMAL)
        repeat(100) { assertEquals(current, fence.enter(VoiceAudioLoop.Mode.NORMAL)) }
    }
}
