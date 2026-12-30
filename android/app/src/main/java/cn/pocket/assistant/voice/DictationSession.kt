package cn.pocket.assistant.voice

/** Identity of the editable conversation, never a request to send or execute text. */
data class DictationTarget(val conversation: String?, val connection: String?, val model: String?, val control: Boolean)
data class DictationTicket(val generation: Long, val target: DictationTarget)

class DictationSession {
    private var generation = 0L
    private var active: DictationTicket? = null
    fun begin(target: DictationTarget): DictationTicket = DictationTicket(++generation, target).also { active = it }
    fun current(ticket: DictationTicket, target: DictationTarget) = active == ticket && ticket.target == target
    fun take(ticket: DictationTicket, target: DictationTarget, text: String): String? {
        if (!current(ticket, target)) return null
        active = null
        return text.trim().takeIf { it.isNotEmpty() && it.length <= 12000 }
    }
    fun cancel() { active = null }
    companion object {
        fun append(draft: String, text: String): String {
            val value = text.trim()
            if (value.isEmpty()) return draft
            return draft + (if (draft.isEmpty() || draft.last().isWhitespace()) "" else "\n") + value
        }
    }
}

enum class DictationPhase { IDLE, PERMISSION, LISTENING, PROCESSING }
data class DictationUiState(val phase: DictationPhase = DictationPhase.IDLE, val requestId: Long = 0, val partial: String = "") {
    val active get() = phase != DictationPhase.IDLE
}

interface DictationRecognizer {
    interface Listener {
        fun ready()
        fun partial(text: String)
        fun processing()
        fun result(text: String)
        fun error(message: String)
    }
    fun available(): Boolean
    fun start(listener: Listener)
    fun finish()
    fun cancel()
}

/** Main-thread ownership fence shared with the app's existing Call / wake entry points. */
object ChatDictationAudio {
    private var owner: Any? = null
    private var cancelOwner: (() -> Unit)? = null
    fun acquire(value: Any, cancel: () -> Unit) {
        if (owner !== value) cancelActive()
        owner = value; cancelOwner = cancel
    }
    fun release(value: Any) { if (owner === value) { owner = null; cancelOwner = null } }
    fun cancelActive() {
        val cancel = cancelOwner
        owner = null; cancelOwner = null
        cancel?.invoke()
    }
}

/** Receives recognizer callbacks but can only append an editable draft, never send a message. */
class DictationController(
    private val recognizer: DictationRecognizer,
    private val target: () -> DictationTarget,
    private val blocked: () -> String?,
    private val append: (DictationTarget, String) -> Boolean,
    private val notice: (String) -> Unit,
    private val changed: (DictationUiState) -> Unit
) {
    private val session = DictationSession()
    private var ticket: DictationTicket? = null
    private var disposed = false
    var state = DictationUiState(); private set
    private fun update(value: DictationUiState) { state = value; changed(value) }
    private fun current(value: DictationTicket) = !disposed && session.current(value, target())

    /** True asks the UI to request permission; a later result is tied to this exact ticket. */
    fun start(permissionGranted: Boolean): Boolean {
        if (disposed || state.active) return false
        blocked()?.let { notice(it); return false }
        if (!runCatching { recognizer.available() }.getOrDefault(false)) {
            notice("当前手机没有可用的系统语音识别服务，请启用系统语音输入或继续打字；草稿未改变。")
            return false
        }
        val next = session.begin(target()); ticket = next
        ChatDictationAudio.acquire(this) { cancel() }
        if (!permissionGranted) {
            update(DictationUiState(DictationPhase.PERMISSION, next.generation))
            return true
        }
        listen(next)
        return false
    }

    fun permissionResult(requestId: Long, granted: Boolean) {
        val activeTicket = ticket ?: return
        if (activeTicket.generation != requestId) return
        if (state.phase != DictationPhase.PERMISSION || !current(activeTicket)) { cancel(); return }
        if (!granted) { cancel(); notice("麦克风未授权，可以继续编辑原草稿。") }
        else listen(activeTicket)
    }

    private fun listen(value: DictationTicket) {
        if (!current(value)) { cancel(); return }
        blocked()?.let { cancel(); notice(it); return }
        update(DictationUiState(DictationPhase.LISTENING, value.generation))
        try {
            recognizer.start(object : DictationRecognizer.Listener {
                override fun ready() { if (current(value) && state.phase == DictationPhase.LISTENING) update(state.copy(partial = "")) }
                override fun partial(text: String) {
                    if (current(value) && state.phase == DictationPhase.LISTENING) update(state.copy(partial = text.take(200)))
                }
                override fun processing() { if (current(value)) update(state.copy(phase = DictationPhase.PROCESSING)) }
                override fun result(text: String) {
                    if (!current(value)) return
                    val recognized = session.take(value, target(), text)
                    cancel()
                    if (recognized == null) notice("没有识别到可用文字，原草稿未改变。")
                    else if (append(value.target, recognized)) notice("语音已加入草稿，可编辑后点击发送。")
                }
                override fun error(message: String) { if (current(value)) { cancel(); notice(message) } }
            })
        } catch (_: SecurityException) { cancel(); notice("麦克风未授权，可以继续编辑原草稿。") }
        catch (_: Exception) { cancel(); notice("系统语音暂时无法启动，请检查语音服务或麦克风占用；草稿未改变。") }
    }

    fun finish() {
        val activeTicket = ticket ?: return
        if (!current(activeTicket)) { cancel(); return }
        if (state.phase != DictationPhase.LISTENING) return
        update(state.copy(phase = DictationPhase.PROCESSING))
        try { recognizer.finish() }
        catch (_: Exception) { cancel(); notice("语音转写未完成，原草稿未改变，请重试。") }
    }

    fun cancel(showNotice: Boolean = false) {
        val wasActive = state.active
        session.cancel(); ticket = null
        update(DictationUiState())
        ChatDictationAudio.release(this)
        runCatching { recognizer.cancel() }
        if (showNotice && wasActive) notice("已取消语音输入，原草稿未改变。")
    }

    fun checkTarget() { ticket?.let { if (!current(it)) cancel() } }
    fun timeout() { if (state.active) { cancel(); notice("语音识别等待超时，原草稿未改变，请重试。") } }
    fun dispose() { disposed = true; cancel() }
}
