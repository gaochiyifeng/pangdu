package cn.pocket.assistant.mika

import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.device.AppControlPolicy
import cn.pocket.assistant.device.AppDecision
import cn.pocket.assistant.mika.core.MikaControlRuntime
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
import org.junit.Assert.*
import org.junit.Test

class PangduPhoneAuthorizationTest {
    private val pkg = "com.example.notes"
    private fun allow(sensitive: Boolean = true) = AppControlPolicy(AppDecision.ALLOW, true, true, true, sensitive)
    private fun ask() = AppControlPolicy(AppDecision.ASK, true, true, true, true)

    private inner class Port(private val auth: PangduPhoneAuthorization) : ScreenPort {
        var label = "下一页"
        var nativeLabel: String? = null
        var writes = 0
        var reads = 0
        private fun checked(op: PhoneOperation, name: String, vararg args: Any?) {
            auth.gate.check(op, pkg, listOf(name) + args)
        }
        override suspend fun snapshot(): ScreenSnapshot {
            checked(PhoneOperation.READ, "snapshot")
            reads++
            return ScreenSnapshot("s1", pkg, listOf(
                UiElement("@e1", "button", label, 100, 100, listOf(0, 0, 100, 100), null, true, false, false),
            ), 1080, 2400)
        }
        override suspend fun screenshotPng(): ByteArray? { checked(PhoneOperation.READ, "screenshotPng"); return null }
        private fun act(op: PhoneOperation, name: String): ActionResult {
            checked(op, name)
            nativeLabel?.let { checked(op, name, "performAction:16 target=$it id=notes:id/next") }
            writes++; return ActionResult.Ok(true)
        }
        override suspend fun tapRef(ref: String, snapshotId: String) = act(PhoneOperation.ACT, "tapRef")
        override suspend fun tapXY(x: Int, y: Int) = act(PhoneOperation.ACT, "tapXY")
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = act(PhoneOperation.WRITE, "typeText")
        override suspend fun clearText(ref: String?, snapshotId: String?) = act(PhoneOperation.WRITE, "clearText")
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = act(PhoneOperation.ACT, "scroll")
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = act(PhoneOperation.ACT, "swipe")
        override suspend fun back() = act(PhoneOperation.ACT, "back")
        override suspend fun pressKey(keyCode: Int) = act(PhoneOperation.ACT, "pressKey")
        override suspend fun openApp(packageName: String, cold: Boolean) = act(PhoneOperation.LAUNCH, "openApp")
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = listOf(pkg to "笔记")
    }

    @Test fun persistentAllowPerformsMultipleActionsWithoutRepeatedPrompts() = runTest {
        var prompts = 0
        val auth = PangduPhoneAuthorization("整理笔记", { allow() }, { setOf(pkg) }, { prompts++; true }, { true })
        val raw = Port(auth); val phone = auth.wrap(raw)
        phone.openApp(pkg, false); phone.tapRef("@e1", "s1"); phone.back()
        assertEquals(3, raw.writes)
        assertEquals(0, prompts)
    }

    @Test fun askIsApprovedOncePerTaskAndCannotLeakToAnotherTask() = runTest {
        var prompts = 0
        fun make() = PangduPhoneAuthorization("看笔记", { ask() }, { setOf(pkg) }, { prompts++; true }, { true })
        val first = make(); val p1 = first.wrap(Port(first))
        p1.snapshot(); p1.openApp(pkg, false); p1.back()
        assertEquals(1, prompts)
        val second = make(); second.wrap(Port(second)).snapshot()
        assertEquals(2, prompts)
    }

    @Test fun missingActScopeIsNotWidenedByApprovalDialog() = runTest {
        var prompts = 0
        val auth = PangduPhoneAuthorization("打开笔记", { AppControlPolicy() }, { setOf(pkg) }, { prompts++; true }, { true })
        try { auth.prepare(ToolCall("c", "phone_launch_app", """{"package":"$pkg"}""")); fail("act scope required") }
        catch (e: PangduPhoneAuthorization.AuthorizationException) { assertEquals("app_access_scope_denied", e.denial.code) }
        assertEquals(0, prompts)
    }

