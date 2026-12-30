package cn.pocket.assistant

import android.Manifest
import android.app.UiAutomation
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.device.EmulatorAccessibilitySetup
import cn.pocket.assistant.mika.PangduPhoneController
import cn.pocket.assistant.mika.PangduPhoneSession
import cn.pocket.assistant.mika.PhoneActionGate
import cn.pocket.assistant.mika.PhoneOperation
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.core.access.AppAccessPolicy
import com.wangzan101.mika.core.access.AppAccessState
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Dedicated-emulator proof that a live same-APK helper needs no continuing Wi-Fi/ADB connection.
 * The runner must activate the helper and authorize Pangdu accessibility before instrumentation.
 * The runner must also approve wireless debugging for the emulator's current Wi-Fi network in
 * Android's confirmation dialog. Merely writing adb_wifi_enabled does not trust that network.
 * All app actions use the production Binder/independent-display path, never UiAutomation input.
 * Uses only the test APK's framework fixture, so this test also supports release instrumentation.
 */
@RunWith(AndroidJUnit4::class)
class MikaWifiIndependentInstrumentedTest {
    @Test fun sameHelperOpensReadsAndClicksWithWifiAndWirelessDebuggingOff(): Unit = runBlocking {
        assumeTrue("Dedicated emulator required; do not change a real phone's network settings", emulator())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        EmulatorAccessibilitySetup.requireService()
        val context = instrumentation.targetContext
        val displays = context.getSystemService(DisplayManager::class.java)
        val testPackage = instrumentation.context.packageName
        val ui = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        fun wifiState(): Int {
            ui.adoptShellPermissionIdentity(Manifest.permission.ACCESS_WIFI_STATE)
            return try { wifi.wifiState } finally { ui.dropShellPermissionIdentity() }
        }
        suspend fun shellSetup(command: String): String = withContext(Dispatchers.IO) {
            // Commands here are fixed setup/restore commands. No command is used to open, read,
            // or click the tested background app. Read to EOF so changes cannot race ahead.
            ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).use {
                it.bufferedReader().readText().trim()
            }.also { output ->
                check(output.isEmpty() || command.startsWith("settings delete ") &&
                    output.matches(Regex("Deleted [0-9]+ rows?"))) { "Setup command failed: $output" }
            }
        }
        suspend fun awaitWifi(enabled: Boolean) {
            val expected = if (enabled) WifiManager.WIFI_STATE_ENABLED else WifiManager.WIFI_STATE_DISABLED
            withTimeout(15_000) { while (wifiState() != expected) delay(100) }
        }
        suspend fun awaitWifiTransport() {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            withTimeout(15_000) {
                @Suppress("DEPRECATION")
                while (connectivity.allNetworks.none {
                    connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }) delay(100)
            }
        }
        fun wirelessDebugging(): String? = Settings.Global.getString(context.contentResolver, ADB_WIFI_ENABLED)
        suspend fun setWirelessDebugging(value: String?) {
            require(value == null || value == "0" || value == "1") { "Unexpected original wireless debugging value" }
            shellSetup(if (value == null) "settings delete global $ADB_WIFI_ENABLED"
                else "settings put global $ADB_WIFI_ENABLED $value")
            // SettingsProvider changes before AdbService validates network trust. A single
            // matching read can observe a transient 1 that the system immediately rejects.
            val deadline = SystemClock.elapsedRealtime() + 10_000
            var stableSince = -1L
            while (SystemClock.elapsedRealtime() < deadline) {
                val now = SystemClock.elapsedRealtime()
                if (wirelessDebugging() == value) {
                    if (stableSince < 0) stableSince = now
                    if (now - stableSince >= 1_000) return
                } else stableSince = -1L
                delay(50)
            }
            error("Wireless debugging did not remain $value; actual=${wirelessDebugging()}. " +
                "Before this dedicated-emulator test, approve its connected Wi-Fi network " +
                "in Android's wireless-debugging confirmation dialog.")
        }

