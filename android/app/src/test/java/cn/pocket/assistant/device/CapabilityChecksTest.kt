package cn.pocket.assistant.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityChecksTest {

    @Test
    fun parsesEnabledNotificationListeners() {
        val value = "cn.pocket.assistant/cn.pocket.assistant.parcels.ParcelNotificationListener:" +
            "com.example.other/com.example.other.Listener"
        assertTrue(CapabilityChecks.isNotificationListenerEnabled(value, "cn.pocket.assistant"))
        assertFalse(CapabilityChecks.isNotificationListenerEnabled(value, "cn.other.app"))
        assertFalse(CapabilityChecks.isNotificationListenerEnabled(null, "cn.pocket.assistant"))
        assertFalse(CapabilityChecks.isNotificationListenerEnabled("", "cn.pocket.assistant"))
        // A package that merely shares a prefix must not count as granted.
        assertFalse(CapabilityChecks.isNotificationListenerEnabled("cn.pocket.assistant.pro/com.x.Y", "cn.pocket.assistant"))
    }

    @Test fun smsIsOptional() {
        val sms = Capability("sms", "新短信", "", false, Capability.Target.SMS_READ)
        assertEquals(0, CapabilityChecks.pendingCount(listOf(sms)))
    }

    @Test
    fun summaryCountsPendingItems() {
        val rows = listOf(
            Capability("a", "A", "", true, Capability.Target.NONE),
            Capability("b", "B", "", false, Capability.Target.OVERLAY),
            Capability("c", "C", "", false, Capability.Target.BATTERY)
        )
        assertEquals(2, CapabilityChecks.pendingCount(rows))
        assertEquals("2 项还需要你授权或处理", CapabilityChecks.summary(rows))
        assertEquals("全部就绪", CapabilityChecks.summary(rows.map { it.copy(ok = true) }))
    }
}
