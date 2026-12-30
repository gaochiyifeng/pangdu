package cn.pocket.assistant

import cn.pocket.assistant.context.*
import cn.pocket.assistant.core.*
import org.junit.Assert.*
import org.junit.Test

class ConversationIsolationV009Test {
    private val route = ConversationRoute("relay", "model", false)
    private val modelKey = ConversationModelOptions.modelKey("relay", "model")

    @Test fun preferencesSurviveRestartAndStayWithinConversationAndModel() {
        var state = ConversationState.fresh(StoredState(), route, 1, "a")
        val a = state.activeConversationKey!!
        state = ConversationState.fresh(state, route, 2, "b")
        val b = state.activeConversationKey!!
        val aOptions = ConversationModelOptions(ContextOptions(4096, false), "ultra", "enabled", 2048)
        val bOptions = ConversationModelOptions(ContextOptions(8192), "low")
        state = state.copy(conversationModelOptions = mapOf(a to mapOf(modelKey to aOptions), b to mapOf(modelKey to bOptions)))
        val restored = StateJson.decode(StateJson.encode(state))
        assertEquals(aOptions, restored.conversationModelOptions[a]?.get(modelKey))
        assertEquals(bOptions, restored.conversationModelOptions[b]?.get(modelKey))
        val switched = ConversationState.switchRoute(ConversationState.open(restored, a, 3), route.copy(modelId = "different"), 4)
        assertEquals(a, switched.activeConversationKey)
        assertNull(switched.conversationModelOptions[a]?.get(ConversationModelOptions.modelKey("relay", "different")))
        assertEquals(aOptions, switched.conversationModelOptions[a]?.get(modelKey))
        val deleted = ConversationState.delete(switched, a, 5)
        assertFalse(deleted.conversationModelOptions.containsKey(a))
        assertEquals(bOptions, deleted.conversationModelOptions[b]?.get(modelKey))
    }

    @Test fun oldStateKeepsHistoryWithoutInventingSharedConversationPreferences() {
        val state = ConversationState.fresh(StoredState(), route, 1, "old")
        val encoded = org.json.JSONObject(StateJson.encode(state)).put("version", 6).apply {
            remove("conversationModelOptions"); remove("conversationSummaries")
        }
        val restored = StateJson.decode(encoded.toString())
        assertEquals(state.sessions, restored.sessions)
        assertTrue(restored.conversationModelOptions.isEmpty())
        assertTrue(restored.conversationSummaries.isEmpty())
    }

    @Test fun serializedSummaryIsBoundToConversationAndDroppedWithIt() {
        var state = ConversationState.fresh(StoredState(), route, 1, "one")
        val key = state.activeConversationKey!!
        val summary = ContextSummarySnapshot(key, "route", 3, "a".repeat(64), "summary", 1024)
        state = state.copy(conversationSummaries = mapOf(key to summary))
        assertEquals(summary, StateJson.decode(StateJson.encode(state)).conversationSummaries[key])
        val forged = state.copy(conversationSummaries = mapOf(key to summary.copy(conversationId = "another")))
        assertTrue(StateJson.decode(StateJson.encode(forged)).conversationSummaries.isEmpty())
        assertTrue(ConversationState.delete(state, key, 2).conversationSummaries.isEmpty())
    }
}
