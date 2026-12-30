package cn.pocket.assistant

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import cn.pocket.assistant.device.*
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SystemGuideInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun guideSeparatesUserMarksFromSystemChecksAndDoesNotChangePermissions() {
        val manual = mutableStateOf(emptySet<GuideStep>())
        val opened = mutableListOf<GuideStep>()
        ui.setContent {
            PocketTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SystemGuideContent("OriginOS · 5", BackgroundStatus(false, false, false),
                        listOf(GuideItem(GuideStep.START, "自启动管理"), GuideItem(GuideStep.BATTERY, "电池优化列表")),
                        mapOf(GuideStep.BATTERY to false), manual.value, emptyList(), "",
                        { step, checked -> manual.value = if (checked) setOf(step) else emptySet() },
                        { opened += it.step }, {})
                }
            }
        }
        ui.onNodeWithTag("system-guide").performClick()
        ui.onNodeWithTag("manual-BATTERY").assertDoesNotExist()
        ui.onNodeWithTag("manual-START").performScrollTo().performClick().assertIsOn()
        ui.onNodeWithText("已手动核对").assertExists()
        ui.onNodeWithText("系统未允许").assertExists()
        ui.runOnIdle { assertEquals(0,opened.size) }
        ui.onNodeWithTag("settings-BATTERY").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(GuideStep.BATTERY),opened) }
        ui.onNodeWithTag("manual-START").performScrollTo().performClick().assertIsOff()
    }
}
