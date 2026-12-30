package cn.pocket.assistant

import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Checks next-step routing with isolated status; does not enable permissions or launch a task. */
@RunWith(AndroidJUnit4::class)
class AdvancedSettingsInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun capture(name: String) {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "qa-v010-advanced")
        check(directory.isDirectory || directory.mkdirs())
        val bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        File(directory, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test fun missingPermissionsExplainTheNextStepAndKeepAllEntriesAccessible() {
        val opened = mutableStateOf("")
        ui.setContent {
            PocketTheme {
                AdvancedSettingsContent(AdvancedSettingsSnapshot(), { opened.value = it }, { opened.value = "help" })
            }
        }
        ui.onNodeWithText("后台助手未连接").assertExists()
        ui.onNodeWithText("还没有允许操作的应用").assertExists()
        capture("missing.png")
        ui.onNodeWithTag("advanced-control_demo-next").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("permissions", opened.value) }
        ui.onNodeWithTag("advanced-background-next").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("background", opened.value) }
        ui.onNodeWithText("任务执行规则").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("tasks", opened.value) }
        ui.onNodeWithTag("advanced-help").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("help", opened.value) }
    }

    @Test fun connectedStatusStillRequiresAppVerificationAndActiveTaskRoutesToTaskCenter() {
        val state = mutableStateOf(AdvancedSettingsSnapshot(helperConnected = true,
            accessibilityReady = true, controllableApps = 2, offscreenAllowed = true, backgroundOnly = true))
        val opened = mutableStateOf("")
        ui.setContent {
            PocketTheme { AdvancedSettingsContent(state.value, { opened.value = it }, {}) }
        }
        ui.onNodeWithText("通道已连接 · 应用能力需验证").assertExists()
        ui.onNodeWithText("已允许 2 个应用 · 可开始后台验证").assertExists()
        capture("ready.png")
        ui.onNodeWithTag("advanced-control_demo-next").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals("control_demo", opened.value)
            state.value = state.value.copy(controlBusy = true, runningTasks = 1)
        }
        ui.onNodeWithText("有手机任务运行中 · 结束后验证").assertExists()
        ui.onNodeWithTag("advanced-control_demo-next").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("task_center", opened.value) }
        ui.runOnIdle { state.value = state.value.copy(controlBusy = false, offscreenAllowed = false) }
        ui.onNodeWithText("仅后台模式 · 控制通道待配置").assertExists()
        ui.onNodeWithTag("advanced-control_demo-next").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("permissions", opened.value) }
    }
}
