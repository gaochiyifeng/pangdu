package cn.pocket.assistant.tasks

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Pauses at safe boundaries. In-flight device operations finish and are recorded once. */
class TaskPauseGate {
    private val requested = MutableStateFlow(false)
    private var generation = 0L
    private var observedGeneration = 0L
    val isRequested get() = requested.value
    fun pause() { if (!requested.value) { generation++; requested.value = true } }
    /** StateFlow can resume a Main.immediate waiter inline, before this method returns. */
    fun resume(publishRunning: () -> Unit = {}) {
        publishRunning()
        requested.value = false
    }
    /** True also covers a rapid pause/resume, so stale planned UI actions are discarded. */
    suspend fun awaitReady(onWaiting: () -> Unit = {}): Boolean {
        if (requested.value) { onWaiting(); requested.first { !it } }
        return (observedGeneration != generation).also { observedGeneration = generation }
    }
}