        val services = PhoneServices.of(context)
        val controller = PangduPhoneController.get(context)
        suspend fun awaitLifecycleEvents(sinceMillis: Long, required: Set<String>): List<JSONObject> =
            withTimeout(10_000) {
                while (true) {
                    val rows = controller.helperLifecycleRows().mapNotNull { row ->
                        runCatching { JSONObject(row) }.getOrNull()
                    }.filter { row -> row.optLong("timestamp_ms") >= sinceMillis }
                    if (required.all { expected -> rows.any { it.optString("event") == expected } }) {
                        return@withTimeout rows
                    }
                    delay(100)
                }
                @Suppress("UNREACHABLE_CODE")
                emptyList()
            }
        val previousAccess = services.eventAccess
        val recoveryBefore = services.recoverySettings.consent.value
        val access = AppAccessPolicy { AppAccessState(available = true) }
        val gate = PhoneActionGate { operation, packageName, _ ->
            check(operation != PhoneOperation.FOREGROUND) { "Offline test must not request the main screen" }
            check(packageName == null || packageName == testPackage || packageName == "com.android.systemui" ||
                packageName.contains("inputmethod")) { "Unexpected package: $packageName" }
        }
        val fixture = Uri.parse("content://cn.pocket.assistant.test.background-fixture")
        val reportFile = File(context.filesDir, "mika-wifi-independent-v011.json")
        val started = SystemClock.elapsedRealtime()
        val report = JSONObject().put("passed", false).put("device_scope", "dedicated_android_emulator")
            .put("bootstrap", "preactivated same-APK helper; runner chooses USB or wireless startup")
            .put("engine", "Mika actual IMikaShell + AndroidScreen")
            .put("wifi_initial", wifiState()).put("wireless_debugging_initial", wirelessDebugging() ?: JSONObject.NULL)
        val stages = JSONArray(); report.put("stages", stages)
        var stage = "setup"
        fun checkpoint(name: String) {
            stage = name
            stages.put(JSONObject().put("stage", name).put("elapsed_ms", SystemClock.elapsedRealtime() - started))
            report.put("stage", name)
            reportFile.writeText(report.toString(2))
        }
        fun observed(): JSONObject = context.contentResolver.query(fixture, null, null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            JSONObject().put("display", it.getInt(it.getColumnIndexOrThrow("display_id")))
                .put("clicks", it.getInt(it.getColumnIndexOrThrow("clicks")))
                .put("ready", it.getInt(it.getColumnIndexOrThrow("input_ready")) == 1)
                .also { value -> report.put("last_fixture", value) }
        }
        suspend fun awaitFixture(predicate: (JSONObject) -> Boolean): JSONObject = withTimeout(10_000) {
            var value = observed()
            while (!predicate(value)) { delay(100); value = observed() }
            value
        }
        suspend fun snapshot(session: PangduPhoneSession, predicate: (ScreenSnapshot) -> Boolean): ScreenSnapshot = withTimeout(10_000) {
            suspend fun read(): ScreenSnapshot = session.screen.snapshot().also { value ->
                report.put("last_snapshot", JSONObject().put("package", value.packageName).put("snapshot_id", value.snapshotId)
                    .put("element_count", value.elements.size).put("has_window", value.hasWindow)
                    .put("protected", value.protected).put("changed_during_read", value.changedDuringRead)
                    .put("names", JSONArray(value.elements.map { it.name })))
            }
            fun ready(value: ScreenSnapshot) = value.packageName == testPackage && value.hasWindow &&
                !value.changedDuringRead && !value.protected && predicate(value)
            var value = read()
            while (!ready(value)) { delay(100); value = read() }
            value
        }

