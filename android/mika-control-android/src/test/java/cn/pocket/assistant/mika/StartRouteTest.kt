package cn.pocket.assistant.mika

import org.junit.Assert.assertEquals
import org.junit.Test

class StartRouteTest {
    @Test
    fun testAllEightCombinations() {
        // Root takes top priority regardless of wifi or tcp
        assertEquals(StartRoute.ROOT, recommendStart(root = true, wifi = true, tcp = true))
        assertEquals(StartRoute.ROOT, recommendStart(root = true, wifi = true, tcp = false))
        assertEquals(StartRoute.ROOT, recommendStart(root = true, wifi = false, tcp = true))
        assertEquals(StartRoute.ROOT, recommendStart(root = true, wifi = false, tcp = false))

        // No root, but wifi connected -> wireless pairing
        assertEquals(StartRoute.WIRELESS_PAIRING, recommendStart(root = false, wifi = true, tcp = true))
        assertEquals(StartRoute.WIRELESS_PAIRING, recommendStart(root = false, wifi = true, tcp = false))

        // No root, no wifi, but tcp available -> direct resume
        assertEquals(StartRoute.TCP_RESUME, recommendStart(root = false, wifi = false, tcp = true))

        // No root, no wifi, no tcp -> hotspot or USB
        assertEquals(StartRoute.HOTSPOT_OR_USB, recommendStart(root = false, wifi = false, tcp = false))
    }
}
