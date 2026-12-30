package cn.pocket.assistant

import cn.pocket.assistant.core.Turn
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConversationStateTest {
    private val route = ConversationRoute("station", "model", false)
    private val base = SessionHistory.key(route.connectionId, route.modelId, route.control)
    private val old = "archive::100::$base"
    private fun fixture() = StoredState(selectedConnection = "station", selectedModel = "model", sessions = linkedMapOf(
        old to listOf(Turn("user", "旧对话限制：不要改音量"), Turn("assistant", "旧回复", native = "keep-native-verbatim")),
        base to listOf(Turn("user", "新的独立对话"))
    ))

    @Test fun legacyArchiveKeysRemainNormalHistoryAndEveryTurnIsPreserved() {
        val original = fixture()
        val migrated = ConversationState.migrate(original, false, 1000)
        assertEquals(original.sessions, migrated.sessions)
        assertEquals(base, migrated.activeConversationKey)
        assertTrue(migrated.archivedConversationKeys.isEmpty())
        assertEquals(setOf(old, base), ConversationState.list(migrated, false).toSet())
        assertEquals("keep-native-verbatim", migrated.sessions.getValue(old).last().native)
    }
    @Test fun openingAndContinuingOldHistoryUpdatesItsOwnIdentityOnly() {
        val before = ConversationState.migrate(fixture(), false, 1000)
        val opened = ConversationState.open(before, old, 2000)
        assertEquals(old, opened.activeConversationKey)
        val appended = opened.copy(sessions = opened.sessions + (old to (opened.sessions.getValue(old) + Turn("user", "继续"))))
        assertEquals(before.sessions.getValue(base), appended.sessions.getValue(base))
        assertEquals("继续", appended.sessions.getValue(old).last().text)
        assertEquals(before.sessions.keys, appended.sessions.keys)
    }
    @Test fun newConversationKeepsEarlierHistoryAndGetsItsOwnStableKey() {
        val original = ConversationState.migrate(fixture(), false, 1000)
        val fresh = ConversationState.fresh(original, route, 1001, "new-1")
        assertEquals(SessionHistory.newKey(route, "new-1"), fresh.activeConversationKey)
        assertEquals(original.sessions.getValue(base), fresh.sessions.getValue(base))
        assertEquals(original.sessions.getValue(old), fresh.sessions.getValue(old))
        assertTrue(fresh.sessions.getValue(fresh.activeConversationKey!!).isEmpty())
        assertTrue(fresh.archivedConversationKeys.isEmpty())
    }
    @Test fun archiveRestoreAndDeleteTouchOnlyTheChosenConversation() {
        val original = ConversationState.migrate(fixture(), false, 1000)
        val archived = ConversationState.archive(original, base, 1001)
        assertEquals(setOf(base), archived.archivedConversationKeys)
        assertNotEquals(base, archived.activeConversationKey)
        assertEquals(original.sessions.getValue(base), archived.sessions.getValue(base))
        assertEquals(listOf(base), ConversationState.list(archived, true))
        val restored = ConversationState.restore(archived, base, 1002)
        assertTrue(restored.archivedConversationKeys.isEmpty())
        val deleted = ConversationState.delete(restored, old, 1003)
        assertFalse(old in deleted.sessions)
        assertEquals(restored.activeConversationKey, deleted.activeConversationKey)
        assertEquals(restored.sessions.getValue(base), deleted.sessions.getValue(base))
        assertEquals(restored.sessions.keys - old, deleted.sessions.keys)
    }
    @Test fun deletingActiveChatStartsBlankAndPreservesAllOtherChats() {
        val original = ConversationState.migrate(fixture(), false, 1000)
        val deleted = ConversationState.delete(original, base, 2000)
        assertFalse(base in deleted.sessions)
        assertNotEquals(base, deleted.activeConversationKey)
        assertTrue(deleted.sessions.getValue(deleted.activeConversationKey!!).isEmpty())
        assertEquals(original.sessions.getValue(old), deleted.sessions.getValue(old))
    }
    @Test fun switchingModelAndControlModeReturnsToTheCorrectIndependentChat() {
        var state = ConversationState.migrate(fixture(), false, 1000)
        state = ConversationState.activate(state, route.copy(modelId = "other"), 1001)
        val other = requireNotNull(state.activeConversationKey)
        state = state.copy(sessions = state.sessions + (other to listOf(Turn("user", "other model"))))
        state = ConversationState.activate(state, route.copy(control = true), 1002)
        val controlled = state.activeConversationKey
        assertNotEquals(base, controlled)
        state = ConversationState.activate(state, route, 1003)
        assertEquals(base, state.activeConversationKey)
        state = ConversationState.activate(state, route.copy(modelId = "other"), 1004)
        assertEquals(other, state.activeConversationKey)
        assertEquals("other model", state.sessions.getValue(other).single().text)
    }
    @Test fun changedConnectionRetainsNativeHistoryReadOnlyAndCannotAutoReuseIt() {
        val original = ConversationState.migrate(fixture(), false, 1000).copy(sessions = fixture().sessions + ("unrelated::m::chat" to listOf(Turn("user", "别的连接"))))
        val detached = ConversationState.detachConnection(original, "station")
        assertEquals(original.sessions, detached.sessions)
        assertEquals(setOf(old, base), detached.readOnlyConversationKeys)
        assertNull(detached.activeConversationKey)
        val next = ConversationState.activate(detached, route, 2000)
        assertTrue(next.activeConversationKey !in detached.readOnlyConversationKeys)
        assertTrue(next.sessions.getValue(next.activeConversationKey!!).isEmpty())
        assertEquals(original.sessions.getValue(old), ConversationState.open(next, old, 2001).sessions.getValue(old))
    }
    @Test fun migrationCleansDanglingMetadataWithoutDeletingAnyHistory() {
        val original = fixture().copy(selectedConnection = null, selectedModel = null, activeConversationKey = "missing",
            archivedConversationKeys = setOf(old, "missing"), readOnlyConversationKeys = setOf(base, "missing"), conversationUpdatedAt = mapOf("missing" to 8L, base to -10L))
        val migrated = ConversationState.migrate(original, false, 1000)
        assertEquals(original.sessions, migrated.sessions)
        assertNull(migrated.activeConversationKey)
        assertEquals(setOf(old), migrated.archivedConversationKeys)
        assertEquals(setOf(base), migrated.readOnlyConversationKeys)
        assertEquals(mapOf(old to 100L, base to 0L), migrated.conversationUpdatedAt)
    }
    @Test fun conversationMetadataRoundTripsAndOlderVersionsRemainLoadable() {
        val state = fixture().copy(activeConversationKey = base, archivedConversationKeys = setOf(old), readOnlyConversationKeys = setOf(old), conversationUpdatedAt = mapOf(old to 100L, base to 200L))
        assertEquals(state, StateJson.decode(StateJson.encode(state)))
        assertEquals(state, StateJson.decode(JSONObject(StateJson.encode(state)).put("version", 2).toString()))
        val v1 = JSONObject(StateJson.encode(fixture())).put("version", 1)
        listOf("activeConversationKey", "archivedConversationKeys", "readOnlyConversationKeys", "conversationUpdatedAt").forEach(v1::remove)
        val migrated = ConversationState.migrate(StateJson.decode(v1.toString()), false, 1000)
        assertEquals(fixture().sessions, migrated.sessions)
        assertTrue(migrated.archivedConversationKeys.isEmpty())
    }
    @Test fun modelIdsContainingDelimitersAndEarliestTextKeysAreReadable() {
        val unusual = ConversationRoute("station", "vendor::model", true)
        assertEquals(unusual, SessionHistory.route(SessionHistory.newKey(unusual, "id")))
        assertEquals(ConversationRoute("station", "old-model", false), SessionHistory.route("station::old-model"))
        assertTrue(SessionHistory.belongsToConnection(SessionHistory.newKey(unusual, "id"), "station"))
        assertFalse(SessionHistory.belongsToConnection(SessionHistory.newKey(unusual, "id"), "sta"))
    }
}
