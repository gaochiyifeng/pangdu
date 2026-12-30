package cn.pocket.assistant

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Real local shell only. Never pairs ADB, requests root, sends IR or contacts a model. */
class V009ScreensInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun fastBackgroundWorkCompletesBeforeServiceStartWithoutCrashing() {
        assumeTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk")))
        assumeTrue(BackgroundWorkRegistry.count == 0)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            repeat(3) { index ->
                val id = "v009-fast-${System.nanoTime()}-$index"
                assertTrue(BackgroundWorkRegistry.start(instrumentation.targetContext, id, "快速任务验证") {})
                BackgroundWorkRegistry.finish(id)
            }
        }
        // Wait beyond Android's service-promotion timeout: the old early-return path crashed.
        android.os.SystemClock.sleep(7_000)
        ui.onNodeWithContentDescription("打开设置").assertIsDisplayed()
        assertEquals(0, BackgroundWorkRegistry.count)
    }
    @Test fun terminalKeepsRunningAfterLeavingPageAndCanBeStoppedFromTaskCenter() {
        assumeTrue(BuildConfig.DEBUG && (Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk")))
        assumeTrue(BackgroundWorkRegistry.count == 0)
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开设置").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("打开设置").performClick()
        ui.onNodeWithText("增强执行环境").performScrollTo().performClick()
        ui.onNodeWithText("后台执行、文件与终端").assertIsDisplayed()
        snapshot("execution")
        ui.onNodeWithText("打开终端").performScrollTo().performClick()
        ui.onNodeWithText("普通模式命令").performScrollTo().performTextReplacement("echo v009-verified; sleep 25")
        try {
            ui.onNodeWithText("后台执行", useUnmergedTree = false).performScrollTo().performClick()
            ui.waitUntil(10_000) { BackgroundWorkRegistry.count == 1 }
            ui.onNodeWithContentDescription("返回上一页").performClick()
            ui.onNodeWithText("模型与账号").performScrollTo().assertIsDisplayed()
            ui.onNodeWithContentDescription("返回上一页").performClick()
            ui.onNodeWithText("1 项").performClick()
            ui.onNodeWithText("本机后台任务").assertIsDisplayed()
            snapshot("local-task")
            ui.onNodeWithContentDescription("停止本机任务").performClick()
            ui.waitUntil(10_000) { BackgroundWorkRegistry.count == 0 }
            ui.onNodeWithText("当前没有运行任务。可以在不同会话分别发送任务。").assertIsDisplayed()
            ui.onNodeWithContentDescription("返回上一页").performClick()
            ui.onNodeWithContentDescription("打开设置").assertIsDisplayed()
        } finally { BackgroundWorkRegistry.cancelAll() }
    }
    private fun snapshot(name: String) {
        ui.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val folder = File(instrumentation.targetContext.filesDir, "qa-v009").apply { mkdirs() }
        requireNotNull(instrumentation.uiAutomation.takeScreenshot()).let { bitmap ->
            File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
