package cn.pocket.assistant

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountToolsNavigationInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    /** Opens production pages without submitting credentials, changing prices, or calling models. */
    @Test fun usageAndContextPagesAreAccessibleWithoutSendingAnything() {
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开会话侧栏").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("打开会话侧栏").performClick()
        ui.onNodeWithText("用量与费用").performClick()
        ui.onNodeWithText("统计说明").assertExists()
        ui.onNodeWithText("高级手动覆盖").assertDoesNotExist()
        ui.onNodeWithText("价格管理").performScrollTo().performClick()
        ui.onNodeWithText("高级手动覆盖").performScrollTo().performClick()
        ui.onNodeWithText("普通输入 / 百万").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("币种，例如 CNY 或 USD").performScrollTo().assertIsDisplayed()
        // The first back closes the nested manual editor, keeping the usage page open.
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithText("高级手动覆盖").assertExists()
        ui.onNodeWithText("自动价格 / 来源").performScrollTo().performClick()
        ui.onNodeWithText("模型价格").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithText("自动价格 / 来源").assertExists()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        // In an unconfigured installation, the footer must take the user to model setup.
        // The verified-model editor itself is exercised in V10ContextSettingsInstrumentedTest.
        ui.onNodeWithText("上下文").assertIsDisplayed().performClick()
        ui.onNodeWithText("模型连接与密钥").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回上一页").performClick()
        ui.onNodeWithText("上下文").assertIsDisplayed()
    }
}
