package cn.pocket.assistant.device

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses only our permission overlay on an already configured emulator; no target-app actions. */
@RunWith(AndroidJUnit4::class)
class PhoneApprovalQueueInstrumentedTest {
    private suspend fun service(): PhoneAccessibilityService = EmulatorAccessibilitySetup.requireService()
    private suspend fun waitForPrompt(service: PhoneAccessibilityService, expected: String) = withTimeout(5_000) {
        while (withContext(Dispatchers.Main) { service.pendingApprovalText } != expected) delay(20)
    }

    @Test fun laterRequestWaitsUntilTheFirstOwnerAnswersAndVoicePromptFollowsTheQueue() = runBlocking {
        val service = service()
        val previous = service.onApprovalPrompt
        val prompts = mutableListOf<String>()
        try {
            withContext(Dispatchers.Main) { service.onApprovalPrompt = { prompts += it } }
            val first = async { service.requestTaskApproval("fixture-first") }
            waitForPrompt(service, "fixture-first")
            val second = async { service.requestTaskApproval("fixture-second") }
            delay(120)
            withContext(Dispatchers.Main) {
                assertEquals("fixture-first", service.pendingApprovalText)
                assertEquals(listOf("fixture-first"), prompts)
                assertTrue(service.answerPendingApproval(true))
            }
            assertTrue(first.await())
            waitForPrompt(service, "fixture-second")
            withContext(Dispatchers.Main) {
                assertEquals(listOf("fixture-first", "fixture-second"), prompts)
                assertTrue(service.answerPendingApproval(false))
            }
            assertFalse(second.await())
            withContext(Dispatchers.Main) { assertNull(service.pendingApprovalText) }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { service.cancelPendingApproval(); service.onApprovalPrompt = previous }
        }
    }

    @Test fun cancellingAQueuedCallerDoesNotCancelTheCurrentDialog() = runBlocking {
        val service = service()
        val previous = service.onApprovalPrompt
        try {
            withContext(Dispatchers.Main) { service.onApprovalPrompt = {} }
            val first = async { service.requestTaskApproval("fixture-owner") }
            waitForPrompt(service, "fixture-owner")
            val queued = async { service.requestTaskApproval("fixture-cancelled-waiter") }
            delay(80)
            queued.cancelAndJoin()
            withContext(Dispatchers.Main) {
                assertEquals("fixture-owner", service.pendingApprovalText)
                assertTrue(service.answerPendingApproval(true))
            }
            assertTrue(first.await())
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { service.cancelPendingApproval(); service.onApprovalPrompt = previous }
        }
    }

    @Test fun cancellingTheOwnerReleasesTheQueueAndLateCleanupCannotDismissTheNextDialog() = runBlocking {
        val service = service()
        val previous = service.onApprovalPrompt
        try {
            withContext(Dispatchers.Main) { service.onApprovalPrompt = {} }
            val first = async { service.requestTaskApproval("fixture-cancelled-owner") }
            waitForPrompt(service, "fixture-cancelled-owner")
            val next = async { service.requestTaskApproval("fixture-next-owner") }
            delay(80)
            first.cancelAndJoin()
            waitForPrompt(service, "fixture-next-owner")
            delay(100)
            withContext(Dispatchers.Main) {
                assertEquals("fixture-next-owner", service.pendingApprovalText)
                assertTrue(service.answerPendingApproval(true))
            }
            assertTrue(next.await())
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { service.cancelPendingApproval(); service.onApprovalPrompt = previous }
        }
    }

