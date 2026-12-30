package cn.pocket.assistant.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PetSystemTest {

    @Test
    fun testPhysicsFreeFallAndBounce() {
        val physics = PetPhysics(screenWidth = 1000f, screenHeight = 2000f, navBarHeight = 100f)
        physics.petWidth = 100f
        physics.petHeight = 100f

        // Drop from y = 1000
        physics.y = 1000f
        physics.vy = 0f
        physics.release()
        assertTrue(physics.isFalling)

        // Step 0.2 second mid-air
        physics.step(0.2f)
        assertTrue(physics.y > 1000f)
        assertTrue(physics.vy > 0f)

        // Simulate reaching ground multiple times until bounce stops
        for (i in 1..200) {
            physics.step(0.05f)
        }
        assertEquals(physics.groundY, physics.y, 1.0f)
        assertFalse(physics.isFalling)
        assertTrue("Bounce count should be > 0", physics.bounceCount > 0)
    }

    @Test
    fun testPhysicsSnapToEdgePeek() {
        val physics = PetPhysics(screenWidth = 1000f, screenHeight = 2000f)
        physics.petWidth = 100f
        physics.x = 20f // Within 24dp of left border
        physics.release()

        assertTrue(physics.isPeeking)
        assertEquals(0f, physics.x, 0.1f)
        assertFalse(physics.isFalling)
    }

    @Test
    fun testPetMindStateAndEvents() {
        val mind = PetMind(energy = 100f, mood = 70f, curiosity = 50f, boredom = 20f)

        // Daytime idle/walk evaluation
        val actionDay = mind.evaluateBestAction(hourOfDay = 14)
        assertTrue("Expected look or idle, got $actionDay", actionDay in setOf("look", "walk", "idle"))

        // Low energy at night should trigger sleep
        mind.energy = 10f
        val actionNight = mind.evaluateBestAction(hourOfDay = 23)
        assertEquals("sleep", actionNight)

        // Direct events trigger immediately
        mind.onTaskStarted()
        assertEquals("think", mind.currentAction)

        mind.onFloatingPreviewShown()
        assertEquals("work", mind.currentAction)

        mind.onApprovalRequired()
        assertEquals("raise", mind.currentAction)
        assertEquals("需要主人确认一下", mind.bubbleText)

        mind.onTaskSuccess()
        assertEquals("cheer", mind.currentAction)
    }

    @Test
    fun testPetPackManifestValidation() {
        val validJson = """
        {
          "id": "sister",
          "name": "胖嘟狗",
          "version": 1,
          "quality": "low",
          "slider_order": 1,
          "anchor": {"x": 0.5, "y": 0.8},
          "box": {"w": 0.62, "h": 0.86},
          "actions": {
            "idle": {"file": "actions/idle.webp", "loop": true},
            "walk": {"file": "actions/walk.webp", "loop": true, "speed_dp_s": 60},
            "happy": {"file": "actions/happy.webp", "loop": false},
            "sleep": {"file": "actions/sleep.webp", "loop": true},
            "think": {"file": "actions/think.webp", "loop": true}
          }
        }
        """
        val manifest = PetPackManifest.parse(validJson)
        assertEquals("sister", manifest.id)
        assertEquals("胖嘟狗", manifest.name)
        assertEquals(5, manifest.actions.size)
        assertEquals("actions/walk.webp", manifest.actions["walk"]?.file)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testPetPackManifestMissingRequiredAction() {
        val invalidJson = """
        {
          "id": "dog",
          "name": "胖嘟狗",
          "actions": {
            "idle": {"file": "actions/idle.webp"}
          }
        }
        """
        PetPackManifest.parse(invalidJson)
    }

    @Test(expected = IllegalArgumentException::class)
    fun testPetPackManifestPathTraversalRejected() {
        val traversalJson = """
        {
          "id": "dog",
          "name": "胖嘟狗",
          "actions": {
            "idle": {"file": "../secret/idle.webp"},
            "walk": {"file": "actions/walk.webp"},
            "happy": {"file": "actions/happy.webp"},
            "sleep": {"file": "actions/sleep.webp"},
            "think": {"file": "actions/think.webp"}
          }
        }
        """
        PetPackManifest.parse(traversalJson)
    }
}
