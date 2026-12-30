package cn.pocket.assistant

import cn.pocket.assistant.core.Turn
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProjectStateTest {
    private val route = ConversationRoute("station", "model", false)
    private val first = SessionHistory.newKey(route, "first")
    private val second = SessionHistory.newKey(route, "second")
    private fun fixture() = StoredState(
        selectedConnection = route.connectionId, selectedModel = route.modelId, activeConversationKey = first,
        sessions = linkedMapOf(first to listOf(Turn("user", "项目一内容"), Turn("assistant", "已完成", native = "original-native")),
            second to listOf(Turn("user", "另一条记录"))),
        projects = listOf(LocalProject("p_work", "工作"), LocalProject("p_home", "家庭")),
        conversationProjects = mapOf(first to "p_work"), conversationUpdatedAt = mapOf(first to 10L, second to 20L)
    )

    @Test fun namesNormalizeAndRejectBlankDuplicateLongOrControlInput() {
        val state = ProjectState.create(StoredState(), "  Ｗｏｒｋ   Notes  ", "project")
        assertEquals("Work Notes", state.projects.single().name)
        listOf("", "   ", "wORK notes", "x".repeat(41), "工作\n计划", "\t项目").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { ProjectState.create(state, bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { ProjectState.create(state, "不同名称", "project") }
        assertThrows(IllegalArgumentException::class.java) { ProjectState.create(state, "另一个", ProjectState.ALL) }
    }

    @Test fun creationSelectsProjectWithoutSwitchingChatAndRenameKeepsIdentity() {
        val before = fixture()
        val created = ProjectState.create(before, "学习", "p_study")
        assertEquals("p_study", created.selectedProjectFilter)
        assertEquals(before.activeConversationKey, created.activeConversationKey)
        assertEquals(before.sessions, created.sessions)
        val renamed = ProjectState.rename(created, "p_work", "开发")
        assertEquals("开发", renamed.projects.first { it.id == "p_work" }.name)
        assertEquals(before.conversationProjects, renamed.conversationProjects)
        assertThrows(IllegalArgumentException::class.java) { ProjectState.rename(renamed, "p_work", "家庭") }
    }

    @Test fun movingChangesOnlyClassificationEvenForArchivedReadonlyConversation() {
        val before = fixture().copy(archivedConversationKeys = setOf(second), readOnlyConversationKeys = setOf(second))
        val moved = ProjectState.move(before, second, "p_home")
        assertEquals(before.copy(conversationProjects = before.conversationProjects + (second to "p_home")), moved)
        assertEquals(before, ProjectState.move(moved, second, null))
        assertThrows(IllegalArgumentException::class.java) { ProjectState.move(before, "missing", "p_home") }
        assertThrows(IllegalArgumentException::class.java) { ProjectState.move(before, first, "missing") }
    }

    @Test fun deletingProjectNeverDeletesOrRedirectsConversations() {
        val before = fixture().copy(selectedProjectFilter = "p_work", archivedConversationKeys = setOf(second), readOnlyConversationKeys = setOf(first))
        val deleted = ProjectState.delete(before, "p_work")
        assertEquals(before.sessions, deleted.sessions)
        assertEquals(before.activeConversationKey, deleted.activeConversationKey)
        assertEquals(before.archivedConversationKeys, deleted.archivedConversationKeys)
        assertEquals(before.readOnlyConversationKeys, deleted.readOnlyConversationKeys)
        assertEquals(before.conversationUpdatedAt, deleted.conversationUpdatedAt)
        assertEquals(before.selectedConnection, deleted.selectedConnection)
        assertEquals(before.selectedModel, deleted.selectedModel)
        assertEquals("original-native", deleted.sessions.getValue(first).last().native)
        assertTrue(deleted.conversationProjects.isEmpty())
        assertEquals(ProjectState.ALL, deleted.selectedProjectFilter)
        assertEquals(listOf(LocalProject("p_home", "家庭")), deleted.projects)
    }

    @Test fun selectionFiltersWithoutChangingActiveChatAndArchiveIsIndependent() {
        val before = fixture().copy(archivedConversationKeys = setOf(first))
        val selected = ProjectState.select(before, "p_home")
        assertEquals(before.copy(selectedProjectFilter = "p_home"), selected)
        assertTrue(ProjectState.matches(before, first, ProjectState.ALL))
        assertTrue(ProjectState.matches(before, first, "p_work"))
        assertFalse(ProjectState.matches(before, second, "p_work"))
        assertTrue(ProjectState.matches(before, second, ProjectState.UNCLASSIFIED))
        assertFalse(ProjectState.matches(before, first, ProjectState.UNCLASSIFIED))
        assertEquals(listOf(first), ConversationState.list(before, true).filter { ProjectState.matches(before, it, "p_work") })
    }

    @Test fun newChatInheritsSelectedProjectOrActiveProjectButUnclassifiedIsExplicit() {
        val before = fixture()
        val fromAll = ConversationState.fresh(before, route, 30, "all-new")
        assertEquals("p_work", fromAll.conversationProjects[fromAll.activeConversationKey])
        val fromHome = ConversationState.fresh(ProjectState.select(before, "p_home"), route, 31, "home-new")
        assertEquals("p_home", fromHome.conversationProjects[fromHome.activeConversationKey])
        val plain = ConversationState.fresh(ProjectState.select(before, ProjectState.UNCLASSIFIED), route, 32, "plain-new")
        assertNull(plain.conversationProjects[plain.activeConversationKey])
        assertEquals(before.sessions.getValue(first), plain.sessions.getValue(first))
    }

    @Test fun switchingModelAndControlModeDoesNotReuseOtherProjectsHistory() {
        val anotherRoute = route.copy(modelId = "another")
        val outside = SessionHistory.newKey(anotherRoute, "outside")
        val before = fixture().copy(sessions = fixture().sessions + (outside to listOf(Turn("user", "家庭历史"))),
            conversationProjects = fixture().conversationProjects + (outside to "p_home"), conversationUpdatedAt = mapOf(outside to 100L))
        val switched = ConversationState.activate(before, anotherRoute, 200)
        assertNotEquals(outside, switched.activeConversationKey)
        assertEquals("p_work", switched.conversationProjects[switched.activeConversationKey])
        assertTrue(switched.sessions.getValue(switched.activeConversationKey!!).isEmpty())
        val control = ConversationState.activate(switched, anotherRoute.copy(control = true), 201)
        assertEquals("p_work", control.conversationProjects[control.activeConversationKey])
        val back = ConversationState.activate(control, anotherRoute, 202)
        assertEquals(switched.activeConversationKey, back.activeConversationKey)
        val home = ConversationState.activate(ProjectState.select(back, "p_home"), anotherRoute, 203)
        assertEquals(outside, home.activeConversationKey)
    }

    @Test fun archiveAndDeleteKeepReplacementInActiveChatsProjectDespiteDifferentFilter() {
        val before = ProjectState.select(fixture(), "p_home")
        val archived = ConversationState.archive(before, first, 100)
        assertEquals("p_work", archived.conversationProjects[archived.activeConversationKey])
        assertEquals("p_work", archived.conversationProjects[first])
        val deleted = ConversationState.delete(before, first, 100)
        assertFalse(first in deleted.conversationProjects)
        assertEquals("p_work", deleted.conversationProjects[deleted.activeConversationKey])
        assertEquals(before.sessions.getValue(second), deleted.sessions.getValue(second))
    }

    @Test fun migrationCleansDanglingMetadataAndNormalizesNamesWithoutLosingMessages() {
        val before = fixture().copy(projects = listOf(LocalProject("p_work", " Ｗｏｒｋ "), LocalProject("p_home", "work"),
            LocalProject("p_home", "重复标识"), LocalProject("bad::id", "无效")),
            conversationProjects = mapOf(first to "p_work", second to "missing", "absent" to "p_home"), selectedProjectFilter = "missing")
        val migrated = ProjectState.migrate(before)
        assertEquals(listOf(LocalProject("p_work", "Work"), LocalProject("p_home", "work (2)")), migrated.projects)
        assertEquals(mapOf(first to "p_work"), migrated.conversationProjects)
        assertEquals(ProjectState.ALL, migrated.selectedProjectFilter)
        assertEquals(before.sessions, migrated.sessions)
        assertEquals(before.activeConversationKey, migrated.activeConversationKey)
        assertEquals(migrated, ProjectState.migrate(migrated))
    }

    @Test fun schemaThreeRoundTripsAndOlderSchemasBecomeUnclassifiedWithoutLoss() {
        val state = fixture().copy(selectedProjectFilter = "p_work", archivedConversationKeys = setOf(second))
        val encoded = StateJson.encode(state)
        assertEquals(7, JSONObject(encoded).getInt("version"))
        assertEquals(state, StateJson.decode(encoded))
        for (version in 1..2) {
            val old = JSONObject(encoded).put("version", version)
            listOf("projects", "conversationProjects", "selectedProjectFilter").forEach(old::remove)
            val migrated = ConversationState.migrate(StateJson.decode(old.toString()), false, 300)
            assertTrue(migrated.projects.isEmpty())
            assertTrue(migrated.conversationProjects.isEmpty())
            assertEquals(ProjectState.ALL, migrated.selectedProjectFilter)
            assertEquals(state.sessions, migrated.sessions)
            assertEquals(state.archivedConversationKeys, migrated.archivedConversationKeys)
        }
    }

    @Test fun missingOrDeletedProjectCannotReceiveFutureConversations() {
        val deleted = ProjectState.delete(fixture().copy(selectedProjectFilter = "p_work"), "p_work")
        val next = ConversationState.fresh(deleted, route, 50, "after-delete")
        assertTrue(next.conversationProjects.isEmpty())
        assertEquals(deleted.sessions.getValue(first), next.sessions.getValue(first))
        assertThrows(IllegalArgumentException::class.java) { ConversationState.fresh(deleted, route, 51, "invalid", "p_work") }
    }
}
