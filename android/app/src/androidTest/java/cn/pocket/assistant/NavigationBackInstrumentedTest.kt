package cn.pocket.assistant

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NavigationBackInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun toolbarAndSystemBackReturnOneLevelAndSurviveRecreation() {
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开角色侧栏").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("打开角色侧栏").performClick()
        ui.onNodeWithText("设置").performScrollTo().performClick()
        ui.onNodeWithText("高级设置").performScrollTo().performClick()
        ui.onNodeWithText("任务执行规则").performClick()
        ui.onNodeWithText("任务执行设置").assertIsDisplayed()
        ui.activityRule.scenario.recreate()
        ui.onNodeWithText("任务执行设置").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithText("任务执行规则").assertIsDisplayed()
        Espresso.pressBack()
        ui.onNodeWithText("模型与账号").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithContentDescription("打开角色侧栏").assertIsDisplayed()
    }
}
