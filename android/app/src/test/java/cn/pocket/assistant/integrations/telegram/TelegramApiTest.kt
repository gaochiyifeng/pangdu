package cn.pocket.assistant.integrations.telegram

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramApiTest {

    private val sample = """
        {"ok":true,"result":[
          {"update_id":101,"message":{"message_id":5,"from":{"id":9001,"first_name":"林"},"chat":{"id":9001,"type":"private"},"text":"帮我看看今天天气"}},
          {"update_id":102,"message":{"message_id":6,"from":{"id":9001,"first_name":"林"},"chat":{"id":9001,"type":"private"},"text":"/start"}},
          {"update_id":103,"message":{"message_id":7,"from":{"id":9002,"first_name":"Z"},"chat":{"id":9002,"type":"private"},"photo":[{"file_id":"x"}]}},
          {"update_id":104,"message":{"message_id":8,"chat":{"id":9001,"type":"private"},"text":"sender missing"}}
        ]}
    """.trimIndent()

    @Test
    fun parsesOnlyTextMessages() {
        val messages = TelegramApi.parseUpdates(sample)
        assertEquals(2, messages.size)
        assertEquals("帮我看看今天天气", messages[0].text)
        assertEquals(101L, messages[0].updateId)
        assertEquals(9001L, messages[0].chatId)
        assertEquals("林", messages[0].fromName)
    }

    @Test
    fun ignoresStartCommandAndOtherChats() {
        val messages = TelegramApi.parseUpdates(sample)
        assertFalse(TelegramApi.shouldHandle(messages[1], 9001L, 9001L))
        assertFalse(TelegramApi.shouldHandle(messages[0], 0L, 0L)) // New and legacy unbound configurations deny all.
        assertFalse(TelegramApi.shouldHandle(messages[0], 42L, 42L))
        assertTrue(TelegramApi.shouldHandle(messages[0], 9001L, 9001L))
        assertFalse(TelegramApi.shouldHandle(messages[0].copy(fromId = 9002L), 9001L, 9001L))
        assertFalse(TelegramApi.shouldHandle(messages[0].copy(chatType = "group"), 9001L, 9001L))
        assertFalse(TelegramApi.shouldHandle(messages[0].copy(text = "/help"), 9001L, 9001L))
    }

    @Test
    fun onlyPersonalChatsCanBecomeExplicitBindingCandidates() {
        val message = TelegramApi.parseUpdates(sample).first()
        assertTrue(TelegramApi.isPersonalChat(message))
        assertFalse(TelegramApi.isPersonalChat(message.copy(chatId = -1001L, chatType = "supergroup")))
        assertFalse(TelegramApi.isPersonalChat(message.copy(chatId = 9002L)))
        assertFalse(TelegramApi.hasPersonalBinding(0L, 0L))
        assertFalse(TelegramApi.hasPersonalBinding(9001L, 9002L))
        assertTrue(TelegramApi.hasPersonalBinding(9001L, 9001L))
    }

    @Test
    fun legacyStoredConfigWithoutBoundUserRemainsUnbound() {
        val oldConfig = TelegramConfig.fromStoredJson(JSONObject().put("token", "not-a-real-token")
            .put("username", "sample_bot").put("chatId", 9001L))
        val noChatConfig = TelegramConfig.fromStoredJson(JSONObject().put("token", "not-a-real-token"))
        assertEquals(9001L, oldConfig?.chatId)
        assertEquals(0L, oldConfig?.userId)
        assertFalse(oldConfig!!.hasPersonalBinding)
        assertEquals(0L, noChatConfig?.chatId)
        assertFalse(noChatConfig!!.hasPersonalBinding)
        assertNull(TelegramConfig.fromStoredJson(JSONObject().put("token", " ")))
    }

    @Test
    fun persistedPollingCursorSkipsAlreadyCommittedUpdatesAfterRestart() {
        assertEquals(0L, TelegramApi.pollingOffset(-1L))
        assertEquals(102L, TelegramApi.pollingOffset(101L))
        assertTrue(TelegramApi.isNewUpdate(101L, 102L))
        assertFalse(TelegramApi.isNewUpdate(102L, 102L))
        assertFalse(TelegramApi.isNewUpdate(102L, 101L))
        val updates = TelegramApi.parseUpdateBatch(sample)
        assertEquals(listOf(101L, 102L, 103L, 104L), updates.map { it.updateId })
        assertNull(updates[2].message)
        assertNull(updates.last().message) // Updates without a sender still advance the cursor but cannot authorize.
        assertTrue(updates.all { it.updateId < TelegramApi.pollingOffset(104L) })
    }

    @Test
    fun botUsernameOnlyWhenOk() {
        assertEquals("pangdu_bot", TelegramApi.parseBotUsername("""{"ok":true,"result":{"username":"pangdu_bot"}}"""))
        assertNull(TelegramApi.parseBotUsername("""{"ok":false,"error_code":401}"""))
        assertNull(TelegramApi.parseBotUsername("not json"))
    }

    @Test
    fun buildsPollingAndSendRequests() {
        val first = TelegramApi.getUpdatesUrl("123:AA", offset = 0)
        assertTrue(first.contains("timeout=25"))
        assertFalse(first.contains("offset="))
        assertTrue(TelegramApi.getUpdatesUrl("123:AA", 88).contains("offset=88"))

        val body = TelegramApi.sendBody(9001, "你好 & 再见")
        assertTrue(body.contains("chat_id=9001"))
        assertTrue(body.contains("%26"))
        assertTrue(body.contains("disable_web_page_preview=true"))
    }

    @Test
    fun parsesSendResult() {
        assertTrue(TelegramApi.parseSent("""{"ok":true,"result":{"message_id":9}}"""))
        assertFalse(TelegramApi.parseSent("""{"ok":false,"description":"blocked"}"""))
    }
}
