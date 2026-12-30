package cn.pocket.assistant.device

import android.app.UiAutomation
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.background.BackgroundBridgeClient
import cn.pocket.assistant.core.ToolCall
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The exact production tools registered for model calls, with a harmless test-APK app. */
@RunWith(AndroidJUnit4::class)
class OffscreenExecutorInstrumentedTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val fixture get() = instrumentation.context.packageName
    private val uri = Uri.parse("content://cn.pocket.assistant.test.background-fixture")

    private suspend fun ready(): BackgroundBridgeClient {
        check(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true)) { "Dedicated emulator required" }
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        for (command in listOf("settings put secure enabled_accessibility_services null",
            "settings put secure enabled_accessibility_services cn.pocket.assistant/cn.pocket.assistant.device.PhoneAccessibilityService",
            "settings put secure accessibility_enabled 1")) {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
        }
        withTimeout(15_000) { while (PhoneAccessibilityService.instance == null) delay(100) }
        val bridge = BackgroundBridgeClient(context)
        withTimeout(15_000) { while (runCatching { bridge.status().optBoolean("appBound") }.getOrDefault(false).not()) delay(100) }
        assertEquals(-1, bridge.status().getInt("displayId"))
        return bridge
    }
    private fun observation(): JSONObject = context.contentResolver.query(uri, null, null, null, null)!!.use {
        check(it.moveToFirst())
        JSONObject().put("display", it.getInt(0)).put("clicks", it.getInt(1)).put("backs", it.getInt(2)).put("typed", it.getString(5))
    }
    private suspend fun call(device: DeviceTools, name: String, args: JSONObject = JSONObject()): JSONObject =
        JSONObject(device.execute(ToolCall(name, name, args.toString())))
    private fun node(screen: JSONObject, predicate: (JSONObject) -> Boolean): JSONObject {
        val array = screen.getJSONArray("nodes")
        return (0 until array.length()).map { array.getJSONObject(it) }.single(predicate)
    }
    private fun actionArgs(screen: JSONObject, node: JSONObject) = JSONObject()
        .put("snapshot_id", screen.getString("snapshot_id")).put("node_id", node.getString("node_id"))

    @Test fun registeredModelToolsOpenTypeClickReadBackAndReleaseWithoutTakingPrimaryScreen(): Unit = runBlocking {
        val bridge = ready()
        val device = DeviceTools(context)
        val previous = device.configuredPolicies[fixture]
        val oldOffscreen = device.allowOffscreenControl
        val oldBackground = device.backgroundOnly
        val primary = bridge.status().getString("primaryTopPackage")
        try {
            context.contentResolver.call(uri, "reset", null, null)
            device.allowOffscreenControl = true; device.backgroundOnly = true
            device.setPolicy(fixture, AppControlPolicy(AppDecision.ALLOW, true, true, true))
            assertTrue(device.specs().any { it.name == "background_input_text" })
            assertFalse(device.specs().any { it.name == "open_app" })
            device.beginTask("在测试应用中填写文字并点击测试按钮")
            val opened = call(device, "background_open_app", JSONObject().put("package_name", fixture))
            assertTrue(opened.toString(), opened.optBoolean("ok"))
            var screen = opened.getJSONObject("screen_after")
            val display = screen.getInt("display_id"); assertTrue(display > 0)
            val input = node(screen) { it.optBoolean("editable") }
            val typed = call(device, "background_input_text", actionArgs(screen, input).put("text", "后台输入已完成"))
            assertTrue(typed.toString(), typed.optBoolean("ok")); assertEquals("后台输入已完成", observation().getString("typed"))
            screen = typed.getJSONObject("screen_after")
            val button = node(screen) { it.optBoolean("clickable") && it.optString("text").contains("增加一次") }
            val clicked = call(device, "background_click_node", actionArgs(screen, button))
            assertTrue(clicked.toString(), clicked.optBoolean("ok")); assertEquals(1, observation().getInt("clicks"))
            screen = clicked.getJSONObject("screen_after")
            val back = call(device, "background_go_back", JSONObject().put("snapshot_id", screen.getString("snapshot_id")).put("package_name", fixture))
            assertTrue(back.toString(), back.optBoolean("ok")); assertTrue(observation().getInt("backs") > 0)
            val capture = call(device, "background_capture_screen")
            assertTrue(capture.toString(), capture.optBoolean("ok")); assertNotNull(device.takePendingImage())
            assertEquals(primary, bridge.status().getString("primaryTopPackage"))
            assertNull(PhoneAccessibilityService.instance?.pendingApprovalText)
            device.cancelTask()
            withTimeout(10_000) { while (bridge.status().getInt("displayId") != -1) delay(100) }
            assertEquals("cancelled", call(device, "background_read_screen").getString("code"))
        } finally {
            device.endTask()
            device.allowOffscreenControl = oldOffscreen; device.backgroundOnly = oldBackground
            if (previous == null) device.removePolicy(fixture) else device.setPolicy(fixture, previous)
        }
    }

    @Test fun backgroundActivationDoesNotBypassAppScopesOrPaymentDenial(): Unit = runBlocking {
        val bridge = ready(); val device = DeviceTools(context)
        val previous = device.configuredPolicies[fixture]; val old = device.allowOffscreenControl
        try {
            device.allowOffscreenControl = true
            device.setPolicy(fixture, AppControlPolicy(AppDecision.ALLOW, read = true, act = false, write = false))
            device.beginTask("打开安全测试应用")
            val denied = call(device, "background_open_app", JSONObject().put("package_name", fixture))
            assertEquals("scope_denied", denied.getString("code")); assertEquals(-1, bridge.status().getInt("displayId"))
            device.setPolicy(fixture, AppControlPolicy(AppDecision.ALLOW, true, true, true))
            device.beginTask("帮我付款")
            val payment = call(device, "background_open_app", JSONObject().put("package_name", fixture))
            assertEquals("payment_prohibited", payment.getString("code")); assertEquals(-1, bridge.status().getInt("displayId"))
        } finally {
            device.endTask(); device.allowOffscreenControl = old
            if (previous == null) device.removePolicy(fixture) else device.setPolicy(fixture, previous)
        }
    }
}
