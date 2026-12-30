package cn.pocket.assistant

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Exercises production navigation without saving connections, sending model requests or running tools. */
class ExtensionsNavigationInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun sidebarExtensionsAndPreviousPageNavigationAreUsable() {
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开会话侧栏").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("打开会话侧栏").performClick()
        snapshot("sidebar")
        ui.onNodeWithText("技能").performClick()
        ui.onNodeWithText("导入 SKILL.md / ZIP").assertIsDisplayed()
        snapshot("skills")
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithContentDescription("打开会话侧栏").assertIsDisplayed().performClick()
        ui.onNodeWithText("MCP 工具").performClick()
        ui.waitUntil(10_000) { ui.onAllNodes(hasTestTag("mcp-add") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        snapshot("mcp")
        ui.onNodeWithTag("mcp-add").performClick()
        ui.onNodeWithText("当前版本仅支持 HTTPS 连接。").assertExists()
        snapshot("mcp-add")
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithContentDescription("打开会话侧栏").performClick()
        ui.onNodeWithText("任务中心").performClick()
        ui.onNodeWithText("运行中 0 / 4").assertIsDisplayed()
        snapshot("tasks-empty")
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithContentDescription("打开设置").assertIsDisplayed()
    }
    private fun snapshot(name: String) {
        ui.waitForIdle()
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "qa-v008").also { it.mkdirs() }
        requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()).let { bitmap ->
            File(root, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
