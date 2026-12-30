package cn.pocket.assistant

import cn.pocket.assistant.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StateJsonTest {
    @Test fun perReplyModelSurvivesSerializationAndDoesNotRetagOlderMessages() {
        val models = listOf(
            ReplyModel("openai", "gpt-5-codex", "Coding", "high"),
            ReplyModel("custom", "anthropic/claude-opus", "Writing", "auto"),
            ReplyModel("custom", "gemini-3-pro", "Search", "low"),
            ReplyModel("openai", "gpt-4o", "GPT", "auto")
        )
        val replies = listOf(Turn("assistant", "old")) + models.map { Turn("assistant", "ok", replyModel = it) }
        val state = StoredState(sessions = mapOf("thread" to replies))
        val restored = StateJson.decode(StateJson.encode(state)).sessions.getValue("thread")
        assertEquals(replies, restored)
        assertEquals(listOf(null, "codex", "claude", "gemini", null), restored.map { it.replyModel?.character() })
        assertEquals("claude", ReplyModel("anthropic", "opus", "custom", "").character())
        assertNull(ReplyModel("openai", "notcodex", "unrelated", "").character())
    }

    @Test fun encryptedStorePayloadRoundTripsCredentialsAndNativeStateWithoutMixingSessions() {
        val a = Connection("a", "anthropic", "我的中转", "https://one.example/v1", "test-only-key-a", Protocol.ANTHROPIC,
            effortMapping = mapOf("ultra" to "max"), maxOutputTokens = 8192)
        val b = Connection("b", "openai", "第二个中转", "https://two.example/v1", "test-only-key-b", Protocol.CHAT_COMPLETIONS,
            chatTokenParameter = "max_completion_tokens", streaming = false)
        val call = ToolCall("tool-1", "read_screen", "{}")
        val native = JSONObject().put("payload", JSONObject().put("signature", "opaque-signature")).toString()
        val state = StoredState(
            listOf(SavedConnection(a, listOf(ModelInfo("same-id", "名称", 200000, "{\"owned_by\":\"upstream\"}")), "same-id"),
                SavedConnection(b, listOf(ModelInfo("same-id", "同名型号")), error = "未测试")),
            "a", "same-id", mapOf("a::same-id" to listOf(Turn("user", "中文 🧋"), Turn("assistant", "", listOf(call), native = native),
                Turn("tool", "{\"ok\":true}", toolCallId = "tool-1")), "b::same-id" to listOf(Turn("user", "独立会话"))))
        val restored = StateJson.decode(StateJson.encode(state))
        assertEquals(state, restored)
        assertTrue(restored.connections[0].ready)
        assertFalse(restored.connections[1].ready)
        assertEquals("opaque-signature", JSONObject(restored.sessions.getValue("a::same-id")[1].native!!).getJSONObject("payload").getString("signature"))
        assertEquals("独立会话", restored.sessions.getValue("b::same-id").single().text)
    }

    @Test fun previouslyVerifiedModelMustStillExistInCatalog() {
        val c = Connection("a", "openai", "中转", "https://one.example", "test", Protocol.RESPONSES)
        assertFalse(SavedConnection(c, listOf(ModelInfo("new-model", "新型号")), "removed-model").ready)
        assertFalse(SavedConnection(c, listOf(ModelInfo("new-model", "新型号"))).ready)
    }

    @Test fun olderSchemaWithoutTokenParameterLoadsItsOriginalDefault() {
        val c = Connection("a", "openai", "中转", "https://one.example", "test", Protocol.CHAT_COMPLETIONS)
        val json = JSONObject(StateJson.encode(StoredState(listOf(SavedConnection(c)))))
        json.getJSONArray("connections").getJSONObject(0).remove("chatTokenParameter")
        json.getJSONArray("connections").getJSONObject(0).remove("streaming")
        assertEquals("max_tokens", StateJson.decode(json.toString()).connections.single().connection.chatTokenParameter)
        assertTrue(StateJson.decode(json.toString()).connections.single().connection.streaming)
    }

    @Test(expected = IllegalArgumentException::class)
    fun unsupportedStorageVersionIsNotSilentlyReset() {
        StateJson.decode("{\"version\":999,\"connections\":[]}")
    }

    @Test fun previousVersionLoadsWithoutPersonalizationFields() {
        val original = StoredState()
        val json = JSONObject(StateJson.encode(original))
        json.remove("memories"); json.remove("assistantStyle")
        assertEquals(original, StateJson.decode(json.toString()))
    }

    @Test fun personalPreferencesRoundTripButScreenImagesNeverPersist() {
        val state = StoredState(memories = listOf("偏好简短中文答复"), assistantStyle = "简洁",
            sessions = mapOf("a::m::control" to listOf(Turn("user", "截图", imageDataUrl = "data:image/png;base64,c2VjcmV0"))))
        val encoded = StateJson.encode(state)
        assertFalse(encoded.contains("c2VjcmV0"))
        val restored = StateJson.decode(encoded)
        assertEquals(state.memories, restored.memories)
        assertEquals(state.assistantStyle, restored.assistantStyle)
        assertNull(restored.sessions.getValue("a::m::control").single().imageDataUrl)
    }
}
