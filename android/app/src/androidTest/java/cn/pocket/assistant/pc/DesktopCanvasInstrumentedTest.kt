package cn.pocket.assistant.pc

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DesktopCanvasInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private data class Input(val id: Int, val action: String, val x: Int, val y: Int, val text: String)
    private val sent = mutableListOf<Input>()
    private val control = mutableStateOf(false)
    private val stalled = mutableStateOf(false)
    private val frame = mutableStateOf(1)
    private var accept = true

    private fun show(enabled: Boolean, wide: Boolean = false, extended: Boolean = false) {
        control.value = enabled
        // Synthetic pixels only. No desktop, network channel or OS input injection.
        val picture = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
            android.graphics.Canvas(this).drawRect(0f, 0f, 80f, 90f,
                android.graphics.Paint().apply { color = Color.YELLOW })
        }
        ui.setContent {
            PocketTheme {
                Column(if (wide) Modifier.width(560.dp).height(210.dp) else Modifier.width(260.dp).height(360.dp)) {
                    DesktopCanvas(picture, frame.value, control.value, stalled.value, extended) { id, action, x, y, text ->
                        sent += Input(id, action, x, y, text)
                        accept
                    }
                }
            }
        }
    }

    private fun button(name: String) = ui.onNodeWithTag("desktop-" + name)
    @Test fun computerTextNeedsPreviewAndExplicitCopyAndPauseDiscardsIt() {
        val pending = mutableStateOf<DesktopTextOffer?>(DesktopTextOffer("来自电脑的一段文字", 1L))
        val copies = mutableListOf<String>()
        control.value = true
        ui.setContent {
            PocketTheme {
                pending.value?.let { candidate ->
                    DesktopTextReceipt(candidate, control.value, { offered, accept ->
                        if (pending.value !== offered) null else {
                            pending.value = null
                            offered.text.takeIf { accept && control.value }
                        }
                    }) { copies.add(it) }
                }
            }
        }
        ui.onNodeWithText("来自电脑的一段文字").assertDoesNotExist()
        button("copy-view").performClick()
        ui.onNodeWithText("来自电脑的一段文字").assertIsDisplayed()
        ui.runOnIdle { assertTrue(copies.isEmpty()) }
        button("copy-confirm").performClick()
        ui.runOnIdle {
            assertEquals(listOf("来自电脑的一段文字"), copies)
            pending.value = DesktopTextOffer("忽略", 2L)
        }
        button("copy-ignore").performClick()
        ui.runOnIdle { assertNull(pending.value); pending.value = DesktopTextOffer("撤回", 3L) }
        button("copy-view").performClick()
        ui.runOnIdle { control.value = false }
        button("copy-confirm").assertDoesNotExist()
        ui.runOnIdle { assertNull(pending.value); assertEquals(1, copies.size) }
    }
    @Test fun pasteRequiresSeparateReadPreviewAndSendAndNeverResolvesUris() {
        val plain = android.content.ClipData.newPlainText("note", "核对内容")
        val secret = android.content.ClipData.newPlainText("note", "私密")
        secret.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        assertNull(desktopClipText(secret))
        assertNull(desktopClipText(android.content.ClipData.newRawUri("file", android.net.Uri.parse("content://test/fixture"))))
        assertNull(desktopClipText(android.content.ClipData.newPlainText("note", "a\nb")))
        assertNull(desktopClipText(android.content.ClipData.newPlainText("note", "one").apply {
            addItem(android.content.ClipData.Item("two"))
        }))
        var reads = 0
        val deliveries = mutableListOf<String>()
        ui.setContent {
            PocketTheme {
                DesktopTextEntry({ if (++reads == 1) secret else plain }) { deliveries.add(it) }
            }
        }
        ui.runOnIdle { assertEquals(0, reads) }
        button("paste").performClick()
        button("send").assertIsNotEnabled()
        button("paste").performClick()
        button("text").assertTextContains("核对内容")
        button("paste").assertDoesNotExist()
        ui.runOnIdle { assertTrue(deliveries.isEmpty()); assertEquals(2, reads) }
        button("text").performTextReplacement("改后发送")
        button("send").performClick()
        ui.runOnIdle { assertEquals(listOf("改后发送"), deliveries); assertEquals(2, reads) }
        button("send").assertIsNotEnabled()
    }
    @Test fun negotiatedDragCommitsOnlyOnceAndStopsOnPause() {
        show(true, wide = true, extended = true)
        button("drag").performScrollTo().performClick()
        button("canvas").performTouchInput { swipe(center - Offset(52f, 0f), center + Offset(52f, 0f), 350) }
        ui.runOnIdle { assertEquals("drag", sent.single().action) }
        button("mode").performClick()
        button("drag").assertDoesNotExist()
        button("canvas").performTouchInput { click() }
        ui.runOnIdle { assertEquals(1, sent.size) }
    }
    @Test fun trackpadOnlySendsMotionWithNewPeer() {
        show(true, extended = true)
        button("pointer-mode").performScrollTo().performClick()
        button("canvas").performTouchInput { swipe(center, center + Offset(130f,0f), 400) }
        ui.runOnIdle { assertTrue(sent.isNotEmpty()); assertTrue(sent.all { it.action == "hover" }) }
    }
    @Test fun expiredImageBlocksEventsAndRecoveryNeverUndoesManualPause() {
        show(true)
        button("mode").performClick()
        ui.runOnIdle { stalled.value = true }
        button("mode").assertIsNotEnabled()
        button("keyboard").assertDoesNotExist()
        button("canvas").performTouchInput { click() }
        ui.runOnIdle { frame.value = 2; stalled.value = false }
        button("mode").assertTextContains("已暂停")
        button("canvas").performTouchInput { click() }
        button("mode").performClick()
        ui.runOnIdle { stalled.value = true }
        button("mode").assertIsNotEnabled()
        button("canvas").performTouchInput { click() }
        ui.runOnIdle { frame.value = 3; stalled.value = false }
        button("canvas").performTouchInput { click() }
        ui.runOnIdle {
            assertEquals(1, sent.size)
            assertEquals(3, sent.single().id)
        }
    }

    private fun magnify() {
        button("canvas").performTouchInput {
            down(0, center - Offset(width * .1f, 0f))
            down(1, center + Offset(width * .1f, 0f))
            moveBy(0, Offset(-width * .15f, 0f))
            moveBy(1, Offset(width * .15f, 0f))
            up(1)
            up(0)
        }
        button("fit").assertIsEnabled()
    }

    @Test fun readOnlyIsNavigableButNeverSendsAndMissingFrameHasNoActions() {
        show(false)
        button("keyboard").assertDoesNotExist()
        button("canvas").performTouchInput { click(); longClick() }
        magnify()
        button("canvas").performTouchInput { swipeLeft() }
        button("fit").performClick().assertIsNotEnabled()
        ui.runOnIdle {
            assertTrue(sent.isEmpty())
            control.value = true
            frame.value = 0
        }
        ui.onNodeWithText("等待电脑画面").assertExists()
        button("keyboard").assertDoesNotExist()
        button("canvas").performTouchInput { click() }
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    @Test fun clicksMapToImageNotLetterboxAndWheelUsesLastPointOnLatestFrame() {
        show(true)
        button("canvas").performTouchInput {
            click(Offset(center.x, 2f))
            click(center)
        }
        ui.runOnIdle {
            assertEquals(1, sent.size)
            val tap = sent.single()
            assertEquals("tap", tap.action)
            assertTrue(tap.x in 4960..5040 && tap.y in 4960..5040)
            frame.value = 2
        }
        button("canvas").performTouchInput { longClick(Offset(width * .25f, center.y)) }
        for (key in listOf("scrollUp", "scrollDown", "ENTER", "ESC", "TAB", "BACKSPACE",
            "LEFT", "UP", "DOWN", "RIGHT")) {
            button(key).performScrollTo().performClick()
        }
        ui.runOnIdle {
            assertEquals(listOf("tap", "right", "scrollUp", "scrollDown", "ENTER", "ESC",
                "TAB", "BACKSPACE", "LEFT", "UP", "DOWN", "RIGHT"), sent.map { it.action })
            assertTrue(sent.drop(1).all { it.id == 2 })
            assertTrue(sent[1].x in 2460..2540)
            assertTrue(sent.slice(2..3).all { it.x == sent[1].x && it.y == sent[1].y })
        }
    }

    @Test fun pinchAndPanNeverClickAndResetRestoresCenter() {
        show(true)
        magnify()
        button("canvas").performTouchInput { swipeLeft() }
        button("canvas").performTouchInput { click() }
        button("fit").performClick()
        button("canvas").performTouchInput { click() }
        ui.runOnIdle {
            assertEquals(listOf("tap", "tap"), sent.map { it.action })
            assertTrue(sent.first().x > 5500)
            assertTrue(sent.last().x in 4960..5040)
        }
    }

    @Test fun textRemainsOnFailureAndIsDiscardedOnRevocation() {
        show(true)
        button("keyboard").performClick()
        button("text").performTextInput("x".repeat(257))
        button("send").assertIsNotEnabled()
        button("text").performTextReplacement("测试文本")
        ui.runOnIdle { accept = false }
        button("send").performClick()
        ui.onNodeWithText("操作未发出，请重试").assertExists()
        button("text").assertTextContains("测试文本")
        ui.runOnIdle { accept = true }
        button("send").performClick().assertIsNotEnabled()
        button("text").performTextInput("尚未发送")
        ui.runOnIdle { control.value = false }
        button("text").assertDoesNotExist()
        button("keyboard").assertDoesNotExist()
        ui.runOnIdle { control.value = true }
        button("keyboard").performClick()
        button("send").assertIsNotEnabled()
        ui.onNodeWithText("尚未发送").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(2, sent.size)
            assertTrue(sent.all { it.action == "text" && it.text == "测试文本" })
        }
    }

    @Test fun pausedInputIsClearedAndAChangedGrantDoesNotResumeIt() {
        show(true)
        button("mode").assertTextContains("遥控中")
        button("keyboard").performClick()
        button("text").performTextInput("私有草稿")
        button("mode").performClick().assertTextContains("已暂停")
        button("keyboard").assertDoesNotExist()
        button("canvas").performTouchInput { click(); longClick() }
        magnify()
        button("fit").performClick()
        ui.runOnIdle { control.value = false }
        button("mode").assertIsNotEnabled().assertTextContains("只读")
        ui.runOnIdle { control.value = true }
        button("mode").assertTextContains("已暂停")
        button("canvas").performTouchInput { click() }
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        button("mode").performClick()
        button("keyboard").performClick()
        button("send").assertIsNotEnabled()
        ui.onNodeWithText("私有草稿").assertDoesNotExist()
    }

    @Test fun wideToolbarKeepsModeAndFitInReachWhenKeysScroll() {
        show(true, wide = true)
        button("canvas").assertIsDisplayed()
        magnify()
        button("RIGHT").performScrollTo().assertIsDisplayed()
        button("mode").assertIsDisplayed()
        button("fit").assertIsDisplayed().performClick().assertIsNotEnabled()
        button("canvas").performTouchInput { click(center) }
        ui.runOnIdle {
            assertEquals(1, sent.size)
            assertTrue(sent.single().x in 4960..5040 && sent.single().y in 4960..5040)
            frame.value = 0
        }
        button("toolbar").assertDoesNotExist()
        button("canvas").performTouchInput { click(center) }
        ui.runOnIdle { assertEquals(1, sent.size) }
    }

    @Test fun trackpadMotionStaysLocalAndWheelRightAndLeftClickShareTheCursor() {
        show(true)
        button("pointer-mode").assertTextContains("直点").performClick().assertTextContains("触控板")
        button("canvas").performTouchInput {
            swipe(center, Offset(width * .73f, center.y))
        }
        ui.runOnIdle {
            assertTrue(sent.isEmpty())
            frame.value = 2
        }
        button("canvas").performTouchInput {
            // Finger positions differ; the remote clicks belong to the cursor, not either finger.
            click(Offset(width * .15f, center.y))
            longClick(Offset(width * .35f, center.y))
        }
        button("scrollDown").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf("tap", "right", "scrollDown"), sent.map { it.action })
            assertTrue(sent.first().x in 6700..7600)
            assertTrue(sent.all { it.id == 2 && it.x == sent.first().x && it.y == sent.first().y })
        }
        button("pointer-mode").performScrollTo().performClick()
        button("canvas").performTouchInput { click(Offset(width * .25f, center.y)) }
        ui.runOnIdle { assertTrue(sent.last().x in 2460..2540) }
    }

    @Test fun trackpadResetAndGrantChangesCannotCarryActionsToTheNextMode() {
        show(true)
        button("keyboard").performClick()
        button("text").performTextInput("未发送文字")
        button("pointer-mode").performClick()
        button("text").assertDoesNotExist()
        magnify()
        button("fit").performClick()
        button("canvas").performTouchInput { swipeLeft() }
        button("mode").performClick()
        button("pointer-mode").assertDoesNotExist()
        button("mode").performClick()
        button("pointer-mode").assertTextContains("直点").performClick()
        ui.runOnIdle {
            assertTrue(sent.isEmpty())
            control.value = false
        }
        button("pointer-mode").assertDoesNotExist()
        ui.runOnIdle { control.value = true }
        button("pointer-mode").assertTextContains("直点").performClick()
        button("canvas").performTouchInput { click(Offset(width * .25f, center.y)) }
        ui.runOnIdle {
            val action = sent.single()
            assertEquals("tap", action.action)
            assertTrue(action.x in 4960..5040 && action.y in 4960..5040)
        }
        button("keyboard").performClick()
        button("send").assertIsNotEnabled()
        ui.onNodeWithText("未发送文字").assertDoesNotExist()
    }
}
