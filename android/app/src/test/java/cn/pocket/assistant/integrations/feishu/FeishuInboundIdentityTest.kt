package cn.pocket.assistant.integrations.feishu

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FeishuInboundIdentityTest {
    private val now = 1_800_000_000_000L
    private val access = FeishuGatewayAccess("channel", "a".repeat(64), "ou_owner", true, "oc_chat")
    private val message = FeishuInboundMessage("evt_1", "om_1", "oc_chat", "p2p", "text",
        "private-body", "ou_owner", "user", now)

    @Test fun wrongChatAndInvalidIdsDoNotConsumeEitherIdentity() {
        val gate = FeishuGatewaySession(FeishuGatewayRecord(access))
        for (invalid in listOf(message.copy(chatId = "oc_other"), message.copy(senderOpenId = "ou_other"),
            message.copy(chatId = ""), message.copy(eventId = ""), message.copy(eventId = "../bad"),
            message.copy(chatId = "oc_other", text = "/stop"))) {
            assertEquals(FeishuGatewayDecision.Ignore, gate.receive(invalid, now))
        }
        assertTrue(gate.snapshot().seenEventIds.isEmpty())
        assertTrue(gate.snapshot().seenMessageIds.isEmpty())
        assertTrue(gate.receive(message, now) is FeishuGatewayDecision.Execute)
    }

    @Test fun dedupIsBoundToEitherPlatformIdButNotToTextOrTheSenderAlone() {
        val gate = FeishuGatewaySession(FeishuGatewayRecord(access))
        assertTrue(gate.receive(message, now) is FeishuGatewayDecision.Execute)
        val json = FeishuGatewayCodec.encode(mapOf(access.connectionId to gate.snapshot()))
        assertFalse(json.contains("private-body"))
        val restored = FeishuGatewaySession(FeishuGatewayCodec.decode(json).getValue(access.connectionId))
        assertEquals(access, restored.access)
        assertEquals(FeishuGatewayDecision.Ignore, restored.receive(message.copy(messageId = "om_2"), now))
        assertEquals(FeishuGatewayDecision.Ignore, restored.receive(message.copy(eventId = "evt_2"), now))
        assertTrue(restored.receive(message.copy(eventId = "evt_2", messageId = "om_2"), now)
            is FeishuGatewayDecision.Execute)
        val later = now + FeishuGatewaySession.DEDUP_TTL_MS + 1
        assertTrue(restored.receive(message.copy(createTimeMillis = later), later) is FeishuGatewayDecision.Execute)
    }

    @Test fun sameFailedBindingEventWithNewMessageIdsUsesOneAttempt() {
        val gate = FeishuGatewaySession(FeishuGatewayRecord(FeishuGatewayAccess("channel", "a".repeat(64)))) { "ABCD2345" }
        gate.beginBinding(now)
        repeat(8) { gate.receive(message.copy(messageId = "om_bad_$it"), now) }
        assertNotNull(gate.challenge)
        assertEquals(FeishuGatewayDecision.Bind("ou_owner"),
            gate.receive(message.copy(messageId = "om_bind", eventId = "evt_bind", text = "绑定 ABCD2345"), now))
    }

    @Test fun legacyRecordKeepsMessageReplayProtectionAndMalformedNewFieldsFailClosed() {
        val raw = JSONObject(FeishuGatewayCodec.encode(mapOf("channel" to FeishuGatewayRecord(access, mapOf("om_1" to now)))))
        val item = raw.getJSONArray("records").getJSONObject(0)
        item.remove("events")
        item.remove("bound_chat_id")
        val legacy = FeishuGatewayCodec.decode(raw.toString()).getValue("channel")
        assertNull(legacy.access.boundChatId)
        assertEquals(FeishuGatewayDecision.Ignore, FeishuGatewaySession(legacy).receive(message, now))
        item.put("events", JSONObject().put("../event", now))
        assertThrows(IllegalArgumentException::class.java) { FeishuGatewayCodec.decode(raw.toString()) }
        item.put("events", JSONObject()).put("bound_chat_id", 42)
        assertThrows(IllegalArgumentException::class.java) { FeishuGatewayCodec.decode(raw.toString()) }
    }

    @Test fun parsingNeverConvertsNumbersOrNullIntoStringIdentities() {
        val header = FeishuProtocolTest.fixture().apply { getJSONObject("header").put("app_id", 123) }
        assertThrows(IllegalArgumentException::class.java) { FeishuEventParser.parse(header.toString().toByteArray(), "123") }
        for (bad in listOf(JSONObject.NULL, 1, true)) {
            val event = FeishuProtocolTest.fixture().apply { getJSONObject("header").put("event_id", bad) }
            assertThrows(IllegalArgumentException::class.java) { FeishuEventParser.parse(event.toString().toByteArray(), "cli_test") }
        }
        val content = FeishuProtocolTest.fixture().apply {
            getJSONObject("event").getJSONObject("message").put("content", JSONObject().put("text", 123).toString())
        }
        assertNull(FeishuEventParser.parse(content.toString().toByteArray(), "cli_test"))
    }
}
