package cn.pocket.assistant

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.device.EmulatorAccessibilitySetup
import cn.pocket.assistant.mika.MikaForegroundFixtureActivity
import cn.pocket.assistant.mika.PangduPhoneController
import cn.pocket.assistant.mika.PangduPhoneSession
import cn.pocket.assistant.mika.PhoneActionGate
import cn.pocket.assistant.mika.PhoneOperation
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.core.access.AppAccessPolicy
import com.wangzan101.mika.core.access.AppAccessState
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import kotlinx.coroutines.CancellationException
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
import java.util.concurrent.atomic.AtomicBoolean

/** Exercises production Mika port + actual helper, never a model or a real third-party app.
 * Prerequisites: debug APK and test APK installed; same-APK USB helper started; Pangdu a11y enabled.
 * Permission/bootstrap failures fail the test rather than being silently skipped.
 */
@RunWith(AndroidJUnit4::class)
class MikaPhoneIntegrationInstrumentedTest {
    @Test fun realBackgroundActionsRetainMainFocusRespectLiveGrantsAndReleaseResources(): Unit = runBlocking {
        assumeTrue("Dedicated emulator required", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        EmulatorAccessibilitySetup.requireService()
        val context = instrumentation.targetContext
        val testPackage = instrumentation.context.packageName
        val fixture = Uri.parse("content://cn.pocket.assistant.test.background-fixture")
        val services = PhoneServices.of(context)
        val previousAccess = services.eventAccess
        val controller = PangduPhoneController.get(context)
        val granted = AtomicBoolean(true)
        val writeGranted = AtomicBoolean(true)
        val access = AppAccessPolicy { AppAccessState(available = granted.get()) }
        val gate = PhoneActionGate { operation, packageName, _ ->
            check(granted.get()) { "Test permission revoked" }
            check(operation != PhoneOperation.WRITE || writeGranted.get()) { "Test write scope revoked" }
            check(operation != PhoneOperation.FOREGROUND) { "No test may use the main screen" }
            check(packageName == null || packageName == testPackage || packageName.contains("inputmethod") || packageName == "com.android.systemui") {
                "Unexpected package: $packageName"
            }
        }
        controller.start(access)
        val shell = withTimeout(20_000) { services.hub.shell.first { it != null }!! }
        assertEquals("Helper must really be Android shell", 2000, shell.identity()[0])
        val sessions = mutableListOf<PangduPhoneSession>()
        val report = JSONObject().put("engine", "Mika 5d3c7f9 actual IMikaShell + AndroidScreen").put("passed", false)
        val reportFile = File(context.filesDir, "mika-real-integration-v010.json")
        val started = SystemClock.elapsedRealtime()
        val stages = JSONArray(); val snapshots = JSONArray(); val fixtureReads = JSONArray()
        report.put("stages", stages).put("snapshots", snapshots).put("fixture_reads", fixtureReads)
        var stage = "setup"
        fun checkpoint(name: String) {
            stage = name
            val item = JSONObject().put("name", name).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
            stages.put(item); report.put("stage", name)
            reportFile.writeText(report.toString(2))
        }
        fun observed(): JSONObject = context.contentResolver.query(fixture, null, null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            fun number(column: String) = it.getInt(it.getColumnIndexOrThrow(column))
            JSONObject().put("display", number("display_id")).put("clicks", number("clicks"))
                .put("typed", it.getString(it.getColumnIndexOrThrow("typed")))
                .put("ready", number("input_ready") == 1).put("backs", number("backs"))
                .put("scroll_y", number("scroll_y")).put("scroll_height", number("scroll_height"))
                .put("scroll_content_height", number("scroll_content_height"))
                .put("window_focused", number("window_focused") == 1).put("animation_complete", number("animation_complete") == 1)
                .put("button_x", number("button_x")).put("button_y", number("button_y"))
                .also { value ->
                    report.put("last_fixture", value)
                    fixtureReads.put(JSONObject().put("stage", stage).put("elapsed_ms", SystemClock.elapsedRealtime() - started).put("value", value))
                }
        }
        suspend fun awaitObserved(predicate: (JSONObject) -> Boolean): JSONObject = withTimeout(8_000) {
            var value = observed()
            while (!predicate(value)) { delay(100); value = observed() }
            value
        }
        suspend fun readSnapshot(session: PangduPhoneSession): ScreenSnapshot = session.screen.snapshot().also { value ->
            val elements = JSONArray()
            value.elements.forEach { element -> elements.put(JSONObject().put("ref", element.ref).put("name", element.name)
                .put("role", element.role).put("clickable", element.clickable).put("editable", element.editable)
                .put("scrollable", element.scrollable).put("focused", element.focused).put("bounds", JSONArray(element.bounds))) }
            val sample = JSONObject().put("stage", stage).put("elapsed_ms", SystemClock.elapsedRealtime() - started)
                .put("snapshot_id", value.snapshotId).put("package", value.packageName ?: JSONObject.NULL)
                .put("has_window", value.hasWindow).put("protected", value.protected)
                .put("capture_error", value.captureError ?: JSONObject.NULL).put("unreadable_app", value.unreadableApp ?: JSONObject.NULL)
                .put("changed_during_read", value.changedDuringRead).put("width", value.width).put("height", value.height)
                .put("element_count", value.elements.size).put("elements", elements)
            snapshots.put(sample); report.put("last_snapshot", sample)
        }
        suspend fun snapshot(session: PangduPhoneSession, predicate: (ScreenSnapshot) -> Boolean = { it.elements.isNotEmpty() }): ScreenSnapshot = withTimeout(8_000) {
            var value = readSnapshot(session)
            while (!predicate(value)) { delay(100); value = readSnapshot(session) }
            assertEquals(testPackage, value.packageName)
            assertFalse("Main content leaked into a background snapshot", value.elements.any {
                it.name.contains(MikaForegroundFixtureActivity.MAIN_MARKER) || it.name.contains(MikaForegroundFixtureActivity.OVERLAY_MARKER)
            })
            value
        }
        var initialFocusLosses = 0
        fun assertMainUnaffected() {
            report.put("main_focus", JSONObject().put("resumed", MikaForegroundFixtureActivity.resumed.get())
                .put("focused", MikaForegroundFixtureActivity.focused.get()).put("losses", MikaForegroundFixtureActivity.focusLosses.get())
                .put("baseline_losses", initialFocusLosses))
            assertTrue("Foreground activity was paused", MikaForegroundFixtureActivity.resumed.get())
            assertTrue("Background display stole primary focus", MikaForegroundFixtureActivity.focused.get())
            assertEquals("Primary window lost focus during a background operation", initialFocusLosses, MikaForegroundFixtureActivity.focusLosses.get())
        }
        var primaryFailure: Throwable? = null
        try {
            checkpoint("reset_fixture")
            context.contentResolver.call(fixture, "reset", null, null)
            checkpoint("launch_main_fixture")
            instrumentation.runOnMainSync {
                context.startActivity(Intent(context, MikaForegroundFixtureActivity::class.java)
                    .putExtra("overlay", true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }
            checkpoint("await_main_focus")
            withTimeout(8_000) { while (!MikaForegroundFixtureActivity.focused.get()) delay(50) }
            delay(300)
            initialFocusLosses = MikaForegroundFixtureActivity.focusLosses.get()
            checkpoint("open_first_session")
            val first = controller.openSession("mika-test-a", access, gate).also(sessions::add)
            checkpoint("launch_background_fixture")
            val opened = first.screen.openApp(testPackage)
            report.put("launch_result", opened.toString())
            assertTrue("Background launch failed: $opened", opened is ActionResult.Ok)
            checkpoint("await_background_input_ready")
            val observation = awaitObserved { it.getInt("display") > 0 && it.getBoolean("ready") }
            val displayId = observation.getInt("display")
            report.put("first_display", displayId)
            assertMainUnaffected()
            checkpoint("observe_button")
            val firstSnapshot = snapshot(first) { it.elements.any { e -> e.name.contains("测试按钮") } }
            val button = firstSnapshot.elements.first { it.clickable && it.name.contains("测试按钮") }
            checkpoint("tap_button")
            val tapped = first.screen.tapRef(button.ref, firstSnapshot.snapshotId)
            report.put("tap_result", tapped.toString())
            assertTrue("Tap action failed: $tapped", tapped is ActionResult.Ok)
            checkpoint("verify_click_counter")
            awaitObserved { it.getInt("clicks") == 1 }
            assertMainUnaffected()

            checkpoint("observe_editor")
            val beforeType = snapshot(first) { it.elements.any { e -> e.editable } }
            val input = beforeType.elements.first { it.editable && !it.secret }
            val marker = "Mika actual isolated input 2026"
            checkpoint("type_marker")
            val typed = first.screen.typeText(input.ref, beforeType.snapshotId, marker)
            report.put("type_result", typed.toString())
            assertTrue("Type action failed: $typed", typed is ActionResult.Ok)
            checkpoint("verify_typed_marker")
            awaitObserved { it.getString("typed") == marker }
            assertMainUnaffected()

            checkpoint("revoke_write_keep_read")
            writeGranted.set(false)
            val readOnly = snapshot(first) { it.elements.any { e -> e.editable } }
            val readOnlyInput = readOnly.elements.first { it.editable && !it.secret }
            try { first.screen.clearText(readOnlyInput.ref, readOnly.snapshotId); fail("Write revocation must retain read access but forbid editing") }
            catch (_: IllegalStateException) { }
            assertEquals(marker, observed().getString("typed"))
            assertTrue(readSnapshot(first).elements.isNotEmpty())
            writeGranted.set(true)

            checkpoint("observe_scrollable_container")
            val scrollFixture = observed()
            assertTrue("Fixture content must overflow its actual viewport: $scrollFixture",
                scrollFixture.getInt("scroll_content_height") > scrollFixture.getInt("scroll_height"))
            val beforeScroll = snapshot(first) { it.elements.any { e -> e.scrollable } }
            val scroll = beforeScroll.elements.first { it.scrollable }
            val namesBefore = beforeScroll.elements.map { it.name }
            val scrollYBefore = observed().getInt("scroll_y")
            checkpoint("scroll_container")
            val scrolled = first.screen.scroll(scroll.ref, beforeScroll.snapshotId, true)
            report.put("scroll_result", scrolled.toString())
            assertTrue("Scroll action failed: $scrolled", scrolled is ActionResult.Ok)
            checkpoint("verify_scroll_position")
            awaitObserved { it.getInt("scroll_y") > scrollYBefore }
            checkpoint("verify_scroll_snapshot")
            val afterScroll = snapshot(first) { it.elements.map { e -> e.name } != namesBefore }
            assertNotEquals(namesBefore, afterScroll.elements.map { it.name })
            assertMainUnaffected()
            checkpoint("verify_frame_and_screenshot")
            assertNotNull("No real frame was produced", withTimeout(5_000) { first.frames.first { it != null } })
            assertTrue("Screenshot must contain actual pixels", first.screen.screenshotPng()!!.size > 1_000)

            checkpoint("verify_task_reservation")
            val second = controller.openSession("mika-test-b", access, gate).also(sessions::add)
            val conflict = second.screen.openApp(testPackage)
            assertTrue("Same app must be reserved by its active task: $conflict", conflict is ActionResult.Failed)
            assertEquals("app_in_use_by_other_task", (conflict as ActionResult.Failed).reason)
            second.closeAndJoin()
            assertEquals("Closing another session released the first display", displayId, observed().getInt("display"))
            assertTrue(readSnapshot(first).elements.isNotEmpty())

            checkpoint("verify_live_revocation")
            granted.set(false)
            val countBeforeDenial = observed().getInt("clicks")
            try { first.screen.tapXY(button.centerX, button.centerY); fail("Revocation must stop an existing session") }
            catch (_: SecurityException) { }
            catch (_: IllegalStateException) { }
            assertEquals(countBeforeDenial, observed().getInt("clicks"))
            granted.set(true)
            writeGranted.set(true)
            checkpoint("release_first_session")
            first.closeAndJoin()
            assertEquals("Session display was not released", -1, shell.topTaskId(displayId))
            try { first.screen.snapshot(); fail("Closed session accepted an operation") }
            catch (_: CancellationException) { }
            checkpoint("reopen_after_release")
            val third = controller.openSession("mika-test-c", access, gate).also(sessions::add)
            assertTrue("Reservation was not released", third.screen.openApp(testPackage) is ActionResult.Ok)
            awaitObserved { it.getInt("display") > 0 && it.getInt("display") != displayId }
            assertMainUnaffected()
            report.put("passed", true).put("first_display", displayId).put("final_fixture", observed())
                .put("main_focus_losses", MikaForegroundFixtureActivity.focusLosses.get())
            checkpoint("complete")
        } catch (error: Throwable) {
            primaryFailure = error
            report.put("failed_stage", stage).put("failure", error.javaClass.name + ": " + error.message)
                .put("failure_stack", error.stackTraceToString())
            runCatching { observed() }.onFailure { report.put("final_fixture_error", it.toString()) }
            throw AssertionError("Mika integration failed at '$stage'; last fixture=${report.opt("last_fixture")}; " +
                "last snapshot=${report.optJSONObject("last_snapshot")?.let { "${it.optString("package")}/${it.optInt("element_count")} elements" }}. " +
                "Full diagnostics: ${reportFile.name}", error)
        } finally {
            granted.set(true)
            writeGranted.set(true)
            val cleanupErrors = JSONArray()
            withContext(NonCancellable) {
                sessions.forEach { session ->
                    try { withTimeout(10_000) { session.closeAndJoin() } }
                    catch (error: Throwable) { cleanupErrors.put(JSONObject().put("task", session.taskId).put("error", error.toString())) }
                }
                services.eventAccess = previousAccess
                report.put("cleanup_errors", cleanupErrors).put("duration_ms", SystemClock.elapsedRealtime() - started)
                if (cleanupErrors.length() > 0) report.put("passed", false)
                reportFile.writeText(report.toString(2))
                // Full snapshots stay in the app-private diagnostic file, not a potentially huge Binder status bundle.
                instrumentation.sendStatus(0, Bundle().apply { putString("mika_integration", JSONObject()
                    .put("passed", report.optBoolean("passed")).put("stage", stage).put("failed_stage", report.opt("failed_stage"))
                    .put("last_fixture", report.opt("last_fixture")).put("report", reportFile.name).toString()) })
            }
            if (primaryFailure == null) assertEquals("Session cleanup failed: $cleanupErrors", 0, cleanupErrors.length())
        }
    }
}