    @Test fun legacyEndCannotCancelMikaAndRevokesOnlyItsOwnQueuedRequest() = runBlocking {
        val service = service()
        val previous = service.onApprovalPrompt
        val prompts = mutableListOf<String>()
        try {
            withContext(Dispatchers.Main) { service.onApprovalPrompt = { prompts += it } }
            val mika = async { service.requestTaskApproval("fixture-mika-owner", owner = "mika-task-1") }
            waitForPrompt(service, "fixture-mika-owner")
            val legacy = async { service.requestTaskApproval("fixture-revoked-legacy") }
            delay(80)
            withContext(Dispatchers.Main) {
                service.cancelPendingApproval("legacy")
                assertEquals("fixture-mika-owner", service.pendingApprovalText)
                assertTrue(service.answerPendingApproval(true))
            }
            assertTrue(mika.await())
            assertFalse(legacy.await())
            withContext(Dispatchers.Main) {
                assertEquals(listOf("fixture-mika-owner"), prompts)
                assertNull(service.pendingApprovalText)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { service.cancelPendingApproval(); service.onApprovalPrompt = previous }
        }
    }

    @Test fun cancellingActiveLegacyTransfersTheDialogToMikaWithoutCancellingMika() = runBlocking {
        val service = service()
        val previous = service.onApprovalPrompt
        try {
            withContext(Dispatchers.Main) { service.onApprovalPrompt = {} }
            val legacy = async { service.requestTaskApproval("fixture-legacy-owner") }
            waitForPrompt(service, "fixture-legacy-owner")
            val mika = async { service.requestTaskApproval("fixture-mika-successor", owner = "mika-task-2") }
            delay(80)
            withContext(Dispatchers.Main) { service.cancelPendingApproval("legacy") }
            assertFalse(legacy.await())
            waitForPrompt(service, "fixture-mika-successor")
            withContext(Dispatchers.Main) {
                service.cancelPendingApproval("legacy")
                assertEquals("fixture-mika-successor", service.pendingApprovalText)
                assertTrue(service.answerPendingApproval(true))
            }
            assertTrue(mika.await())
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { service.cancelPendingApproval(); service.onApprovalPrompt = previous }
        }
    }

    @Test fun unscopedLifecycleCancellationRevokesBothTheActiveAndQueuedOwners() = runBlocking {
        val service = service()
        val previous = service.onApprovalPrompt
        val prompts = mutableListOf<String>()
        try {
            withContext(Dispatchers.Main) { service.onApprovalPrompt = { prompts += it } }
            val first = async { service.requestTaskApproval("fixture-global-owner", owner = "mika-task-3") }
            waitForPrompt(service, "fixture-global-owner")
            val queued = async { service.requestTaskApproval("fixture-global-queued") }
            delay(80)
            withContext(Dispatchers.Main) { service.cancelPendingApproval() }
            assertFalse(first.await())
            assertFalse(queued.await())
            withContext(Dispatchers.Main) {
                assertEquals(listOf("fixture-global-owner"), prompts)
                assertNull(service.pendingApprovalText)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { service.cancelPendingApproval(); service.onApprovalPrompt = previous }
        }
    }

    @Test fun revokingMainScreenConsentDismissesOnlyTheAffectedActiveAndQueuedRequests() = runBlocking {
        val service = service()
        val previous = service.onApprovalPrompt
        val prompts = mutableListOf<String>()
        val foregroundAllowed = AtomicBoolean(true)
        try {
            withContext(Dispatchers.Main) { service.onApprovalPrompt = { prompts += it } }
            val active = async {
                service.requestTaskApproval("foreground-active", owner = "task-a", stillAllowed = foregroundAllowed::get)
            }
            waitForPrompt(service, "foreground-active")
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                service.requestTaskApproval("foreground-queued", owner = "task-b", stillAllowed = foregroundAllowed::get)
            }
            val background = async(start = CoroutineStart.UNDISPATCHED) {
                service.requestTaskApproval("isolated-screen", owner = "task-c")
            }
            withContext(Dispatchers.Main) {
                foregroundAllowed.set(false)
                service.cancelInvalidApprovals()
                foregroundAllowed.set(true)
            }
            waitForPrompt(service, "isolated-screen")
            withContext(Dispatchers.Main) {
                assertEquals(listOf("foreground-active", "isolated-screen"), prompts)
                assertTrue(service.answerPendingApproval(true))
            }
            assertFalse(active.await())
            assertFalse(queued.await())
            assertTrue(background.await())
        } finally {
            withContext(NonCancellable + Dispatchers.Main) { service.cancelPendingApproval(); service.onApprovalPrompt = previous }
        }
    }
}
