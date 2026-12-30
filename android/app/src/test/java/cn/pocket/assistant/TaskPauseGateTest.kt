package cn.pocket.assistant

import cn.pocket.assistant.tasks.TaskPauseGate
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TaskPauseGateTest {
    @Test fun immediateWaiterSeesRunningStateBeforeResuming() = runBlocking {
        val gate = TaskPauseGate()
        var pauseRequested = true
        gate.pause()
        val observed = async(Dispatchers.Unconfined) {
            gate.awaitReady()
            pauseRequested
        }
        assertFalse(observed.isCompleted)
        gate.resume { pauseRequested = false }
        assertFalse("Immediate waiter saw a stale pause flag", observed.await())
    }
    @Test fun pendingActionsWaitAndResumeRequiresFreshObservation() = runTest {
        val gate = TaskPauseGate(); gate.pause()
        val boundary = async { gate.awaitReady() }
        runCurrent(); assertFalse(boundary.isCompleted)
        gate.resume(); assertTrue(boundary.await()); assertFalse(gate.awaitReady())
    }
    @Test fun quickPauseResumeStillInvalidatesPreparedActions() = runTest {
        val gate = TaskPauseGate(); gate.pause(); gate.resume(); assertTrue(gate.awaitReady())
    }
    @Test fun stoppingCanCancelAPausedTask() = runTest {
        val gate = TaskPauseGate(); gate.pause()
        val boundary = async { gate.awaitReady() }; runCurrent()
        boundary.cancel(); boundary.join(); assertTrue(boundary.isCancelled)
    }
}
