package cn.pocket.assistant.device

import org.junit.Assert.*
import org.junit.Test

class PhoneControlAvailabilityTest {
    @Test fun enabledButDisconnectedKeepsPermissionDistinctFromConnection() {
        val state = PhoneControlAvailability(true, false, false, false, false)
        assertFalse(state.ready)
        assertEquals("已开启 · 未连接", state.label)
        assertTrue(state.message.contains("系统开关已开启"))
    }
    @Test fun connectedWithoutGestureCapabilityIsNotFullyReady() {
        val state = PhoneControlAvailability(true, true, true, false, true)
        assertFalse(state.ready)
        assertEquals("已连接 · 能力受限", state.label)
    }
    @Test fun screenshotCapabilityIsSeparateFromNodeControl() {
        val state = PhoneControlAvailability(true, true, true, true, false)
        assertTrue(state.ready)
        assertFalse(state.canScreenshot)
    }
    @Test fun isolatedDisplayAndScreenshotSupportedBySdk() {
        assertFalse(PhoneControlAvailability.isolatedDisplaySupported(31))
        assertFalse(PhoneControlAvailability.isolatedDisplaySupported(33))
        assertTrue(PhoneControlAvailability.isolatedDisplaySupported(34))
        assertTrue(PhoneControlAvailability.isolatedDisplaySupported(35))

        assertFalse(PhoneControlAvailability.windowScreenshotSupported(31))
        assertFalse(PhoneControlAvailability.windowScreenshotSupported(33))
        assertTrue(PhoneControlAvailability.windowScreenshotSupported(34))
        assertTrue(PhoneControlAvailability.windowScreenshotSupported(35))
    }
}
