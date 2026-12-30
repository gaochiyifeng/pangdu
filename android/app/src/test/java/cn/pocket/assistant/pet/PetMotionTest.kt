package cn.pocket.assistant.pet

import org.junit.Assert.*
import org.junit.Test

class PetMotionTest {
    @Test fun `motion reverses at edges instead of escaping screen`() {
        val motion = PetMotion(95f, 1)
        motion.advance(.1f, 100f, 100f)
        assertEquals(100f, motion.x, .001f); assertEquals(-1, motion.direction)
        repeat(30) { motion.advance(.1f, 100f, 100f); assertTrue(motion.x in 0f..100f) }
    }
    @Test fun `rotation and tiny windows cannot create negative positions`() {
        val motion = PetMotion(100f, -1)
        assertEquals(0f, motion.advance(4f, -10f, 100f), .001f)
    }
    @Test fun `long frame pauses do not cause large jump`() {
        val motion = PetMotion(10f, 1)
        assertEquals(12.4f, motion.advance(60f, 500f, 24f), .001f)
    }
}
