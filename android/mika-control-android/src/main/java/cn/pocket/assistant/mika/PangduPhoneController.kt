package cn.pocket.assistant.mika

import android.content.Context
import com.wangzan101.mika.cap.phone.PhoneServices
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.access.AppAccessPolicy
import com.wangzan101.mika.core.access.AppAccessState
import com.wangzan101.mika.core.shell.BuiltinShellStatus
import com.wangzan101.mika.core.shell.PermissionResult
import com.wangzan101.mika.core.shell.RecoveryCapability
import com.wangzan101.mika.core.shell.RestoreWish
import com.wangzan101.mika.core.shell.RestoreWishSender
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** The host checks CURRENT permission/task state. Throw to refuse; never cache a grant here. */
fun interface PhoneActionGate {
    fun check(operation: PhoneOperation, packageName: String?, arguments: List<Any?>)
}

enum class PhoneOperation { READ, ACT, WRITE, LAUNCH, SYSTEM, FOREGROUND }

data class PhoneRuntimeState(
    val status: String = "not_paired",
    val helperConnected: Boolean = false,
    val accessibilityConnected: Boolean = false,
    val paired: Boolean = false,
    val rootAvailable: Boolean = false,
    val rootStartSelected: Boolean = false,
    val activeSessions: Int = 0,
    val detail: String? = null,
    val helperExited: Boolean = false,
) {
    val ready: Boolean get() = helperConnected && accessibilityConnected
}

/** APK-contained Mika bootstrap. Pairing/USB/root all launch this APK's own helper. */
class PangduPhoneController private constructor(context: Context) {
    private val app = context.applicationContext
    internal val services = PhoneServices.of(app)
    internal val clipboardLock = ReentrantLock()
    internal val clipboardRecovery = ClipboardRecovery(app)
    private val sessions = ConcurrentHashMap<String, PangduPhoneSession>()
    private val reservations = ConcurrentHashMap<String, String>()
    private val waitingFor = ConcurrentHashMap<String, String>()
    private val sessionCount = MutableStateFlow(0)
    private val _state = MutableStateFlow(PhoneRuntimeState())
    val state: StateFlow<PhoneRuntimeState> = _state.asStateFlow()
    val pairingDiscovery get() = services.shellControl.pairingDiscovery
    val recoveryConsent get() = services.recoverySettings.consent
    val rootState get() = services.shellManager.root.state
    val usbCommand: String get() = services.shellManager.usbScript.command()
    fun helperLifecycleRows(): List<String> = services.hub.lifecycleLog.recent()
    @Volatile private var started = false

    @Synchronized
    fun start(appAccess: AppAccessPolicy? = null) {
        appAccess?.let { services.eventAccess = it }
        services.quit.value = false
        if (started) return
        started = true
        services.shellManager.start()
        services.recovery.start()
        services.scope.launch {
            combine(services.shellControl.status, services.hub.shell, ScreenAccessibility.instance,
                services.shellManager.root.state, sessionCount) { status, shell, a11y, root, count ->
                PhoneRuntimeState(
                    status = when (status) {
                        BuiltinShellStatus.Running -> "running"
                        BuiltinShellStatus.Connecting -> "connecting"
                        BuiltinShellStatus.NotPaired -> "not_paired"
                        BuiltinShellStatus.WirelessDebuggingOff -> "wireless_debugging_off"
                        is BuiltinShellStatus.Failed -> "failed"
                    },
                    helperConnected = shell != null,
                    accessibilityConnected = a11y != null,
                    paired = services.shellControl.paired,
                    rootAvailable = root.suPresent,
                    rootStartSelected = root.startRequested,
                    activeSessions = count,
                    detail = (status as? BuiltinShellStatus.Failed)?.reason?.toString(),
                )
            }.combine(services.hub.helperExited) { state, exited ->
                state.copy(helperExited = exited)
            }.collect { _state.value = it }
        }
        services.scope.launch(Dispatchers.IO) {
            services.hub.shell.collect { shell ->
                if (shell != null) clipboardLock.run {
                    lock()
                    try { clipboardRecovery.restore(shell) } finally { unlock() }
                }
            }
        }
        val sender = RestoreWishSender<IMikaShell> { shell, wish ->
            runCatching { shell.setRestoreWish(wish.flags) }.isSuccess
        }
        services.scope.launch(Dispatchers.IO) {
            combine(services.hub.shell, services.recoverySettings.consent,
                services.recovery.accessibility, services.quit) { shell, consent, a11y, quit ->
                // Recovery is opt-in; merely opening a task never grants persistence privileges.
                val restore = !quit && consent.isApplied(RecoveryCapability.RestoreAfterReboot)
                shell to RestoreWish(restore, restore && a11y.enabled && consent.wants(RecoveryCapability.Accessibility))
            }.collect { (shell, wish) -> sender.update(shell, wish) }
        }
    }

