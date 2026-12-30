package cn.pocket.assistant.integrations.weixin

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class WeixinProtocolTest {
    private val account = WeixinAccount("sample-secret", WeixinProtocol.BASE_URL, "bot", "owner")
    private val now = 1_800_000_000_000L
    private fun msg(id: String = "one", sender: String = "owner", time: Long = now) = WeixinMessage(id, sender, "测试资料", "context", time)

    @Test fun metadataUsesOfficialDecimalVersionAndDecimalUint32Base64() {
        assertEquals("65547", WeixinProtocol.versionCode("1.0.11"))
        val uin = String(Base64.getDecoder().decode(WeixinProtocol.randomUin()), Charsets.UTF_8).toLong()
        assertTrue(uin in 0..0xffffffffL)
        assertEquals("Pangdu/0.006", WeixinProtocol.baseInfo().getString("bot_agent"))
    }
    @Test fun onlyTrustedHttpsOriginsCanReceiveCredentials() {
        assertEquals(WeixinProtocol.BASE_URL, WeixinProtocol.trustedBase(WeixinProtocol.BASE_URL))
        for (url in listOf("http://ilinkai.weixin.qq.com", "https://weixin.qq.com.evil.example", "https://user:pass@ilinkai.weixin.qq.com", "https://ilinkai.weixin.qq.com/path", "https://ilinkai.weixin.qq.com?token=x", "https://127.0.0.1"))
            assertThrows(IllegalArgumentException::class.java) { WeixinProtocol.trustedBase(url) }
    }
    @Test fun confirmedLoginRequiresCompleteAccountAndTrustsNoArbitraryServer() {
        val data = JSONObject().put("status", "confirmed").put("bot_token", "secret").put("ilink_bot_id", "bot").put("ilink_user_id", "owner").put("baseurl", WeixinProtocol.BASE_URL)
        assertEquals("owner", WeixinProtocol.login(data).account!!.ownerId)
        data.put("baseurl", "https://evil.example")
        assertThrows(IllegalArgumentException::class.java) { WeixinProtocol.login(data) }
        data.put("baseurl", WeixinProtocol.BASE_URL).remove("ilink_user_id")
        assertThrows(Exception::class.java) { WeixinProtocol.login(data) }
    }
    @Test fun protocolErrorAndStaleSessionCannotBecomeSuccess() {
        for (value in listOf(JSONObject().put("ret", -14), JSONObject().put("errcode", 400), JSONObject().put("ret", 0.5)))
            assertThrows(WeixinApiException::class.java) { WeixinProtocol.checkError(value) }
    }
    @Test fun onlyFinalIdentifiedTextWithContextBecomesTaskInput() {
        fun wire(type: Int, state: Int, token: String) = JSONObject().put("message_id", 1001).put("from_user_id", "owner")
            .put("create_time_ms", now).put("message_type", type).put("message_state", state).put("context_token", token)
            .put("item_list", JSONArray().put(JSONObject().put("type", 1).put("text_item", JSONObject().put("text", "hello"))))
        val input = JSONObject().put("ret", 0).put("get_updates_buf", "cursor").put("msgs", JSONArray()
            .put(wire(1, 2, "ctx")).put(wire(2, 2, "ctx")).put(wire(1, 1, "ctx")).put(wire(1, 2, "")))
        val parsed = WeixinProtocol.updates(input)
        assertEquals(1, parsed.messages.size); assertEquals("1001", parsed.messages.single().id)
        assertEquals("cursor", parsed.cursor)
    }
    @Test fun ownerGateRejectsOtherSendersReplayAndOldMessages() {
        val original = WeixinRecord(account)
        assertNull(WeixinGate.accept(original, msg(sender = "stranger"), now))
        assertNull(WeixinGate.accept(original, msg(time = now - 120_001), now))
        assertNull(WeixinGate.accept(original, msg(time = now + 30_001), now))
        val accepted = requireNotNull(WeixinGate.accept(original, msg(), now))
        assertNull(WeixinGate.accept(accepted, msg(), now))
        assertFalse(accepted.allowPhoneControl)
        assertEquals(1, accepted.seen.size)
    }
    @Test fun fullLiveReplayWindowFailsClosedAndOldRecordsMayExpire() {
        val full = WeixinRecord(account, seen = (0 until WeixinGate.MAX_SEEN).associate { "m$it" to now })
        assertThrows(IllegalStateException::class.java) { WeixinGate.accept(full, msg(), now) }
        assertNotNull(WeixinGate.accept(full.copy(seen = full.seen.mapValues { now - 600_001 }), msg(), now))
    }
    @Test fun responseIsBoundToOriginalOwnerAndContext() {
        val sent = WeixinProtocol.send(account, msg(), "回复", "stable-id").getJSONObject("msg")
        assertEquals("owner", sent.getString("to_user_id")); assertEquals("context", sent.getString("context_token"))
        assertEquals("stable-id", sent.getString("client_id")); assertEquals(2, sent.getInt("message_type"))
        assertThrows(IllegalArgumentException::class.java) { WeixinProtocol.send(account, msg(sender = "other"), "回复", "id") }
    }
    @Test fun persistedRecordKeepsReplayGuardButNeverMessageBodyOrContext() {
        val original = WeixinRecord(account, "cursor", true, mapOf("one" to now))
        val encoded = WeixinStoreCodec.encode(original)
        assertEquals(original, WeixinStoreCodec.decode(encoded))
        assertFalse(encoded.contains("context_token")); assertFalse(encoded.contains("测试资料"))
        assertFalse(account.toString().contains("sample-secret"))
    }
}
