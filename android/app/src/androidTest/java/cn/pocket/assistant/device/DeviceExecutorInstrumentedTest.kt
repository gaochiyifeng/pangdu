package cn.pocket.assistant.device

import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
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
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith

/** Device tests: model API is absent, but every tested action runs the production executor. */
@RunWith(AndroidJUnit4::class)
class DeviceExecutorInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val device get() = (context.applicationContext as PangduApplication).assistant.device

    @Test fun backgroundVolumeActuallyChangesAndForegroundIsBlockedInBackgroundOnlyMode() = runBlocking {
        assumeTrue("Volume mutation requires a dedicated emulator", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val audio = context.getSystemService(AudioManager::class.java)
        val before = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val oldVolume = device.allowVolumeControl
        val oldMode = device.backgroundOnly
        try {
            withContext(Dispatchers.Main) {
                device.allowVolumeControl = true
                device.backgroundOnly = true
                assertTrue(device.beginManualTest("真实后台媒体音量测试"))
            }
            val runner = DeviceDemoRunner(device)
            val actualBefore = runner.call("get_volume")
            assertEquals(before, actualBefore.getInt("actual_index"))
            val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val minimum = audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
            val percent = if (before > (maximum + minimum) / 2) 30 else 70
            val changed = runner.call("set_volume", JSONObject().put("percent", percent))
            assertEquals("background_android_api", changed.getString("route"))
            assertTrue(changed.getBoolean("verified"))
            assertTrue(changed.getBoolean("command_submitted"))
            assertTrue(changed.getBoolean("readback_stable"))
            assertTrue(changed.getLong("readback_elapsed_ms") >= MediaVolumeControl.STABLE_MS)
            assertTrue(changed.getJSONArray("readback_samples").length() >= 4)
            assertEquals(DeviceValueRules.volumeIndex(percent, minimum, maximum), audio.getStreamVolume(AudioManager.STREAM_MUSIC))
            val blocked = JSONObject(device.execute(ToolCall("blocked-foreground", "open_app", """{"package_name":"com.android.settings"}""")))
            assertFalse(blocked.getBoolean("ok"))
            assertEquals("background_only", blocked.getString("code"))
            assertFalse(device.specs().any { it.name == "open_app" || it.name == "click_node" })
        } finally {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, before, 0)
            withContext(Dispatchers.Main) { device.endManualTest(); device.allowVolumeControl = oldVolume; device.backgroundOnly = oldMode }
        }
    }

    @Test fun flashlightNeverClaimsSuccessOnDeviceWithoutFlash() = runBlocking {
        assertTrue(device.beginManualTest("读取手电筒硬件状态"))
        try {
            val result = JSONObject(device.execute(ToolCall("flash-state", "get_flashlight", "{}")))
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH))
                assertFalse("No flash hardware must never report success", result.optBoolean("ok"))
            if (result.optBoolean("ok")) {
                assertTrue(result.optBoolean("verified"))
                assertTrue(result.get("enabled") is Boolean)
            }
        } finally { device.endManualTest() }
    }

    /** Root enables our real AccessibilityService on the emulator before invoking this test. */
    @Test fun persistedAppScopeOpensReadsAndClicksAndroidSettingsThroughActualAccessibility() = runBlocking {
        // Starting instrumentation kills the target process and can leave a previously bound
        // service marked crashed. Rebind only our emulator-authorized service for this test.
        val service = EmulatorAccessibilitySetup.requireService()
        val previousPrompt = service.onApprovalPrompt
        var mainScreenPrompts = 0
        val pkg = "com.android.settings"
        val previous = device.configuredPolicies[pkg]
        val oldMode = device.backgroundOnly
        try {
            // open_app intentionally resumes an app's existing task. Establish the root Settings
            // page here so this regression does not depend on a previous test's sub-page.
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }
            withTimeout(8_000) {
                while (withContext(Dispatchers.Main) {
                    PhoneAccessibilityService.instance?.foregroundMetadata()?.optString("foreground_package")
                } != pkg) delay(100)
            }
            withContext(Dispatchers.Main) {
                service.onApprovalPrompt = { description ->
                    assertTrue("Only the per-task main-screen permission should be requested for an ALLOW app", description.contains("本任务准备改用手机前台界面"))
                    mainScreenPrompts++
                    assertTrue(service.answerPendingApproval(true))
                }
                device.backgroundOnly = false
                device.setPolicy(pkg, AppControlPolicy(AppDecision.ALLOW, true, true, false, confirmSensitive = true))
                assertTrue(device.beginManualTest("打开系统设置并进入网络或显示页面"))
            }
            val runner = DeviceDemoRunner(device)
            var screen = runner.openAndRead(pkg)
            assertEquals(pkg, screen.getString("package_name"))
            assertEquals("R01 main-screen use must be explicitly approved once", 1, mainScreenPrompts)
            assertNull("The answered permission dialog must close", PhoneAccessibilityService.instance?.pendingApprovalText)
            val labels = setOf("Network & internet", "网络和互联网", "网络与互联网", "Connected devices", "已连接的设备", "Display", "显示", "显示与亮度")
            fun visibleTarget(): String? = screen.getJSONArray("nodes").let { array ->
                (0 until array.length()).map { array.getJSONObject(it).optString("text") }.firstOrNull { it in labels }
            }
            // Settings loads its rows asynchronously. Only retry the read; never replay a click.
            val label = withTimeout(8_000) {
                while (visibleTarget() == null) {
                    delay(100)
                    screen = runner.call("read_screen", JSONObject().put("package_name", pkg))
                }
                requireNotNull(visibleTarget())
            }
            val result = runner.clickLabel(pkg, label)
            assertTrue(result.getBoolean("action_accepted"))
            assertTrue("A fresh post-action tree must be observed", result.getBoolean("screen_observed"))
            assertEquals(pkg, result.getJSONObject("screen_after").getString("package_name"))
            assertNotEquals(screen.getString("state_hash"), result.getJSONObject("screen_after").getString("state_hash"))
            assertNull("Ordinary persisted app actions must not prompt repeatedly", PhoneAccessibilityService.instance?.pendingApprovalText)
            assertEquals(1, mainScreenPrompts)
        } finally {
            withContext(Dispatchers.Main) {
                device.endManualTest()
                service.onApprovalPrompt = previousPrompt
                if (previous == null) device.removePolicy(pkg) else device.setPolicy(pkg, previous)
                device.backgroundOnly = oldMode
                context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
