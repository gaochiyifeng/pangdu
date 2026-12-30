package cn.pocket.assistant

import cn.pocket.assistant.core.Turn
import cn.pocket.assistant.tasks.TaskStep
import cn.pocket.assistant.tasks.TaskTrace
import org.junit.Assert.*
import org.junit.Test

class TaskTracePersistenceTest {
    @Test fun taskReceiptsStayWithTheOriginalReplyAcrossPersistence() {
        val run = TaskTrace("task-1", 100, "complete", 1, listOf(TaskStep("call-1", "ir_transmit", "unknown", "已发码，实际响应待核实")), listOf("详情"), 200)
        val state = StoredState(sessions = mapOf("chat-1" to listOf(Turn("user", "开空调"), Turn("assistant", "已发码"))), taskRuns = mapOf("chat-1" to listOf(run)))
        val restored = StateJson.decode(StateJson.encode(state))
        assertEquals(run, restored.taskRuns["chat-1"]!!.single())
        assertTrue(restored.taskRuns["chat-1"]!!.single().title.contains("待核实"))
    }
    @Test fun removingConversationAlsoRemovesItsExecutionDetails() {
        val state = StoredState(sessions = mapOf("chat-1" to listOf(Turn("user", "test"))), taskRuns = mapOf("chat-1" to listOf(TaskTrace("task-1", 100))))
        assertFalse(ConversationState.delete(state, "chat-1", 200).taskRuns.containsKey("chat-1"))
    }
}
