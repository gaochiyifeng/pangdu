package cn.pocket.assistant

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.home.HomeTools
import cn.pocket.assistant.home.SmartIrCatalog
import cn.pocket.assistant.home.SmartIrEntry
import cn.pocket.assistant.home.SmartIrKind
import cn.pocket.assistant.ui.PocketTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Production composables and packaged Midea codes; never presses an emitting control. */
@RunWith(AndroidJUnit4::class)
class HomeRemoteUiInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun completeRemoteExposesCapabilityControlsWithoutSending(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val base = instrumentation.targetContext
        val directory = File(base.cacheDir, "remote-ui-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = File(directory, "no-backup").apply { mkdirs() }
            override fun getFilesDir(): File = File(directory, "files").apply { mkdirs() }
        }
        try {
            val source = context.assets.open("ir-catalog/codes/climate/1380.json").bufferedReader().use { it.readText() }
            val preset = SmartIrCatalog.parsePreset(SmartIrEntry(SmartIrKind.CLIMATE, 1380, "Midea", "Unknown"), source)
            assertTrue(preset.commands.size > 100)
            val home = HomeTools(context)
            home.saveRemote(preset, setOf("off", "cool/low/23"), "客厅空调", allowAi = true)
            ui.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    PocketTheme(dark = true) {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.systemBarsPadding().imePadding()) { HomeControlScreen(home) }
                        }
                    }
                }
            }
            ui.onNodeWithText("遥控器").performScrollTo().performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithText("模式：制冷").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("模式：制冷").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("风速：低").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("温度：23").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("23 °C").assertIsDisplayed()
            // Validate persistence still reports no transmitted state after opening controls.
            assertTrue(home.state.value.remoteDevices.single().lastSentState == null)
            assertTrue(home.state.value.remoteDevices.single().stateSource == "not_sent")
            ui.waitForIdle()
            val target = File(base.filesDir, "qa-v009/home-remote.png")
            check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
            val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "系统截图不可用。" }
            target.outputStream().use { stream -> check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, stream)) }
            screenshot.recycle()
            assertTrue(target.length() > 0)
        } finally {
            ui.activityRule.scenario.onActivity { it.setContent {} }
            directory.deleteRecursively()
        }
    }
}
