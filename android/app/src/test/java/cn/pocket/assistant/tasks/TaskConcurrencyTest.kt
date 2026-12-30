package cn.pocket.assistant.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class TaskConcurrencyTest {
    @Test fun admissionSeparatesConversationOverlapFromGlobalCapacity() {
        assertNull(TaskAdmission.rejection(false, 3))
        assertTrue(TaskAdmission.rejection(true, 1)!!.contains("这条会话"))
        assertTrue(TaskAdmission.rejection(false, 4)!!.contains("4 个任务"))
    }

    @Test fun cancelledWaiterCannotReleaseOrReplaceActiveOwner() = runTest {
        val lease = TaskControlLease()
        lease.acquire("first")
        var entered = false
        val waiter = launch { lease.acquire("cancelled"); entered = true }
        runCurrent()
        assertFalse(entered)
        waiter.cancelAndJoin()
        assertFalse(lease.release("cancelled"))
        assertTrue(lease.owns("first"))
        assertTrue(lease.release("first"))
        assertFalse(lease.release("first"))
    }

    @Test fun nextOwnerRunsOnlyAfterOwningTaskReleases() = runTest {
        val lease = TaskControlLease()
        val entered = CompletableDeferred<Unit>()
        lease.acquire("first")
        val waiter = launch { lease.acquire("second"); entered.complete(Unit) }
        runCurrent()
        assertFalse(entered.isCompleted)
        assertFalse(lease.release("unrelated"))
        runCurrent()
        assertFalse(entered.isCompleted)
        assertTrue(lease.release("first"))
        waiter.join()
        assertTrue(entered.isCompleted)
        assertTrue(lease.owns("second"))
        assertFalse(lease.release("first"))
        assertTrue(lease.release("second"))
    }
}
