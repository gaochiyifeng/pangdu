package cn.pocket.assistant.mika

import com.wangzan101.mika.core.access.AppAccessDenied
import cn.pocket.assistant.mika.core.MikaControlRuntime
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class PhonePauseGuardTest {
    private val pkg = "com.example.notes"
    private fun observed() = JSONObject().put("ok", true).put("currentApp", pkg)
        .put("snapshotId", "fresh").put("elements", JSONArray().put(JSONObject().put("name", "下一页")))

    @Test fun pauseDuringActionWaitBlocksTheFinalNativeDispatch() {
        var paused = false
        var epoch = 0L
        var mutations = 0
        val guard = PhonePauseGuard.wrap(PhoneActionGate { operation, _, _ ->
            if (operation != PhoneOperation.READ) mutations++
        }, { paused }, { epoch }, { 0L })

        guard.check(PhoneOperation.READ, pkg, listOf("peek")) // Preflight already completed.
        paused = true
        epoch++ // User presses pause while AndroidScreen is waiting before its click.
        try {
            guard.check(PhoneOperation.ACT, pkg, listOf("tapRef", "performAction:16 target=下一页 id=next"))
            fail("The click must not cross the final native boundary")
        } catch (e: AppAccessDenied) { assertEquals("app_access_resume_requires_observation", e.code) }
        assertEquals(0, mutations)
    }

    @Test fun resumeDoesNotReuseTheOldPlanButFreshEpochCanProceed() {
        var observed = 4L
        var mutations = 0
        val guard = PhonePauseGuard.wrap(PhoneActionGate { _, _, _ -> mutations++ }, { false }, { 5L }, { observed })
        for (operation in PhoneOperation.entries.filter { it != PhoneOperation.READ }) {
            try { guard.check(operation, pkg, listOf("stale-action")); fail("Stale $operation was accepted") }
            catch (e: AppAccessDenied) { assertEquals("app_access_resume_requires_observation", e.code) }
        }
        assertEquals(0, mutations)
        observed = 5L // Host updates this only for the new plan after fresh observation.
        guard.check(PhoneOperation.WRITE, pkg, listOf("typeText", "new plan"))
        assertEquals(1, mutations)
    }

    @Test fun pausedStateAloneAlsoBlocksEvenBeforeEpochChangesAreVisible() {
        val guard = PhonePauseGuard.wrap(PhoneActionGate { _, _, _ -> fail("must not dispatch") }, { true }, { 3L }, { 3L })
        try { guard.check(PhoneOperation.LAUNCH, pkg, listOf("startApp")); fail("paused") }
        catch (e: AppAccessDenied) { assertEquals("app_access_resume_requires_observation", e.code) }
    }

    @Test fun readsAndFreshActionsStillReachTheLiveRevocationGate() {
        var revoked = false
        val calls = mutableListOf<PhoneOperation>()
        val expectedArguments = listOf("snapshot")
        val guard = PhonePauseGuard.wrap(PhoneActionGate { operation, actualPackage, arguments ->
            assertEquals(pkg, actualPackage)
            assertSame(expectedArguments, arguments)
            calls += operation
            if (revoked) throw AppAccessDenied("app_access_scope_denied", actualPackage)
        }, { false }, { 7L }, { 7L })
        guard.check(PhoneOperation.READ, pkg, expectedArguments)
        revoked = true
        for (operation in listOf(PhoneOperation.READ, PhoneOperation.ACT)) {
            try { guard.check(operation, pkg, expectedArguments); fail("Revocation must be delegated") }
            catch (e: AppAccessDenied) { assertEquals("app_access_scope_denied", e.code) }
        }
        assertEquals(listOf(PhoneOperation.READ, PhoneOperation.READ, PhoneOperation.ACT), calls)
    }

    @Test fun newActionEpochAloneCannotUnlockAfterResumeWithoutAFullObservation() {
        var observedEpoch = 4L
        var calls = 0
        val guard = PhonePauseGuard.wrap(PhoneActionGate { _, _, _ -> calls++ },
            { false }, { 5L }, { observedEpoch }, { 5L })
        try { guard.check(PhoneOperation.ACT, pkg, listOf("tapXY", 300, 400)); fail("New plan reused old screen") }
        catch (_: AppAccessDenied) { }
        assertFalse(PhonePauseGuard.isFreshObservation("phone_tap", MikaControlRuntime.Result(observed().toString())))
        assertTrue(PhonePauseGuard.isFreshObservation("phone_observe", MikaControlRuntime.Result(observed().toString())))
        observedEpoch = 5L
        guard.check(PhoneOperation.ACT, pkg, listOf("tapXY", 300, 400))
        assertEquals(1, calls)
    }

    @Test fun aReadWithoutReliableContentCannotUnlockActions() {
        for (screen in listOf(
            observed().put("ok", false),
            observed().put("snapshotId", ""), observed().put("screenChangedDuringRead", true),
            observed().put("protected", true), observed().put("captureError", "frame_black"),
            observed().put("readable", false), observed().put("elements", JSONArray()),
            observed().put("opened", JSONObject().put("onUserScreen", true)),
        )) assertFalse(screen.toString(), PhonePauseGuard.isFreshObservation("phone_observe", MikaControlRuntime.Result(screen.toString())))
    }

    @Test fun freshVisualObservationOfTextlessAppCanUnlockButStoppedOrHandoffCannot() {
        val visual = MikaControlRuntime.Result(observed().put("readable", false).put("elements", JSONArray()).toString(),
            images = listOf(byteArrayOf(1, 2, 3)))
        assertFalse(PhonePauseGuard.isFreshObservation("phone_screenshot", visual))
        assertFalse(PhonePauseGuard.isFreshObservation("phone_observe", visual.copy(stopped = true)))
        assertFalse(PhonePauseGuard.isFreshObservation("phone_observe", visual.copy(outcome = MikaControlRuntime.Interaction.Input("请处理", null))))
        assertTrue(PhonePauseGuard.isFreshObservation("phone_observe", visual))
        val empty = MikaControlRuntime.Result(observed().put("currentApp", "").put("elements", JSONArray()).toString())
        assertTrue("An explicitly observed empty task display must still permit launching the first app",
            PhonePauseGuard.isFreshObservation("phone_observe", empty))
    }

    @Test fun freshObservationCannotReviveAnActionStartedBeforePause() {
        val guard = PhonePauseGuard.wrap(PhoneActionGate { _, _, _ -> fail("Old action resumed") },
            { false }, { 5L }, { 5L }, { 4L })
        try { guard.check(PhoneOperation.WRITE, pkg, listOf("injectAsciiText")); fail("Old action accepted") }
        catch (e: AppAccessDenied) { assertEquals("app_access_resume_requires_observation", e.code) }
    }
}