    fun startPairingDiscovery() { start(); services.shellControl.startDiscovery() }
    fun stopPairingDiscovery() = services.shellControl.stopDiscovery()
    suspend fun pair(port: Int?, code: String) {
        require(port == null || port in 1..65535) { "配对端口无效" }
        require(code.length == 6 && code.all(Char::isDigit)) { "请输入系统显示的六位配对码" }
        start()
        services.shellControl.startPairing(code, port)
    }
    suspend fun connectWithPort(port: Int) {
        require(port in 1..65535) { "连接端口无效" }
        start()
        services.shellManager.connectWithPort(port)
    }
    suspend fun retry() { start(); services.shellControl.retry() }
    fun refreshSetup() { services.shellManager.usbScript.refresh(); services.shellManager.root.refresh() }
    /** Call only from the explicit existing-root setup button. This does not root the phone. */
    fun requestRootStart() { start(); services.shellManager.root.requestStart() }
    fun disableRootStart() = services.shellManager.root.turnOffStart()
    suspend fun setRecovery(capability: RecoveryCapability, on: Boolean): PermissionResult {
        start()
        return services.recovery.permissions.set(capability, on)
    }

    suspend fun forget() {
        services.quit.value = true
        sessions.values.toList().forEach { it.closeAndJoin() }
        services.recovery.unpair()
    }

    /** Revokes task gates immediately; caller can await [PangduPhoneSession.closeAndJoin] for cleanup. */
    fun stopAll() { sessions.values.toList().forEach { it.close() } }

    suspend fun openSession(taskId: String, appAccess: AppAccessPolicy, gate: PhoneActionGate): PangduPhoneSession {
        require(taskId.isNotBlank())
        gate.check(PhoneOperation.READ, null, listOf("openSession"))
        require(appAccess.current().available) { "手机控制已关闭" }
        start()
        check(!sessions.containsKey(taskId)) { "同一任务已有手机执行会话" }
        val binding = services.sharedShell.acquire()
        try {
            val shell = withTimeout(20_000) { binding.shell.first { it != null }!! }
            val a11y = ScreenAccessibility.instance.value ?: error("请先开启胖嘟无障碍服务")
            return PangduPhoneSession(app, taskId, this, shell, a11y, appAccess, gate).also { session ->
                check(sessions.putIfAbsent(taskId, session) == null) { "同一任务已有手机执行会话" }
                sessionCount.value = sessions.size
                session.watchConnection()
            }
        } catch (e: Throwable) {
            services.sharedShell.release()
            throw e
        }
    }

    internal fun released(session: PangduPhoneSession) {
        sessions.remove(session.taskId, session)
        reservations.entries.removeAll { it.value == session.taskId }
        waitingFor.remove(session.taskId)
        sessionCount.value = sessions.size
        services.sharedShell.release()
    }

    private fun key(pkg: String, user: Int?) = "$pkg@${user ?: (android.os.Process.myUid() / 100_000)}"
    internal fun reserve(taskId: String, pkg: String, user: Int?): Boolean {
        val owner = reservations.putIfAbsent(key(pkg, user), taskId)
        return owner == null || owner == taskId
    }
    internal fun appFree(taskId: String, pkg: String, user: Int?) =
        reservations[key(pkg, user)].let { it == null || it == taskId }
    internal fun unreserve(taskId: String, pkg: String, user: Int?) {
        reservations.remove(key(pkg, user), taskId)
    }
    internal fun beginWait(taskId: String, pkg: String, user: Int?): Boolean {
        val owner = reservations[key(pkg, user)] ?: return true
        waitingFor[taskId] = owner
        var next: String? = owner
        val visited = mutableSetOf<String>()
        while (next != null && visited.add(next)) {
            if (next == taskId) { waitingFor.remove(taskId); return false }
            next = waitingFor[next]
        }
        return true
    }
    internal fun endWait(taskId: String) { waitingFor.remove(taskId) }

    companion object {
        @Volatile private var instance: PangduPhoneController? = null
        fun get(context: Context): PangduPhoneController = instance ?: synchronized(this) {
            instance ?: PangduPhoneController(context).also { instance = it }
        }
        val DENY_ALL = AppAccessPolicy { AppAccessState(available = false) }
    }
}
