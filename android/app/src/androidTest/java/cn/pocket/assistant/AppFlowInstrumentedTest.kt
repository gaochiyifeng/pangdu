package cn.pocket.assistant

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AppFlowInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private fun screenshot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val target = File(inst.targetContext.filesDir, "qa-v006").also { it.mkdirs() }
        ui.waitForIdle()
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        File(target, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun Bitmap.useBitmap(block: (Bitmap) -> Unit) { try { block(this) } finally { recycle() } }
    private fun openHome() {
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开会话侧栏").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("打开会话侧栏").performClick()
        ui.onNodeWithText("生活").assertIsDisplayed().performClick()
        ui.onNodeWithText("生活服务").assertIsDisplayed()
        ui.onNodeWithText("智能家居").performScrollTo().performClick()
    }
    @Test fun startupAndRecreationExposeOneComposerForTheSameRestoredConversation() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PangduApplication
        fun awaitComposer() {
            ui.waitUntil(15_000) { ui.onAllNodesWithTag("chat-composer").fetchSemanticsNodes().size == 1 }
            ui.onNodeWithTag("chat-restoring").assertDoesNotExist()
            ui.onNodeWithTag("chat-composer").assertIsDisplayed()
            ui.onNode(hasSetTextAction()).assertIsDisplayed()
            ui.runOnIdle { assertTrue(app.assistant.chatAvailable) }
        }
        awaitComposer()
        val engine = app.assistant
        val original = ui.runOnIdle { engine.inputTarget() to engine.draft }
        ui.activityRule.scenario.recreate()
        awaitComposer()
        ui.runOnIdle {
            assertSame(engine, app.assistant)
            assertEquals(original.first, app.assistant.inputTarget())
            assertTrue(original.second == app.assistant.draft)
        }
    }

    @Test fun productionWizardLoadsPublicBrandAndButtonsWithoutTransmitting() {
        openHome()
        ui.onNodeWithText("添加遥控器 · 按键匹配").performScrollTo().performClick()
        ui.waitUntil(40_000) { ui.onAllNodesWithTag("brand-midea").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("brand-search").performTextInput("美的")
        screenshot("production-pairing-brand")
        ui.onNodeWithTag("brand-midea").performScrollTo().performClick()
        ui.waitUntil(40_000) { ui.onAllNodesWithTag("test-off").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("test-cool/low/26").assertExists()
        ui.onNodeWithTag("test-off").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("response-yes").assertDoesNotExist()
        ui.onNodeWithTag("continue-save").assertDoesNotExist()
        screenshot("production-pairing-buttons")
    }
    @Test fun compactChatKeyboardAndSmartHomeSettingsAreReachable() {
        ui.waitUntil(15_000) { ui.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("添加图片、PDF、Word或文本附件").assertIsDisplayed()
        ui.onNodeWithContentDescription("语音输入到草稿").assertIsDisplayed()
        val before = ui.onNodeWithContentDescription("与助手语音通话").fetchSemanticsNode().boundsInRoot.top
        ui.onNode(hasSetTextAction()).performClick().performTextInput("界面验证，不发送")
        ui.waitUntil(5000) { ui.onNodeWithContentDescription("与助手语音通话").fetchSemanticsNode().boundsInRoot.top < before - 100 }
        val ready = ui.runOnIdle {
            val vm = (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as PangduApplication).assistant
            vm.selected?.ready == true && vm.model != null
        }
        ui.onNodeWithContentDescription(if (ready) "发送" else "连接模型后发送").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithContentDescription("添加图片、PDF、Word或文本附件").assertIsDisplayed()
        ui.onNodeWithContentDescription("语音输入到草稿").assertIsDisplayed()
        screenshot("chat-keyboard")
        ui.onNode(hasSetTextAction()).performTextClearance()
        ui.activityRule.scenario.onActivity { activity ->
            androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView).hide(androidx.core.view.WindowInsetsCompat.Type.ime())
        }
        openHome()
        ui.onNodeWithText("家电直控").assertIsDisplayed()
        screenshot("home-settings")
        ui.onNodeWithText("添加遥控器 · 按键匹配").assertExists()
        ui.onNodeWithText("高级设置 / 旧版命令").performScrollTo().performClick()
        ui.onNodeWithText("检测手机红外").performScrollTo().performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithText("当前设备没有可供第三方应用使用的原生红外发射器。").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("当前设备没有可供第三方应用使用的原生红外发射器。").performScrollTo()
        screenshot("infrared-capability")
        // Home is reached via Life. Both levels must remain on the real visit stack.
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithText("生活服务").assertIsDisplayed()
        ui.onNodeWithText("智能家居").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("打开会话侧栏").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithContentDescription("打开角色侧栏").assertIsDisplayed().performClick()
        ui.onNodeWithText("设置").performScrollTo().performClick()
        ui.onNodeWithText("模型与账号").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("打开角色侧栏").assertDoesNotExist()
        ui.onNodeWithText("称呼、音色与主题色").performScrollTo().performClick()
        ui.onNodeWithText("专属于你的助手").assertIsDisplayed()
        screenshot("personalization")
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithText("模型与账号").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("打开角色侧栏").assertDoesNotExist()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithContentDescription("打开角色侧栏").assertIsDisplayed()
        ui.onNodeWithContentDescription("添加图片、PDF、Word或文本附件").assertIsDisplayed()
        ui.onNodeWithContentDescription("语音输入到草稿").assertIsDisplayed()
        screenshot("chat-compact")
    }
}