    @Test fun sensitiveButtonsFollowPreferenceButPaymentAlwaysStops() = runTest {
        var confirms = 0
        var policy = allow()
        val auth = PangduPhoneAuthorization("整理笔记", { policy }, { setOf(pkg) }, { confirms++; true }, { true })
        val raw = Port(auth).apply { label = "发送" }; val phone = auth.wrap(raw)
        phone.tapRef("@e1", "s1")
        assertEquals(1, confirms)
        policy = allow(sensitive = false)
        phone.tapRef("@e1", "s1")
        assertEquals(1, confirms)
        raw.label = "确认支付"
        try { phone.tapRef("@e1", "s1"); fail("payment must never execute") }
        catch (e: PangduPhoneAuthorization.AuthorizationException) { assertEquals("payment_prohibited", e.denial.code) }
        assertEquals(2, raw.writes)
    }

    @Test fun foregroundRequiresExplicitSingleActionConsentEvenWithPersistentAllow() = runTest {
        var prompts = 0
        val auth = PangduPhoneAuthorization("查看手机", { allow() }, { setOf(pkg) }, { prompts++; true }, { true },
            foregroundPermissionRevision = { 0L })
        val args = listOf("moveTask", 7, 2)
        try { auth.gate.check(PhoneOperation.FOREGROUND, pkg, args); fail("foreground needs consent") }
        catch (e: AppAccessDenied) { assertEquals("app_access_approval_required", e.code) }
        assertEquals(PangduPhoneAuthorization.Kind.FOREGROUND, auth.pendingRequest?.kind)
        assertTrue(auth.resolvePending())
        auth.gate.check(PhoneOperation.FOREGROUND, pkg, args)
        try { auth.gate.check(PhoneOperation.FOREGROUND, pkg, args); fail("ticket is single-use") }
        catch (e: AppAccessDenied) { assertEquals("app_access_approval_required", e.code) }
        assertEquals(1, prompts)
    }

    private fun requireForegroundDenial(auth: PangduPhoneAuthorization, code: String, mainRead: Boolean = false) {
        try {
            if (mainRead) auth.gate.check(PhoneOperation.FOREGROUND, null, listOf("readMainScreen"))
            else auth.gate.check(PhoneOperation.FOREGROUND, pkg, listOf("moveTask", 7, 2))
            fail("主屏操作应被拦截")
        } catch (e: AppAccessDenied) { assertEquals(code, e.code) }
    }

    @Test fun backgroundOnlyRevokesBothMainScreenOperationsAndLeavesTheIsolatedScreenAvailable() = runTest {
        var revision: Long? = 1L
        var prompts = 0
        val auth = PangduPhoneAuthorization("查看手机", { allow() }, { setOf(pkg) }, { prompts++; true }, { true },
            foregroundPermissionRevision = { revision })
        for (mainRead in listOf(true, false)) {
            requireForegroundDenial(auth, "app_access_approval_required", mainRead)
            assertTrue(auth.resolvePending())
        }
        revision = null
        for (mainRead in listOf(true, false)) requireForegroundDenial(auth, "app_access_background_only", mainRead)
        assertNull(auth.pendingRequest)
        assertEquals(pkg, auth.wrap(Port(auth)).snapshot().packageName)
        assertEquals(2, prompts)
    }

    @Test fun switchingBackBeforeDispatchCannotResurrectASingleUseGrant() = runTest {
        var revision: Long? = 4L
        var prompts = 0
        val auth = PangduPhoneAuthorization("查看手机", { allow() }, { setOf(pkg) }, { prompts++; true }, { true },
            foregroundPermissionRevision = { revision })
        requireForegroundDenial(auth, "app_access_approval_required")
        assertTrue(auth.resolvePending())
        revision = 6L // Background-only was enabled and disabled before the next dispatch.
        requireForegroundDenial(auth, "app_access_approval_required")
        assertTrue(auth.resolvePending())
        auth.gate.check(PhoneOperation.FOREGROUND, pkg, listOf("moveTask", 7, 2))
        assertEquals(2, prompts)
    }

