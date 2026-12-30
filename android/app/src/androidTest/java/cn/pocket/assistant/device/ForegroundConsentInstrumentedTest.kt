package cn.pocket.assistant.device

import android.app.ActivityOptions
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.PangduApplication
import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.mika.MikaForegroundFixtureActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ForegroundConsentInstrumentedTest {
    @Test fun everyNewTaskRequestsMainScreenConsentEvenWithOffscreenControlDisabled(): Unit = runBlocking {
        val service = EmulatorAccessibilitySetup.requireService()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = (context.applicationContext as PangduApplication).assistant.device
        val previousPrompt = service.onApprovalPrompt
        val oldBackgroundOnly = device.backgroundOnly
        val oldOffscreen = device.allowOffscreenControl
        val target = "com.android.settings"
        val oldPolicy = device.configuredPolicies[target]
        var fixture: MikaForegroundFixtureActivity? = null
        try {
            withContext(Dispatchers.Main) {
                service.onApprovalPrompt = {}
                device.backgroundOnly = false
                device.setPolicy(target, AppControlPolicy(AppDecision.ALLOW, true, true, false))
            }
            // R01 tests screen ownership, not production Compose startup. Synchronously
            // launch an actual lightweight fixture on display 0 and replace stale task tops.
            fixture = instrumentation.startActivitySync(Intent(context, MikaForegroundFixtureActivity::class.java)
                .putExtra("overlay", false)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(0).toBundle()) as MikaForegroundFixtureActivity
            withTimeout(8_000) {
                while (!MikaForegroundFixtureActivity.resumed.get() || !MikaForegroundFixtureActivity.focused.get() ||
                    withContext(Dispatchers.Main) { service.foregroundMetadata().optString("foreground_package") } != context.packageName) delay(50)
            }
            for (offscreen in listOf(false, true, false)) {
                withContext(Dispatchers.Main) {
                    device.allowOffscreenControl = offscreen
                    assertTrue(device.beginManualTest("fixture-main-screen-consent-$offscreen"))
                }
                val operation = async { JSONObject(device.execute(ToolCall("r01", "open_app", JSONObject().put("package_name", target).toString()))) }
                withTimeout(5_000) {
                    while (withContext(Dispatchers.Main) { service.pendingApprovalText } == null) delay(25)
                }
                withContext(Dispatchers.Main) {
                    assertTrue(service.pendingApprovalText!!.contains("本任务准备改用手机前台界面"))
                    assertFalse("No foreground action may finish before consent", operation.isCompleted)
                    // The secure permission overlay can make accessibility's active root
                    // temporarily private/null. Launching Settings would pause this fixture.
                    assertTrue("The original fixture must remain resumed while permission is pending",
                        MikaForegroundFixtureActivity.resumed.get())
                    assertTrue(service.answerPendingApproval(false))
                }
                val result = operation.await()
                assertFalse(result.getBoolean("ok")); assertEquals("user_denied", result.getString("code"))
                assertFalse(device.taskActive)
                assertFalse("A denied request must not dispatch the target launch", result.optBoolean("action_accepted"))
                withTimeout(5_000) {
                    while (!withContext(Dispatchers.Main) {
                        val foreground = service.foregroundMetadata().optString("foreground_package")
                        assertNotEquals("Settings must not launch after permission was denied", target, foreground)
                        service.pendingApprovalText == null && MikaForegroundFixtureActivity.resumed.get() &&
                            MikaForegroundFixtureActivity.focused.get() && foreground == context.packageName
                    }) delay(25)
                }
                withContext(Dispatchers.Main) {
                    assertNull(service.pendingApprovalText)
                    assertTrue(MikaForegroundFixtureActivity.resumed.get())
                    assertTrue(MikaForegroundFixtureActivity.focused.get())
                    assertEquals(context.packageName, service.foregroundMetadata().optString("foreground_package"))
                }
            }
            withContext(Dispatchers.Main) {
                device.backgroundOnly = true
                assertTrue(device.beginManualTest("fixture-background-only"))
            }
            val blocked = JSONObject(device.execute(ToolCall("r01-background-only", "open_app", JSONObject().put("package_name", target).toString())))
            assertEquals("background_only", blocked.getString("code"))
            withContext(Dispatchers.Main) { assertNull(service.pendingApprovalText) }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                device.endManualTest(); service.onApprovalPrompt = previousPrompt
                if (oldPolicy == null) device.removePolicy(target) else device.setPolicy(target, oldPolicy)
                device.backgroundOnly = oldBackgroundOnly; device.allowOffscreenControl = oldOffscreen
                fixture?.finish()
            }
        }
    }
}
