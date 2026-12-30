package cn.pocket.assistant.pc

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProjectReviewTest {
    private val owner = Computer(name="desk",host="192.0.2.1",user="qa",fingerprint=Computer.fingerprint(byteArrayOf(1)),pairedPhone="f".repeat(64))
    private val project = HostedWorkspace(AgentSpec.CODEX_CLI,"D:/test")
    private var now = 1400L
    private fun review() = ProjectReview(owner,project,false,false,now) { now }
    @Test fun declineAndApprovalCannotBeReplayed() = runBlocking {
        val a=review()
        assertTrue(a.decide(false))
        assertFalse(a.decide(true))
        assertFalse(a.approved())
        val b=review()
        assertTrue(b.decide(true))
        assertFalse(b.decide(false))
        assertTrue(b.approved())
    }
    @Test fun expirationAlsoRejectsLateUiDelivery() = runBlocking {
        val a=review()
        val b=review()
        assertTrue(a.decide(true))
        now += ProjectReview.LIFETIME
        assertTrue(b.decide(true))
        assertFalse(a.approved())
        assertFalse(b.approved())
        assertFalse(b.matches(owner,listOf(owner),1))
    }
    @Test fun cannotMoveApprovalBetweenComputersUsersAndSlots() {
        val a=review()
        assertTrue(a.matches(owner,listOf(owner.copy(lastConnected=1500)),1))
        assertFalse(a.matches(owner,listOf(owner),2))
        assertFalse(a.matches(owner,emptyList(),1))
        for (bad in listOf(owner.copy(pairedPhone="d".repeat(64)),owner.copy(port=23),
            owner.copy(host="192.0.2.2"),owner.copy(altHost="192.0.2.3"),owner.copy(user="other"),
            owner.copy(fingerprint=Computer.fingerprint(byteArrayOf(2))),owner.copy(id="other"))) {
            assertFalse(a.matches(bad,listOf(owner),1))
            assertFalse(a.matches(owner,listOf(bad),1))
        }
    }
    @Test fun passwordCannotEnableAutomaticReconnectOrSkipPairing() {
        assertThrows(IllegalArgumentException::class.java){ ProjectReview(owner,project,false,true,0L){0L} }
        assertThrows(IllegalArgumentException::class.java){ ProjectReview(owner.copy(pairedPhone=""),project,true,false,0L){0L} }
    }
}
