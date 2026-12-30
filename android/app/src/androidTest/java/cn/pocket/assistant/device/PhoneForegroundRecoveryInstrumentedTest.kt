package cn.pocket.assistant.device

import android.app.UiAutomation
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.MainActivity
import cn.pocket.assistant.PangduApplication
import cn.pocket.assistant.core.ToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Emulator only. Requires accessibility already enabled; never edits secure/global permissions. */
@RunWith(AndroidJUnit4::class)
class PhoneForegroundRecoveryInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val device get() = (context.applicationContext as PangduApplication).assistant.device
    private val settings = "com.android.settings"

    private suspend fun requireEmulatorService() {
        assumeTrue("This regression must not drive a personal phone", Build.FINGERPRINT.contains("generic") ||
            Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        EmulatorAccessibilitySetup.requireService()
    }

    private suspend fun waitForForeground(packageName: String) = withTimeout(8_000) {
        while (withContext(Dispatchers.Main) { PhoneAccessibilityService.instance?.foregroundMetadata()?.optString("foreground_package") } != packageName) delay(100)
    }

    private suspend fun call(name: String, args: JSONObject = JSONObject()): JSONObject =
        JSONObject(device.execute(ToolCall("foreground-regression", name, args.toString())))

    @Test fun returnToPangduReadAndCaptureReportPrivateWindowThenOpenAppRecovers() = runBlocking {
        requireEmulatorService()
        val service = requireNotNull(PhoneAccessibilityService.instance)
        val previousPrompt = service.onApprovalPrompt
        val old = device.configuredPolicies[settings]
        val oldMode = device.backgroundOnly
        try {
            withContext(Dispatchers.Main) {
                service.onApprovalPrompt = { description ->
                    assertTrue(description.contains("本任务准备改用手机前台界面"))
                    assertTrue(service.answerPendingApproval(true))
                }
                device.backgroundOnly = false
                device.setPolicy(settings, AppControlPolicy(AppDecision.ALLOW, true, true, false))
                assertTrue(device.beginManualTest("验证目标窗口返回与恢复"))
            }
            val opened = DeviceDemoRunner(device).openAndRead(settings)
            assertEquals(settings, opened.getString("package_name"))
            withContext(Dispatchers.Main) { context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            waitForForeground(context.packageName)
            for (tool in listOf("read_screen", "capture_screen")) {
                val failed = call(tool)
                assertFalse(failed.getBoolean("ok"))
                assertEquals("assistant_private", failed.getString("code"))
                assertEquals(context.packageName, failed.getString("foreground_package"))
                assertEquals(settings, failed.getString("expected_package"))
                assertTrue(failed.getJSONObject("diagnostics").getJSONObject("expected_policy").getBoolean("can_read"))
                assertEquals("open_app", failed.getString("next_step"))
                assertFalse(failed.has("nodes"))
                assertNull(device.takePendingImage())
            }
            val recovered = call("open_app", JSONObject().put("package_name", settings))
            assertTrue(recovered.getBoolean("verified"))
            assertEquals(settings, recovered.getJSONObject("screen_after").getString("package_name"))
            assertNull(PhoneAccessibilityService.instance?.pendingApprovalText)
        } finally {
            withContext(Dispatchers.Main) {
                device.endManualTest()
                service.onApprovalPrompt = previousPrompt
                if (old == null) device.removePolicy(settings) else device.setPolicy(settings, old)
                device.backgroundOnly = oldMode
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    @Test fun crossingToAnotherAllowedAppRequiresExplicitTargetAndNeverReadsItAccidentally() = runBlocking {
        requireEmulatorService()
        val service = requireNotNull(PhoneAccessibilityService.instance)
        val previousPrompt = service.onApprovalPrompt
        // An explicit test app makes the two-package invariant independent of the emulator's
        // HOME resolver/defaults. It is launched by the fixture setup, not the AI executor.
        val secondApp = instrumentation.context.packageName
        assertNotEquals(settings, secondApp)
        assertNotEquals(context.packageName, secondApp)
        val fixtureIntent = Intent().setComponent(ComponentName(secondApp,
            "cn.pocket.assistant.background.BackgroundFixtureActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        val oldSettings = device.configuredPolicies[settings]
        val oldSecondApp = device.configuredPolicies[secondApp]
        val oldMode = device.backgroundOnly
        try {
            withContext(Dispatchers.Main) {
                service.onApprovalPrompt = { description ->
                    assertTrue(description.contains("本任务准备改用手机前台界面"))
                    assertTrue(service.answerPendingApproval(true))
                }
                device.backgroundOnly = false
                device.setPolicy(settings, AppControlPolicy(AppDecision.ALLOW, true, true, false))
                device.setPolicy(secondApp, AppControlPolicy(AppDecision.ALLOW, true, false, false))
                assertTrue(device.policyFor(settings).permits("open_app"))
                assertTrue(device.policyFor(secondApp).permits("read_screen"))
                assertFalse(device.policyFor(secondApp).permits("open_app"))
                assertTrue(device.beginManualTest("验证跨包前台隔离"))
            }
            DeviceDemoRunner(device).openAndRead(settings)
            withContext(Dispatchers.Main) {
                context.startActivity(fixtureIntent, ActivityOptions.makeBasic().setLaunchDisplayId(0).toBundle())
            }
            waitForForeground(secondApp)
            val failed = call("read_screen")
            assertEquals("foreground_changed", failed.getString("code"))
            assertEquals(secondApp, failed.getString("foreground_package"))
            assertEquals(settings, failed.getString("expected_package"))
            assertFalse(failed.has("nodes"))
            assertTrue(failed.getJSONObject("diagnostics").getJSONObject("foreground_policy").getBoolean("can_read"))
            assertTrue(failed.getJSONObject("diagnostics").getJSONObject("expected_policy").getBoolean("can_read"))
            assertNull(device.takePendingImage())
            val explicit = call("read_screen", JSONObject().put("package_name", secondApp))
            assertTrue(explicit.getBoolean("ok"))
            assertEquals(secondApp, explicit.getString("package_name"))
            val blocked = call("open_app", JSONObject().put("package_name", secondApp))
            assertEquals("scope_denied", blocked.getString("code"))
            withContext(Dispatchers.Main) {
                device.setPolicy(secondApp, AppControlPolicy(AppDecision.ALLOW, false, true, true))
                assertTrue(device.beginManualTest("验证未开启读取时仍拒绝"))
            }
            val noRead = call("read_screen", JSONObject().put("package_name", secondApp))
            assertEquals("app_not_allowed", noRead.getString("code"))
            assertFalse(noRead.getJSONObject("diagnostics").getJSONObject("expected_policy").getBoolean("can_read"))
            assertFalse(noRead.has("nodes"))
        } finally {
            withContext(Dispatchers.Main) {
                device.endManualTest()
                service.onApprovalPrompt = previousPrompt
                if (oldSettings == null) device.removePolicy(settings) else device.setPolicy(settings, oldSettings)
                if (oldSecondApp == null) device.removePolicy(secondApp) else device.setPolicy(secondApp, oldSecondApp)
                device.backgroundOnly = oldMode
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            // NO_HISTORY finishes the fixture root when MainActivity resumes, leaving no test
            // app task on display 0 that could block a later isolated-display regression.
            waitForForeground(context.packageName)
        }
    }
}
