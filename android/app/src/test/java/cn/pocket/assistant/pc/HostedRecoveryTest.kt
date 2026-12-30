package cn.pocket.assistant.pc

import java.net.SocketTimeoutException
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HostedRecoveryTest {
    private val id = "a".repeat(32)
    private fun wire(expected: String?) = AgentWire("C:/work",AgentSpec.CODEX,expected)
    private fun init(client:AgentWire, actual:String?, resumed:Boolean) {
        client.receive("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}""") {}
        client.receive("""{"jsonrpc":"2.0","id":2,"result":{"sessionId":"x"}}""") {}
        assertFalse(client.ready)
        client.receive(JSONObject().put("pangdu","attached").put("instance",actual).put("busy",false)
            .put("resumed",resumed).put("promptId",7).toString()) {}
    }
    @Test fun existingGrantOnlyAndNoPromptReplay() {
        val client=wire(id)
        val hello=client.init().trim().lines()
        assertEquals(2,hello.size)
        assertEquals(id,JSONObject(hello[0]).getString("resumeInstance"))
        assertEquals("initialize",JSONObject(hello[1]).getString("method"))
        init(client,id,true)
        assertTrue(client.ready)
        assertEquals(id,client.instance)
        assertEquals(8,JSONObject(client.prompt("新的请求")).getInt("id"))
    }
    @Test fun mismatchOrNewGrantNeverBecomesReady() {
        listOf("b".repeat(32) to true, null to true, id to false).forEach { (actual,resumed) ->
            val client=wire(id)
            init(client,actual,resumed)
            assertTrue(client.failed)
            assertFalse(client.ready)
            assertTrue(runCatching { client.prompt("禁止") }.isFailure)
        }
    }
    @Test fun legacyConnectionStillWorksWithoutRecovery() {
        val client=wire(null)
        assertFalse(client.init().contains("resumeInstance"))
        init(client,null,false)
        assertTrue(client.ready)
        val state=HostedRecovery()
        state.confirm(client.instance)
        assertNull(state.nextDelay(null,true))
        assertNull(state.nextDelay(ConnectException(),true))
    }
    @Test fun networkLossIsBoundedAcrossAttempts() {
        val state=HostedRecovery()
        state.confirm(id)
        assertEquals(1500L,state.nextDelay(null,true))
        assertEquals(4000L,state.nextDelay(UnknownHostException(),false))
        assertEquals(9000L,state.nextDelay(SocketTimeoutException(),false))
        assertNull(state.nextDelay(ConnectException(),true))
        assertEquals(3,state.retries)
    }
    @Test fun identityRejectionAndCancellationDoNotRetry() {
        val state=HostedRecovery()
        state.confirm(id)
        assertNull(state.nextDelay(null,false))
        for(e in listOf(IdentityReview("changed",true), SecurityException(), CancellationException(),
            Exception("Auth fail",ConnectException()), IllegalStateException())) assertNull(state.nextDelay(e,true))
        assertEquals(0,state.retries)
        assertTrue(runCatching { state.confirm("b".repeat(32)) }.isFailure)
        assertTrue(runCatching { wire("bad").init() }.isFailure)
    }
    @Test fun aRecoveryNeverAdoptsAnotherSlotsInstanceOrRetryBudget() {
        val left = HostedRecovery()
        val right = HostedRecovery(2)
        assertThrows(IllegalArgumentException::class.java) { HostedRecovery(-1) }
        assertThrows(IllegalArgumentException::class.java) { right.confirm(id) }
        assertThrows(IllegalArgumentException::class.java) { left.confirm(id, 2) }
        assertNull(right.nextDelay(ConnectException(), true))
        right.confirm(id, 2)
        assertEquals(2, right.slot)
        assertEquals(1500L, right.nextDelay(ConnectException(), false))
        assertEquals(0, left.retries)
        assertNull(left.instance)
        assertThrows(IllegalArgumentException::class.java) { right.confirm(id, 1) }
    }
}
