package cn.pocket.assistant

import cn.pocket.assistant.core.*
import org.junit.Assert.*
import org.junit.Test

class TaskContextTest {
    @Test fun longTaskKeepsPairedCallsAndTheGoalBeyondEightRounds() {
        val history = listOf(Turn("user", "完成任务")) + (1..40).flatMap { n ->
            listOf(Turn("assistant", "", listOf(ToolCall("call$n", "read_screen", "{}")), native = "native$n"), Turn("tool", "结果$n".repeat(60), toolCallId = "call$n"))
        }
        val request = TaskContext.requestWindow(history, "完成任务", 4000)
        assertTrue(request.first().text.contains("完成任务"))
        assertTrue(request.first().text.contains("可能过时"))
        val calls = request.flatMap { it.toolCalls }.map { it.id }.toSet()
        assertEquals(calls, request.filter { it.role == "tool" }.map { it.toolCallId }.toSet())
        assertTrue(calls.contains("call40"))
    }
    @Test fun shortConversationsStayUnmodified() {
        val history = listOf(Turn("user", "你好"), Turn("assistant", "你好"))
        assertEquals(history, TaskContext.requestWindow(history, "你好"))
    }
    @Test fun continuingLongTaskRetainsOriginalGoalAndUserRestrictions() {
        val history = listOf(Turn("user", "打开客厅空调，设置26度，不要改卧室")) + (1..50).flatMap { n ->
            listOf(Turn("assistant", "", listOf(ToolCall("c$n", "home_get_state", "{}"))), Turn("tool", "状态".repeat(300), toolCallId = "c$n"))
        } + Turn("user", "继续")
        val request = TaskContext.requestWindow(history, "继续", 4000)
        assertTrue(request.first().text.contains("打开客厅空调，设置26度，不要改卧室"))
        assertEquals("继续", request.last().text)
    }
}
