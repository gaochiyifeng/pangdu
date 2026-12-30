package cn.pocket.assistant

import cn.pocket.assistant.attachments.*
import cn.pocket.assistant.context.ConversationModelOptions
import cn.pocket.assistant.core.*
import cn.pocket.assistant.tasks.TaskTrace
import org.junit.Assert.*
import org.junit.Test

class ConversationRetryTest {
    private val route = ConversationRoute("c", "m", false)
    private val pair = listOf(Turn("user", "归属项目 A"), Turn("assistant", "原答案"))
    private val before = StoredState(activeConversationKey = "a", selectedConnection = "c", selectedModel = "m",
        projects = listOf(LocalProject("pa", "甲"), LocalProject("pb", "乙")), selectedProjectFilter = "pb",
        conversationProjects = mapOf("a" to "pa"), conversationRoutes = mapOf("a" to route),
        conversationContextStarts = mapOf("a" to 4), restoredDrafts = mapOf("a" to "不提交"),
        conversationModelOptions = mapOf("a" to mapOf("model" to ConversationModelOptions(effort = "high"))),
        sessions = mapOf("a" to pair + pair, "b" to listOf(Turn("user", "B"))),
        taskRuns = mapOf("a" to listOf(TaskTrace("old", 1, "complete", 1))))
    @Test fun branchKeepsProjectAndOnlyCopiedHistory() {
        val next = ConversationState.branch(before, "a", 1, 12)
        val id = requireNotNull(next.activeConversationKey)
        assertNotEquals("a", id)
        assertEquals("pa", ProjectState.projectFor(next, id)?.id)
        assertEquals(route, ConversationState.route(next, id))
        assertEquals(pair, next.sessions[id])
        assertEquals(2, next.conversationContextStarts[id])
        assertEquals(before.conversationModelOptions["a"], next.conversationModelOptions[id])
        assertEquals(before.sessions["a"], next.sessions["a"])
        assertFalse(id in next.taskRuns || id in next.restoredDrafts || id in next.conversationSummaries)
    }
    @Test fun branchRefusesReadOnlyAndUnfinishedTools() {
        val pending = listOf(Turn("assistant", "", listOf(ToolCall("1","call","{}")))) + pair
        assertTrue(runCatching { ConversationState.branch(before.copy(readOnlyConversationKeys = setOf("a")), "a", 1, 1) }.isFailure)
        assertTrue(runCatching { ConversationState.branch(before.copy(sessions = mapOf("a" to pending)), "a", 2, 1) }.isFailure)
    }
    @Test fun retryOnlyAcceptsAnOrdinaryFinalPairEvenIfQuestionIsAttachmentOnly() {
        val file = AttachmentRef("1", "a.txt", "text/plain", AttachmentKind.TEXT, 1, "0".repeat(64))
        val question = Turn("user", "", attachments = listOf(file))
        assertEquals(question, ConversationState.retryQuestion(pair + question + pair.last()))
        assertNull(ConversationState.retryQuestion(pair + question))
        assertNull(ConversationState.retryQuestion(pair + Turn("tool", "done", toolCallId = "1") + pair.last()))
        assertNull(ConversationState.retryQuestion(pair + question.copy(internalNote = true) + pair.last()))
        assertNull(ConversationState.retryQuestion(pair + question + pair.last().copy(card = "{}")))
    }
    @Test fun failedCommitRestoresOneAnswerWithoutOverwritingOtherChats() {
        val current = before.copy(activeConversationKey = "b",
            sessions = mapOf("a" to pair, "b" to pair), conversationContextStarts = mapOf("a" to 1, "b" to 2),
            restoredDrafts = mapOf("a" to "正在编辑"), taskRuns = mapOf("b" to listOf(TaskTrace("parallel", 2))))
        val saved = ConversationState.rollbackRetry(current, before, "a")
        assertEquals(before.sessions["a"], saved.sessions["a"])
        assertEquals(before.taskRuns["a"], saved.taskRuns["a"])
        assertEquals(4, saved.conversationContextStarts["a"])
        assertEquals(current.sessions["b"], saved.sessions["b"])
        assertEquals(current.taskRuns["b"], saved.taskRuns["b"])
        assertEquals("b", saved.activeConversationKey)
        assertEquals(current.restoredDrafts, saved.restoredDrafts)
    }
}
