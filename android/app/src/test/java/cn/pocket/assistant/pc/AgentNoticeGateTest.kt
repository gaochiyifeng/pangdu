package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test

class AgentNoticeGateTest {
    private val gate = AgentNoticeGate()
    private val request = Any()
    private val target = AgentNoticeTarget("visit", request)

    @Test fun onlyBackgroundLiveAndEnabledCanIssueReminder() {
        gate.update(target, false, true, 10)
        assertNull(gate.marker)
        gate.update(target, true, false, 20)
        assertNull(gate.marker)
        gate.update(null, true, true, 30)
        assertNull(gate.marker)
        gate.update(target, true, true, 40)
        assertNotNull(gate.marker)
        gate.update(target, false, true, 50)
        assertNull(gate.marker)
    }

    @Test fun newSnapshotDoesNotDuplicateAndTapIsSingleUse() {
        gate.update(target, true, true, 10)
        val token = gate.marker
        gate.update(AgentNoticeTarget("visit", request), true, true, 11)
        assertEquals(token, gate.marker)
        assertFalse(gate.consume("different", target, 12))
        assertTrue(gate.consume(token, target, 13))
        assertFalse(gate.consume(token, target, 14))
        gate.update(target, true, true, 15)
        assertNull(gate.marker)
    }

    @Test fun changedRequestOrSessionNeverAcceptsOldReminder() {
        gate.update(target, true, true, 10)
        val first = gate.marker
        assertFalse(gate.consume(first, AgentNoticeTarget("other", request), 11))
        assertFalse(gate.consume(first, AgentNoticeTarget("visit", Any()), 11))
        val next = AgentNoticeTarget("visit", Any())
        gate.update(next, true, true, 12)
        val second = gate.marker
        assertNotEquals(first, second)
        assertFalse(gate.consume(first, next, 13))
        gate.update(null, true, true, 14)
        assertNull(gate.marker)
        assertFalse(gate.consume(second, next, 15))
        assertFalse(AgentNoticeGate().consume(second, next, 16))
    }

    @Test fun expiryDoesNotReissueUntilStateChanges() {
        gate.update(target, true, true, 0)
        val token = gate.marker
        val deadline = AgentNoticeGate.LIFETIME_MS
        assertFalse(gate.consume(token, target, deadline))
        gate.update(target, true, true, deadline + 1)
        assertNull(gate.marker)
        gate.update(null, true, true, deadline + 2)
        gate.update(target, true, true, deadline + 3)
        assertNotEquals(token, gate.marker)
        gate.update(target, true, true, 2 * deadline + 3)
        assertNull(gate.marker)
    }

    @Test fun evenIdenticalVisitAndRequestObjectsAreScopedToTheirLiveSlot() {
        val second = AgentNoticeGate(2)
        val other = AgentNoticeTarget("visit", request, 2)
        assertNotEquals(target, other)
        gate.update(target, true, true, 5)
        second.update(other, true, true, 5)
        val one = checkNotNull(gate.marker)
        val two = checkNotNull(second.marker)
        assertNotEquals(one, two)
        assertFalse(second.consume(one, other, 6))
        assertFalse(gate.consume(two, target, 6))
        assertFalse(second.consume(two, target, 6))
        assertTrue(second.consume(two, other, 7))
        assertTrue(gate.consume(one, target, 7))
        second.update(target, true, true, 8)
        assertNull(second.marker)
        assertThrows(IllegalArgumentException::class.java) { AgentNoticeGate(3) }
        assertThrows(IllegalArgumentException::class.java) { AgentNoticeTarget("visit", request, 0) }
    }
}
