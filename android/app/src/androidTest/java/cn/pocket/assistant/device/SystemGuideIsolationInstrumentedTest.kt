package cn.pocket.assistant.device

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.SystemGuideContent
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Runs an isolated ComponentActivity with synthetic capability values. Only public firmware metadata
 * and packaged guide resources are read. Settings intents stop at the recording ContextWrapper.
 */
@RunWith(AndroidJUnit4::class)
class SystemGuideIsolationInstrumentedTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun catalog() = app.assets.open("background_guide.json").bufferedReader().use { it.readText() }

    @Test fun emulatorFirmwareMatchesPublicBuildAndPackagedGuide() {
        val device = SystemGuide.identify()
        assertEquals(BackgroundGuide.identify(Build.MANUFACTURER, Build.BRAND, Build.MODEL), device.guide)
        assertEquals(Build.VERSION.RELEASE, device.android)
        assertTrue(device.label.contains("Android " + Build.VERSION.RELEASE))
        val items = vendorSteps(device.guide, Build.VERSION.SDK_INT, catalog())
        assertTrue(items.all { it.hint.isNotBlank() })
        assertEquals(Build.VERSION.SDK_INT >= 33, items.any { it.step == GuideStep.RESTRICTED })
        assertEquals(Build.VERSION.SDK_INT >= 34, PhoneControlAvailability.isolatedDisplaySupported())
        assertEquals(Build.VERSION.SDK_INT >= 34, PhoneControlAvailability.windowScreenshotSupported())
    }

    @Test fun vendorFixturesUseRealPackagedCatalogAndAndroidComponentParser() {
        data class Sample(val brand: String, val key: String, val release: String, val guide: BackgroundGuide,
                          val expected: String)
        val source = catalog()
        val samples = listOf(
            Sample("iQOO", "ro.vivo.os.version", "OriginOS 5", BackgroundGuide.VIVO, "OriginOS"),
            Sample("vivo", "ro.vivo.os.version", "OriginOS 4", BackgroundGuide.VIVO, "OriginOS"),
            Sample("OPPO", "ro.build.version.opporom", "V14.0", BackgroundGuide.OPPO, "ColorOS"),
            Sample("OnePlus", "ro.oxygen.version", "15", BackgroundGuide.OPPO, "OxygenOS"),
            Sample("Redmi", "ro.mi.os.version.name", "OS2.0", BackgroundGuide.XIAOMI, "HyperOS"),
            Sample("HONOR", "ro.build.version.magic", "8.0", BackgroundGuide.HONOR, "MagicOS"),
            Sample("Samsung", "ro.build.version.oneui", "60100", BackgroundGuide.SAMSUNG, "One UI"),
            Sample("HUAWEI", "hw_sc.build.platform.version", "4.2", BackgroundGuide.HUAWEI, "HarmonyOS"),
            Sample("HUAWEI", "ro.build.version.emui", "13", BackgroundGuide.HUAWEI, "EMUI")
        )
        for (sample in samples) {
            val manufacturer = if (sample.brand == "HONOR") "huawei" else sample.brand
            val rom = RomInfo.detect(manufacturer, sample.brand, "", "14", mapOf(sample.key to sample.release))
            assertEquals(sample.guide, rom.guide)
            assertEquals(sample.expected, rom.name)
            if (sample.brand == "Samsung") assertEquals("6.1", rom.version)
            val steps = vendorSteps(rom.guide, 34, source)
            assertEquals(steps.size, steps.map { it.step }.distinct().size)
            assertTrue(steps.any { it.step == GuideStep.POWER })
            val candidates = steps.flatMap { it.candidates }
            assertTrue("Missing packaged guide for " + sample.brand, candidates.isNotEmpty())
            assertTrue(candidates.all { ComponentName.unflattenFromString(it) != null })
        }
        val fallback = RomInfo.detect("Unknown", "unknown", "test", "12")
        assertEquals("Android 12", fallback.label)
        assertFalse(vendorSteps(fallback.guide, 31, source).any { it.step == GuideStep.RESTRICTED })
    }

    @Test fun manualChecksDoNotGrantPermissionsAndRefreshReflectsRevocation() {
        val manual = mutableStateOf(emptySet<GuideStep>())
        val allowed = mutableStateOf(true)
        val chosen = mutableListOf<GuideStep>()
        val steps = listOf(GuideItem(GuideStep.START, "请手动核对"),
            GuideItem(GuideStep.RECENTS, "通过最近任务锁定"), GuideItem(GuideStep.NOTIFICATIONS, "用于任务进度"))
        ui.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SystemGuideContent("OriginOS · 5 · Android 14", BackgroundStatus(true, false, false),
                        steps, mapOf(GuideStep.NOTIFICATIONS to allowed.value), manual.value, emptyList(), "",
                        onMark = { step, checked ->
                            manual.value = if (checked) manual.value + step else manual.value - step
                        }, onSettings = { chosen += it.step }, refresh = { allowed.value = false })
                }
            }
        }
        ui.onNodeWithText("系统限制了后台活动").assertExists()
        ui.onNodeWithTag("system-guide").performClick()
        ui.onNodeWithText("系统已允许").assertExists()
        ui.onNodeWithTag("manual-NOTIFICATIONS").assertDoesNotExist()
        ui.onNodeWithTag("settings-RECENTS").assertDoesNotExist()
        ui.onNodeWithTag("manual-START").performScrollTo().performClick()
        ui.onNodeWithTag("manual-START").assertIsOn()
        ui.onNodeWithText("保持后台运行 · 已核对 2 / 3").assertExists()
        ui.onNodeWithText("重新检查").performScrollTo().performClick()
        ui.onNodeWithText("系统未允许").assertExists()
        ui.onNodeWithText("保持后台运行 · 已核对 1 / 3").assertExists()
        ui.runOnIdle { assertTrue(chosen.isEmpty()) }
        ui.onNodeWithTag("settings-NOTIFICATIONS").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(GuideStep.NOTIFICATIONS), chosen)
            assertFalse(allowed.value)
        }
        ui.onNodeWithTag("manual-START").performScrollTo().performClick()
        ui.onNodeWithText("保持后台运行 · 已核对 0 / 3").assertExists()
    }

    @Test fun generatedSettingsIntentsStopAtCaptureContextAndRespectAppScope() {
        val observed = mutableListOf<Intent>()
        var rejectAll = false
        val probe = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                observed += Intent(intent)
                if (rejectAll) throw SecurityException("stub")
            }
        }
        val steps = vendorSteps(BackgroundGuide.ANDROID, 34, catalog()).associateBy { it.step }
        fun capture(step: GuideStep): Intent {
            observed.clear()
            SystemGuide.open(probe, steps.getValue(step))
            return observed.single()
        }
        val notifications = capture(GuideStep.NOTIFICATIONS)
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, notifications.action)
        assertEquals(app.packageName, notifications.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, capture(GuideStep.BATTERY).action)
        val overlay = capture(GuideStep.OVERLAY)
        assertEquals(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, overlay.action)
        assertEquals("package:" + app.packageName, overlay.dataString)
        val restricted = capture(GuideStep.RESTRICTED)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, restricted.action)
        assertEquals("package:" + app.packageName, restricted.dataString)
        observed.clear()
        rejectAll = true
        val message = SystemGuide.open(probe, steps.getValue(GuideStep.NOTIFICATIONS))
        assertTrue(message.contains("手动"))
        assertEquals(listOf(Settings.ACTION_APP_NOTIFICATION_SETTINGS, Settings.ACTION_APPLICATION_DETAILS_SETTINGS),
            observed.map { it.action })
    }

    @Test fun disabledAccessibilityRemainsOffAcrossRefreshWithIsolatedStoredHistory() {
        val name = "test-access-history-" + UUID.randomUUID()
        val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val probe = object : ContextWrapper(app) {
            override fun getSharedPreferences(key: String, mode: Int): SharedPreferences {
                check(key == "access_switch_history")
                return prefs
            }
            override fun startActivity(intent: Intent) { fail("Unexpected settings launch") }
        }
        try {
            val now = 1_800_000_000_000L
            val old = now - 90_000_000L
            val disabled = recordAccessChange(listOf(AccessChange(false, old)), true, false, now - 1)
            assertEquals(listOf(AccessChange(false, now - 1)), disabled)
            assertEquals(disabled, recordAccessChange(disabled, false, false, now))
            check(prefs.edit().putString("events", "-$old,-" + (now - 1)).putBoolean("last_enabled", false).commit())
            val history = AccessSwitchHistory.recent(probe, now)
            assertEquals(disabled, history)
            assertEquals(AccessPrompt.OFF, accessPrompt(false, true, false))
            assertEquals(AccessPrompt.OFF, accessPrompt(false, false, true))
            assertEquals(AccessPrompt.OFFER, accessPrompt(true, false, false))
            assertEquals(AccessPrompt.DISMISSED, accessPrompt(true, false, true))
            val state = PhoneControlAvailability(false, true, true, true, true)
            assertFalse(state.ready)
            assertEquals("未开启", state.label)
            var refreshes = 0
            ui.setContent {
                MaterialTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SystemGuideContent("Android 14", BackgroundStatus(null, null, false),
                            emptyList(), emptyMap(), emptySet(), history, "", { _, _ -> fail("Marked") },
                            { fail("Opened settings") }, { refreshes++ })
                    }
                }
            }
            ui.onNodeWithTag("system-guide").performClick()
            ui.onNodeWithText("观察到关闭 1 次", substring = true).assertExists()
            ui.onNodeWithText("胖嘟不会擅自开启", substring = true).assertExists()
            ui.onNodeWithText("重新检查").performScrollTo().performClick()
            ui.runOnIdle { assertEquals(1, refreshes) }
            assertEquals(disabled, AccessSwitchHistory.recent(probe, now))
            assertFalse(prefs.getBoolean("last_enabled", true))
        } finally {
            app.deleteSharedPreferences(name)
        }
    }

    @Test fun notificationListenerMatchingDoesNotConfuseSimilarPackageNames() {
        val target = "example.synthetic"
        val other = ComponentName("example.synthetic.other", "example.synthetic.other.Listener").flattenToString()
        val own = ComponentName(target, "example.synthetic.Listener").flattenToString()
        assertFalse(CapabilityChecks.isNotificationListenerEnabled(null, target))
        assertFalse(CapabilityChecks.isNotificationListenerEnabled(other, target))
        assertTrue(CapabilityChecks.isNotificationListenerEnabled("$other:$own", target))
        assertFalse(CapabilityChecks.isNotificationListenerEnabled("", target))
    }
}