    @Test fun aRuleChangeBeforeOrDuringTheDialogDiscardsTheAnswerAndClearsTheRequest() = runTest {
        var revision: Long? = 1L
        val answer = CompletableDeferred<Boolean>()
        var prompts = 0
        val auth = PangduPhoneAuthorization("查看手机", { allow() }, { setOf(pkg) }, { prompts++; answer.await() }, { true },
            foregroundPermissionRevision = { revision })
        suspend fun resolve(): String? = try { auth.resolvePending(); null }
            catch (e: PangduPhoneAuthorization.AuthorizationException) { e.denial.code }

        requireForegroundDenial(auth, "app_access_approval_required", mainRead = true)
        revision = null
        assertEquals("app_access_policy_changed", resolve())
        assertNull(auth.pendingRequest)
        assertEquals(0, prompts)

        revision = 3L
        requireForegroundDenial(auth, "app_access_approval_required", mainRead = true)
        val waiting = async { resolve() }
        runCurrent()
        assertEquals(1, prompts)
        revision = 5L
        answer.complete(true)
        assertEquals("app_access_policy_changed", waiting.await())
        assertNull(auth.pendingRequest)
        requireForegroundDenial(auth, "app_access_approval_required", mainRead = true)
    }

    @Test fun refusingTheFirstSnapshotEndsTheTaskWithoutReadingOrRetrying() = runTest {
        var prompts = 0
        val auth = PangduPhoneAuthorization("查看笔记", { ask() }, { setOf(pkg) }, { prompts++; false }, { true })
        val raw = Port(auth)
        val phone = auth.wrap(raw)
        try { phone.snapshot(); fail("The declined read must stop") }
        catch (e: AppAccessDenied) { assertEquals("app_access_user_denied", e.code) }
        assertEquals("app_access_user_denied", auth.lastDenial?.code)
        assertNull(auth.pendingRequest)
        assertFalse(auth.appAccess.current().available)
        try { phone.back(); fail("The next action must not run") }
        catch (_: CancellationException) { }
        assertEquals(1, prompts)
        assertEquals(0, raw.reads)
        assertEquals(0, raw.writes)
    }

    @Test fun cancelledObservationReachesTheModelLoopAsATerminalDenial() = runTest {
        val auth = PangduPhoneAuthorization("查看笔记", { ask() }, { setOf(pkg) }, { false }, { true })
        val raw = Port(auth)
        val runtime = MikaControlRuntime("task", "conversation", "查看笔记", "cn.pocket.assistant", auth.wrap(raw),
            callbacks = object : MikaControlRuntime.Callbacks { override suspend fun checkpoint() {} })
        try {
            val result = runtime.execute("read", "phone_observe", "{}", 1)
            assertTrue(result.json, result.json.contains("app_access_user_denied"))
            assertFalse(result.json.contains("app_access_approval_required"))
            assertTrue(result.images.isEmpty())
            assertNull(auth.pendingRequest)
            assertEquals(0, raw.reads)
        } finally { runtime.close(); auth.close() }
    }

    @Test fun policyChangeWhileAwaitingConsentPreventsDispatch() = runTest {
        var policy = ask()
        val answer = CompletableDeferred<Boolean>()
        val auth = PangduPhoneAuthorization("打开笔记", { policy }, { setOf(pkg) }, { answer.await() }, { true })
        val raw = Port(auth); val phone = auth.wrap(raw)
        val task = async {
            try { phone.openApp(pkg, false); null }
            catch (e: PangduPhoneAuthorization.AuthorizationException) { e.denial.code }
        }
        runCurrent()
        policy = AppControlPolicy(AppDecision.DENY, false, false, false)
        answer.complete(true)
        assertEquals("app_access_policy_changed", task.await())
        assertEquals(0, raw.writes)
    }

    @Test fun revokedScopeAndStoppedTaskAreCheckedAgainForEveryAction() = runTest {
        var policy = allow(); var running = true
        val auth = PangduPhoneAuthorization("看笔记", { policy }, { setOf(pkg) }, { true }, { running })
        val raw = Port(auth); val phone = auth.wrap(raw)
        phone.back()
        policy = allow().copy(act = false)
        try { phone.back(); fail("revoked") } catch (_: PangduPhoneAuthorization.AuthorizationException) { }
        running = false
        try { phone.snapshot(); fail("stopped") } catch (_: CancellationException) { }
        assertEquals(1, raw.writes)
    }

    @Test fun discoveryRetainsUnconfiguredAppsButBlocksDeniedAndFinancialApps() {
        val auth = PangduPhoneAuthorization("找应用", { if (it == "com.example.blocked") allow().copy(decision = AppDecision.DENY) else AppControlPolicy() },
            { setOf(pkg, "com.example.blocked", "com.example.bank") }, { true }, { true })
        val state = auth.appAccess.current()
        assertNull(state.denial(pkg))
        assertNotNull(state.denial("com.example.blocked"))
        assertNotNull(state.denial("com.example.bank"))
    }

