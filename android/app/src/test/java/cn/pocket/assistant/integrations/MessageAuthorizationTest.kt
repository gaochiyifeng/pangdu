package cn.pocket.assistant.integrations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class MessageAuthorizationTest {
    private val target = MessageTarget("recipient-1", "connection-1", "a".repeat(64), "工作群", "chat_id", "oc_example", true)
    @Test fun grantsAndPendingReservationsSurviveRoundTrip() {
        val original = MessageAuthorization(listOf(target), listOf(MessageLedger("request-1", "b".repeat(64), "PENDING")))
        assertEquals(original, MessageAuthorizationCodec.decode(MessageAuthorizationCodec.encode(original)))
    }
    @Test fun userAndGroupIdentifiersCannotBeMixed() {
        assertThrows(IllegalArgumentException::class.java) { target.copy(receiveIdType = "open_id").validate() }
        assertThrows(IllegalStateException::class.java) { target.copy(receiveIdType = "email").validate() }
    }
    @Test fun duplicateGrantIdentifiersAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { MessageAuthorizationCodec.encode(MessageAuthorization(listOf(target, target))) }
    }
    @Test fun acceptedIsNotReadOrDelivered() {
        val result = MessageTools.result("ACCEPTED_BY_PLATFORM", "om_example", false)
        assertTrue(result.getBoolean("ok")); assertTrue(result.isNull("recipient_read"))
        assertTrue(result.getString("message").contains("不代表"))
    }
    @Test fun pendingAndUnknownNeverClaimSuccess() {
        for (state in listOf("PENDING", "UNKNOWN", "FAILED")) assertFalse(MessageTools.result(state, null, true).getBoolean("ok"))
    }
    @Test fun oldNullMessageIdCannotClaimAcceptanceOrBypassTheDuplicateBlock() {
        val existing = MessageLedger("request-1", "b".repeat(64), "ACCEPTED_BY_PLATFORM", "null")
        val decoded = MessageAuthorizationCodec.decode(MessageAuthorizationCodec.encode(MessageAuthorization(ledger = listOf(existing))))
        val blocked = MessageAuthorizationPolicy.replay(decoded.ledger, "request-2", existing.contentHash)
        assertEquals("UNKNOWN", blocked?.state)
        assertNull(blocked?.messageId)
    }
    @Test fun receiptWriteFailureStillReturnsAnUnknownOutcomeAndNeverResubmits() = runBlocking {
        var attempts = 0
        val result = MessageTools.submitReserved("request-1", {
            attempts++
            IntegrationSendReceipt(IntegrationDeliveryState.ACCEPTED_BY_PLATFORM, "om_message")
        }) { throw IOException("sensitive-storage-diagnostic") }
        assertEquals(1, attempts)
        assertFalse(result.getBoolean("ok"))
        assertFalse(result.getBoolean("receipt_saved"))
        assertEquals("UNKNOWN", result.getString("state"))
        assertEquals("request-1", result.getString("request_id"))
        assertFalse(result.toString().contains("sensitive-storage-diagnostic"))
    }
    @Test fun onlyExplicitRejectionReleasesTheUnknownSendBlock() = runBlocking {
        var saved: IntegrationSendReceipt? = null
        val uncertain = MessageTools.submitReserved("request-1", { throw IOException("disconnect") }) { saved = it }
        assertEquals("UNKNOWN", uncertain.getString("state"))
        assertEquals(IntegrationDeliveryState.UNKNOWN, saved?.state)
        val failed = MessageTools.submitReserved("request-2", { throw IntegrationException("明确拒绝") }) { saved = it }
        assertEquals("FAILED", failed.getString("state"))
        assertEquals(IntegrationDeliveryState.FAILED, saved?.state)
        val missingId = MessageTools.submitReserved("request-3", { IntegrationSendReceipt(IntegrationDeliveryState.ACCEPTED_BY_PLATFORM) }) { saved = it }
        assertEquals("UNKNOWN", missingId.getString("state"))
        assertEquals(IntegrationDeliveryState.UNKNOWN, saved?.state)
    }
    @Test fun cancellationPreservesTheUnknownReservationEvenIfReceiptStorageFails() = runBlocking {
        var saved: IntegrationSendReceipt? = null
        try {
            MessageTools.submitReserved("request-1", { throw CancellationException("cancelled") }) {
                saved = it
                throw IOException("storage failure")
            }
            fail("Cancellation must propagate")
        } catch (e: CancellationException) { assertEquals("cancelled", e.message) }
        assertEquals(IntegrationDeliveryState.UNKNOWN, saved?.state)
    }
    @Test fun pendingReservationIsReusedAndConflictingTextIsRejected() {
        val existing = MessageLedger("request-1", "b".repeat(64), "PENDING")
        assertEquals(existing, MessageAuthorizationPolicy.replay(listOf(existing), "request-1", "b".repeat(64)))
        assertThrows(IllegalArgumentException::class.java) { MessageAuthorizationPolicy.replay(listOf(existing), "request-1", "c".repeat(64)) }
    }
    @Test fun changingRequestIdCannotReplayUncertainContent() {
        for (state in listOf("PENDING", "UNKNOWN")) {
            val pending = MessageLedger("request-1", "b".repeat(64), state)
            assertEquals(pending, MessageAuthorizationPolicy.replay(listOf(pending), "request-2", "b".repeat(64)))
            assertNull(MessageAuthorizationPolicy.replay(listOf(pending), "request-2", "c".repeat(64)))
        }
    }
    @Test fun manualCheckedStateAllowsNewRequestButNeverReplaysOldRequest() {
        val closed = MessageLedger("request-1", "b".repeat(64), "CHECKED")
        assertNull(MessageAuthorizationPolicy.replay(listOf(closed), "request-2", "b".repeat(64)))
        assertEquals(closed, MessageAuthorizationPolicy.replay(listOf(closed), "request-1", "b".repeat(64)))
    }
    @Test fun recipientRecreationOrSecretRotationCannotBypassUncertainContent() {
        val connection = IntegrationConnection("connection-1", "feishu", "飞书", mapOf("app_id" to "cli_test", "app_secret" to "old"))
        val hash = MessageAuthorizationPolicy.contentHash(target, connection, "你好")
        val renamed = target.copy(id = "other-id", label = "重命名", fingerprint = "b".repeat(64))
        assertEquals(hash, MessageAuthorizationPolicy.contentHash(renamed, connection.copy(fields = connection.fields + ("app_secret" to "new")), "你好"))
        assertNotEquals(hash, MessageAuthorizationPolicy.contentHash(target.copy(receiveId = "oc_other"), connection, "你好"))
    }
    @Test fun disabledTargetAndChangedCredentialsCannotSend() {
        val raw = IntegrationConnection("connection-1", "feishu", "飞书", mapOf("app_id" to "cli_test", "app_secret" to "test-secret"))
        val connection = raw.verified(IntegrationVerification("feishu", raw.fingerprint(), "verified"), 1)
        val permitted = target.copy(fingerprint = connection.fingerprint())
        assertEquals(connection, MessageAuthorizationPolicy.access(listOf(permitted), listOf(connection), permitted.id).second)
        assertThrows(IllegalStateException::class.java) { MessageAuthorizationPolicy.access(listOf(permitted.copy(enabled = false)), listOf(connection), permitted.id) }
        assertThrows(IllegalArgumentException::class.java) { MessageAuthorizationPolicy.access(listOf(permitted), listOf(connection.edited("changed", connection.fields)), permitted.id) }
    }
}
