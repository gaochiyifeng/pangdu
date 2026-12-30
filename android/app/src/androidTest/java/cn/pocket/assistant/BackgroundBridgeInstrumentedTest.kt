package cn.pocket.assistant

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.background.BackgroundBridgeClient
import cn.pocket.assistant.background.BackgroundBridgeException
import cn.pocket.assistant.background.BackgroundBinderContract
import cn.pocket.assistant.background.BackgroundBinderHub
import android.os.Build
import android.net.Uri
import android.graphics.BitmapFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.io.File

/** Run after ADB activation; records the real App-UID result, including ROM refusal. */
@RunWith(AndroidJUnit4::class)
class BackgroundBridgeInstrumentedTest {
    @Test fun appUidTransportAndIsolatedDisplayCapabilityAreReportedHonestly(): Unit = runBlocking {
        assumeTrue("Use a dedicated emulator only", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val client = BackgroundBridgeClient(context)
        assertTrue("Activate helper before running this probe", client.isActivated)
        val report = JSONObject()
        try {
            val status = withTimeout(15_000) {
                var ready: JSONObject? = null
                while (ready == null) {
                    try { client.status().let { if (it.optBoolean("appBound")) ready = it } }
                    catch (_: BackgroundBridgeException) { }
                    if (ready == null) delay(200)
                }
                requireNotNull(ready)
            }
            assertTrue(status.getBoolean("ok"))
            assertEquals("binder", status.getString("transport"))
            assertTrue(status.getBoolean("appBound"))
            report.put("transport", "app_uid_connected").put("status", status)
            try {
                val created = client.create()
                report.put("create", created)
                assertTrue(created.getInt("displayId") > 0)
                assertEquals("offscreen_virtual_display", created.getString("route"))
                assertEquals(status.getString("primaryTopPackage"), created.getString("primaryTopPackage"))
            }
            catch (e: BackgroundBridgeException) {
                report.put("create_error", e.code).put("message", e.message)
                assertFalse("A ROM reporting focus-isolation support must create the test display: ${e.code}", status.getBoolean("focusIsolationSupported"))
                assertEquals("unsupported_focus_isolation", e.code)
            } finally { runCatching { client.release() } }
        } catch (e: BackgroundBridgeException) {
            report.put("transport", "blocked").put("code", e.code).put("message", e.message)
            fail("App UID Binder transport must connect; blocked is not a passing result: ${e.code}")
        } finally {
            File(context.filesDir, "background-probe-v006.json").writeText(report.toString(2))
        }
    }

    @Test fun binderEnforcesNonceBoundOperationsAndRejectsUnsupportedCommands(): Unit = runBlocking {
        assumeTrue("Use a dedicated emulator only", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val binder = withTimeout(15_000) {
            var ready: android.os.IBinder? = null
            while (ready == null) {
                ready = BackgroundBinderHub.current(BackgroundBinderHub.readConfig(context))
                if (ready == null) delay(200)
            }
            requireNotNull(ready)
        }
        assertEquals(2000, BackgroundBinderContract.identity(binder)[0])
        val denied = JSONObject(BackgroundBinderContract.request(binder, JSONObject().put("op", "status").put("token", "incorrect").toString()))
        assertFalse(denied.getBoolean("ok")); assertEquals("unauthorized", denied.getString("code"))
        val config = BackgroundBinderHub.readConfig(context)
        val unknown = JSONObject(BackgroundBinderContract.request(binder, JSONObject().put("op", "arbitrary_shell_is_not_supported").put("token", config.getString("token")).toString()))
        assertFalse(unknown.getBoolean("ok")); assertEquals("unsupported_operation", unknown.getString("code"))
        try { BackgroundBinderContract.request(binder, "x".repeat(BackgroundBinderContract.MAX_REQUEST_BYTES + 1)); fail("Oversized request must be rejected") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun appUidLaunchCaptureTapAndBackStayOnIndependentFixtureDisplay(): Unit = runBlocking {
        assumeTrue("Use a dedicated emulator only", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixturePackage = instrumentation.context.packageName
        val uri = Uri.parse("content://cn.pocket.assistant.test.background-fixture")
        val client = BackgroundBridgeClient(context)
        suspend fun readyStatus(): JSONObject = withTimeout(15_000) {
            var ready: JSONObject? = null
            while (ready == null) {
                try { client.status().let { if (it.optBoolean("appBound")) ready = it } } catch (_: BackgroundBridgeException) { }
                if (ready == null) delay(200)
            }
            requireNotNull(ready)
        }
        fun observation(): JSONObject = context.contentResolver.query(uri, null, null, null, null)!!.use { cursor ->
            assertTrue(cursor.moveToFirst())
            JSONObject().put("display_id", cursor.getInt(0)).put("clicks", cursor.getInt(1)).put("backs", cursor.getInt(2))
                .put("button_x", cursor.getInt(3)).put("button_y", cursor.getInt(4)).put("typed", cursor.getString(5))
                .put("input_ready", cursor.getInt(6))
        }
        suspend fun observed(predicate: (JSONObject) -> Boolean): JSONObject = withTimeout(8_000) {
            var state = observation()
            while (!predicate(state)) { delay(100); state = observation() }
            state
        }
        val before = readyStatus()
        assertEquals("Do not replace another task display", -1, before.getInt("displayId"))
        assertTrue("Activate the test APK package explicitly for this synthetic test", (0 until before.getJSONArray("allowedPackages").length()).any {
            before.getJSONArray("allowedPackages").getString(it) == fixturePackage
        })
        context.contentResolver.call(uri, "reset", null, null)
        var ownedDisplay: Int? = null
        val report = JSONObject().put("transport", "app_uid_binder").put("before", before)
        try {
            val created = client.create(); ownedDisplay = created.getInt("displayId")
            val displayId = requireNotNull(ownedDisplay)
            report.put("create", created)
            val launched = client.launch(fixturePackage, displayId); report.put("launch", launched)
            val first = observed { it.getInt("display_id") == displayId && it.getInt("button_x") > 0 && it.getInt("button_y") > 0 && it.getInt("input_ready") == 1 }
            val frame = client.screenshot(displayId)
            val bitmap = requireNotNull(BitmapFactory.decodeByteArray(frame.png, 0, frame.png.size))
            try { assertEquals(frame.width, bitmap.width); assertEquals(frame.height, bitmap.height) } finally { bitmap.recycle() }
            File(context.filesDir, "background-fixture-before.png").writeBytes(frame.png)
            assertTrue(client.tap(first.getInt("button_x"), first.getInt("button_y"), displayId).getBoolean("dispatched"))
            report.put("after_tap", observed { it.getInt("clicks") == 1 })
            fun showsClickResult(png: ByteArray): Boolean {
                val image = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return false
                return try { image.getPixel(5, 5) == android.graphics.Color.rgb(235, 220, 255) }
                finally { image.recycle() }
            }
            val changedFrame = withTimeout(6_000) {
                var latest = client.screenshot(displayId)
                // A launch-animation frame can differ without showing the click result.
                // Wait for the fixture's actual rendered state, not merely different PNG bytes.
                while (!showsClickResult(latest.png)) { delay(100); latest = client.screenshot(displayId) }
                latest
            }
            assertFalse(changedFrame.png.contentEquals(frame.png))
            report.put("after_frame_verified", true)
            File(context.filesDir, "background-fixture-after.png").writeBytes(changedFrame.png)
            assertTrue(client.back(displayId).getBoolean("dispatched"))
            report.put("after_back", observed { it.getInt("backs") >= 1 })
            val after = client.status(displayId); report.put("after", after)
            assertEquals(before.getString("primaryTopPackage"), after.getString("primaryTopPackage"))
            assertEquals(before.getString("primaryTopPackage"), launched.getString("primaryTopPackage"))
            client.release(displayId)
            val replacement = client.create(); ownedDisplay = replacement.getInt("displayId")
            assertNotEquals(displayId, requireNotNull(ownedDisplay))
            try { client.release(displayId); fail("Late cleanup must not release a newer task display") }
            catch (e: BackgroundBridgeException) { assertEquals("display_changed", e.code) }
            assertEquals(requireNotNull(ownedDisplay), client.status(ownedDisplay).getInt("displayId"))
            report.put("late_cleanup_rejected", true)
        } finally {
            ownedDisplay?.let { runCatching { client.release(it) } }
            File(context.filesDir, "background-fixture-v006.json").writeText(report.toString(2))
        }
    }
}
