package cn.pocket.assistant.pc

import cn.pocket.assistant.voice.DictationRecognizer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AgentDictationTest {
    private class Fake : DictationRecognizer {
        val sessions = mutableListOf<DictationRecognizer.Listener>()
        override fun available() = true
        override fun start(listener: DictationRecognizer.Listener) { sessions.add(listener) }
        override fun finish() = Unit
        override fun cancel() = Unit
    }
    private val recognizer = Fake()
    private val first = agentDictationTarget("pc", "visit", "CODEX", true)
    private var live = first
    private var draft = "文字草稿"
    private var edits = 0
    private val notices = mutableListOf<String>()
    private val controller = agentDictationController(recognizer, { live }, { draft },
        { draft = it; edits++ }, { notices.add(it) }, {})
    @After fun cleanup() { controller.dispose() }

    @Test fun onlyFinalTextAppendsOnceToLatestUserDraft() {
        assertTrue(recognizer.sessions.isEmpty())
        controller.start(true)
        val listener = recognizer.sessions.single()
        listener.partial("一句")
        assertEquals("文字草稿", draft)
        draft += "补充"
        listener.result("  一句话  ")
        listener.result("重复结果")
        assertEquals("文字草稿补充\n一句话", draft)
        assertEquals(1, edits)
    }

    @Test fun delayedResultCannotReachAnotherConnectionVisitOrAgent() {
        listOf(
            agentDictationTarget("other", "visit", "CODEX", true),
            agentDictationTarget("pc", "later", "CODEX", true),
            agentDictationTarget("pc", "visit", "CLAUDE", true),
            agentDictationTarget("pc", "visit", "CODEX", false),
            null
        ).forEach { next ->
            live = first
            controller.start(true)
            val listener = recognizer.sessions.last()
            live = next
            listener.result("过期")
            controller.checkTarget()
            live = first
            listener.result("迟到的回调")
            assertFalse(controller.state.active)
        }
        assertEquals("文字草稿", draft)
        assertEquals(0, edits)
    }

    @Test fun blockedOrDisposedCannotStartOrFinishDictation() {
        assertNull(agentDictationTarget("pc", null, "CODEX", true))
        assertNull(agentDictationTarget("pc", "visit", null, true))
        live = null
        controller.start(true)
        assertTrue(recognizer.sessions.isEmpty())
        live = first
        controller.start(true)
        controller.dispose()
        recognizer.sessions.single().result("已经离开")
        assertEquals(0, edits)
    }

    @Test fun excessLengthLeavesEntireDraftUntouched() {
        draft = "字".repeat(15999)
        controller.start(true)
        recognizer.sessions.single().result("超长")
        assertEquals(0, edits)
        assertEquals(15999, draft.length)
        assertTrue(notices.last().contains("16000"))
    }
}
