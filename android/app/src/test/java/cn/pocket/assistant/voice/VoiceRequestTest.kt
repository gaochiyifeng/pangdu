package cn.pocket.assistant.voice

import cn.pocket.assistant.ConversationRoute
import cn.pocket.assistant.ConversationState
import cn.pocket.assistant.StoredState
import cn.pocket.assistant.core.Turn
import org.junit.Assert.*
import org.junit.Test

class VoiceRequestTest {
    private val a = DictationTarget("A", "relay-a", "model-a", true)
    private val b = DictationTarget("B", "relay-b", "model-b", false)
    private val state = StoredState(
        activeConversationKey = "A", selectedConnection = a.connection, selectedModel = a.model,
        sessions = mapOf("A" to listOf(Turn("user", "A 的任务")), "B" to emptyList()),
        conversationRoutes = mapOf("A" to ConversationRoute("relay-a", "model-a", true),
            "B" to ConversationRoute("relay-b", "model-b", false))
    )

    @Test fun singleInputAfterWakeIsNoLongerContinuousAndCanOnlyAppendADraftWhenDisabled() {
        val wake = VoiceRequest(VoiceMode.WAKE, a, false)
        assertTrue(wake.continuous)
        assertTrue(wake.canSwitchTo(VoiceMode.LISTEN, busy = false))
        val single = VoiceRequest(VoiceMode.LISTEN, a, false)
        assertFalse(single.continuous)
        assertEquals(VoiceDelivery.DRAFT, single.delivery(a, autoSendNow = false))
        assertEquals(VoiceDelivery.DRAFT, single.delivery(a, autoSendNow = true))
        assertEquals(VoiceDelivery.IGNORE, single.delivery(b, autoSendNow = false))
        val allowed = single.copy(autoSendAtStart = true)
        assertEquals(VoiceDelivery.DRAFT, allowed.delivery(a, autoSendNow = false))
        assertEquals(VoiceDelivery.SUBMIT, allowed.delivery(a, autoSendNow = true))
    }

    @Test fun callCalibrationAndLiveTaskCannotBeSilentlyReplacedByOneShotInput() {
        val call = VoiceRequest(VoiceMode.CALL, a, false)
        assertTrue(call.continuous)
        assertFalse(call.canSwitchTo(VoiceMode.LISTEN, busy = false))
        assertFalse(call.canSwitchTo(VoiceMode.WAKE, busy = false))
        assertFalse(VoiceRequest(VoiceMode.WAKE, a, true).canSwitchTo(VoiceMode.LISTEN, busy = true))
        val calibration = VoiceRequest(VoiceMode.CALIBRATE, a, true)
        assertFalse(calibration.canSwitchTo(VoiceMode.LISTEN, busy = false))
        assertEquals(VoiceDelivery.IGNORE, calibration.delivery(a, autoSendNow = true))
        assertFalse(calibration.acceptsRoute(state, a))
    }

    @Test fun archivedFirstWakeTargetCannotReceiveNewCommandsOrRedirectToAnotherAccount() {
        val wake = VoiceRequest(VoiceMode.WAKE, a, false)
        assertTrue(wake.acceptsRoute(state, a))
        val next = ConversationState.open(ConversationState.archive(state, "A", 2L), "B", 3L)
        assertTrue("A" in next.sessions)
        assertTrue("A" in next.archivedConversationKeys)
        assertFalse(wake.acceptsRoute(next, a))
        assertFalse(wake.acceptsRoute(next, b))
        assertEquals(VoiceDelivery.IGNORE, wake.delivery(b, autoSendNow = true))
        assertEquals(VoiceTargetChange.REARM_WAKE, wake.targetChange(b, busy = false))
        assertEquals(VoiceTargetChange.END, wake.targetChange(b, busy = true))
        val fresh = wake.copy(target = b)
        assertTrue(fresh.acceptsRoute(next, b))
        assertEquals(VoiceDelivery.SUBMIT, fresh.delivery(b, autoSendNow = false))
        assertFalse(fresh.target.control)
    }

    @Test fun routeSwitchOnSameChatInvalidatesAudioBeforeItCanBeSent() {
        val wake = VoiceRequest(VoiceMode.WAKE, a, true)
        for (changed in listOf(a.copy(connection = "other"), a.copy(model = "other"), a.copy(control = false))) {
            assertEquals(VoiceTargetChange.REARM_WAKE, wake.targetChange(changed, busy = false))
            assertEquals(VoiceDelivery.IGNORE, wake.delivery(changed, autoSendNow = true))
            assertFalse(wake.acceptsRoute(state, changed))
            for (mode in listOf(VoiceMode.CALL, VoiceMode.LISTEN))
                assertEquals(VoiceTargetChange.END, wake.copy(mode = mode).targetChange(changed, busy = false))
        }
        assertFalse(wake.acceptsRoute(state.copy(archivedConversationKeys = setOf("A")), a))
        assertFalse(wake.acceptsRoute(state.copy(readOnlyConversationKeys = setOf("A")), a))
        assertFalse(wake.acceptsRoute(state.copy(sessions = state.sessions - "A"), a))
        assertFalse(wake.acceptsRoute(state.copy(conversationRoutes = mapOf("A" to
            ConversationRoute("relay-a", "model-a", false))), a))
    }

    @Test fun firstConversationMayBeCreatedOnlyIfBothTargetsAreStillUnbound() {
        val unbound = a.copy(conversation = null)
        val call = VoiceRequest(VoiceMode.CALL, unbound, false)
        assertTrue(call.acceptsRoute(state.copy(activeConversationKey = null), unbound))
        assertFalse(call.acceptsRoute(state, unbound))
        assertFalse(call.acceptsRoute(state, a))
        val bound = call.copy(target = a)
        assertTrue(bound.acceptsRoute(state, a))
        assertFalse(bound.acceptsRoute(state.copy(activeConversationKey = null), unbound))
    }
}
