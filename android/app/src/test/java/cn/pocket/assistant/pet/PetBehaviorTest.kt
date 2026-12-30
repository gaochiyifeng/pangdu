package cn.pocket.assistant.pet

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class PetBehaviorTest {
    @Test fun `pause freezes both the pose and animation clock`() {
        val behavior = PetBehavior(Random(7))
        behavior.show(PetPose.REST)
        repeat(20) { behavior.step(.1f, true) }
        val time = behavior.time
        repeat(600) { behavior.step(.1f, false) }
        assertEquals(PetPose.REST, behavior.pose)
        assertEquals(time, behavior.time, 0f)
    }
    @Test fun `autonomous companion eventually walks watches sits and rests`() {
        val behavior = PetBehavior(Random(4))
        val visited = mutableSetOf<PetPose>()
        repeat(10_000) { behavior.step(.1f, true); visited += behavior.pose }
        assertTrue(visited.containsAll(listOf(PetPose.IDLE, PetPose.OBSERVE, PetPose.WAVE, PetPose.WALK, PetPose.SIT, PetPose.REST)))
    }
    @Test fun `dragging animates even when autonomous motion is paused`() {
        val behavior = PetBehavior(Random(1))
        behavior.show(PetPose.REST)
        behavior.step(.1f, false, dragged = true)
        assertEquals(PetPose.WALK, behavior.pose)
        assertTrue(behavior.time > 0f)
    }
    @Test fun `returning from a long pause does not skip all behaviours`() {
        val behavior = PetBehavior(Random(2))
        behavior.step(120f, true)
        assertEquals(.1f, behavior.time, .0001f)
        assertEquals(PetPose.IDLE, behavior.pose)
        behavior.react()
        assertEquals(PetPose.OBSERVE, behavior.pose)
    }
}
