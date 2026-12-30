package cn.pocket.assistant.pet

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.MainActivity
import cn.pocket.assistant.voice.VoiceState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run on a dedicated test installation with the overlay and microphone initially off. */
@RunWith(AndroidJUnit4::class)
class PetStartupInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun checkChatOnly() {
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("chat-composer").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithTag("chat-composer").assertIsDisplayed()
        ui.onNodeWithContentDescription("登场。双击或长按", substring = true).assertDoesNotExist()
        ui.runOnIdle {
            assertNull(PetOverlayService.instance)
            assertFalse(PetController.running)
            assertFalse(VoiceState.active)
        }
    }

    private fun backgroundAndRestore() {
        val scenario = ui.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        scenario.moveToState(Lifecycle.State.RESUMED)
        checkChatOnly()
        scenario.recreate()
        checkChatOnly()
    }

    @Test fun launchResumeAndRecreationKeepChatAndDoNotStartPetOrMicrophone() {
        checkChatOnly()
        backgroundAndRestore()
    }

    @Test fun hideCancelsQueuedRefreshAndSurvivesRecreationWithOverlayPermission() {
        checkChatOnly()
        val activity = ui.activity
        val context = activity.applicationContext
        // No permission request, wallpaper change or forced grant on the test device.
        assumeTrue("请在专用测试机手动授权悬浮窗后再验证启用和隐藏", PetController.hasOverlayPermission(context))
        assumeTrue(PetPreferences(context).surfaceMode == "overlay")
        try {
            ui.runOnIdle { PetController.start(activity) }
            ui.waitUntil(10_000) { PetController.running }
            ui.runOnIdle {
                PetController.refresh(context)
                PetController.stop(context)
            }
            ui.waitUntil(10_000) { PetOverlayService.instance == null }
            backgroundAndRestore()
        } finally {
            ui.runOnIdle { PetController.stop(context) }
        }
    }
}
