package cn.pocket.assistant

import cn.pocket.assistant.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionHistoryTest {
    @Test fun partialToolBatchRetainsNativeAndCompletedResultsAndClosesOnlyMissingResults() {
        val calls = listOf(ToolCall("one", "open_app", "{}"), ToolCall("two", "read_screen", "{}"))
        val history = listOf(Turn("user", "打开应用"), Turn("assistant", "", calls, native = "opaque"),
            Turn("tool", "{\"ok\":true,\"action_accepted\":true}", toolCallId = "one"))
        val sealed = SessionHistory.closePending(history)
        assertEquals(history, sealed.take(history.size))
        assertEquals(4, sealed.size)
        assertEquals("two", sealed.last().toolCallId)
        assertEquals("result_unavailable", JSONObject(sealed.last().text).getString("code"))
        assertFalse(JSONObject(sealed.last().text).getBoolean("ok"))
    }

    @Test fun sealedHistoryRemainsValidForProtocolAndDoesNotDuplicateResults() {
        val history = listOf(Turn("user", "操作"), Turn("assistant", "", listOf(ToolCall("one", "read_screen", "{}"))))
        val sealed = SessionHistory.closePending(history)
        assertEquals(sealed, SessionHistory.closePending(sealed))
        val c = Connection("a", "openai", "test", "https://example.test/v1", "test-key", Protocol.CHAT_COMPLETIONS)
        val payload = ProtocolCodec.request(c, "model", sealed + Turn("assistant", "任务停止"), emptyList(), "auto")
        assertEquals("one", payload.getJSONArray("messages").getJSONObject(2).getString("tool_call_id"))
    }

    @Test fun controlAndChatNeverReuseOneAnothersHistory() {
        assertNotEquals(SessionHistory.key("a", "m", false), SessionHistory.key("a", "m", true))
        assertNotEquals(SessionHistory.key("a", "m", true), SessionHistory.key("b", "m", true))
        assertNotEquals(SessionHistory.key("a", "m", true), SessionHistory.key("a", "other", true))
    }

    @Test fun deletingConnectionCoversArchivesWithoutMatchingOtherConnections() {
        val key = SessionHistory.key("a", "m", true)
        assertTrue(SessionHistory.belongsToConnection(key, "a"))
        assertTrue(SessionHistory.belongsToConnection("archive::123456::$key", "a"))
        assertEquals(key, SessionHistory.canonicalKey("archive::123456::$key"))
        assertFalse(SessionHistory.belongsToConnection("ab::m::control", "a"))
        assertFalse(SessionHistory.belongsToConnection("archive::123456::b::m::control", "a"))
    }
}
