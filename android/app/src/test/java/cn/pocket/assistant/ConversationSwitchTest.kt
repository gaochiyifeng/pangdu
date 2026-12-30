package cn.pocket.assistant

import cn.pocket.assistant.attachments.AttachmentKind
import cn.pocket.assistant.attachments.AttachmentRef
import cn.pocket.assistant.core.Turn
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConversationSwitchTest {
    private val first = ConversationRoute("openai-station", "gpt-test", false)
    private val second = ConversationRoute("claude-station", "claude-test", false)
    private val key = SessionHistory.newKey(first, "stable-chat-id")
    private val otherKey = SessionHistory.newKey(second, "separate-existing-chat")
    private fun fixture(): StoredState = StoredState(
        selectedConnection = first.connectionId, selectedModel = first.modelId,
        sessions = linkedMapOf(key to listOf(Turn("user", "记住这次任务"), Turn("assistant", "已收到", native = "opaque-first-provider")),
            otherKey to listOf(Turn("user", "不要切到这个已有的其他对话"))),
        activeConversationKey = key,
        projects = listOf(LocalProject("p", "旅行")), conversationProjects = mapOf(key to "p"), selectedProjectFilter = "p",
        conversationUpdatedAt = mapOf(key to 1L, otherKey to 2L)
    )

    @Test fun explicitModelSwitchKeepsCurrentIdentityHistoryProjectAndOtherConversation() {
        val before = fixture()
        val after = ConversationState.switchRoute(before, second, 10)
        assertEquals(key, after.activeConversationKey)
        assertEquals(before.sessions, after.sessions)
        assertEquals(before.sessions.keys, after.sessions.keys)
        assertEquals(before.conversationProjects, after.conversationProjects)
        assertEquals(before.projects, after.projects)
        assertEquals("p", after.selectedProjectFilter)
        assertEquals(second, ConversationState.route(after, key))
        assertEquals(second.connectionId, after.selectedConnection)
        assertEquals(second.modelId, after.selectedModel)
        assertEquals(2, after.conversationContextStarts[key])
        assertEquals("opaque-first-provider", after.sessions.getValue(key).last().native)
    }

    @Test fun repeatedSameRouteDoesNotMoveBoundaryButSwitchingBackDoes() {
        val switched = ConversationState.switchRoute(fixture(), second, 10)
        val continued = switched.copy(sessions = switched.sessions + (key to switched.sessions.getValue(key) + Turn("assistant", "第二个模型回复", native = "opaque-second-provider")))
        val same = ConversationState.switchRoute(continued, second, 11)
        assertEquals(2, same.conversationContextStarts[key])
        val back = ConversationState.switchRoute(same, first, 12)
        assertEquals(key, back.activeConversationKey)
        assertEquals(3, back.conversationContextStarts[key])
        assertEquals(first, SessionHistory.route(back, key))
        assertEquals(continued.sessions, back.sessions)
    }

    @Test fun routeAndContextBoundarySurviveRestartAndOverrideLegacyKey() {
        val switched = ConversationState.switchRoute(fixture(), second, 10)
        assertEquals(first, SessionHistory.route(key))
        val restored = StateJson.decode(StateJson.encode(switched))
        assertEquals(switched, restored)
        val migrated = ConversationState.migrate(restored, true, 100)
        assertEquals(key, migrated.activeConversationKey)
        assertEquals(second, ConversationState.route(migrated, key))
        assertEquals(second.modelId, migrated.selectedModel)
        assertEquals(2, migrated.conversationContextStarts[key])
        assertEquals(switched.sessions, migrated.sessions)
    }

    @Test fun removingHistoricalConnectionDoesNotDetachChatRoutedToAnotherConnection() {
        val switched = ConversationState.switchRoute(fixture(), second, 10)
        val oldRemoved = ConversationState.detachConnection(switched, first.connectionId)
        assertEquals(key, oldRemoved.activeConversationKey)
        assertFalse(key in oldRemoved.readOnlyConversationKeys)
        assertTrue(SessionHistory.belongsToConnection(oldRemoved, key, second.connectionId))
        assertFalse(SessionHistory.belongsToConnection(oldRemoved, key, first.connectionId))
        val activeRemoved = ConversationState.detachConnection(oldRemoved, second.connectionId)
        assertNull(activeRemoved.activeConversationKey)
        assertTrue(key in activeRemoved.readOnlyConversationKeys)
        assertTrue(otherKey in activeRemoved.readOnlyConversationKeys)
        assertEquals(switched.sessions, activeRemoved.sessions)
    }

    @Test fun explicitSelectionCanContinueReadOnlyHistoryAndResetsChangedCredentialBoundary() {
        val detached = ConversationState.detachConnection(fixture(), first.connectionId)
        val opened = ConversationState.open(detached, key, 10)
        assertTrue(key in opened.readOnlyConversationKeys)
        val continued = ConversationState.switchRoute(opened, first, 11)
        assertEquals(key, continued.activeConversationKey)
        assertFalse(key in continued.readOnlyConversationKeys)
        assertEquals(2, continued.conversationContextStarts[key])
        assertEquals(opened.sessions, continued.sessions)
    }

    @Test fun archiveAndDeleteUseCurrentRouteAndCleanOnlyDeletedMetadata() {
        val switched = ConversationState.switchRoute(fixture(), second, 10)
        val archived = ConversationState.archive(switched, key, 11)
        assertTrue(key in archived.archivedConversationKeys)
        assertEquals(second, ConversationState.route(archived, archived.activeConversationKey!!))
        assertEquals("p", archived.conversationProjects[archived.activeConversationKey])
        assertEquals(second, archived.conversationRoutes[key])
        val deleted = ConversationState.delete(archived, key, 12)
        assertFalse(key in deleted.sessions)
        assertFalse(key in deleted.conversationRoutes)
        assertFalse(key in deleted.conversationContextStarts)
        assertFalse(key in deleted.conversationProjects)
        assertEquals(archived.activeConversationKey, deleted.activeConversationKey)
        assertEquals(switched.sessions[otherKey], deleted.sessions[otherKey])
    }

    @Test fun explicitNewChatStillCreatesSeparateIdentityWithCurrentRoute() {
        val switched = ConversationState.switchRoute(fixture(), second, 10)
        val fresh = ConversationState.fresh(switched, second, 11, "new-explicit-chat")
        assertNotEquals(key, fresh.activeConversationKey)
        assertEquals(switched.sessions.getValue(key), fresh.sessions.getValue(key))
        assertEquals(second, ConversationState.route(fresh, fresh.activeConversationKey!!))
        assertEquals(0, fresh.conversationContextStarts[fresh.activeConversationKey])
    }

    @Test fun initialModelChoiceCreatesOneBlankChatWithoutOpeningAnotherChat() {
        val state = fixture().copy(activeConversationKey = null)
        val switched = ConversationState.switchRoute(state, second, 10)
        assertNotEquals(otherKey, switched.activeConversationKey)
        assertEquals(state.sessions.size + 1, switched.sessions.size)
        assertTrue(switched.sessions.getValue(switched.activeConversationKey!!).isEmpty())
        assertEquals(state.sessions.getValue(otherKey), switched.sessions.getValue(otherKey))
    }

    @Test fun legacyVersionFourFallsBackToKeyAndMigrationClampsBoundaryMetadata() {
        val json = JSONObject(StateJson.encode(fixture())).put("version", 4)
        json.remove("conversationRoutes"); json.remove("conversationContextStarts")
        val restored = StateJson.decode(json.toString())
        assertEquals(first, ConversationState.route(restored, key))
        assertTrue(restored.conversationContextStarts.isEmpty())
        val invalid = restored.copy(conversationRoutes = mapOf(key to second, "missing" to first),
            conversationContextStarts = mapOf(key to 999, otherKey to -3, "missing" to 7))
        val clean = ConversationState.migrate(invalid, false, 100)
        assertEquals(mapOf(key to second), clean.conversationRoutes)
        assertEquals(mapOf(key to 2, otherKey to 0), clean.conversationContextStarts)
    }

    @Test fun attachmentOnlyConversationAppearsWithFilenameAndSurvivesRouteSwitch() {
        val ref = AttachmentRef("12345678-1234-1234-1234-123456789abc", "空调说明.md", "text/plain", AttachmentKind.TEXT, 8, "a".repeat(64))
        val state = fixture().copy(sessions = mapOf(key to listOf(Turn("user", "", attachments = listOf(ref)))))
        assertEquals("空调说明.md", ConversationState.title(state.sessions.getValue(key)))
        assertEquals(listOf(key), ConversationState.list(state, false))
        val switched = ConversationState.switchRoute(state, second, 10)
        assertEquals(listOf(ref), switched.sessions.getValue(key).single().attachments)
        assertEquals(listOf(key), ConversationState.list(switched, false))
    }

    @Test fun routeActivationFindsOverrideInsteadOfStaleKeyRoute() {
        val switched = ConversationState.switchRoute(fixture(), second, 10)
        val active = ConversationState.activate(switched, second, 11)
        assertEquals(key, active.activeConversationKey)
        assertEquals(switched.sessions, active.sessions)
    }
}
