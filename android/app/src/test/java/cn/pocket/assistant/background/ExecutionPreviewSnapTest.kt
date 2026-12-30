package cn.pocket.assistant.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionPreviewSnapTest {

    @Test
    fun testSnapToLeftEdge() {
        val screenWidth = 1080
        val viewWidth = 300
        // Center is at 100 + 150 = 250, which is < 540 -> snaps to 0
        assertEquals(0, snapToEdge(100, viewWidth, screenWidth))
    }

    @Test
    fun testSnapToRightEdge() {
        val screenWidth = 1080
        val viewWidth = 300
        // Center is at 500 + 150 = 650, which is >= 540 -> snaps to 780
        assertEquals(780, snapToEdge(500, viewWidth, screenWidth))
    }

    @Test
    fun testSnapAtExactCenter() {
        val screenWidth = 1000
        val viewWidth = 200
        // Center is at 400 + 100 = 500 -> snaps to 800
        assertEquals(800, snapToEdge(400, viewWidth, screenWidth))
    }

    @Test
    fun testSampledBlackDetection() {
        // All black pixels (0x000000 or full alpha 0xFF000000)
        val blackSampler: (Int, Int) -> Int = { _, _ -> 0xFF000000.toInt() }
        assertTrue(isSampledBlack(100, 100, blackSampler))

        // Non-black pixel at center
        val coloredSampler: (Int, Int) -> Int = { x, y ->
            if (x == 50 && y == 50) 0xFFFF0000.toInt() else 0xFF000000.toInt()
        }
        assertFalse(isSampledBlack(100, 100, coloredSampler))
    }
}
