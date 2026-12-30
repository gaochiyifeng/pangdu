package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test
import java.net.ConnectException
import java.net.UnknownHostException

class ConnectionCheckTest {
    private val first = Computer.fingerprint(byteArrayOf(1,2,3))
    private val pc = Computer(name = "home", host = "192.0.2.10", user = "qa", fingerprint = first)

    @Test fun missingPinDoesNotEnrollOrAllowLogin() {
        val blank = pc.copy(fingerprint = "")
        val result = ConnectionCheck.identity(blank, first, pc.host)
        assertEquals(ConnectionCheck.State.NEW_IDENTITY, result.state)
        assertFalse(result.mayLogin)
        assertFalse(result.complete)
        assertTrue(blank.fingerprint.isEmpty())
    }
    @Test fun changedPinNeverOffersACredentialRetry() {
        val result = ConnectionCheck.identity(pc, Computer.fingerprint(byteArrayOf(3,2,1)), pc.host)
        assertEquals(ConnectionCheck.State.CHANGED_IDENTITY, result.state)
        assertFalse(result.mayLogin)
        assertFalse(result.complete)
        assertEquals(first, pc.fingerprint)
    }
    @Test fun aMatchIdentifiesTheRouteButHasNotLoggedIn() {
        val result = ConnectionCheck.identity(pc, first, "192.0.2.11")
        assertEquals("192.0.2.11", result.address)
        assertTrue(result.mayLogin)
        assertFalse(result.complete)
        assertTrue(ConnectionCheck.identity(pc.copy(user = ""), first, pc.host).detail.contains("用户名"))
    }
    @Test fun localFailureClearsCredentialBeforeReturning() {
        val bytes = "test-only".toByteArray()
        PcTerminal().use {
            val result = ConnectionCheck.checkLogin(pc.copy(fingerprint = ""), it, bytes, false)
            assertEquals(ConnectionCheck.State.SIGN_IN, result.state)
            assertFalse(result.mayLogin)
        }
        assertTrue(bytes.all { it.toInt() == 0 })
    }
    @Test fun messagesNeverQuoteTransportDetails() {
        assertTrue(pcError(IllegalStateException(UnknownHostException("sensitive"))).contains("主机名"))
        assertTrue(pcError(ConnectException("sensitive")).contains("端口"))
        assertFalse(pcError(Exception("Auth fail sensitive")).contains("sensitive"))
        assertFalse(pcError(Exception("sensitive")).contains("sensitive"))
    }
}
