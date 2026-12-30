package cn.pocket.assistant.mika

import com.wangzan101.mika.cap.phone.a11y.AndroidScreen
import com.wangzan101.mika.core.uistate.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A live boundary around EVERY ScreenPort entry, including each subcall of a composite script. */
internal class LiveScreenPort(private val session: PangduPhoneSession, private val target: AndroidScreen) : ScreenPort {
    override val appAccess get() = session.access
    // Session cleanup deliberately releases its display rather than moving tasks onto the main screen.
    override val afterTask: AfterTaskMarks? get() = null

    private suspend fun <T> call(operation: PhoneOperation, name: String, vararg args: Any?,
        packageName: String? = null, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val arguments = listOf(name) + args
        val record = PhoneCall(operation, arguments, currentCoroutineContext()[Job])
        return withContext(session.callContext.asContextElement(record)) {
            session.checkpoint(operation, packageName ?: session.currentPackage(), arguments)
            // Includes permission/system overlays; unknown ownership is handled by the host policy.
            if (name !in setOf("openApp", "openAppCopy", "openLink", "listApps", "otherProfiles", "appCopies")) {
                target.accessPackages().forEach { pkg ->
                    appAccess.current().denial(pkg)?.let { throw it }
                    session.checkpoint(operation, pkg, arguments)
                }
            }
            block().also {
                currentCoroutineContext().ensureActive()
                // Do not release observations captured during a permission revocation.
                session.checkpoint(operation, packageName ?: session.currentPackage(), arguments)
            }
        }
    }