    @Test fun metadataDiscoveryDoesNotAskForAppContentPermissionOrLeaveARandomPendingRequest() {
        val auth = PangduPhoneAuthorization("找应用", { AppControlPolicy() }, { setOf(pkg) },
            { error("Package metadata must not ask for content permission") }, { true })
        for (name in listOf("listApps", "otherProfiles", "appCopies"))
            auth.gate.check(PhoneOperation.READ, pkg, listOf(name))
        assertNull(auth.pendingRequest)
        for (name in listOf("snapshot", "peek", "screenshotPng", "readVisibleText")) {
            try { auth.gate.check(PhoneOperation.READ, pkg, listOf(name)); fail("Actual content still needs task consent") }
            catch (e: AppAccessDenied) { assertEquals("app_access_approval_required", e.code) }
        }
        assertEquals(PangduPhoneAuthorization.Kind.APP_TASK, auth.pendingRequest?.kind)
    }

    @Test fun discoveryStillEnforcesLiveDenyReadScopeAndTaskCancellation() {
        var policy = AppControlPolicy()
        var active = true
        val auth = PangduPhoneAuthorization("找应用", { policy }, { setOf(pkg) }, { true }, { active })
        auth.gate.check(PhoneOperation.READ, pkg, listOf("listApps"))
        for (deniedPolicy in listOf(policy.copy(read = false), policy.copy(decision = AppDecision.DENY))) {
            policy = deniedPolicy
            try { auth.gate.check(PhoneOperation.READ, pkg, listOf("listApps")); fail("Metadata cannot bypass revocation") }
            catch (e: AppAccessDenied) { assertEquals("app_access_scope_denied", e.code) }
        }
        policy = AppControlPolicy()
        try { auth.gate.check(PhoneOperation.READ, "com.example.bank", listOf("listApps")); fail("Financial app blocked") }
        catch (e: AppAccessDenied) { assertEquals("app_blocked", e.code) }
        active = false
        try { auth.gate.check(PhoneOperation.READ, pkg, listOf("listApps")); fail("Task stopped") }
        catch (_: CancellationException) { }
    }

    @Test fun synchronousGateNeverInventsAConsentOrAllowsDirectUnpreparedMutation() {
        val auth = PangduPhoneAuthorization("看笔记", { allow() }, { setOf(pkg) }, { error("must not run synchronously") }, { true })
        try { auth.gate.check(PhoneOperation.WRITE, pkg, listOf("typeText", "hello")); fail("unprepared") }
        catch (e: AppAccessDenied) { assertEquals("app_access_action_not_prepared", e.code) }
        try { auth.gate.check(PhoneOperation.SYSTEM, pkg, listOf("runSystemCommand", "id")); fail("shell denied") }
        catch (e: AppAccessDenied) { assertEquals("app_access_shell_denied", e.code) }
    }

    @Test fun nativeTargetChangeAfterPreflightRequiresFreshSpecificConsent() = runTest {
        var prompts = 0
        val auth = PangduPhoneAuthorization("查看笔记", { allow() }, { setOf(pkg) }, { prompts++; true }, { true })
        val raw = Port(auth).apply { nativeLabel = "删除" }; val phone = auth.wrap(raw)
        try { phone.tapRef("@e1", "s1"); fail("changed sensitive native target") }
        catch (e: AppAccessDenied) { assertEquals("app_access_approval_required", e.code) }
        assertEquals(0, raw.writes)
        assertTrue(auth.resolvePending())
        phone.tapRef("@e1", "s1")
        assertEquals(1, prompts)
        assertEquals(1, raw.writes)
        raw.nativeLabel = "确认支付"
        try { phone.tapRef("@e1", "s1"); fail("native payment never allowed") }
        catch (e: AppAccessDenied) { assertEquals("payment_prohibited", e.code) }
        assertEquals(1, raw.writes)
    }

    @Test fun foregroundConsentCannotOverrideDeniedApplicationScope() {
        val auth = PangduPhoneAuthorization("查看手机", { allow().copy(decision = AppDecision.DENY) }, { setOf(pkg) }, { true }, { true })
        try { auth.gate.check(PhoneOperation.FOREGROUND, pkg, listOf("moveTask", 7, 2)); fail("denied scope") }
        catch (e: AppAccessDenied) { assertEquals("app_access_scope_denied", e.code) }
        assertNull(auth.pendingRequest)
    }
}
