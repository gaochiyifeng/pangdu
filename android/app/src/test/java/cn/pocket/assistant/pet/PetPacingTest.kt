package cn.pocket.assistant.pet

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class PetPacingTest {
    @Test fun quietHoursCrossMidnightAndEndExactly() {
        assertTrue(PetQuietHours.contains(true, 23, 7, 23))
        assertTrue(PetQuietHours.contains(true, 23, 7, 0))
        assertFalse(PetQuietHours.contains(true, 23, 7, 7))
        assertFalse(PetQuietHours.contains(false, 23, 7, 0))
        assertTrue(PetQuietHours.contains(true, 8, 8, 15))
    }
    @Test fun zeroActivityKeepsAutonomousPetFromWalking() {
        val pet = PetBehavior(Random(2))
        repeat(10000) { pet.step(.1f, true, pacing = PetPacing(activity = 0f)); assertFalse(pet.walking) }
    }
    @Test fun specifiedIntervalKeepsPetIdleBetweenActions() {
        val pet = PetBehavior(Random(2))
        pet.show(PetPose.WAVE)
        repeat(51) { pet.step(.1f, true, pacing = PetPacing(intervalSeconds = 60f)) }
        // Initial greeting may finish first; force the next transition through the configured gap.
        repeat(100) { pet.step(.1f, true, pacing = PetPacing(intervalSeconds = 60f)) }
        assertEquals(PetPose.IDLE, pet.pose)
        repeat(100) { pet.step(.1f, true, pacing = PetPacing(intervalSeconds = 60f)) }
        assertEquals(PetPose.IDLE, pet.pose)
    }
}
