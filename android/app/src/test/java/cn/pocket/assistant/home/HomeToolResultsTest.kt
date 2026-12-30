package cn.pocket.assistant.home

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HomeToolResultsTest {
    private val powerOn = HomeAction("switch.tv", "switch", "turn_on", JSONObject().put("entity_id", "switch.tv"))
    private fun state(value: String = "on", assumed: Boolean = false) = HomeEntity("switch.tv", "电视", value,
        JSONObject().put("assumed_state", assumed))
    private fun accepted(entity: HomeEntity?, readError: Boolean = false) =
        HomeToolResults.background(HomeToolResults.accepted(powerOn, entity, readError))

    @Test fun readbackMatchingTargetIsNotClaimedAsPhysicalConfirmation() {
        val result = accepted(state())
        assertEquals("STATE_MATCHED", result.getString("code"))
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("accepted"))
        assertTrue(result.getBoolean("verified"))
        assertTrue(result.getBoolean("state_matches_requested"))
        assertEquals("home_assistant_state", result.getString("verification_source"))
        assertFalse(result.getBoolean("physical_confirmation"))
        assertEquals("background", result.getString("route"))
    }

    @Test fun optimisticIntegrationStateNeverBecomesVerifiedEvenWhenMatching() {
        val result = accepted(state(assumed = true))
        assertEquals("ACCEPTED_UNVERIFIED", result.getString("code"))
        assertTrue(result.getBoolean("accepted"))
        assertTrue(result.getBoolean("state_matches_requested"))
        assertFalse(result.getBoolean("verified"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
        assertEquals("home_get_state", result.getString("next_step"))
    }

    @Test fun staleStateFollowingAcceptedCommandIsNotReportedAsFinished() {
        val result = accepted(state("off"))
        assertEquals("ACCEPTED_UNVERIFIED", result.getString("code"))
        assertTrue(result.getBoolean("ok")) // HTTP acceptance is known; physical effect is not.
        assertFalse(result.getBoolean("verified"))
        assertFalse(result.getBoolean("state_matches_requested"))
        assertEquals("off", result.getJSONObject("device").getString("state"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
    }

    @Test fun unknownAndUnavailableReadbacksCannotVerifyPowerOn() {
        listOf("unknown", "unavailable").forEach { value ->
            val result = accepted(state(value))
            assertEquals("ACCEPTED_UNVERIFIED", result.getString("code"))
            assertFalse(result.getBoolean("verified"))
            assertFalse(result.getBoolean("physical_confirmation"))
        }
    }

    @Test fun aDifferentEntityCannotVerifyTheRequestedDevice() {
        val result = accepted(state().copy(id = "switch.other"))
        assertFalse(result.getBoolean("verified"))
        assertFalse(result.getBoolean("state_matches_requested"))
    }

    @Test fun failedReadbackRetainsAcceptanceAndExplicitlySaysStateIsUnknown() {
        val result = accepted(null, readError = true)
        assertTrue(result.getBoolean("accepted"))
        assertFalse(result.getBoolean("verified"))
        assertTrue(result.getBoolean("state_read_failed"))
        assertTrue(result.isNull("device"))
        assertEquals("ACCEPTED_UNVERIFIED", result.getString("code"))
        assertEquals("home_get_state", result.getString("next_step"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
    }

    @Test fun failedReadbackCannotVerifyEvenIfAnEarlierStateMatched() {
        val result = accepted(state(), readError = true)
        assertTrue(result.getBoolean("state_matches_requested"))
        assertFalse(result.getBoolean("verified"))
        assertEquals("ACCEPTED_UNVERIFIED", result.getString("code"))
    }

    @Test fun authorizationRejectedDuringReadbackDoesNotEraseAcceptedMutation() {
        val result = HomeToolResults.background(HomeToolResults.accepted(powerOn, null, true, "HOME_AUTHORIZATION_DENIED"))
        assertTrue(result.getBoolean("accepted"))
        assertFalse(result.getBoolean("verified"))
        assertEquals("HOME_AUTHORIZATION_DENIED", result.getString("state_read_error_code"))
        assertEquals("check_home_authorization", result.getString("next_step"))
        assertTrue(result.getString("message").contains("拒绝授权"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
    }

    @Test fun networkAmbiguityIsNeitherKnownFailureNorKnownAcceptance() {
        val result = HomeToolResults.background(HomeToolResults.unknown(powerOn, null))
        assertEquals("OUTCOME_UNKNOWN", result.getString("code"))
        assertFalse(result.getBoolean("ok"))
        assertTrue(result.isNull("accepted"))
        assertTrue(result.getBoolean("outcome_unknown"))
        assertFalse(result.getBoolean("verified"))
        assertEquals("switch.tv", result.getString("entity_id"))
        assertEquals("home_get_state", result.getString("next_step"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
    }

    @Test fun irSuccessOnlyConfirmsTheSignalAndNeverInventsApplianceState() {
        val result = HomeToolResults.background(HomeToolResults.signalSent("tv_on"))
        assertEquals("SIGNAL_SENT", result.getString("code"))
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("signal_sent"))
        assertFalse(result.getBoolean("verified"))
        assertFalse(result.getBoolean("physical_confirmation"))
        assertFalse(result.has("device"))
        assertEquals("observe_device", result.getString("next_step"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
    }

    @Test fun nativeIrExceptionAfterCommitNeverClaimsNoSignalWasSent() {
        val result = HomeToolResults.background(HomeToolResults.signalUnknown("tv_on"))
        assertEquals("OUTCOME_UNKNOWN", result.getString("code"))
        assertFalse(result.getBoolean("ok"))
        assertTrue(result.isNull("signal_sent"))
        assertFalse(result.getBoolean("verified"))
        assertFalse(result.getBoolean("automatic_replay_allowed"))
        assertEquals("observe_device", result.getString("next_step"))
    }

    @Test fun completeRemoteReceiptsSeparateEmissionFromPhysicalResponseAndStorage() {
        val state = IrRemoteState(true, "cool", "low", 24.0)
        val device = IrRemoteDevice("test", "空调", "", emptyList(), "climate", "Midea", 1380, "hash", 38000, emptySet(), true, state)
        val plan = IrRemotePlan(SmartIrCommand("cool/low/24", "制冷24°", listOf(100, 100)), state)
        val sent = HomeToolResults.remoteEmission(HomeToolResults.signalSent("id"), device, plan, persisted = false)
        assertTrue(sent.getBoolean("signal_sent"))
        assertFalse(sent.getBoolean("state_persisted"))
        assertTrue(sent.getString("message").contains("无法确认"))
        assertTrue(sent.getString("message").contains("未保存"))
        assertEquals(24, sent.getJSONObject("last_sent_state").getInt("temperature"))
        val unknown = HomeToolResults.remoteEmission(HomeToolResults.signalUnknown("id"), device, plan, persisted = true)
        assertFalse(unknown.getBoolean("ok"))
        assertTrue(unknown.isNull("signal_sent"))
        assertTrue(unknown.isNull("last_sent_state"))
        assertEquals("unknown", unknown.getString("state_source"))
        val saved = HomeToolResults.savedOnly("test", state.copy(power = false))
        assertFalse(saved.getBoolean("signal_sent"))
        assertTrue(saved.getBoolean("saved_only"))
        assertEquals("SAVED_ONLY", saved.getString("code"))
        for (result in listOf(sent, unknown, saved)) {
            assertFalse(result.getBoolean("physical_confirmation"))
            assertFalse(result.getBoolean("verified"))
            assertFalse(result.getBoolean("automatic_replay_allowed"))
        }
    }

    @Test fun unconfiguredListRemainsFailureAfterBackgroundEnvelope() {
        val result = HomeToolResults.background(JSONObject().put("ok", false).put("code", "HOME_NOT_CONFIGURED"))
        assertFalse(result.getBoolean("ok"))
        assertEquals("HOME_NOT_CONFIGURED", result.getString("code"))
    }

    @Test fun upstreamAuthorizationDenialIsDistinctFromDeviceGrantRevocation() {
        val auth = HomeToolResults.failure(HomeRequestException("请检查令牌。", resultCode = "HOME_AUTHORIZATION_DENIED"))
        val revoked = HomeToolResults.failure(HomeToolException("permission_revoked", "家电授权已撤销。"))
        assertEquals("HOME_AUTHORIZATION_DENIED", auth.getString("code"))
        assertEquals("permission_revoked", revoked.getString("code"))
        assertFalse(auth.getBoolean("ok"))
        assertFalse(revoked.getBoolean("ok"))
    }

    @Test fun unknownHardwareFailureAndSecurityExceptionDoNotEchoRawDiagnostic() {
        listOf(RuntimeException("secret diagnostic"), SecurityException("secret token")).forEach { error ->
            val result = HomeToolResults.failure(error)
            assertFalse(result.getBoolean("ok"))
            assertFalse(result.toString().contains("secret"))
        }
    }
}
