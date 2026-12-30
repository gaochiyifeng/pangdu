package cn.pocket.assistant.integrations.feishu

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FeishuGatewaySessionTest {
    private val now = 1_800_000_000_000L
    private val owner = "ou_owner"
    private val other = "ou_other"
    private val access = FeishuGatewayAccess("connection-test", "a".repeat(64))
    private fun session(bound: Boolean = false, phone: Boolean = false, seen: Map<String, Long> = emptyMap()) =
        FeishuGatewaySession(FeishuGatewayRecord(access.copy(senderOpenId = owner.takeIf { bound }, allowPhoneControl = phone), seen)) { "ABCD2345" }
    private fun message(id: String = "om_message", sender: String = owner, text: String = "帮我解释这个概念", at: Long = now) =
        FeishuInboundMessage("event-$id", id, "oc_private", "p2p", "text", text, sender, "user", at)

    @Test fun unboundGatewayDeniesEveryoneAndDoesNotGrantPhoneControl() {
        val gate = session()
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message(), now))
        assertNull(gate.access.senderOpenId)
        assertFalse(gate.access.allowPhoneControl)
        assertTrue(gate.snapshot().seenMessageIds.isEmpty())
    }

    @Test fun matchingSingleUseCodeRequiresDurableBindingCommitBeforeCommands() {
        val gate = session()
        val challenge = gate.beginBinding(now)
        assertEquals(now + 300_000, challenge.expiresAt)
        val matched = gate.receive(message(text = "绑定 ${challenge.code}"), now + 1)
        assertEquals(FeishuGatewayDecision.Bind(owner), matched)
        assertNull(gate.challenge)
        assertNull(gate.access.senderOpenId)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_before_commit"), now + 2))
        gate.commitAccess(access.copy(senderOpenId = owner))
        val decision = gate.receive(message("om_after_commit"), now + 3) as FeishuGatewayDecision.Execute
        assertEquals(owner, decision.task.senderOpenId)
        assertEquals("connection-test", decision.task.connectionId)
        assertFalse(decision.task.allowPhoneControl)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_replayed_code", other, challenge.code), now + 4))
    }

    @Test fun bindingCodeExpiresAtFiveMinutesAndOldEventsCannotRedeemIt() {
        val gate = session()
        gate.beginBinding(now)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message(text = "ABCD2345", at = now - 120_001), now))
        assertNotNull(gate.challenge)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_expired", text = "ABCD2345", at = now + 300_000), now + 300_000))
        assertNull(gate.challenge)
    }

    @Test fun fiveDistinctFailedAttemptsInvalidateChallengeButDuplicateEventCountsOnce() {
        val gate = session()
        gate.beginBinding(now)
        repeat(10) { gate.receive(message("om_same_wrong", other, "wrong"), now) }
        assertNotNull(gate.challenge)
        repeat(3) { gate.receive(message("om_wrong_$it", other, "wrong"), now) }
        assertNotNull(gate.challenge)
        gate.receive(message("om_fifth", other, "wrong"), now)
        assertNull(gate.challenge)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_correct_too_late", text = "ABCD2345"), now))
    }

    @Test fun newChallengeStartsFreshAttemptsAndReplacesOldCode() {
        var code = "ABCD2345"
        val gate = FeishuGatewaySession(FeishuGatewayRecord(access)) { code }
        gate.beginBinding(now)
        repeat(5) { gate.receive(message("om_bad_$it", other, "wrong"), now) }
        code = "WXYZ6789"
        gate.beginBinding(now + 1)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_old_code", text = "ABCD2345"), now + 2))
        assertEquals(FeishuGatewayDecision.Bind(owner), gate.receive(message("om_new_code", text = "WXYZ6789"), now + 3))
    }

    @Test fun groupsBotsNonTextAndInvalidSendersCannotBindOrUseUpAttempts() {
        val gate = session()
        gate.beginBinding(now)
        val candidate = message(text = "ABCD2345")
        val invalid = listOf(candidate.copy(chatType = "group"), candidate.copy(senderType = "app"), candidate.copy(messageType = "image"),
            candidate.copy(senderOpenId = ""), candidate.copy(senderOpenId = "untrusted_owner"), candidate.copy(messageId = "../../path"))
        invalid.forEach { assertEquals(FeishuGatewayDecision.Ignore, gate.receive(it, now)) }
        assertNotNull(gate.challenge)
        assertEquals(FeishuGatewayDecision.Bind(owner), gate.receive(candidate, now))
    }

    @Test fun onlyBoundHumanCanExecuteAndPhonePermissionIsIndependent() {
        val gate = session(bound = true)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message(sender = other), now))
        val first = gate.receive(message("om_first"), now) as FeishuGatewayDecision.Execute
        assertFalse(first.task.allowPhoneControl)
        gate.commitAccess(gate.access.copy(allowPhoneControl = true))
        val second = gate.receive(message("om_second"), now) as FeishuGatewayDecision.Execute
        assertTrue(second.task.allowPhoneControl)
        assertFalse(first.task.allowPhoneControl)
        gate.commitAccess(gate.access.copy(allowPhoneControl = false))
        assertFalse((gate.receive(message("om_third"), now) as FeishuGatewayDecision.Execute).task.allowPhoneControl)
    }

    @Test fun clearingBindingDeniesPreviousOwnerAndCannotLeavePhoneControlEnabled() {
        val gate = session(bound = true, phone = true)
        assertThrows(IllegalArgumentException::class.java) { gate.commitAccess(gate.access.copy(senderOpenId = null)) }
        gate.commitAccess(gate.access.copy(senderOpenId = null, allowPhoneControl = false))
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message(), now))
    }

    @Test fun onlyExactStopCommandsAreRecognizedAfterSenderAuthorization() {
        val gate = session(bound = true)
        listOf("停止", "取消任务", " /STOP ").forEachIndexed { index, value ->
            assertTrue((gate.receive(message("om_stop_$index", text = value), now) as FeishuGatewayDecision.Execute).task.isStopCommand)
        }
        listOf("请解释停止这个词", "停止后打开空调", "/stop all").forEachIndexed { index, value ->
            assertFalse((gate.receive(message("om_not_stop_$index", text = value), now) as FeishuGatewayDecision.Execute).task.isStopCommand)
        }
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_other_stop", other, "/stop"), now))
    }

    @Test fun duplicateMessagesRemainBlockedAfterRecordReload() {
        val gate = session(bound = true, phone = true)
        assertTrue(gate.receive(message(text = "打开空调"), now) is FeishuGatewayDecision.Execute)
        val saved = FeishuGatewayCodec.decode(FeishuGatewayCodec.encode(mapOf(access.connectionId to gate.snapshot())))
        val restarted = FeishuGatewaySession(saved.getValue(access.connectionId))
        assertEquals(FeishuGatewayDecision.Ignore, restarted.receive(message(text = "打开空调"), now + 100))
        assertTrue(restarted.receive(message("om_fresh"), now + 100) is FeishuGatewayDecision.Execute)
    }

    @Test fun staleOrFutureEventsNeverExecuteAndDoNotConsumeMessageId() {
        val gate = session(bound = true)
        listOf(0L, now - FeishuGatewaySession.EVENT_TTL_MS - 1, now + FeishuGatewaySession.FUTURE_SKEW_MS + 1).forEach {
            assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message(at = it), now))
        }
        assertTrue(gate.receive(message(), now) is FeishuGatewayDecision.Execute)
    }

    @Test fun backwardClockAdjustmentDoesNotEraseActionDedupAndExpiresBindingChallenge() {
        val gate = session(bound = true)
        assertTrue(gate.receive(message(), now) is FeishuGatewayDecision.Execute)
        gate.beginBinding(now)
        gate.expire(now - 60_000)
        assertTrue(gate.snapshot().seenMessageIds.containsKey("om_message"))
        assertNull(gate.challenge)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message(), now + 20_000))
    }

    @Test fun oversizedEmptyAndBinaryCommandsAreIgnored() {
        val gate = session(bound = true)
        listOf(" ", "a".repeat(FeishuGatewaySession.MAX_TEXT_CHARS + 1), "hello\u0000world").forEach {
            assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message(text = it), now))
        }
        assertTrue(gate.receive(message(text = "第一行\n第二行\t内容"), now) is FeishuGatewayDecision.Execute)
    }

    @Test fun fullDedupCacheFailsClosedAndNeverEvictsLiveActionIds() {
        val seen = (0 until FeishuGatewaySession.MAX_SEEN).associate { "om_$it" to now }
        val gate = session(bound = true, seen = seen)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_new"), now))
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_0"), now))
        assertTrue((gate.receive(message("om_owner_stop", text = "停止"), now) as FeishuGatewayDecision.Execute).task.isStopCommand)
        assertEquals(FeishuGatewayDecision.Ignore, gate.receive(message("om_other_stop", other, "停止"), now))
        assertEquals(FeishuGatewaySession.MAX_SEEN, gate.snapshot().seenMessageIds.size)
        val later = now + FeishuGatewaySession.DEDUP_TTL_MS + 1
        assertTrue(gate.receive(message("om_fresh_after_ttl", at = later), later) is FeishuGatewayDecision.Execute)
    }

    @Test fun snapshotContainsNoMessageBodiesBindingCodeOrPlatformSecrets() {
        val gate = session(bound = true)
        gate.beginBinding(now)
        gate.receive(message(text = "private-message-marker"), now)
        val encoded = FeishuGatewayCodec.encode(mapOf(access.connectionId to gate.snapshot()))
        assertFalse(encoded.contains("private-message-marker"))
        assertFalse(encoded.contains("ABCD2345"))
        assertFalse(encoded.contains("app_secret"))
        assertFalse((gate.receive(message("om_second", text = "private-message-marker"), now) as FeishuGatewayDecision.Execute).task.toString().contains("private-message-marker"))
    }

    @Test fun credentialScopeCannotBeReplacedInsideExistingSession() {
        val gate = session(bound = true)
        assertThrows(IllegalArgumentException::class.java) { gate.commitAccess(gate.access.copy(connectionId = "other")) }
        assertThrows(IllegalArgumentException::class.java) { gate.commitAccess(gate.access.copy(credentialFingerprint = "b".repeat(64))) }
    }

    @Test fun corruptedOrFutureBindingStorageNeverSilentlyEnablesAccess() {
        val valid = FeishuGatewayCodec.encode(mapOf(access.connectionId to session(bound = true).snapshot()))
        val future = JSONObject(valid).put("version", 99)
        assertThrows(IllegalArgumentException::class.java) { FeishuGatewayCodec.decode(future.toString()) }
        val noOwner = JSONObject(valid)
        noOwner.getJSONArray("records").getJSONObject(0).remove("sender_open_id")
        noOwner.getJSONArray("records").getJSONObject(0).put("phone_control", true)
        assertThrows(IllegalArgumentException::class.java) { FeishuGatewayCodec.decode(noOwner.toString()) }
        val invalidOwner = JSONObject(valid)
        invalidOwner.getJSONArray("records").getJSONObject(0).put("sender_open_id", "bot")
        assertThrows(IllegalArgumentException::class.java) { FeishuGatewayCodec.decode(invalidOwner.toString()) }
    }
}