    override suspend fun checkAppAccess() = call(PhoneOperation.READ, "checkAppAccess") { target.accessPackages().forEach {
        appAccess.current().denial(it)?.let { denied -> throw denied }
        session.checkpoint(PhoneOperation.READ, it, listOf("checkAppAccess"))
    } }
    override suspend fun snapshot() = call(PhoneOperation.READ, "snapshot") { target.snapshot() }
    override suspend fun peek() = call(PhoneOperation.READ, "peek") { target.peek() }
    override suspend fun screenshotPng() = call(PhoneOperation.READ, "screenshotPng") { target.screenshotPng() }
    override suspend fun readVisibleText() = call(PhoneOperation.READ, "readVisibleText") { target.readVisibleText() }
    override suspend fun tapRef(ref: String, snapshotId: String) = call(PhoneOperation.ACT, "tapRef", ref, snapshotId) { target.tapRef(ref, snapshotId) }
    override suspend fun tapXY(x: Int, y: Int) = call(PhoneOperation.ACT, "tapXY", x, y) { target.tapXY(x, y) }
    override suspend fun doubleTapRef(ref: String, snapshotId: String) = call(PhoneOperation.ACT, "doubleTapRef", ref, snapshotId) { target.doubleTapRef(ref, snapshotId) }
    override suspend fun doubleTapXY(x: Int, y: Int) = call(PhoneOperation.ACT, "doubleTapXY", x, y) { target.doubleTapXY(x, y) }
    override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = call(PhoneOperation.WRITE, "typeText", ref, snapshotId, text) { target.typeText(ref, snapshotId, text) }
    override suspend fun clearText(ref: String?, snapshotId: String?) = call(PhoneOperation.WRITE, "clearText", ref, snapshotId) { target.clearText(ref, snapshotId) }
    override suspend fun typeAt(x: Int, y: Int, text: String) = call(PhoneOperation.WRITE, "typeAt", x, y, text) { target.typeAt(x, y, text) }
    override suspend fun clearAt(x: Int, y: Int) = call(PhoneOperation.WRITE, "clearAt", x, y) { target.clearAt(x, y) }
    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = call(PhoneOperation.ACT, "scroll", ref, snapshotId, down) { target.scroll(ref, snapshotId, down) }
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = call(PhoneOperation.ACT, "swipe", x1, y1, x2, y2, durationMs) { target.swipe(x1, y1, x2, y2, durationMs) }
    override suspend fun idleScroll(fraction: Double) = call(PhoneOperation.ACT, "idleScroll", fraction) { target.idleScroll(fraction) }
    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long) = call(PhoneOperation.ACT, "gesture", paths, durationMs) { target.gesture(paths, durationMs) }
    override suspend fun back() = call(PhoneOperation.ACT, "back") { target.back() }
    override suspend fun pressKey(keyCode: Int) = call(PhoneOperation.ACT, "pressKey", keyCode) { target.pressKey(keyCode) }
    override suspend fun openApp(packageName: String, cold: Boolean) = call(PhoneOperation.LAUNCH, "openApp", packageName, cold, packageName = packageName) { target.openApp(packageName, cold) }
    override suspend fun openAppCopy(packageName: String, userId: Int, cold: Boolean) = call(PhoneOperation.LAUNCH, "openAppCopy", packageName, userId, cold, packageName = packageName) { target.openAppCopy(packageName, userId, cold) }
    override suspend fun awaitAppFree(packageName: String, userId: Int?, timeoutMs: Long) = call(PhoneOperation.LAUNCH, "awaitAppFree", packageName, userId, timeoutMs, packageName = packageName) { target.awaitAppFree(packageName, userId, timeoutMs) }
    override suspend fun openLink(action: String?, uri: String?, packageName: String?) = call(PhoneOperation.LAUNCH, "openLink", action, uri, packageName, packageName = packageName) { target.openLink(action, uri, packageName) }
    override suspend fun shareText(packageName: String, text: String) = call(PhoneOperation.WRITE, "shareText", packageName, text, packageName = packageName) { target.shareText(packageName, text) }
    override suspend fun systemAction(action: SystemAction) = call(PhoneOperation.SYSTEM, "systemAction", action) { target.systemAction(action) }
    override suspend fun setWheel(ref: String, snapshotId: String, value: String) = call(PhoneOperation.WRITE, "setWheel", ref, snapshotId, value) { target.setWheel(ref, snapshotId, value) }
    override suspend fun waitStable(timeoutMs: Long) = call(PhoneOperation.READ, "waitStable", timeoutMs) { target.waitStable(timeoutMs) }
    override suspend fun awaitChange(timeoutMs: Long) = call(PhoneOperation.READ, "awaitChange", timeoutMs) { target.awaitChange(timeoutMs) }
    override suspend fun waitFor(condition: String, value: String?, timeoutMs: Long) = call(PhoneOperation.READ, "waitFor", condition, value, timeoutMs) { target.waitFor(condition, value, timeoutMs) }
    override suspend fun nextEvent(kind: String, packageName: String?, timeoutMs: Long) = call(PhoneOperation.READ, "nextEvent", kind, packageName, timeoutMs, packageName = packageName) {
        target.nextEvent(kind, packageName, timeoutMs)?.also { session.checkpoint(PhoneOperation.READ, it.packageName, listOf("nextEvent", kind)) }
    }
    override suspend fun watchEvents(kind: String, packageName: String?, durationMs: Long, maxEvents: Int) = call(PhoneOperation.READ, "watchEvents", kind, packageName, durationMs, maxEvents, packageName = packageName) {
        target.watchEvents(kind, packageName, durationMs, maxEvents).onEach { session.checkpoint(PhoneOperation.READ, it.packageName, listOf("watchEvents", kind)) }
    }
    override suspend fun systemCommand(command: String) = call(PhoneOperation.SYSTEM, "systemCommand", command) { target.systemCommand(command) }
    override suspend fun listApps() = call(PhoneOperation.READ, "listApps") {
        target.listApps().filter { (pkg, _) -> canReadApp(pkg) }
    }
    override suspend fun otherProfiles() = call(PhoneOperation.READ, "otherProfiles") {
        target.otherProfiles().filterKeys(::canReadApp)
    }
    override suspend fun appCopies() = call(PhoneOperation.READ, "appCopies") {
        target.appCopies().filter { canReadApp(it.packageName) }
    }
    override suspend fun checkScreen() = call(PhoneOperation.READ, "checkScreen") { target.checkScreen() }
    override suspend fun isProtected() = call(PhoneOperation.READ, "isProtected") { target.isProtected() }
    override suspend fun frameGrid() = call(PhoneOperation.READ, "frameGrid") { target.frameGrid() }

    private fun canReadApp(pkg: String): Boolean = appAccess.current().denial(pkg) == null && runCatching {
        session.checkpoint(PhoneOperation.READ, pkg, listOf("listApps"))
    }.isSuccess
}
