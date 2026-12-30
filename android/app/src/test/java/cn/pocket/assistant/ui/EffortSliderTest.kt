package cn.pocket.assistant.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class EffortSliderTest {
    @Test
    fun countOneAlwaysReturnsThree() {
        assertEquals(3, effortAnimation(0, 1))
        assertEquals(3, effortAnimation(1, 1))
    }

    @Test
    fun countTwoMapsToEdges() {
        // N = 2: 0 -> 1, 1 -> 5
        assertEquals(1, effortAnimation(0, 2))
        assertEquals(5, effortAnimation(1, 2))
    }

    @Test
    fun countThreeMapsStartMiddleEnd() {
        // N = 3: 0 -> 1, 1 -> 3, 2 -> 5
        assertEquals(1, effortAnimation(0, 3))
        assertEquals(3, effortAnimation(1, 3))
        assertEquals(5, effortAnimation(2, 3))
    }

    @Test
    fun countFourMapsFourTiers() {
        // N = 4: 0 -> 1, 1 -> 2, 2 -> 4, 3 -> 5
        assertEquals(1, effortAnimation(0, 4))
        assertEquals(2, effortAnimation(1, 4))
        assertEquals(4, effortAnimation(2, 4))
        assertEquals(5, effortAnimation(3, 4))
    }

    @Test
    fun countFiveMapsExactTiers() {
        // N = 5: 0 -> 1, 1 -> 2, 2 -> 3, 3 -> 4, 4 -> 5
        for (i in 0..4) {
            assertEquals(i + 1, effortAnimation(i, 5))
        }
    }

    @Test
    fun countSixMapsSpread() {
        // N = 6
        assertEquals(1, effortAnimation(0, 6))
        assertEquals(2, effortAnimation(1, 6))
        assertEquals(3, effortAnimation(2, 6))
        assertEquals(3, effortAnimation(3, 6))
        assertEquals(4, effortAnimation(4, 6))
        assertEquals(5, effortAnimation(5, 6))
    }

    @Test
    fun outOfBoundsClamped() {
        assertEquals(1, effortAnimation(-1, 5))
        assertEquals(5, effortAnimation(10, 5))
    }
}
