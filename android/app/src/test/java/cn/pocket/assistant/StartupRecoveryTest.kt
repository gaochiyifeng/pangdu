package cn.pocket.assistant

import cn.pocket.assistant.context.ConversationModelOptions
import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.tasks.TaskStep
import cn.pocket.assistant.tasks.TaskTrace
import org.junit.Assert.*
import org.junit.Test

class StartupRecoveryTest {
    private val route = ConversationRoute("station", "model", true)
    private val id = ConversationModelOptions.modelKey(route.connectionId, route.modelId)

    @Test fun restoresMissingOptionsOncePerModelAndPreservesHistoryAndControlMode() {
        val previous = ConversationModelOptions(effort = "high")
        val defaults = ConversationModelOptions(effort = "low")
        val state = StoredState(
            sessions = mapOf("old" to listOf(Turn("user", "原对话")), "a" to emptyList(), "b" to emptyList()),
            activeConversationKey = "old",
            restoredDrafts = mapOf("old" to "未发送"),
            conversationRoutes = mapOf("old" to route, "a" to route, "b" to route.copy(control = false)),
            conversationModelOptions = mapOf("old" to mapOf(id to previous))
        )
        var calls = 0
        val restored = restoreStartupSessions(ConversationState.migrate(state, false, 1234)) {
            calls++
            defaults
        }
        assertEquals(1, calls)
        assertEquals(state.sessions, restored.sessions)
        assertEquals(state.restoredDrafts, restored.restoredDrafts)
        assertEquals(state.conversationRoutes, restored.conversationRoutes)
        assertEquals(previous, restored.conversationModelOptions["old"]?.get(id))
        assertEquals(defaults, restored.conversationModelOptions["a"]?.get(id))
        assertEquals(defaults, restored.conversationModelOptions["b"]?.get(id))
        assertEquals(restored, restoreStartupSessions(restored) { error("saved options must be reused") })
    }

    @Test fun incompleteRunsNeverResumeAndStoppedOrCompletedTasksStayIntact() {
        val done = TaskStep("one", "example", "done")
        val active = listOf("running", "paused", "pausing", "waiting_resource").map { state ->
            TaskTrace(state, 1234, state, steps = listOf(done, TaskStep("two", "example")))
        }
        val finished = listOf(TaskTrace("a", 1234, "stopped"), TaskTrace("b", 1234, "complete"))
        val state = StoredState(
            sessions = mapOf("current" to emptyList()),
            conversationRoutes = mapOf("current" to route),
            taskRuns = mapOf("current" to active + finished, "deleted" to active)
        )
        val restored = restoreStartupSessions(state) { ConversationModelOptions() }
        assertEquals(setOf("current"), restored.taskRuns.keys)
        val runs = restored.taskRuns.getValue("current")
        runs.take(active.size).forEach { run ->
            assertEquals("interrupted", run.state)
            assertEquals(done, run.steps.first())
            assertEquals("unknown", run.steps.last().state)
        }
        assertEquals(finished, runs.drop(active.size))
        assertEquals("running", state.taskRuns.getValue("current").first().state)
    }
}
