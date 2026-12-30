package cn.pocket.assistant.device

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaVolumeControlTest {
    private fun state(index: Int, max: Int = 150, fixed: Boolean = false) = MediaVolumeState(index, 0, max, false, fixed)
    private class Port(val state: () -> MediaVolumeState, val set: (Int) -> Unit = {}) : MediaVolumePort {
        val writes = mutableListOf<Int>()
        var reads = 0
        override fun read(): MediaVolumeState { reads++; return state() }
        override fun setIndex(index: Int) { writes += index; set(index) }
    }

    @Test fun delayedReadbackWaitsForTheTargetToStayStableAndNeverRepeatsTheWrite() = runTest {
        val port = Port({ state(if (testScheduler.currentTime < 800) 100 else 75) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertTrue(result.getBoolean("verified")); assertEquals("target_observed", result.getString("code"))
        assertEquals(1_100L, result.getLong("readback_elapsed_ms")); assertEquals(75, result.getInt("actual_index"))
        assertEquals(listOf(75), port.writes); assertTrue(result.getBoolean("readback_stable"))
        assertEquals(100, result.getJSONArray("readback_samples").getJSONObject(1).getInt("index"))
    }

    @Test fun unchangedWrongReadbackIsFailureWithUnknownCauseNotDoNotDisturb() = runTest {
        val port = Port({ state(100) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertFalse(result.getBoolean("ok")); assertFalse(result.getBoolean("verified"))
        assertEquals("target_not_observed", result.getString("code")); assertEquals("not_determined", result.getString("cause"))
        assertEquals(MediaVolumeControl.TIMEOUT_MS, result.getLong("readback_elapsed_ms"))
        assertFalse(result.getString("message").contains("系统限制")); assertEquals(listOf(75), port.writes)
    }

    @Test fun usersManualChangeFromOneHundredToSeventyDoesNotBecomeAssistantSuccess() = runTest {
        val port = Port({ state(if (testScheduler.currentTime < 500) 100 else 70) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertFalse(result.getBoolean("verified")); assertFalse(result.getBoolean("ok"))
        assertEquals(75, result.getInt("requested_index")); assertEquals(70, result.getInt("actual_index"))
        assertEquals(47, result.getInt("actual_percent")); assertTrue(result.getBoolean("observed_change"))
        assertEquals("not_established", result.getString("change_attribution"))
        assertEquals("target_not_observed", result.getString("code")); assertEquals(listOf(75), port.writes)
    }

    @Test fun publicFifteenStepRangeReportsItsNearestIntegerTargetOnlyWhenActuallyObserved() = runTest {
        val port = Port({ state(if (testScheduler.currentTime == 0L) 5 else 8, max = 15) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertTrue(result.getBoolean("verified")); assertEquals("rounded_target_observed", result.getString("code"))
        assertEquals(8, result.getInt("requested_index")); assertEquals(53, result.getInt("actual_percent"))
        assertEquals(listOf(8), port.writes)
    }

    @Test fun bouncingReadbackNeverClaimsAStableTarget() = runTest {
        val port = Port({ state(if ((testScheduler.currentTime / 100) % 2 == 0L) 75 else 100) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertFalse(result.getBoolean("verified")); assertFalse(result.getBoolean("readback_stable"))
        assertEquals("readback_unstable", result.getString("code")); assertEquals(1_500L, testScheduler.currentTime)
    }

    @Test fun fixedPolicyIsAnExplicitReportedCauseAndDoesNotSubmitAWrite() = runTest {
        val port = Port({ state(100, fixed = true) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertEquals("volume_fixed", result.getString("code")); assertEquals("audio_manager_fixed_policy", result.getString("cause"))
        assertFalse(result.getBoolean("command_submitted")); assertFalse(result.getBoolean("ok")); assertTrue(port.writes.isEmpty())
    }

    @Test fun securityExceptionIsPreservedWithoutGuessingTheSpecificPermissionCause() = runTest {
        val port = Port({ state(100) }, { throw SecurityException("synthetic denial") })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertFalse(result.getBoolean("ok")); assertEquals("security_exception", result.getString("cause"))
        assertFalse(result.getBoolean("command_submitted")); assertEquals(listOf(75), port.writes)
    }

    @Test fun changedVolumeRangeDoesNotVerifyTheOldIndex() = runTest {
        val port = Port({ if (testScheduler.currentTime == 0L) state(100) else state(7, max = 15) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {}
        assertFalse(result.getBoolean("verified")); assertEquals("volume_range_changed", result.getString("code"))
    }

    @Test fun permissionRevocationStopsObservationAndDoesNotRetryMutation() = runTest {
        val port = Port({ state(100) })
        try {
            MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {
                if (testScheduler.currentTime >= 300) throw CancellationException("permission revoked")
            }
            fail("Revocation must propagate")
        } catch (_: CancellationException) { }
        assertEquals(listOf(75), port.writes); assertEquals(3, port.reads)
    }

    @Test fun taskCancellationStopsPendingReadback() = runTest {
        val port = Port({ state(100) })
        val call = async { MediaVolumeControl(port, { testScheduler.currentTime }).execute(50) {} }
        delay(250); call.cancelAndJoin()
        assertEquals(listOf(75), port.writes); assertEquals(3, port.reads)
    }

    @Test fun readOnlyObservationNeverWritesOrClaimsSustainedStability() = runTest {
        val port = Port({ state(70) })
        val result = MediaVolumeControl(port, { testScheduler.currentTime }).execute(null) {}
        assertTrue(result.getBoolean("ok")); assertEquals("observed", result.getString("code"))
        assertEquals(47, result.getInt("actual_percent")); assertTrue(result.isNull("requested_index"))
        assertFalse(result.getBoolean("readback_stable")); assertFalse(result.getBoolean("command_submitted")); assertTrue(port.writes.isEmpty())
    }
}
