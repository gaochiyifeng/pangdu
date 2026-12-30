package cn.pocket.assistant

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.integrations.feishu.*
import cn.pocket.assistant.ui.PocketTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class FeishuConnectionInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private var state by mutableStateOf(FeishuGatewayState())
    private var starts = 0
    private var stops = 0
    private var binds = 0
    private var allowed: Boolean? = null
    private fun show(verified: Boolean) {
        ui.activityRule.scenario.onActivity { activity -> activity.setContent { PocketTheme(dark = true) {
            Surface(Modifier.fillMaxSize()) { Column(Modifier.systemBarsPadding().padding(12.dp)) {
                FeishuConnectionView(state, verified, onStart = { starts++ }, onStop = { stops++ }, onBind = { binds++ },
                    onControl = { allowed = it; state = state.copy(phoneControlAllowed = it) }, onUnbind = { state = state.copy(boundSenderOpenId = null, phoneControlAllowed = false) })
            } }
        } } }
    }
    @Test fun validCredentialsAloneDoNotStartReceivingOrGrantPhoneControl() {
        show(true)
        ui.onNodeWithTag("feishu-start").assertIsEnabled()
        ui.onNodeWithTag("feishu-status").assertTextEquals("收信未开启")
        ui.onNodeWithTag("feishu-reply-test").assertDoesNotExist()
        ui.onNodeWithTag("feishu-phone-control").assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, starts); assertNull(allowed) }
        ui.onNodeWithTag("feishu-start").performClick()
        ui.runOnIdle { assertEquals(1, starts) }
    }
    @Test fun unverifiedCredentialsCannotStartTheConnection() {
        show(false)
        ui.onNodeWithTag("feishu-start").assertIsNotEnabled()
        ui.runOnIdle { assertEquals(0, starts) }
    }
    @Test fun bindingAndBackgroundToolConsentAreSeparateAndStopRemainsAvailable() {
        state = FeishuGatewayState("test", FeishuGatewayPhase.ONLINE, status = "飞书长连接已在线", bindingCode = "ABCD2345")
        show(true)
        ui.onNodeWithTag("feishu-binding-code").assertIsDisplayed()
        ui.onNodeWithTag("feishu-status").assertTextEquals("收信连接在线 · 等待绑定")
        ui.onNodeWithTag("feishu-reply-test").assertDoesNotExist()
        ui.onNodeWithTag("feishu-bind").performClick()
        ui.runOnIdle { assertEquals(1, binds); state = state.copy(boundSenderOpenId = "ou_test", bindingCode = null) }
        ui.onNodeWithTag("feishu-status").assertTextEquals("收信连接在线 · 已绑定一个账号")
        ui.onNodeWithTag("feishu-reply-test").assertTextContains("调用所选模型", substring = true)
        ui.onNodeWithTag("feishu-binding-code").assertDoesNotExist()
        ui.onNodeWithTag("feishu-phone-control").assertIsOff().performClick()
        ui.runOnIdle { assertEquals(true, allowed) }
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "qa-v006").also { it.mkdirs() }
        ui.onRoot().captureToImage().asAndroidBitmap().let { bitmap ->
            File(dir, "feishu-direct-bound.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        ui.onNodeWithTag("feishu-stop").performClick()
        ui.runOnIdle { assertEquals(1, stops) }
    }
}
