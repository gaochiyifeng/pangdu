package cn.pocket.assistant

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.tasks.TaskTrace
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Production sidebar with isolated in-memory records; never launches the user's MainActivity. */
@RunWith(AndroidJUnit4::class)
class ConversationSidebarInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun list() = ui.onNode(hasScrollToIndexAction())

    private fun listNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        list().performScrollToNode(matcher)
        return ui.onNode(matcher)
    }

    private fun showAllRecent() {
        ui.onNodeWithTag("sidebar-最近").performClick()
    }

    private fun showProjects() {
        ui.onNodeWithTag("sidebar-项目").performClick()
    }

    @Test fun runningConversationDoesNotLockOtherChatsOrExtensionEntries() {
        val state = StoredState(
            sessions = mapOf("one" to listOf(Turn("user", "正在执行")), "two" to listOf(Turn("user", "空闲会话"))),
            activeConversationKey = "one",
            taskRuns = mapOf("one" to listOf(TaskTrace("run", 1)))
        )
        val opened = mutableStateOf("")
        ui.setContent {
            PocketTheme {
                ConversationSidebar(state, false, { opened.value = "new" }, { opened.value = it },
                    {}, {}, {}, { opened.value = it }, modifier = Modifier.fillMaxSize())
            }
        }
        ui.onNodeWithText("任务").performClick()
        ui.runOnIdle { assertEquals("task_center", opened.value) }
        ui.onNodeWithText("MCP 工具").performClick()
        ui.runOnIdle { assertEquals("mcp", opened.value) }
        ui.onNodeWithText("技能").performClick()
        ui.runOnIdle { assertEquals("skills", opened.value) }
        ui.onNodeWithText("我的电脑").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals("computer", opened.value) }
        ui.onNodeWithText("生活").performClick()
        ui.runOnIdle { assertEquals("life", opened.value) }
        ui.onNodeWithText("新对话").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals("new", opened.value) }

        showAllRecent()
        listOf("归档对话", "删除对话", "更多对话操作").forEach { action ->
            listNode(hasContentDescription("$action：正在执行")).assertIsNotEnabled()
            listNode(hasContentDescription("$action：空闲会话")).assertIsEnabled()
        }
        listNode(hasText("空闲会话")).performClick()
        ui.runOnIdle { assertEquals("two", opened.value) }
    }

    @Test fun archiveRestoreDeleteConfirmationAndUpperEntriesWorkWithoutTouchingOtherChats() {
        val first = "station::model::chat"
        val second = "archive::100::station::model::chat"
        val state = mutableStateOf(StoredState(
            sessions = mapOf(first to listOf(Turn("user", "第一条测试")), second to listOf(Turn("user", "第二条保留"))),
            activeConversationKey = first,
            conversationUpdatedAt = mapOf(first to 200L, second to 100L)
        ))
        val busy = mutableStateOf(false)
        val target = mutableStateOf("")
        ui.setContent {
            PocketTheme {
                ConversationSidebar(state.value, busy.value, {},
                    { key -> state.value = ConversationState.open(state.value, key, 500) },
                    { key -> state.value = ConversationState.archive(state.value, key, 501) },
                    { key -> state.value = ConversationState.restore(state.value, key, 502) },
                    { key -> state.value = ConversationState.delete(state.value, key, 503) },
                    { target.value = it }, modifier = Modifier.fillMaxSize())
            }
        }
        ui.onNodeWithText("连接中心").performClick()
        ui.runOnIdle { assertEquals("integrations", target.value) }
        ui.onNodeWithText("用量与费用").performClick()
        ui.runOnIdle { assertEquals("usage", target.value) }
        showAllRecent()
        listNode(hasContentDescription("归档对话：第一条测试")).performClick()
        val replacement = ui.runOnIdle {
            assertTrue(first in state.value.archivedConversationKeys)
            assertEquals("第一条测试", state.value.sessions.getValue(first).single().text)
            assertEquals("第二条保留", state.value.sessions.getValue(second).single().text)
            requireNotNull(state.value.activeConversationKey).also {
                assertNotEquals(first, it)
                assertTrue(state.value.sessions.getValue(it).isEmpty())
            }
        }
        ui.onNodeWithTag("conversation-row-$first").assertDoesNotExist()
        ui.onNodeWithText("已归档").performClick()
        listNode(hasText("第一条测试") and hasClickAction()).assertIsNotEnabled()
        ui.onNodeWithTag("conversation-row-$second").assertDoesNotExist()
        listNode(hasContentDescription("恢复对话：第一条测试")).performClick()
        ui.runOnIdle {
            assertFalse(first in state.value.archivedConversationKeys)
            assertEquals(replacement, state.value.activeConversationKey)
        }
        showAllRecent()
        listNode(hasContentDescription("删除对话：第一条测试")).performClick()
        ui.onNodeWithText("删除这条对话？").assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle {
            assertTrue(first in state.value.sessions)
            assertEquals(replacement, state.value.activeConversationKey)
        }
        listNode(hasContentDescription("删除对话：第一条测试")).performClick()
        ui.onNodeWithText("确认删除").performClick()
        ui.runOnIdle {
            assertFalse(first in state.value.sessions)
            assertEquals("第二条保留", state.value.sessions.getValue(second).single().text)
            assertEquals(replacement, state.value.activeConversationKey)
            busy.value = true
        }
        listOf("更多对话操作", "归档对话", "删除对话").forEach { action ->
            listNode(hasContentDescription("$action：第二条保留")).assertIsNotEnabled()
        }
        ui.onNodeWithText("新对话").assertIsNotEnabled()
    }

    @Test fun projectsCreateMoveRenameAndDeleteWithoutDeletingOrSwitchingChats() {
        val route = ConversationRoute("station", "model", false)
        val first = SessionHistory.newKey(route, "project-first")
        val second = SessionHistory.newKey(route, "project-second")
        val created = SessionHistory.newKey(route, "project-new")
        val state = mutableStateOf(StoredState(
            sessions = mapOf(first to listOf(Turn("user", "原对话")), second to listOf(Turn("user", "保留对话"))),
            activeConversationKey = first, selectedConnection = "station", selectedModel = "model"
        ))
        val busy = mutableStateOf(false)
        ui.setContent {
            PocketTheme {
                ConversationSidebar(state.value, busy.value, {
                    val next = ConversationState.fresh(state.value, route, 400, "project-new")
                    state.value = next.copy(sessions = next.sessions + (created to listOf(Turn("user", "项目里的新对话"))))
                }, { key -> state.value = ConversationState.open(state.value, key, 500) },
                    { key -> state.value = ConversationState.archive(state.value, key, 501) },
                    { key -> state.value = ConversationState.restore(state.value, key, 502) },
                    { key -> state.value = ConversationState.delete(state.value, key, 503) }, {},
                    ProjectActions(
                        select = { state.value = ProjectState.select(state.value, it) },
                        create = { name -> runCatching { state.value = ProjectState.create(state.value, name, "p_work") }.exceptionOrNull()?.message },
                        rename = { id, name -> runCatching { state.value = ProjectState.rename(state.value, id, name) }.exceptionOrNull()?.message },
                        delete = { id -> state.value = ProjectState.delete(state.value, id) },
                        move = { key, id -> state.value = ProjectState.move(state.value, key, id) }
                    ), modifier = Modifier.fillMaxSize())
            }
        }
        showProjects()
        listNode(hasTestTag("project-manage")).performClick()
        ui.onNodeWithTag("project-create").performClick()
        ui.onNodeWithTag("project-name").performTextInput("工作")
        ui.onNodeWithText("保存项目").performClick()
        ui.onNodeWithText("完成").performClick()
        ui.runOnIdle {
            assertEquals(first, state.value.activeConversationKey)
            assertEquals("p_work", state.value.selectedProjectFilter)
            assertEquals(2, state.value.sessions.size)
        }
        // Creating a project does not hide other recent conversations or select a different chat.
        showAllRecent()
        listNode(hasContentDescription("更多对话操作：原对话")).assertIsEnabled()
        showProjects()
        listNode(hasTestTag("project-expand-p_work")).performClick()
        listNode(hasText("还没有对话")).assertIsDisplayed()
        ui.runOnIdle { assertEquals(first, state.value.activeConversationKey) }
        listNode(hasContentDescription("在工作新建对话")).performClick()
        ui.runOnIdle {
            assertEquals(created, state.value.activeConversationKey)
            assertEquals("p_work", state.value.conversationProjects[created])
        }
        // A project-scoped chat can be found by its stable project key.
        list().performScrollToKey("project:p_work:$created")
        ui.onAllNodesWithTag("conversation-row-$created").onLast().assertIsDisplayed()
            .assert(hasAnyDescendant(hasText("• 项目里的新对话")) and hasAnyDescendant(hasText("工作")))
        listNode(hasTestTag("project-expand-p_work")).performClick()
        ui.runOnIdle { assertEquals(created, state.value.activeConversationKey) }
        showAllRecent()
        listNode(hasContentDescription("更多对话操作：原对话")).performClick()
        ui.onNodeWithText("移动到项目").performClick()
        ui.onNodeWithTag("project-move-p_work").performClick()
        ui.runOnIdle {
            assertEquals("p_work", state.value.conversationProjects[first])
            assertEquals(created, state.value.activeConversationKey)
        }
        listNode(hasTestTag("conversation-row-$first"))
            .assert(hasAnyDescendant(hasText("原对话")) and hasAnyDescendant(hasText("工作")))
        listNode(hasContentDescription("归档对话：原对话")).performClick()
        ui.onNodeWithText("已归档").performClick()
        listNode(hasContentDescription("恢复对话：原对话")).assertIsEnabled()
        ui.runOnIdle {
            assertEquals(setOf(first), state.value.archivedConversationKeys)
            assertEquals("p_work", state.value.conversationProjects[first])
            assertEquals(created, state.value.activeConversationKey)
        }
        showProjects()
        listNode(hasTestTag("project-manage")).performClick()
        ui.onNodeWithContentDescription("重命名项目：工作").performClick()
        ui.onNodeWithTag("project-name").performTextReplacement("研发")
        ui.onNodeWithText("保存项目").performClick()
        ui.runOnIdle {
            assertEquals("研发", state.value.projects.single().name)
            assertEquals(created, state.value.activeConversationKey)
            assertEquals("p_work", state.value.conversationProjects[first])
        }
        ui.onNodeWithContentDescription("删除项目：研发").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertEquals("研发", state.value.projects.single().name) }
        ui.onNodeWithContentDescription("删除项目：研发").performClick()
        ui.onNodeWithText("仅删除项目").performClick()
        ui.onNodeWithText("完成").performClick()
        ui.runOnIdle {
            assertEquals(setOf(first, second, created), state.value.sessions.keys)
            assertEquals("原对话", state.value.sessions.getValue(first).single().text)
            assertEquals("保留对话", state.value.sessions.getValue(second).single().text)
            assertEquals("项目里的新对话", state.value.sessions.getValue(created).single().text)
            assertEquals(created, state.value.activeConversationKey)
            assertEquals(setOf(first), state.value.archivedConversationKeys)
            assertTrue(state.value.conversationProjects.isEmpty())
            assertEquals(ProjectState.ALL, state.value.selectedProjectFilter)
            busy.value = true
        }
        listNode(hasTestTag("project-manage")).assertIsNotEnabled()
        listNode(hasContentDescription("在未分类新建对话")).assertIsNotEnabled()
        ui.onNodeWithText("新对话").assertIsNotEnabled()
    }

    @Test fun recentProjectTreeAndSearchShowConversationTitlesAndOwningProject() {
        val route = ConversationRoute("station", "model", false)
        val recent = (1..6).map { SessionHistory.newKey(route, "recent-$it") }
        val older = SessionHistory.newKey(route, "older-project-chat")
        val state = mutableStateOf(StoredState(
            sessions = recent.mapIndexed { index, key -> key to listOf(Turn("user", "最近对话${index + 1}")) }.toMap() +
                (older to listOf(Turn("user", "旧项目对话"))),
            activeConversationKey = recent.first(), selectedConnection = "station", selectedModel = "model",
            conversationUpdatedAt = recent.mapIndexed { index, key -> key to (700L - index) }.toMap() + (older to 1L),
            projects = listOf(LocalProject("p_work", "工作")), conversationProjects = mapOf(older to "p_work")
        ))
        ui.setContent {
            PocketTheme {
                ConversationSidebar(state.value, false, {},
                    { key -> state.value = ConversationState.open(state.value, key, 1_000) },
                    {}, {}, {}, {}, modifier = Modifier.fillMaxSize())
            }
        }
        showProjects()
        listNode(hasTestTag("project-expand-p_work")).assert(hasText("工作 · 1"))
        ui.onNodeWithTag("conversation-row-$older").assertDoesNotExist()
        ui.onNodeWithTag("project-expand-p_work").performClick()
        list().performScrollToKey("project:p_work:$older")
        ui.onNodeWithTag("conversation-row-$older").assertIsDisplayed()
            .assert(hasAnyDescendant(hasText("旧项目对话")) and hasAnyDescendant(hasText("工作")))
        listNode(hasTestTag("project-expand-p_work")).performClick()
        ui.onNodeWithTag("conversation-row-$older").assertDoesNotExist()
        ui.runOnIdle { assertEquals(recent.first(), state.value.activeConversationKey) }

        showAllRecent()
        listNode(hasTestTag("conversation-row-$older")).assertIsDisplayed()
        showProjects()
        listNode(hasTestTag("project-expand-p_work")).assertExists()
        ui.onNodeWithTag("conversation-row-$older").assertDoesNotExist()

        val search = ui.onNode(hasSetTextAction())
        search.performTextInput("工作")
        listNode(hasTestTag("conversation-row-$older")).assertIsDisplayed()
        recent.forEach { ui.onNodeWithTag("conversation-row-$it").assertDoesNotExist() }
        search.performTextReplacement("旧项目对话")
        listNode(hasTestTag("conversation-row-$older")).assertIsDisplayed()
        search.performTextReplacement("没有匹配的内容")
        listNode(hasText("暂无匹配对话")).assertIsDisplayed()
        ui.onNodeWithTag("conversation-row-$older").assertDoesNotExist()
        ui.runOnIdle { assertEquals(recent.first(), state.value.activeConversationKey) }
        search.performTextReplacement("旧项目对话")
        listNode(hasText("旧项目对话") and hasClickAction() and
            hasAnyAncestor(hasTestTag("conversation-row-$older"))).performClick()
        ui.runOnIdle { assertEquals(older, state.value.activeConversationKey) }
    }
}
