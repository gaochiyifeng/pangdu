package cn.pocket.assistant.background

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionPreviewSessionsTest {
    private val sessions = ExecutionPreviewSessions()
    private val actions = mutableListOf<String>()
    private var starts = 0
    private var stops = 0

    private fun session(id: String, label: String = id) = ExecutionPreviewSession(
        taskId = id,
        frames = MutableStateFlow(null),
        title = "预览 $label",
        onPause = { actions += "暂停 $label" },
        onStop = { actions += "停止 $label" },
        onExpand = { actions += "放大 $label" }
    )

    private fun register(preview: ExecutionPreviewSession) = sessions.register(preview) { starts++ }
    private fun release(id: String) = sessions.release(id) { stops++ }

    @Test
    fun ordinaryChatCompletionDoesNotStartOrCloseAPreview() {
        release("chat")
        assertNull(sessions.active.value)
        assertEquals(0, starts)
        assertEquals(0, stops)

        val a = session("A")
        register(a)
        release("chat")
        assertSame(a, sessions.active.value)
        assertEquals(1, starts)
        assertEquals(0, stops)
    }

    @Test
    fun olderTaskCompletesFirstWithoutChangingNewerPreviewOrControls() {
        val b = session("B")
        register(session("A"))
        register(b)
        release("A")
        release("A")
        release("chat")
        val visible = requireNotNull(sessions.active.value)
        assertSame(b, visible)
        assertSame(b.frames, visible.frames)
        assertEquals("预览 B", visible.title)
        visible.onPause()
        visible.onStop()
        visible.onExpand()
        assertEquals(listOf("暂停 B", "停止 B", "放大 B"), actions)
        assertEquals(1, starts)
        assertEquals(0, stops)

        release("B")
        assertNull(sessions.active.value)
        assertEquals(1, stops)
    }

    @Test
    fun currentTaskCompletesFirstAndRestoresPreviousFramesTitleAndControls() {
        val a = session("A")
        val b = session("B")
        register(a)
        register(b)
        assertSame(b, sessions.active.value)
        release("B")
        val restored = requireNotNull(sessions.active.value)
        assertSame(a.frames, restored.frames)
        assertEquals("预览 A", restored.title)
        restored.onPause()
        restored.onStop()
        restored.onExpand()
        assertEquals(listOf("暂停 A", "停止 A", "放大 A"), actions)
        assertEquals(1, starts)
        assertEquals(0, stops)
        release("A")
        assertNull(sessions.active.value)
        assertEquals(1, stops)
    }

    @Test
    fun lastReleaseStopsOnceAndNextTaskStartsFresh() {
        register(session("A"))
        release("A")
        release("A")
        release("chat")
        assertNull(sessions.active.value)
        assertEquals(1, stops)
        val b = session("B")
        register(b)
        release("A")
        assertSame(b, sessions.active.value)
        assertEquals(2, starts)
        assertEquals(1, stops)
        release("B")
        assertEquals(2, stops)
    }

    @Test
    fun registeringSameTaskAgainReplacesItsPreviousPreviewWithoutLeakingAnOwner() {
        register(session("A", "A1"))
        val b = session("B")
        register(b)
        val replacement = session("A", "A2")
        register(replacement)
        assertSame(replacement, sessions.active.value)
        release("A")
        assertSame(b, sessions.active.value)
        release("B")
        assertNull(sessions.active.value)
        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test
    fun failedServiceStartLeavesNoTaskOrCallbacksToRestore() {
        val failure = runCatching { sessions.register(session("A")) { error("start rejected") } }
        assertTrue(failure.isFailure)
        assertNull(sessions.active.value)
        release("A")
        assertEquals(0, stops)
        register(session("B"))
        assertEquals(1, starts)
        release("B")
        assertNull(sessions.active.value)
        assertEquals(1, stops)
    }
}