        val originalWifi = withTimeout(10_000) {
            var state = wifiState()
            while (state != WifiManager.WIFI_STATE_ENABLED && state != WifiManager.WIFI_STATE_DISABLED) {
                delay(100); state = wifiState()
            }
            state
        }
        val originalWireless = wirelessDebugging()
        require(originalWireless == null || originalWireless == "0" || originalWireless == "1")
        report.put("wifi_initial", originalWifi).put("wireless_debugging_initial", originalWireless ?: JSONObject.NULL)
        var settingsTouched = false
        val sessions = mutableListOf<PangduPhoneSession>()
        var primaryFailure: Throwable? = null
        try {
            checkpoint("require_same_apk_helper")
            controller.start(access)
            val helper = withTimeout(20_000) { services.hub.shell.first { it != null }!! }
            val originalIdentity = helper.identity()
            assertEquals("Helper must be the shell process", 2000, originalIdentity[0])
            report.put("helper_identity_before", JSONArray(originalIdentity.toList()))
            fun assertOfflineSameHelper() {
                assertEquals("Wi-Fi was re-enabled during the test", WifiManager.WIFI_STATE_DISABLED, wifiState())
                assertEquals("Wireless debugging was re-enabled during the test", "0", wirelessDebugging())
                assertSame("Offline work must reuse the original Binder", helper, services.hub.shell.value)
                assertArrayEquals("Helper must not restart to pass this test", originalIdentity, helper.identity())
            }

            // Prove an actual on -> off transition even if the runner had Wi-Fi disabled.
            val lifecycleStartedAt = System.currentTimeMillis()
            checkpoint("establish_enabled_baseline")
            settingsTouched = true
            shellSetup("svc wifi enable")
            awaitWifi(true)
            // Wireless debugging may be immediately switched back off before Wi-Fi associates.
            // Wait for the emulator's Wi-Fi transport, without requiring internet validation.
            awaitWifiTransport()
            setWirelessDebugging("1")
            assertEquals("The emulator must allow a real wireless-debugging on/off transition", "1", wirelessDebugging())
            report.put("wifi_baseline", wifiState()).put("wireless_debugging_baseline", wirelessDebugging())

            checkpoint("disable_wireless_debugging_and_wifi")
            setWirelessDebugging("0")
            shellSetup("svc wifi disable")
            awaitWifi(false)
            val lifecycleEvents = awaitLifecycleEvents(
                lifecycleStartedAt,
                setOf("wireless_debugging_changed", "wifi_disconnected"),
            )
            report.put("helper_lifecycle_events", JSONArray().apply { lifecycleEvents.forEach { put(it) } })
            assertOfflineSameHelper()
            report.put("wifi_during_actions", wifiState()).put("wireless_debugging_during_actions", wirelessDebugging())
            context.contentResolver.call(fixture, "reset", null, null)
            val primaryTask = helper.topTaskId(0)
            assertTrue("A main-display task is required for the no-takeover check", primaryTask >= 0)
            assertNotEquals("Background fixture must not already be on the main display", testPackage, helper.packageOfTask(primaryTask))
            report.put("primary_task_before", primaryTask)

            // Start a NEW independent screen only after both radios/debugging state are off.
            checkpoint("open_new_offline_session")
            val first = controller.openSession("wifi-independent-${SystemClock.elapsedRealtime()}", access, gate).also(sessions::add)
            val opened = first.screen.openApp(testPackage)
            report.put("open_result", opened.toString())
            assertTrue("Opening the offline fixture failed: $opened", opened is ActionResult.Ok)
            val ready = awaitFixture { it.getInt("display") > 0 && it.getBoolean("ready") }
            val displayId = ready.getInt("display")
            assertNotNull("The offline fixture must have a real public display", displays.getDisplay(displayId))
            report.put("offline_display", displayId)
            assertOfflineSameHelper()
            assertEquals("Opening the offline app changed the main task", primaryTask, helper.topTaskId(0))

            checkpoint("read_and_click_offline")
            val before = snapshot(first) { it.elements.any { e -> e.clickable && e.name.contains("测试按钮") } }
            val button = before.elements.first { it.clickable && it.name.contains("测试按钮") }
            val clicked = first.screen.tapRef(button.ref, before.snapshotId)
            report.put("click_result", clicked.toString())
            assertTrue("Offline click failed: $clicked", clicked is ActionResult.Ok)
            awaitFixture { it.getInt("clicks") == 1 && it.getInt("display") == displayId }
            snapshot(first) { it.elements.any { e -> e.name.contains("已点中 1 次") } }
            assertOfflineSameHelper()
            assertEquals("Offline click changed the main task", primaryTask, helper.topTaskId(0))

            checkpoint("close_and_reopen_offline")
            first.closeAndJoin()
            // closeAndJoin waits for our cleanup/Binder release call, not the system's
            // asynchronous DisplayManager and ActivityTaskManager removal notifications.
            val releaseStarted = SystemClock.elapsedRealtime()
            withTimeout(10_000) {
                while (true) {
                    val displayPresent = displays.getDisplay(displayId) != null
                    val remainingTask = helper.topTaskId(displayId)
                    report.put("closing_display_present", displayPresent).put("closing_display_task", remainingTask)
                    if (!displayPresent && remainingTask == -1) break
                    delay(50)
                }
            }
            report.put("display_release_wait_ms", SystemClock.elapsedRealtime() - releaseStarted)
            assertNull("Closed display was not released", displays.getDisplay(displayId))
            assertEquals("Closed display still has a task", -1, helper.topTaskId(displayId))
            val second = controller.openSession("wifi-independent-again-${SystemClock.elapsedRealtime()}", access, gate).also(sessions::add)
            val reopened = second.screen.openApp(testPackage)
            assertTrue("A subsequent offline task could not open the app: $reopened", reopened is ActionResult.Ok)
            val reopenedFixture = awaitFixture { it.getInt("display") > 0 && it.getInt("display") != displayId && it.getBoolean("ready") }
            val again = snapshot(second) { it.elements.any { e -> e.clickable && e.name.contains("测试按钮") } }
            val againButton = again.elements.first { it.clickable && it.name.contains("测试按钮") }
            val againClick = second.screen.tapRef(againButton.ref, again.snapshotId)
            assertTrue("A subsequent offline task could not click: $againClick", againClick is ActionResult.Ok)
            awaitFixture { it.getInt("clicks") == 2 }
            snapshot(second) { it.elements.any { e -> e.name.contains("已点中 2 次") } }
            assertOfflineSameHelper()
            assertEquals("A later offline task changed the main task", primaryTask, helper.topTaskId(0))
            assertEquals("Recovery preferences changed", recoveryBefore, services.recoverySettings.consent.value)
            report.put("helper_identity_after", JSONArray(helper.identity().toList()))
                .put("primary_task_after", helper.topTaskId(0)).put("reopened_display", reopenedFixture.getInt("display"))
                .put("actions_passed", true)
            checkpoint("offline_actions_complete")
        } catch (error: Throwable) {
            primaryFailure = error
            report.put("failed_stage", stage).put("failure", error.toString()).put("failure_stack", error.stackTraceToString())
            throw AssertionError("Wi-Fi independence failed at '$stage'; diagnostics: ${reportFile.name}", error)
        } finally {
            val cleanupErrors = JSONArray()
            withContext(NonCancellable) {
                suspend fun cleanup(name: String, action: suspend () -> Unit) {
                    try { withTimeout(20_000) { action() } }
                    catch (error: Throwable) { cleanupErrors.put(JSONObject().put("step", name).put("error", error.toString())) }
                }
                sessions.forEach { session -> cleanup("close_${session.taskId}") { session.closeAndJoin() } }
                services.eventAccess = previousAccess
                if (settingsTouched) {
                    cleanup("restore_wifi") {
                        shellSetup(if (originalWifi == WifiManager.WIFI_STATE_ENABLED) "svc wifi enable" else "svc wifi disable")
                        awaitWifi(originalWifi == WifiManager.WIFI_STATE_ENABLED)
                    }
                    cleanup("restore_wireless_debugging") {
                        if (originalWireless == "1") awaitWifiTransport()
                        setWirelessDebugging(originalWireless)
                    }
                }
                cleanup("verify_restoration") {
                    assertEquals("Wi-Fi state was not restored", originalWifi, wifiState())
                    assertEquals("Wireless debugging state was not restored", originalWireless, wirelessDebugging())
                    assertEquals("Recovery settings were not preserved", recoveryBefore, services.recoverySettings.consent.value)
                }
                report.put("wifi_restored", wifiState()).put("wireless_debugging_restored", wirelessDebugging() ?: JSONObject.NULL)
                    .put("cleanup_errors", cleanupErrors).put("duration_ms", SystemClock.elapsedRealtime() - started)
                    .put("passed", primaryFailure == null && report.optBoolean("actions_passed") && cleanupErrors.length() == 0)
                reportFile.writeText(report.toString(2))
                // Essential evidence is also available when a minified release cannot use run-as.
                instrumentation.sendStatus(0, Bundle().apply { putString("mika_wifi_independent", report.toString()) })
            }
            if (primaryFailure == null) assertEquals("Offline-test restoration failed: $cleanupErrors", 0, cleanupErrors.length())
        }
    }

    private fun emulator(): Boolean = Build.FINGERPRINT.contains("generic") ||
        Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true)

    private companion object { const val ADB_WIFI_ENABLED = "adb_wifi_enabled" }
}
