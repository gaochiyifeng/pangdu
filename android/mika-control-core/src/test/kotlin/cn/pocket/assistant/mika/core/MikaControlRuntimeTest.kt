package cn.pocket.assistant.mika.core

import com.wangzan101.mika.core.access.AppAccessDenied
import com.wangzan101.mika.core.uistate.ActionResult
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.core.uistate.ScreenSnapshot
import com.wangzan101.mika.core.uistate.UiElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class MikaControlRuntimeTest {
    private class Phone : ScreenPort {
        var label = "下一页"
        var revision = 0
        var allowed = true
        var onTap: (() -> Unit)? = null
        var beforeRead: (suspend () -> Unit)? = null
        var result: ActionResult = ActionResult.Ok(changed = true)
        val mutations = mutableListOf<String>()
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        private fun check() { if (!allowed) throw AppAccessDenied("app_blocked", "com.example.notes") }
        override suspend fun checkAppAccess() = check()
        override suspend fun snapshot(): ScreenSnapshot {
            check(); beforeRead?.invoke()
            return ScreenSnapshot("native$revision", "com.example.notes", listOf(
                UiElement("@e1", "button", label, 50, 50, listOf(0, 0, 100, 100), "notes:id/next", true, false, false),
                UiElement("@e2", "text", "内容 $revision", 500, 400, listOf(100, 100, 900, 800), null, false, false, false),
            ), 1080, 2400)
        }
        override suspend fun peek() = snapshot()
        override suspend fun screenshotPng(): ByteArray { check(); return png }
        private fun mutate(name: String): ActionResult {
            check(); mutations += name; revision++; onTap?.invoke(); return result
        }
        override suspend fun tapRef(ref: String, snapshotId: String) = mutate("tap")
        override suspend fun tapXY(x: Int, y: Int) = mutate("tap")
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = mutate("type")
        override suspend fun clearText(ref: String?, snapshotId: String?) = mutate("clear")
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = mutate("scroll")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = mutate("swipe")
        override suspend fun back() = mutate("back")
        override suspend fun pressKey(keyCode: Int) = mutate("key")
        override suspend fun openApp(packageName: String, cold: Boolean) = mutate("launch")
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = listOf("com.example.notes" to "笔记")
    }

    private class Events : MikaControlRuntime.Callbacks {
        val events = mutableListOf<MikaControlRuntime.Event>()
        var closes = 0
        override suspend fun checkpoint() {}
        override fun onEvent(event: MikaControlRuntime.Event) { events += event }
        override fun onClose() { closes++ }
    }

    private fun runtime(phone: Phone = Phone(), events: Events = Events(), vision: Boolean = false) =
        MikaControlRuntime("task", "conversation", "查看手机", "cn.pocket.assistant", phone, vision, events)

    private fun String.obj() = Json.parseToJsonElement(this).jsonObject
    private fun tapArgs(observed: String): String {
        val obj = observed.obj()
        val first = obj.getValue("elements").jsonArray.first().jsonObject
        return """{"ref":${first.getValue("ref")},"snapshotId":${obj.getValue("snapshotId")}}"""
    }

    @Test fun exposedToolsAreRealSchemasAndShellCannotBypassHostAuthorization() = runTest {
        val phone = Phone(); val runtime = runtime(phone)
        assertTrue(runtime.handles("phone_run"))
        assertTrue(runtime.handles("phone_observe"))
        assertFalse(runtime.handles("phone_system_command"))
        assertFalse(runtime.handles("request_confirmation"))
        runtime.tools().forEach { assertEquals("object", it.parametersJsonSchema.obj()["type"]?.jsonPrimitive?.content) }
        val denied = runtime.execute("c", "phone_system_command", """{"command":"id"}""", 1)
        assertEquals("tool_not_available", denied.json.obj()["error"]?.jsonPrimitive?.content)
        assertTrue(phone.mutations.isEmpty())
    }

    @Test fun stableObservationDrivesRealActionAndSubsequentVerification() = runTest {
        val phone = Phone(); val events = Events(); val runtime = runtime(phone, events)
        val first = runtime.execute("observe", "phone_observe", "{}", 1)
        val tap = runtime.execute("tap", "phone_tap", tapArgs(first.json), 2)
        assertEquals(listOf("tap"), phone.mutations)
        assertEquals("true", tap.json.obj()["ok"]?.jsonPrimitive?.content)
        assertNotNull(tap.json.obj()["screen"])
        assertTrue(events.events.any { it.kind == "tool_result" && it.callId == "tap" })
    }

    @Test fun paymentIsBlockedByOriginalExecutorAndNeverReachesAndroid() = runTest {
        val phone = Phone().apply { label = "确认支付" }; val runtime = runtime(phone)
        val first = runtime.execute("observe", "phone_observe", "{}", 1)
        val denied = runtime.execute("pay", "phone_tap", tapArgs(first.json), 2)
        assertEquals("confirmation_required", denied.json.obj()["error"]?.jsonPrimitive?.content)
        assertTrue(phone.mutations.isEmpty())
    }

    @Test fun compositePaymentCannotBypassActionExecutor() = runTest {
        val phone = Phone().apply { label = "确认支付" }; val runtime = runtime(phone)
        val result = runtime.execute("batch", "phone_run", """{"commands":[{"op":"tap","targetText":"确认支付"}]}""", 1)
        assertTrue(result.json.contains("confirmation_required"))
        assertTrue(phone.mutations.isEmpty())
    }

    @Test fun revokedLiveGrantStopsRemainingCompositeActions() = runTest {
        val phone = Phone().apply { onTap = { allowed = false } }; val runtime = runtime(phone)
        val result = runtime.execute("batch", "phone_run", """{"commands":[{"op":"back"},{"op":"back"}]}""", 1)
        assertEquals(listOf("back"), phone.mutations)
        assertTrue(result.json.contains("app_blocked"))
    }

    @Test fun actualProgressContinuesPastEightSteps() = runTest {
        val phone = Phone(); val runtime = runtime(phone)
        repeat(12) { i ->
            val read = runtime.execute("o$i", "phone_observe", "{}", i * 2 + 1)
            val result = runtime.execute("t$i", "phone_tap", tapArgs(read.json), i * 2 + 2)
            assertFalse("step $i: ${result.json}", result.stopped)
        }
        assertEquals(12, phone.mutations.size)
    }

    @Test fun screenshotsAreReturnedAsBinaryNotDroppedOrReplacedWithSuccessText() = runTest {
        val phone = Phone(); val runtime = runtime(phone, vision = true)
        val result = runtime.execute("shot", "phone_screenshot", "{}", 1)
        assertEquals(1, result.images.size)
        assertArrayEquals(phone.png, result.images.single())
    }

    @Test fun cancelInterruptsReadAndDoesNotStopAnotherConversation() = runTest {
        val waiting = CompletableDeferred<Unit>()
        val phone = Phone().apply { beforeRead = { waiting.await() } }
        val events = Events(); val runtime = runtime(phone, events)
        val task = async { runtime.execute("o", "phone_observe", "{}", 1) }
        runCurrent()
        runtime.cancel()
        try { task.await(); fail("read must be cancelled") } catch (_: CancellationException) { }
        val other = runtime()
        assertTrue(other.execute("o", "phone_observe", "{}", 1).json.contains("elements"))
        runtime.close(); runtime.close()
        assertEquals(1, events.closes)
    }

    @Test fun compressionOnlyKeepsActuallyVisibleSnapshotBases() {
        assertEquals(setOf("p1", "p2"), MikaControlRuntime.visibleSnapshotIds(listOf(
            """{"snapshotId":"p1","elements":[]}""",
            """{"ok":true,"screen":{"snapshotId":"p2","added":[]}}""",
            """{"snapshotId":"p3","message":"summary only"}""", "broken", "[]",
        )))
    }
}
