package cn.pocket.assistant.mika

import cn.pocket.assistant.core.ToolCall
import cn.pocket.assistant.device.AppControlPolicy
import cn.pocket.assistant.device.AppDecision
import cn.pocket.assistant.device.DeviceSafety
import com.wangzan101.mika.core.access.AppAccessDenied
import com.wangzan101.mika.core.access.AppAccessPolicy
import com.wangzan101.mika.core.access.AppAccessState
import com.wangzan101.mika.core.uistate.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Task-local async consent plus a synchronous, live final dispatch gate. Never blocks a UI thread. */
class PangduPhoneAuthorization(
    private val goal: String,
    private val policyFor: (String) -> AppControlPolicy,
    private val installedPackages: () -> Set<String>,
    private val request: suspend (Request) -> Boolean,
    private val taskActive: () -> Boolean,
    private val ownPackage: String = "cn.pocket.assistant",
    /** Null forbids the main screen. Every change of the rule invalidates earlier consent. */
    private val foregroundPermissionRevision: () -> Long? = { null },
) : AutoCloseable {
    enum class Kind { APP_TASK, SENSITIVE, FOREGROUND }
    data class Request(val kind: Kind, val packageName: String?, val title: String, val message: String,
        internal val policy: AppControlPolicy?, internal val key: String, internal val foregroundRevision: Long? = null)
    data class Denial(val code: String, val message: String, val packageName: String?) {
        fun json(): String = buildJsonObject {
            put("ok", false); put("executed", false); put("error", code); put("message", message)
            put("recoverable", code == "app_access_approval_required"); packageName?.let { put("package", it) }
        }.toString()
    }
    class AuthorizationException(val denial: Denial) : SecurityException(denial.message)

    private data class Prepared(val operation: PhoneOperation, val pkg: String?, val policy: AppControlPolicy?,
        val sensitive: Boolean, val targetLabel: String? = null)
    private val active = AtomicBoolean(true)
    private val grants = ConcurrentHashMap<String, AppControlPolicy>()
    private val rejected = ConcurrentHashMap.newKeySet<String>()
    private val foregroundTickets = ConcurrentHashMap<String, Long>()
    private val sensitiveTickets = ConcurrentHashMap.newKeySet<String>()
    private val packages by lazy { installedPackages() }
    @Volatile private var prepared: Prepared? = null
    @Volatile private var expectedPackage: String? = null
    @Volatile var pendingRequest: Request? = null; private set
    @Volatile var lastDenial: Denial? = null; private set

    val appAccess = AppAccessPolicy {
        AppAccessState(
            blocked = packages.filterTo(mutableSetOf(ownPackage)) { pkg ->
                val p = policyFor(pkg)
                p.decision == AppDecision.DENY || !p.read || DeviceSafety.isFinancialPackage(pkg)
            },
            available = active.get() && taskActive(),
        )
    }

    val gate = PhoneActionGate { operation, packageName, arguments ->
        alive()
        val name = arguments.firstOrNull()?.toString().orEmpty()
        if (operation == PhoneOperation.FOREGROUND) {
            packageName?.let { validPolicy(it, PhoneOperation.ACT) }
            val key = "foreground:${packageName.orEmpty()}:${arguments.joinToString()}"
            val ticket = foregroundTickets.remove(key)
            val revision = foregroundPermissionRevision()
                ?: denied("app_access_background_only", "已开启仅后台执行，未读取或调整主屏。", packageName)
            if (ticket != revision) need(foregroundRequest(packageName, key, revision))
        } else if (operation == PhoneOperation.SYSTEM && name in setOf("systemCommand", "runSystemCommand", "runCommand")) {
            denied("app_access_shell_denied", "终端命令必须通过单独授权的增强执行环境执行。", packageName)
        } else {
            val pkg = packageName ?: prepared?.pkg ?: expectedPackage
            // Discovery and an empty, not-yet-created task display contain no app content.
            if (pkg == null && operation == PhoneOperation.READ) return@PhoneActionGate
            if (pkg == null && operation == PhoneOperation.LAUNCH && name == "createDisplay") {
                if (prepared?.operation == PhoneOperation.LAUNCH || prepared?.operation == PhoneOperation.SYSTEM) return@PhoneActionGate
            }
            if (pkg == null) denied("app_access_unverified", "尚未识别目标应用；请先打开并读取目标应用。", null)
            val p = validPolicy(pkg!!, operation)
            // Package/label discovery does not expose app contents. Keep live deny/read checks,
            // but ask only when a later snapshot or action actually accesses that app.
            if (operation == PhoneOperation.READ && name in setOf("listApps", "otherProfiles", "appCopies"))
                return@PhoneActionGate
            if (p.decision == AppDecision.ASK && grants[pkg] != p) need(appRequest(pkg, p))
            if (operation != PhoneOperation.READ) {
                val ready = prepared
                if (ready == null || (ready.pkg != null && ready.pkg != pkg) || (ready.policy != null && ready.policy != p))
                    denied("app_access_action_not_prepared", "此动作尚未完成权限核对，请重新观察后继续。", pkg)
                // Native node labels supplement the preflight where the Android boundary provides them.
                val labels = arguments.filterIsInstance<String>().joinToString(" ")
                if (DeviceSafety.isPaymentText(labels)) denied("payment_prohibited", "胖嘟不能代为付款、转账或提交购买。", pkg)
                val nativeLabel = arguments.filterIsInstance<String>().lastOrNull { it.startsWith("performAction:") }
                    ?.substringAfter(" target=", "")?.substringBeforeLast(" id=")
                val changedSensitiveTarget = !nativeLabel.isNullOrBlank() && DeviceSafety.isSensitiveMutation(nativeLabel) && nativeLabel != ready!!.targetLabel
                if (p.confirmSensitive && DeviceSafety.isSensitiveMutation(labels) && (!ready!!.sensitive || changedSensitiveTarget)) {
                    val sensitive = sensitiveRequest(pkg, p, labels.take(300))
                    if (!sensitiveTickets.remove(sensitive.key)) need(sensitive)
                    prepared = ready.copy(sensitive = true, targetLabel = nativeLabel ?: ready.targetLabel)
                }
            }
        }
    }

    /** Preflight explicit targets. Missing scopes are explained, never silently widened. */
    suspend fun prepare(call: ToolCall) {
        checkActive()
        lastDenial = null
        val args = runCatching { Json.parseToJsonElement(call.arguments) as? JsonObject }.getOrNull() ?: return
        val pkg = (args["package"] as? JsonPrimitive)?.contentOrNull
            ?: (args["packageName"] as? JsonPrimitive)?.contentOrNull
        if (!pkg.isNullOrBlank()) {
            val op = when (call.name) {
                "phone_launch_app", "phone_open_link" -> PhoneOperation.LAUNCH
                "phone_share_text" -> PhoneOperation.WRITE
                else -> PhoneOperation.READ
            }
            authorizePackage(pkg, op)
        }
    }

    /** Resolve a new app/foreground barrier after a returned failure. Do not replay an entire tool. */
    suspend fun resolvePending(): Boolean {
        val pending = pendingRequest ?: return false
        try {
            val approved = approve(pending)
            if (approved && lastDenial?.code == "app_access_approval_required") lastDenial = null
            return approved
        } finally {
            if (pendingRequest == pending) pendingRequest = null
        }
    }

    /** Wrap the actual port, so phone_run children receive the same asynchronous consent checks. */
    fun wrap(inner: ScreenPort): ScreenPort = object : ScreenPort by inner {
        override val appAccess get() = this@PangduPhoneAuthorization.appAccess

        private suspend fun <T> read(block: suspend () -> T): T {
            checkActive()
            try { return block() } catch (e: AppAccessDenied) {
                // Only pure reads retry after consent; actions may already have partially completed.
                if (e.code != "app_access_approval_required" || pendingRequest == null) throw e
                if (!resolvePending()) {
                    // A cancelled read is terminal even inside a composite phone_run action.
                    this@PangduPhoneAuthorization.close()
                    denied("app_access_user_denied", "你没有允许此次读取，已停止手机任务。", e.packageName)
                }
                checkActive()
                return block()
            }
        }

        private suspend fun shown(): ScreenSnapshot = read { inner.peek() }.also {
            if (it.packageName != null) expectedPackage = it.packageName
        }

        private suspend fun <T> perform(op: PhoneOperation, description: String, pkg: String? = null,
            ref: String? = null, x: Int? = null, y: Int? = null, inspect: Boolean = true,
            forceSensitive: Boolean = false, block: suspend () -> T): T {
            checkActive()
            val screen = if (inspect) shown() else null
            val target = pkg ?: screen?.packageName ?: expectedPackage.takeIf { inspect }
            val p = target?.let { authorizePackage(it, op) }
            val element = when {
                ref != null -> screen?.elements?.firstOrNull { it.ref == ref }
                x != null && y != null && screen != null -> {
                    val nx = normalize(x, screen.width)
                    val ny = normalize(y, screen.height)
                    screen.elements.filter { it.bounds.size == 4 && nx in it.bounds[0]..it.bounds[2] && ny in it.bounds[1]..it.bounds[3] }
                        .minByOrNull { (it.bounds[2] - it.bounds[0]).toLong() * (it.bounds[3] - it.bounds[1]) }
                }
                else -> null
            }
            val targetText = listOfNotNull(description, element?.name).joinToString(" ")
            if (DeviceSafety.isPaymentText(targetText)) fail("payment_prohibited", "胖嘟不能代为付款、转账或提交购买。", target)
            val uncertainTap = (ref != null || x != null) && element == null
            val sensitive = forceSensitive || uncertainTap || DeviceSafety.isSensitiveMutation(targetText)
            if (p?.confirmSensitive == true && sensitive && !approve(sensitiveRequest(target!!, p, targetText)))
                fail("app_access_user_denied", "你没有允许这次敏感动作。", target)
            if (target != null && policyFor(target) != p) fail("app_access_policy_changed", "等待期间应用权限发生变化，未执行。", target)
            val previous = prepared
            prepared = Prepared(op, target, p, sensitive, element?.name?.take(500))
            if (op == PhoneOperation.LAUNCH && target != null) expectedPackage = target
            try { checkActive(); return block() } finally { prepared = previous }
        }

        override suspend fun checkAppAccess() = read { inner.checkAppAccess() }
        override suspend fun snapshot() = read { inner.snapshot() }.also { if (it.packageName != null) expectedPackage = it.packageName }
        override suspend fun peek() = shown()
        override suspend fun screenshotPng() = read { inner.screenshotPng() }
        override suspend fun readVisibleText() = read { inner.readVisibleText() }
        override suspend fun tapRef(ref: String, snapshotId: String) = perform(PhoneOperation.ACT, "点击", ref = ref) { inner.tapRef(ref, snapshotId) }
        override suspend fun tapXY(x: Int, y: Int) = perform(PhoneOperation.ACT, "点击", x = x, y = y) { inner.tapXY(x, y) }
        override suspend fun doubleTapRef(ref: String, snapshotId: String) = perform(PhoneOperation.ACT, "双击", ref = ref) { inner.doubleTapRef(ref, snapshotId) }
        override suspend fun doubleTapXY(x: Int, y: Int) = perform(PhoneOperation.ACT, "双击", x = x, y = y) { inner.doubleTapXY(x, y) }
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = perform(PhoneOperation.WRITE, "输入：$text", ref = ref) { inner.typeText(ref, snapshotId, text) }
        override suspend fun clearText(ref: String?, snapshotId: String?) = perform(PhoneOperation.WRITE, "清除输入内容", ref = ref) { inner.clearText(ref, snapshotId) }
        override suspend fun typeAt(x: Int, y: Int, text: String) = perform(PhoneOperation.WRITE, "输入：$text", x = x, y = y) { inner.typeAt(x, y, text) }
        override suspend fun clearAt(x: Int, y: Int) = perform(PhoneOperation.WRITE, "清除输入内容", x = x, y = y) { inner.clearAt(x, y) }
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = perform(PhoneOperation.ACT, "滚动") { inner.scroll(ref, snapshotId, down) }
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = perform(PhoneOperation.ACT, "滑动") { inner.swipe(x1, y1, x2, y2, durationMs) }
        override suspend fun idleScroll(fraction: Double) = perform(PhoneOperation.ACT, "轻轻滚动") { inner.idleScroll(fraction) }
        override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long) = perform(PhoneOperation.ACT, "手势") { inner.gesture(paths, durationMs) }
        override suspend fun back() = perform(PhoneOperation.ACT, "返回上一页") { inner.back() }
        override suspend fun pressKey(keyCode: Int) = perform(PhoneOperation.ACT, "按键 $keyCode", forceSensitive = keyCode == 66) { inner.pressKey(keyCode) }
        override suspend fun openApp(packageName: String, cold: Boolean) = perform(PhoneOperation.LAUNCH, "打开应用", pkg = packageName, inspect = false) { inner.openApp(packageName, cold) }
        override suspend fun openAppCopy(packageName: String, userId: Int, cold: Boolean) = perform(PhoneOperation.LAUNCH, "打开应用分身", pkg = packageName, inspect = false) { inner.openAppCopy(packageName, userId, cold) }
        override suspend fun awaitAppFree(packageName: String, userId: Int?, timeoutMs: Long) = perform(PhoneOperation.LAUNCH, "等待应用可用", pkg = packageName, inspect = false) { inner.awaitAppFree(packageName, userId, timeoutMs) }
        override suspend fun openLink(action: String?, uri: String?, packageName: String?) = perform(PhoneOperation.LAUNCH, "打开链接 ${uri.orEmpty()}", pkg = packageName, inspect = false) { inner.openLink(action, uri, packageName) }
        override suspend fun shareText(packageName: String, text: String) = perform(PhoneOperation.WRITE, "分享：$text", pkg = packageName, inspect = false, forceSensitive = true) { inner.shareText(packageName, text) }
        override suspend fun systemAction(action: SystemAction) = perform(PhoneOperation.SYSTEM, "系统动作 $action", inspect = false) { inner.systemAction(action) }
        override suspend fun setWheel(ref: String, snapshotId: String, value: String) = perform(PhoneOperation.WRITE, "调节为 $value", ref = ref) { inner.setWheel(ref, snapshotId, value) }
        override suspend fun systemCommand(command: String): SystemCommandResult? = fail("app_access_shell_denied", "终端命令必须通过单独授权的增强执行环境执行。", null)
        override suspend fun waitStable(timeoutMs: Long) = read { inner.waitStable(timeoutMs) }
        override suspend fun awaitChange(timeoutMs: Long) = read { inner.awaitChange(timeoutMs) }
        override suspend fun waitFor(condition: String, value: String?, timeoutMs: Long) = read { inner.waitFor(condition, value, timeoutMs) }
        override suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long) = read { inner.nextEvent(kind, packageName, timeoutMs) }
        override suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int) = read { inner.watchEvents(kind, packageName, durationMs, maxEvents) }
        override suspend fun listApps() = read { inner.listApps() }
        override suspend fun otherProfiles() = read { inner.otherProfiles() }
        override suspend fun appCopies() = read { inner.appCopies() }
        override suspend fun checkScreen() = read { inner.checkScreen() }
        override suspend fun isProtected() = read { inner.isProtected() }
        override suspend fun frameGrid() = read { inner.frameGrid() }
    }

    private suspend fun authorizePackage(pkg: String, operation: PhoneOperation): AppControlPolicy {
        checkActive()
        val policy = try { validPolicy(pkg, operation) } catch (e: AppAccessDenied) {
            throw AuthorizationException(lastDenial ?: Denial(e.code, e.message.orEmpty(), pkg))
        }
        if (policy.decision == AppDecision.ASK && grants[pkg] != policy && !approve(appRequest(pkg, policy)))
            fail("app_access_user_denied", "你没有允许本任务访问该应用。", pkg)
        return policy
    }

    private fun validPolicy(pkg: String, operation: PhoneOperation): AppControlPolicy {
        if (pkg == ownPackage || pkg.startsWith("$ownPackage.") || DeviceSafety.isFinancialPackage(pkg))
            denied("app_blocked", "此应用不允许 AI 自动操作。", pkg)
        val policy = policyFor(pkg)
        val permitted = policy.decision != AppDecision.DENY && policy.read && when (operation) {
            PhoneOperation.READ -> true
            PhoneOperation.ACT, PhoneOperation.LAUNCH -> policy.act
            PhoneOperation.WRITE, PhoneOperation.SYSTEM -> policy.act && policy.write
            PhoneOperation.FOREGROUND -> policy.act
        }
        if (!permitted) denied("app_access_scope_denied", "请先在设置的应用权限中开放此应用所需的读取、操作或输入范围。", pkg)
        return policy
    }

    private fun appRequest(pkg: String, p: AppControlPolicy) = Request(Kind.APP_TASK, pkg, "本次应用许可",
        "任务：${goal.take(300)}\n应用：$pkg\n允许在本任务中按已设置的范围访问？界面文字和必要截图会交给当前模型。", p, "app:$pkg:$p")
    private fun sensitiveRequest(pkg: String, p: AppControlPolicy, detail: String) = Request(Kind.SENSITIVE, pkg, "核对敏感动作",
        "应用：$pkg\n${detail.take(400)}\n仅允许当前这一次动作？", p, "sensitive:$pkg:$detail")
    private fun foregroundRequest(pkg: String?, key: String, revision: Long) = Request(Kind.FOREGROUND, pkg, "需要使用主屏",
        "此步骤需要读取或调整你正在使用的主屏${pkg?.let { "（$it）" }.orEmpty()}。是否允许这一次？", pkg?.let(policyFor), key, revision)

    private fun checkForegroundRule(r: Request) {
        if (r.kind == Kind.FOREGROUND && (r.foregroundRevision == null || foregroundPermissionRevision() != r.foregroundRevision))
            fail("app_access_policy_changed", "主屏使用规则已变化，之前的许可已失效。", r.packageName)
    }

    private suspend fun approve(r: Request): Boolean {
        checkActive()
        checkForegroundRule(r)
        if (r.key in rejected) return false
        val accepted = request(r)
        checkActive()
        checkForegroundRule(r)
        if (r.packageName != null && policyFor(r.packageName) != r.policy) fail("app_access_policy_changed", "等待期间应用权限发生变化，未执行。", r.packageName)
        if (!accepted) { rejected += r.key; return false }
        when (r.kind) {
            Kind.APP_TASK -> grants[r.packageName!!] = r.policy!!
            Kind.FOREGROUND -> foregroundTickets[r.key] = requireNotNull(r.foregroundRevision)
            Kind.SENSITIVE -> if (pendingRequest == r) sensitiveTickets += r.key
        }
        return true
    }

    private fun need(r: Request): Nothing {
        pendingRequest = r
        denied("app_access_approval_required", r.message, r.packageName)
    }
    private fun denied(code: String, message: String, pkg: String?): Nothing {
        lastDenial = Denial(code, message, pkg)
        throw AppAccessDenied(code, pkg)
    }
    private fun fail(code: String, message: String, pkg: String?): Nothing {
        val denial = Denial(code, message, pkg); lastDenial = denial; throw AuthorizationException(denial)
    }
    private fun alive() { if (!active.get() || !taskActive()) throw CancellationException("手机任务已停止") }
    private suspend fun checkActive() { alive(); currentCoroutineContext().ensureActive() }
    override fun close() { active.set(false); grants.clear(); foregroundTickets.clear(); sensitiveTickets.clear(); pendingRequest = null; prepared = null }
}
