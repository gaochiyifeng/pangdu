package cn.pocket.assistant

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntegrationScreenInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    /** Uses only empty local drafts. No account login, HTTP verification or message send occurs. */
    @Test fun platformSearchTutorialAndEmptyCredentialValidationAreReachable() {
        ui.onNodeWithContentDescription("打开会话侧栏").performClick()
        ui.onNodeWithText("连接中心").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("integration-search").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("integration-search").performTextInput("飞书")
        ui.onNodeWithTag("integration-platform-telegram").assertDoesNotExist()
        ui.onNodeWithTag("integration-platform-feishu").performScrollTo().performClick()
        ui.onNodeWithTag("integration-field-app_id").assertExists()
        ui.onNodeWithTag("integration-field-app_secret").assertExists()
        ui.onNodeWithTag("feishu-credential-scope").assertTextContains("只核对应用身份，不发消息", substring = true)
        ui.onNodeWithTag("feishu-send-scope").assertTextContains("不会撤销发信授权", substring = true)
        ui.onNodeWithTag("feishu-send-warning").assertTextContains("实际发送", substring = true)
        ui.onNodeWithTag("feishu-send-warning").assertTextContains("收到或已读", substring = true)
        ui.onNodeWithTag("feishu-send-test").assertIsNotEnabled()
        ui.onNodeWithTag("integration-test-credentials").performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("请填写 App ID。").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("integration-feedback").assertTextEquals("请填写 App ID。").assertIsDisplayed()
        ui.onNodeWithText("官方教程 ↗").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("‹ 平台列表").performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("integration-search").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("integration-search").performTextClearance()
        ui.onNodeWithTag("integration-search").performTextInput("微信官方")
        ui.onNodeWithTag("integration-platform-weixin").performScrollTo().performClick()
        ui.onNodeWithText("微信 · 手机直连").assertIsDisplayed()
        ui.onNodeWithText("获取登录二维码").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("weixin-identity").assertTextContains("不能用你的个人身份代发", substring = true)
        ui.onNodeWithTag("weixin-reception").assertTextEquals("收信未开启")
        ui.onNodeWithTag("weixin-tool-scope").assertTextContains("不授权读屏", substring = true)
        ui.onNodeWithTag("weixin-reply-test").assertTextContains("调用所选模型", substring = true)
        ui.onNodeWithTag("weixin-delivery-limit").assertTextContains("收到或已读", substring = true)
        ui.onNodeWithTag("integration-field-gateway_url").assertDoesNotExist()
        ui.onNodeWithTag("integration-test-credentials").assertDoesNotExist()
        ui.onNodeWithText("开启消息接收").performScrollTo().assertIsNotEnabled()
    }
}
