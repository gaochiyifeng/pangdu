package cn.pocket.assistant.mika.core

import com.wangzan101.mika.core.shell.AccessibilityList
import com.wangzan101.mika.core.shell.PermissionCommands
import org.junit.Assert.*
import org.junit.Test

class HostAccessibilityMappingTest {
    @Test fun hostUsesExistingEnabledServiceInsteadOfMikasSeparateComponent() {
        assertEquals("cn.pocket.assistant/.device.PhoneAccessibilityService", PermissionCommands.accessibilityService("cn.pocket.assistant"))
        assertEquals("cn.pocket.assistant.debug/cn.pocket.assistant.device.PhoneAccessibilityService", PermissionCommands.accessibilityService("cn.pocket.assistant.debug"))
        assertEquals("com.wangzan101.mika/.a11y.MikaAccessibilityService", PermissionCommands.accessibilityService("com.wangzan101.mika"))
    }

    @Test fun grantingOrRemovingPangduPreservesOtherAccessibilityServices() {
        val other = "com.screen.reader/.Service"
        val ours = PermissionCommands.accessibilityService("cn.pocket.assistant")
        val list = AccessibilityList.with(other, ours)
        assertTrue(AccessibilityList.contains(list, "cn.pocket.assistant/cn.pocket.assistant.device.PhoneAccessibilityService"))
        assertEquals(list, AccessibilityList.with(list, ours))
        assertEquals(other, AccessibilityList.without(list, ours))
    }
}
