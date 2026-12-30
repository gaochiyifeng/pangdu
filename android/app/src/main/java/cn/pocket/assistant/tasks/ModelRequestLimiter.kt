package cn.pocket.assistant.tasks

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** A shared bound for parent, summary and worker calls; UI and tool waits do not occupy these permits. */
object ModelRequestLimiter {
    private val permits = Semaphore(4)
    suspend fun <T> run(block: suspend () -> T): T = permits.withPermit { block() }
}
