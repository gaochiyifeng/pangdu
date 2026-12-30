package cn.pocket.assistant.mika

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.view.Display
import com.wangzan101.mika.cap.phone.a11y.AndroidScreen
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.display.AgentDisplay
import com.wangzan101.mika.cap.phone.display.LazyDisplay
import com.wangzan101.mika.core.access.AppAccessPolicy
import com.wangzan101.mika.core.uistate.AppWait
import com.wangzan101.mika.core.uistate.ScreenPort
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal data class PhoneCall(val operation: PhoneOperation, val arguments: List<Any?>, val job: Job?)

/** A task owns one display. Closing it never releases another task's display. */
class PangduPhoneSession internal constructor(
    context: Context,
    val taskId: String,
    private val controller: PangduPhoneController,
    private val rawShell: IMikaShell,
    a11y: ScreenAccessibility,
    internal val access: AppAccessPolicy,
    private val hostGate: PhoneActionGate,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val displayId = AtomicInteger(Display.INVALID_DISPLAY)
    private val lifecycleLock = Any()
    @Volatile private var ownedDisplay: AgentDisplay? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val finished = CompletableDeferred<Unit>()
    private val _frames = MutableStateFlow<Bitmap?>(null)
    val frames: StateFlow<Bitmap?> = _frames.asStateFlow()
    val isClosed: Boolean get() = closed.get()
    internal val callContext = ThreadLocal<PhoneCall?>()
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val metrics = context.resources.displayMetrics
    private val width = metrics.widthPixels.coerceIn(320, 1440)
    private val height = (width.toLong() * metrics.heightPixels / metrics.widthPixels.coerceAtLeast(1)).toInt().coerceIn(480, 3200)

    private val guardedShell: IMikaShell = Proxy.newProxyInstance(IMikaShell::class.java.classLoader,
        arrayOf(IMikaShell::class.java)) { _, method, args ->
        if (method.name == "toString") return@newProxyInstance "PangduTaskShell($taskId)"
        if (method.name == "hashCode") return@newProxyInstance System.identityHashCode(this)
        if (method.name == "equals") return@newProxyInstance false
        val values = args?.toList().orEmpty()
        checkShell(method.name, values)
        try {
            method.invoke(rawShell, *(args ?: emptyArray())).also { result ->
                if (method.name == "createDisplay" && result is Int && result >= 0) displayId.set(result)
            }
        } catch (e: InvocationTargetException) { throw e.targetException }
    } as IMikaShell

    private val display = LazyDisplay(width, height) {
        withContext(Dispatchers.IO) {
            synchronized(lifecycleLock) {
                checkpoint(PhoneOperation.LAUNCH, null, listOf("createDisplay"))
                val made = AgentDisplay(guardedShell, width, height, metrics.densityDpi, displayManager)
                ownedDisplay = made
                if (closed.get()) {
                    // Release through the raw binder: revocation must not prevent cleanup.
                    runCatching { rawShell.releaseDisplay(made.displayId) }
                    made.release()
                    throw CancellationException("手机任务已停止")
                }
                scope.launch { made.frames.collect { frame ->
                    _frames.value = if (!closed.get() && runCatching {
                        checkpoint(PhoneOperation.READ, currentPackage(), listOf("previewFrame"))
                    }.isSuccess) frame else null
                } }
                made
            }
        }
    }

    private val delegate = AndroidScreen(
        a11y, guardedShell, display,
        clipHeld = { held -> if (!held) controller.clipboardRecovery.clear() },
        clipLock = controller.clipboardLock,
        checkOtherTasks = true,
        reserve = { controller.reserve(taskId, it, null) },
        reserveCopy = { pkg, user -> controller.reserve(taskId, pkg, user) },
        clipSaved = controller.clipboardRecovery::save,
        handedOver = { closed.get() },
        appAccess = access,
        beforeOpen = { pkg, _ -> checkpoint(PhoneOperation.LAUNCH, pkg, listOf("beforeOpen", pkg)) },
        notOpened = { pkg, user -> controller.unreserve(taskId, pkg, user) },
        appFree = { pkg, user -> controller.appFree(taskId, pkg, user) },
        awaitApp = { pkg, user, timeout, free ->
            if (!controller.beginWait(taskId, pkg, user)) AppWait.WouldDeadlock
            else try {
                if (withTimeoutOrNull(timeout.coerceIn(0, 60_000)) {
                    while (!free()) {
                        checkpoint(PhoneOperation.LAUNCH, pkg, listOf("awaitAppFree", pkg))
                        delay(100)
                    }
                    true
                } == true) AppWait.Free else AppWait.TimedOut
            } finally { controller.endWait(taskId) }
        },
        beforeMutation = { pkg, action -> checkpoint(callContext.get()?.operation ?: PhoneOperation.ACT,
            pkg ?: currentPackage(), (callContext.get()?.arguments ?: emptyList()) + action) },
        beforeMainScreenRead = { checkpoint(PhoneOperation.FOREGROUND, null, listOf("readMainScreen")) },
    )
    val screen: ScreenPort = LiveScreenPort(this, delegate)

    internal fun currentPackage(): String? = displayId.get().takeIf { it > Display.DEFAULT_DISPLAY }?.let { id ->
        runCatching { rawShell.topTaskId(id).takeIf { it >= 0 }?.let(rawShell::packageOfTask) }.getOrNull()
    }

    internal fun checkpoint(operation: PhoneOperation, pkg: String?, args: List<Any?>) {
        if (closed.get()) throw CancellationException("手机任务已停止")
        if (controller.services.hub.shell.value !== rawShell) throw CancellationException("手机助手连接已变化，请重新执行任务")
        callContext.get()?.job?.ensureActive()
        if (pkg == null && operation in setOf(PhoneOperation.ACT, PhoneOperation.WRITE))
            throw SecurityException("无法核实当前应用，不执行输入操作")
        val state = access.current()
        if (!state.available || (pkg != null && state.denial(pkg) != null)) throw SecurityException("应用授权已撤回")
        hostGate.check(operation, pkg, args)
    }

    private fun checkShell(name: String, values: List<Any?>) {
        // Cleanup returns user state, including after stop/revocation; it cannot create an action.
        if (name == "restoreClip") return
        if (name == "releaseDisplay") {
            require(values.firstOrNull() == displayId.get()) { "不能释放其他任务的屏幕" }
            return
        }
        val args = listOf(name) + values
        val forbidden = setOf("destroy", "releaseAll", "runCommand", "wakeDevice", "dismissDeviceKeyguard",
            "enterDeviceCredential", "revealDeviceCredential", "setRestoreWish", "openDevtoolsSocket", "finishDisplay")
        if (name in forbidden) throw SecurityException("当前手机任务不允许该系统操作")
        val perDisplay = setOf("startApp", "restartApp", "topTaskId", "injectKey", "injectTap", "startView",
            "runSystemCommand", "topActivity", "injectCtrlKey", "startShare", "injectStroke", "startSystemAction",
            "startAppInUser", "injectAsciiText")
        if (name in perDisplay) require(values.firstOrNull() == displayId.get() && displayId.get() > 0) {
            "操作不属于当前任务的独立屏幕"
        }
        if (name == "moveTask") {
            val task = values[0] as Int
            val target = values[1] as Int
            require(target == displayId.get() && target > 0) { "不允许把后台任务移到主屏" }
            if (rawShell.displayOfTask(task) == Display.DEFAULT_DISPLAY)
                checkpoint(PhoneOperation.FOREGROUND, rawShell.packageOfTask(task), args)
        }
        val pkg = when (name) {
            "startApp", "restartApp", "startAppInUser", "startShare" -> values.getOrNull(1) as? String
            "startView" -> (values.getOrNull(3) as? String) ?: resolveIntentPackage(values)
            "startSystemAction" -> (values.getOrNull(1) as? Intent)?.let { intent ->
                intent.component?.packageName ?: intent.`package` ?: intent.resolveActivity(context.packageManager)?.packageName
            }
            "injectAsciiText" -> values.getOrNull(2) as? String
            "setAudioMuted", "setAudioMode", "setAudioMutedInUser", "setAudioModeInUser" -> values.firstOrNull() as? String
            "moveTask" -> rawShell.packageOfTask(values[0] as Int)
            else -> currentPackage()
        }
        val operation = when (name) {
            "createDisplay", "startApp", "restartApp", "startAppInUser", "startView", "moveTask" -> PhoneOperation.LAUNCH
            "setClipText", "injectAsciiText", "injectCtrlKey", "startShare" -> PhoneOperation.WRITE
            "injectKey", "injectTap", "injectStroke" -> callContext.get()?.operation ?: PhoneOperation.ACT
            "runSystemCommand", "startSystemAction", "setAudioMuted", "setAudioMode", "setAudioMutedInUser", "setAudioModeInUser" -> PhoneOperation.SYSTEM
            else -> PhoneOperation.READ
        }
        if (name in setOf("startView", "startSystemAction") && pkg.isNullOrBlank())
            throw SecurityException("无法确定接收应用，请指定已授权的应用")
        checkpoint(operation, pkg, args)
    }

    private val context = context.applicationContext
    internal fun watchConnection() {
        scope.launch {
            controller.services.hub.shell.collect { current ->
                // Never replay a stale task against a replacement helper/display.
                if (current !== rawShell) close()
            }
        }
    }
    private fun resolveIntentPackage(values: List<Any?>): String? = runCatching {
        val action = values.getOrNull(1) as? String
        val uri = values.getOrNull(2) as? String
        val intent = Intent(action ?: Intent.ACTION_VIEW).apply { uri?.let { data = android.net.Uri.parse(it) } }
        intent.resolveActivity(context.packageManager)?.packageName
    }.getOrNull()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        _frames.value = null
        scope.launch {
            try {
                synchronized(lifecycleLock) {
                    ownedDisplay?.release()
                    ownedDisplay = null
                    // Covers creation/close races before LazyDisplay publishes its value.
                    displayId.getAndSet(Display.INVALID_DISPLAY).takeIf { it > 0 }?.let { id ->
                        runCatching { rawShell.releaseDisplay(id) }
                    }
                }
                controller.clipboardLock.lock()
                try { controller.clipboardRecovery.restore(rawShell) } finally { controller.clipboardLock.unlock() }
            } finally {
                controller.released(this@PangduPhoneSession)
                finished.complete(Unit)
                scope.cancel()
            }
        }
    }
    suspend fun closeAndJoin() { close(); finished.await() }
}
