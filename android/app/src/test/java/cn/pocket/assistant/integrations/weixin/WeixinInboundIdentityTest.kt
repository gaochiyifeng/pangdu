package cn.pocket.assistant.integrations.weixin

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WeixinInboundIdentityTest {
    private val now = 1_800_000_000_000L
    private val record = WeixinRecord(WeixinAccount("fixture", WeixinProtocol.BASE_URL, "bot", "owner"))
    private fun text(value: Any) = JSONObject().put("type", 1).put("text_item", JSONObject().put("text", value))
    private fun wire() = JSONObject().put("message_id", 12345L).put("from_user_id", "owner").put("to_user_id", "bot")
        .put("message_type", 1).put("message_state", 2).put("context_token", "private-token")
        .put("create_time_ms", now).put("item_list", JSONArray().put(text("private-body")))
    private fun parse(row: JSONObject) = WeixinProtocol.updates(JSONObject().put("msgs", JSONArray().put(row))).messages.singleOrNull()

    @Test fun recipientAndOwnerMustMatchBeforeAnIdCanBeConsumed() {
        val message = requireNotNull(parse(wire()))
        assertNull(WeixinGate.accept(record, message.copy(senderId = "other"), now))
        val wrongDestination = requireNotNull(parse(wire().put("to_user_id", "other-bot")))
        assertNull(WeixinGate.accept(record, wrongDestination, now))
        val accepted = requireNotNull(WeixinGate.accept(record, message, now))
        val encoded = WeixinStoreCodec.encode(accepted)
        assertFalse(encoded.contains("private-token"))
        assertFalse(encoded.contains("private-body"))
        val replay = requireNotNull(parse(wire().put("message_id", "12345").put("context_token", "new-token")))
        assertNull(WeixinGate.accept(WeixinStoreCodec.decode(encoded), replay, now))
        assertNotNull(WeixinGate.accept(accepted, message.copy(id = "12346"), now))
    }

    @Test fun omittedRecipientUsesTheAuthenticatedAccountButExplicitInvalidValuesAreRejected() {
        val legacy = requireNotNull(parse(wire().apply { remove("to_user_id") }))
        assertNull(legacy.recipientId)
        assertNotNull(WeixinGate.accept(record, legacy, now))
        for (field in listOf("to_user_id", "from_user_id", "context_token")) {
            for (bad in listOf(JSONObject.NULL, false, 12, JSONObject(), "", " padded ", "a\u0000b")) {
                assertNull(field, parse(wire().put(field, bad)))
            }
        }
        for (bad in listOf(JSONObject.NULL, false, JSONObject(), 1.5, "", "id\n")) {
            assertNull(parse(wire().put("message_id", bad)))
        }
        assertNull(parse(wire().put("message_type", 1.2)))
        assertNull(parse(wire().put("message_state", 2.1)))
        assertNull(parse(wire().put("create_time_ms", 1.5)))
    }

    @Test fun groupOrPartiallyReadableInstructionsNeverBecomeTextOnlyCommands() {
        assertNull(parse(wire().put("group_id", "room")))
        assertNull(parse(wire().put("item_list", JSONArray().put(text("停止")).put(JSONObject().put("type", 2)))))
        assertNull(parse(wire().put("item_list", JSONArray().put(text("停止")).put(text(JSONObject.NULL)))))
        assertNull(parse(wire().put("item_list", JSONArray().put(text("a\u0000b")))))
        assertEquals("第一行\n第二行", parse(wire().put("item_list", JSONArray().put(text("第一行")).put(text("第二行"))))?.text)
    }

    @Test fun directGatewayFixturesCannotBypassMessageValidation() {
        val message = requireNotNull(parse(wire()))
        for (bad in listOf(message.copy(id = ""), message.copy(id = "a\u0000b"), message.copy(contextToken = ""),
            message.copy(text = " "), message.copy(text = "x".repeat(WeixinProtocol.MAX_TEXT + 1)))) {
            assertNull(WeixinGate.accept(record, bad, now))
        }
    }
}
