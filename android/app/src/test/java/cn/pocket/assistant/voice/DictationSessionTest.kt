package cn.pocket.assistant.voice

import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class DictationSessionTest {
    private class FakeRecognizer : DictationRecognizer {
        var present = true
        var started = 0
        var finished = 0
        var cancelled = 0
        var startFailure: Exception? = null
        var finishFailure: Exception? = null
        var errorOnCancel = false
        val callbacks = mutableListOf<DictationRecognizer.Listener>()
        val last get() = callbacks.last()
        override fun available() = present
        override fun start(listener: DictationRecognizer.Listener) { startFailure?.let { throw it }; started++; callbacks += listener }
        override fun finish() { finishFailure?.let { throw it }; finished++ }
        override fun cancel() { cancelled++; if (errorOnCancel) callbacks.lastOrNull()?.error("cancelled") }
    }
    private class Fixture {
        val recognizer = FakeRecognizer()
        var target = DictationTarget("chat-a", "connection", "model", false)
        var draft = "原草稿"
        var blocker: String? = null
        var appended = 0
        val notices = mutableListOf<String>()
        val states = mutableListOf<DictationUiState>()
        val controller = DictationController(recognizer, { target }, { blocker }, { expected, text ->
            if (expected != target) false else { draft = DictationSession.append(draft, text); appended++; true }
        }, { notices += it }, { states += it })
    }
    @After fun releaseOwner() = ChatDictationAudio.cancelActive()

    @Test fun finalRecognitionAppendsToTheLatestEditableDraftAndNeverSendsIt() {
        val f = Fixture()
        assertFalse(f.controller.start(permissionGranted = true))
        f.recognizer.last.partial("正在说")
        assertEquals("原草稿", f.draft)
        f.draft = "录音期间手动修改的草稿"
        f.recognizer.last.result(" 打开空调 ")
        assertEquals("录音期间手动修改的草稿\n打开空调", f.draft)
        assertEquals(1, f.appended)
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
        assertTrue(f.notices.last().contains("可编辑后点击发送"))
        f.draft += "，先别执行"
        assertTrue(f.draft.endsWith("先别执行"))
    }

    @Test fun stopRequestsFinalTranscriptionWithoutCommittingPartialText() {
        val f = Fixture(); f.controller.start(true)
        f.recognizer.last.partial("尚未定稿")
        f.controller.finish()
        assertEquals(1, f.recognizer.finished)
        assertEquals(DictationPhase.PROCESSING, f.controller.state.phase)
        assertEquals("原草稿", f.draft)
        f.recognizer.last.result("最终文字")
        assertEquals("原草稿\n最终文字", f.draft)
    }

    @Test fun cancelDropsLatePartialFinalAndErrorCallbacks() {
        val f = Fixture(); f.controller.start(true)
        val old = f.recognizer.last
        f.controller.cancel(showNotice = true)
        old.partial("迟到预览"); old.result("迟到最终结果"); old.error("迟到错误")
        assertEquals("原草稿", f.draft)
        assertEquals(0, f.appended)
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
        assertTrue(f.notices.last().contains("已取消"))
    }

    @Test fun changingConversationRejectsResultsEvenBeforeUiEffectRuns() {
        val f = Fixture(); f.controller.start(true)
        val old = f.recognizer.last
        f.target = f.target.copy(conversation = "chat-b")
        f.draft = "新会话草稿"
        old.result("旧会话识别")
        assertEquals("新会话草稿", f.draft)
        f.controller.checkTarget()
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
    }

    @Test fun switchingModelOrControlModeAlsoInvalidatesTheRecognitionTarget() {
        for (changed in listOf(DictationTarget("chat-a", "connection", "other-model", false), DictationTarget("chat-a", "connection", "model", true))) {
            val f = Fixture(); f.controller.start(true)
            f.target = changed
            f.recognizer.last.result("不应插入")
            assertEquals(0, f.appended)
            f.controller.dispose()
        }
    }

    @Test fun pageDisposalDestroysRecognizerAndRejectsLateResults() {
        val f = Fixture(); f.controller.start(true)
        val old = f.recognizer.last
        f.controller.dispose()
        old.result("页面离开后的结果")
        assertFalse(f.controller.start(true))
        assertEquals(1, f.recognizer.started)
        assertEquals("原草稿", f.draft)
        assertTrue(f.recognizer.cancelled > 0)
    }

    @Test fun missingRecognizerReportsFailureAndLeavesDraftAlone() {
        val f = Fixture(); f.recognizer.present = false
        assertFalse(f.controller.start(true))
        assertEquals(0, f.recognizer.started)
        assertEquals("原草稿", f.draft)
        assertTrue(f.notices.single().contains("没有可用的系统语音识别服务"))
    }

    @Test fun deniedPermissionNeverStartsRecordingOrClearsTheDraft() {
        val f = Fixture()
        assertTrue(f.controller.start(false))
        val requestId = f.controller.state.requestId
        assertEquals(DictationPhase.PERMISSION, f.controller.state.phase)
        f.controller.permissionResult(requestId, false)
        assertEquals(0, f.recognizer.started)
        assertEquals("原草稿", f.draft)
        assertTrue(f.notices.last().contains("未授权"))
    }

    @Test fun permissionGrantedAfterChatSwitchDoesNotStartRecording() {
        val f = Fixture(); f.controller.start(false)
        val requestId = f.controller.state.requestId
        f.target = f.target.copy(conversation = "chat-b")
        f.controller.permissionResult(requestId, true)
        assertEquals(0, f.recognizer.started)
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
    }

    @Test fun oldPermissionCallbackCannotAuthorizeANewRequest() {
        val f = Fixture(); f.controller.start(false)
        val first = f.controller.state.requestId
        f.controller.cancel(); f.controller.start(false)
        val second = f.controller.state.requestId
        f.controller.permissionResult(first, true)
        assertEquals(0, f.recognizer.started)
        assertEquals(DictationPhase.PERMISSION, f.controller.state.phase)
        f.controller.permissionResult(second, true)
        assertEquals(1, f.recognizer.started)
    }

    @Test fun callOrWakeBlockerIsCheckedAgainAfterPermissionGrant() {
        val f = Fixture(); f.controller.start(false)
        val requestId = f.controller.state.requestId
        f.blocker = "连续通话正在使用麦克风"
        f.controller.permissionResult(requestId, true)
        assertEquals(0, f.recognizer.started)
        assertTrue(f.notices.last().contains("连续通话"))
        assertEquals("原草稿", f.draft)
    }

    @Test fun activeWakeOrCallPreventsStartingACompetingRecognizer() {
        val f = Fixture(); f.blocker = "请先关闭后台唤醒"
        assertFalse(f.controller.start(true))
        assertEquals(0, f.recognizer.started)
        assertEquals("原草稿", f.draft)
    }

    @Test fun callEntryOwnershipFenceCancelsPendingDraftRecognition() {
        val f = Fixture(); f.controller.start(true)
        val old = f.recognizer.last
        ChatDictationAudio.cancelActive()
        old.result("切入通话前的结果")
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
        assertEquals(0, f.appended)
    }

    @Test fun secondControllerCancelsThePreviousOwner() {
        val first = Fixture(); first.controller.start(true)
        val old = first.recognizer.last
        val second = Fixture(); second.controller.start(true)
        old.result("旧页面结果")
        assertEquals(0, first.appended)
        assertEquals(DictationPhase.IDLE, first.controller.state.phase)
        second.recognizer.last.result("新页面结果")
        assertEquals(1, second.appended)
    }

    @Test fun duplicateAndEarlierSessionResultsCannotAppendTwice() {
        val f = Fixture(); f.controller.start(true)
        val first = f.recognizer.last
        first.result("第一句"); first.result("重复第一句")
        assertEquals(1, f.appended)
        f.controller.start(true)
        first.result("迟到第一句")
        f.recognizer.last.result("第二句")
        assertEquals("原草稿\n第一句\n第二句", f.draft)
        assertEquals(2, f.appended)
    }

    @Test fun errorsEmptyResultsAndTimeoutsNeverReplaceExistingText() {
        val f = Fixture(); f.controller.start(true)
        f.recognizer.last.error("没有听清")
        f.controller.start(true); f.recognizer.last.result("  ")
        f.controller.start(true); f.controller.timeout()
        assertEquals("原草稿", f.draft)
        assertEquals(0, f.appended)
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
    }

    @Test fun startAndFinishFailuresRestoreIdleWithoutLosingText() {
        val f = Fixture(); f.recognizer.startFailure = SecurityException("no permission")
        f.controller.start(true)
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
        f.recognizer.startFailure = null; f.controller.start(true)
        f.recognizer.finishFailure = IllegalStateException("service stopped")
        f.controller.finish()
        assertEquals(DictationPhase.IDLE, f.controller.state.phase)
        assertEquals("原草稿", f.draft)
    }

    @Test fun synchronousErrorFromRecognizerCancelCannotOverwriteCompletionNotice() {
        val f = Fixture(); f.recognizer.errorOnCancel = true
        f.controller.start(true); f.recognizer.last.result("最终文本")
        assertEquals("原草稿\n最终文本", f.draft)
        assertTrue(f.notices.last().contains("加入草稿"))
    }

    @Test fun appendingPreservesExistingWhitespaceAndDoesNotInsertEmptyRecognition() {
        assertEquals("一句话", DictationSession.append("", " 一句话 "))
        assertEquals("原文\n一句话", DictationSession.append("原文", "一句话"))
        assertEquals("原文 一句话", DictationSession.append("原文 ", "一句话"))
        assertEquals("原文\n一句话", DictationSession.append("原文\n", "一句话"))
        assertEquals("原文\n", DictationSession.append("原文\n", " "))
    }
}
