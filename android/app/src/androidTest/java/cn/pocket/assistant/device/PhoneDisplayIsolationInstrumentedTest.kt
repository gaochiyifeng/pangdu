package cn.pocket.assistant.device

import android.app.UiAutomation
import android.os.Build
import android.os.ParcelFileDescriptor
import android.net.Uri
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.background.BackgroundBridgeClient
import cn.pocket.assistant.background.BackgroundBridgeException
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
import java.io.File

/** Real service + real isolated display, using only the test APK's synthetic controls. */
@RunWith(AndroidJUnit4::class)
class PhoneDisplayIsolationInstrumentedTest {
    @Test fun readClickInputScrollAndVisualClickStayOnTheSelectedDisplay(): Unit = runBlocking {
        assumeTrue("Use a dedicated emulator only", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixturePackage = instrumentation.context.packageName
        val fixtureUri = Uri.parse("content://cn.pocket.assistant.test.background-fixture")
        val client = BackgroundBridgeClient(context)
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        val component = "${context.packageName}/${PhoneAccessibilityService::class.java.name}"
        val originalServices = shell("settings get secure enabled_accessibility_services")
        val retainedServices = originalServices.split(':').filter { it.isNotBlank() && it != "null" && it != component }
        shell("settings put secure enabled_accessibility_services ${retainedServices.joinToString(":").ifBlank { "null" }}")
        shell("settings put secure enabled_accessibility_services ${(retainedServices + component).joinToString(":")}")
        shell("settings put secure accessibility_enabled 1")
        val service = withTimeout(10_000) {
            while (PhoneAccessibilityService.instance == null) delay(100)
            requireNotNull(PhoneAccessibilityService.instance)
        }
        val before = withTimeout(15_000) {
            var status: JSONObject? = null
            while (status == null) {
                try { client.status().let { if (it.optBoolean("appBound")) status = it } }
                catch (_: BackgroundBridgeException) { }
                if (status == null) delay(150)
            }
            requireNotNull(status)
        }
        assertEquals("Do not replace another task's display", -1, before.getInt("displayId"))
        assertTrue("Activate the test APK package explicitly", (0 until before.getJSONArray("allowedPackages").length()).any {
            before.getJSONArray("allowedPackages").getString(it) == fixturePackage
        })
        fun observed(): JSONObject = context.contentResolver.query(fixtureUri, null, null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            JSONObject().put("display_id", it.getInt(0)).put("clicks", it.getInt(1)).put("backs", it.getInt(2))
                .put("button_x", it.getInt(3)).put("button_y", it.getInt(4)).put("typed", it.getString(5))
                .put("input_ready", it.getInt(6) == 1)
        }
        suspend fun awaitObservation(predicate: (JSONObject) -> Boolean): JSONObject = withTimeout(8_000) {
            var current = observed()
            while (!predicate(current)) { delay(100); current = observed() }
            current
        }
        fun node(screen: JSONObject, predicate: (JSONObject) -> Boolean): JSONObject {
            val nodes = screen.getJSONArray("nodes")
            return (0 until nodes.length()).map(nodes::getJSONObject).firstOrNull(predicate)
                ?: error("Synthetic fixture node was not exposed: $screen")
        }
        suspend fun denied(code: String, block: suspend () -> Unit) {
            try { block(); fail("Expected $code before any input was dispatched") }
            catch (error: DeviceControlException) { assertEquals(code, error.code) }
        }
        val allowed = setOf(fixturePackage, "com.android.settings")
        val report = JSONObject().put("before", before)
        var ownedDisplay: Int? = null
        context.contentResolver.call(fixtureUri, "reset", null, null)
        try {
            ownedDisplay = client.create().getInt("displayId")
            val displayId = requireNotNull(ownedDisplay)
            report.put("display_id", displayId)
            client.launch(fixturePackage, displayId)
            awaitObservation { it.getInt("display_id") == displayId && it.getInt("button_x") > 0 && it.getBoolean("input_ready") }
            val first = withContext(Dispatchers.Main) { service.readStableScreen({ allowed }, expectedPackage = fixturePackage, displayId = displayId) }
            assertEquals(displayId, first.getInt("display_id"))
            assertEquals(fixturePackage, first.getString("package_name"))
            assertFalse(first.getBoolean("truncated"))
            assertTrue(first.getBoolean("safe_to_mutate"))
            report.put("first", first)
            val clicked = withContext(Dispatchers.Main) {
                denied("background_window_unavailable") { service.readScreen(allowed, fixturePackage, displayId + 10_000) }
                denied("background_target_changed") { service.readScreen(allowed, "com.android.settings", displayId) }
                denied("background_target_required") { service.readScreen(allowed, displayId = displayId) }
                // Test cross-display rejection against a known-current snapshot in this same
                // Main turn. An earlier snapshot may correctly expire during a window event.
                val fresh = service.readStableScreen({ allowed }, expectedPackage = fixturePackage, displayId = displayId)
                val button = node(fresh) { it.optBoolean("clickable") && it.optString("text") == "测试按钮 · 增加一次" }
                val clickArgs = JSONObject().put("snapshot_id", fresh.getString("snapshot_id")).put("node_id", button.getString("node_id"))
                denied("display_mismatch") { service.targetPackage("click_node", clickArgs, allowed, displayId = 0) }
                denied("display_mismatch") { service.targetPackage("click_node", clickArgs, allowed, displayId = displayId + 1) }
                denied("display_mismatch") { service.performTaskAction("click_node", clickArgs, { allowed }) }
                for (action in listOf("open_app", "go_back", "go_home")) {
                    denied("background_navigation_required") {
                        service.performTaskAction(action, JSONObject().put("package_name", fixturePackage), { allowed }, displayId)
                    }
                }
                assertEquals(0, observed().getInt("clicks"))
                service.performTaskAction("click_node", clickArgs, { allowed }, displayId)
            }
            assertTrue(clicked.getBoolean("action_accepted"))
            assertTrue(clicked.getBoolean("screen_observed"))
            assertEquals(displayId, clicked.getJSONObject("screen_after").getInt("display_id"))
            awaitObservation { it.getInt("clicks") == 1 }
            report.put("after_node_click", clicked)

            val afterClick = clicked.getJSONObject("screen_after")
            val input = node(afterClick) { it.optBoolean("editable") && !it.optBoolean("password") }
            val inputArgs = JSONObject().put("snapshot_id", afterClick.getString("snapshot_id"))
                .put("node_id", input.getString("node_id")).put("text", "独立显示器输入验证")
            val typed = withContext(Dispatchers.Main) { service.performTaskAction("input_text", inputArgs, { allowed }, displayId) }
            assertTrue(typed.getBoolean("action_accepted"))
            awaitObservation { it.getString("typed") == "独立显示器输入验证" }
            report.put("after_input", typed)

            val afterInput = typed.getJSONObject("screen_after")
            val scroll = node(afterInput) { it.optBoolean("scrollable") }
            val scrollArgs = JSONObject().put("snapshot_id", afterInput.getString("snapshot_id"))
                .put("node_id", scroll.getString("node_id")).put("direction", "forward")
            val scrolled = withContext(Dispatchers.Main) { service.performTaskAction("scroll_node", scrollArgs, { allowed }, displayId) }
            assertTrue(scrolled.getBoolean("action_accepted"))
            assertTrue(scrolled.getBoolean("screen_observed"))
            assertTrue(scrolled.getBoolean("ui_changed"))
            report.put("after_scroll", scrolled)

            val capture = withContext(Dispatchers.Main) { service.captureScreen({ allowed }, fixturePackage, displayId) }
            assertEquals(displayId, capture.metadata.getInt("display_id"))
            assertTrue(capture.dataUrl.startsWith("data:image/jpeg;base64,"))
            File(context.filesDir, "background-accessibility-fixture.jpg").writeBytes(Base64.decode(capture.dataUrl.substringAfter(','), Base64.NO_WRAP))
            val bounds = capture.metadata.getJSONArray("window_bounds")
            val observedButton = observed()
            val x = (observedButton.getInt("button_x") - bounds.getInt(0)) * 1000.0 / (bounds.getInt(2) - bounds.getInt(0) - 1)
            val y = (observedButton.getInt("button_y") - bounds.getInt(1)) * 1000.0 / (bounds.getInt(3) - bounds.getInt(1) - 1)
            val visualArgs = JSONObject().put("snapshot_id", capture.metadata.getString("snapshot_id"))
                .put("x", x).put("y", y).put("target_description", "测试按钮，增加合成点击计数")
            val visualClick = withContext(Dispatchers.Main) { service.performTaskAction("click_point", visualArgs, { allowed }, displayId) }
            assertTrue(visualClick.getBoolean("action_accepted"))
            report.put("after_visual_click", visualClick).put("fixture", awaitObservation { it.getInt("clicks") == 2 })
            val after = client.status(displayId)
            assertEquals(before.getString("primaryTopPackage"), after.getString("primaryTopPackage"))
            report.put("after", after)
        } finally {
            withContext(Dispatchers.Main) { service.invalidateSnapshot() }
            ownedDisplay?.let { runCatching { client.release(it) } }
            File(context.filesDir, "background-accessibility-v006.json").writeText(report.toString(2))
        }
    }
}
