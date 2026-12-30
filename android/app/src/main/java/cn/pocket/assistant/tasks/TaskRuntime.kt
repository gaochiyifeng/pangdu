package cn.pocket.assistant.tasks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cn.pocket.assistant.context.ContextBudgetPlan
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex

/** Mutable execution state is owned by one task; UI selection never owns the running coroutine. */
class TaskRuntime(
    val id: String,
    val conversationId: String,
    val connectionId: String,
    val modelName: String,
    val control: Boolean,
    val voiceSessionId: String? = null,
    val remoteOwner: String? = null,
    val serviceHosted: Boolean = true
) {
    internal var job: Job? = null
    internal val pauseGate = TaskPauseGate()
    internal var ownsControl by mutableStateOf(false)
    internal var controlStarted = false
    internal var waitingControl by mutableStateOf(false)
    internal var pauseVersion = 0L
    internal var pauseStartedAt: Long? = null
    internal var pausedDurationMillis = 0L
    var active by mutableStateOf(true); internal set
    var state by mutableStateOf("running"); internal set
    var status by mutableStateOf("等待模型回复…"); internal set
    var events by mutableStateOf(emptyList<String>()); internal set
    var pauseRequested by mutableStateOf(false); internal set
    var paused by mutableStateOf(false); internal set
    var contextPlan by mutableStateOf<ContextBudgetPlan?>(null); internal set
    var contextTokens by mutableStateOf(0); internal set
}

/** One UI/device executor currently owns one authorization registry, snapshot and virtual display. */
internal class TaskControlLease {
    private val mutex = Mutex()
    @Volatile private var holder: String? = null
    suspend fun acquire(taskId: String) { mutex.lock(taskId); holder = taskId }
    fun owns(taskId: String) = holder == taskId
    fun release(taskId: String): Boolean {
        if (holder != taskId) return false
        holder = null; mutex.unlock(taskId); return true
    }
}

/** Admission is deterministic and separately testable; existing conversations remain readable. */
internal object TaskAdmission {
    const val MAX_ACTIVE = 4
    fun rejection(conversationBusy: Boolean, activeCount: Int): String? = when {
        conversationBusy -> "这条会话已有任务运行，请先停止或等待完成；可以新建或切换到其他会话。"
        activeCount >= MAX_ACTIVE -> "已有 $MAX_ACTIVE 个任务运行或等待资源，请等待其中一个结束后再发送。"
        else -> null
    }
}
