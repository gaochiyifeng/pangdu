package cn.pocket.assistant

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.ui.PocketTheme
import cn.pocket.assistant.voice.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Fake callbacks exercise the real input buttons without recording the user's microphone. */
@RunWith(AndroidJUnit4::class)
class ChatDictationInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private class FakeRecognizer : DictationRecognizer {
        var listener: DictationRecognizer.Listener? = null
        var finishes = 0
        var cancels = 0
        override fun available() = true
        override fun start(listener: DictationRecognizer.Listener) { this.listener = listener }
        override fun finish() { finishes++ }
        override fun cancel() { cancels++ }
    }
    private val recognizer = FakeRecognizer()
    private var target = DictationTarget("chat-a", "connection", "model", false)
    private var controller: DictationController? = null
    private var draft by mutableStateOf("原有草稿")
    private var state by mutableStateOf(DictationUiState())
    private var sent = 0

    private fun show() {
        ui.activityRule.scenario.onActivity { activity ->
            val control = DictationController(recognizer, { target }, { null }, { expected, text ->
                if (expected != target) false else { draft = DictationSession.append(draft, text); true }
            }, {}, { state = it })
            controller = control
            activity.setContent { PocketTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
                Column(Modifier.padding(16.dp)) {
                    ChatDictationStatus(state) { control.cancel(true) }
                    Row {
                        TextField(draft, { draft = it }, Modifier.weight(1f).testTag("test-draft"))
                        ChatDictationButton(state, true) {
                            if (state.phase == DictationPhase.LISTENING) control.finish() else control.start(true)
                        }
                    }
                    Button(onClick = { sent++ }, modifier = Modifier.testTag("test-send")) { Text("发送") }
                }
            } } }
        }
    }
    @After fun close() { ui.runOnIdle { controller?.dispose(); ChatDictationAudio.cancelActive() } }

    @Test fun microphoneAddsEditableDraftAndRequiresTheSendButton() {
        show()
        ui.onNodeWithTag("chat-dictation-mic").assertContentDescriptionEquals("语音输入到草稿").performClick()
        ui.runOnIdle { recognizer.listener!!.partial("准备输入") }
        ui.onNodeWithTag("test-draft").assertTextEquals("原有草稿")
        ui.onNodeWithTag("chat-dictation-mic").performClick()
        ui.runOnIdle { assertEquals(1, recognizer.finishes); recognizer.listener!!.result("帮我打开空调") }
        ui.onNodeWithTag("test-draft").assertTextEquals("原有草稿\n帮我打开空调")
        ui.runOnIdle { assertEquals(0, sent) }
        ui.onNodeWithTag("test-draft").performTextReplacement("编辑后再发送")
        ui.onNodeWithTag("test-send").performClick()
        ui.runOnIdle { assertEquals("编辑后再发送", draft); assertEquals(1, sent) }
    }

    @Test fun cancelButtonPreservesDraftAndIgnoresLateResult() {
        show()
        ui.onNodeWithTag("chat-dictation-mic").performClick()
        ui.onNodeWithTag("chat-dictation-cancel").performClick()
        ui.runOnIdle { recognizer.listener!!.result("迟到结果"); assertTrue(recognizer.cancels > 0) }
        ui.onNodeWithTag("test-draft").assertTextEquals("原有草稿")
        ui.onNodeWithTag("chat-dictation-status").assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, sent) }
    }

    @Test fun switchingConversationDoesNotWriteIntoTheNewDraft() {
        show()
        ui.onNodeWithTag("chat-dictation-mic").performClick()
        ui.runOnIdle {
            target = target.copy(conversation = "chat-b"); draft = "新会话内容"
            recognizer.listener!!.result("上一会话录音"); controller!!.checkTarget()
        }
        ui.onNodeWithTag("test-draft").assertTextEquals("新会话内容")
        ui.runOnIdle { assertEquals(0, sent) }
    }
}
