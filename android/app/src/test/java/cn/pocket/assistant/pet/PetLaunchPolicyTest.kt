package cn.pocket.assistant.pet

import cn.pocket.assistant.pet.PetOverlaySession.Command
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PetLaunchPolicyTest {
    @Test fun coldStartAndProcessReplacementHaveNoOverlaySession() {
        val previous = PetOverlaySession().begin()
        val fresh = PetOverlaySession()
        assertFalse(fresh.owns(null))
        for (action in listOf(null, PetOverlaySession.START, PetOverlaySession.PAUSE, PetOverlaySession.STOP)) {
            assertEquals(Command.IGNORE, fresh.command(action, null, null))
            assertEquals(Command.IGNORE, fresh.command(action, previous, null))
        }
    }

    @Test fun onlyExplicitStartCanAttachAndOnlyAnAttachedPetCanPause() {
        val sessions = PetOverlaySession()
        val token = sessions.begin()
        assertEquals(Command.IGNORE, sessions.command(null, token, null))
        assertEquals(Command.IGNORE, sessions.command(PetOverlaySession.PAUSE, token, null))
        assertEquals(Command.START, sessions.command(PetOverlaySession.START, token, null))
        assertEquals(Command.IGNORE, sessions.command(PetOverlaySession.START, token, token))
        assertEquals(Command.PAUSE, sessions.command(PetOverlaySession.PAUSE, token, token))
        assertEquals(Command.STOP, sessions.command(PetOverlaySession.STOP, token, token))
        sessions.end(token)
        assertFalse(sessions.owns(token))
        assertEquals(Command.IGNORE, sessions.command(PetOverlaySession.PAUSE, token, token))
    }

    @Test fun closingBeforeServiceDeliveryCancelsStartAndInvalidatesQueuedRefresh() {
        val sessions = PetOverlaySession()
        val token = sessions.begin()
        sessions.cancel()
        assertFalse(sessions.owns(token))
        assertEquals(Command.IGNORE, sessions.command(PetOverlaySession.START, token, null))
    }

    @Test fun delayedNotificationOrTeardownCannotChangeFreshManualChoice() {
        val sessions = PetOverlaySession()
        val old = sessions.begin()
        sessions.cancel()
        val next = sessions.begin()
        sessions.end(old)
        assertTrue(sessions.owns(next))
        assertEquals(Command.START, sessions.command(PetOverlaySession.START, next, null))
        assertEquals(Command.IGNORE, sessions.command(PetOverlaySession.PAUSE, old, next))
        assertEquals(Command.IGNORE, sessions.command(PetOverlaySession.STOP, old, next))
    }

    @Test fun restoringOrReturningFromRecentsNeverReplaysMicrophoneIntent() {
        val entry = PetLaunchPolicy.ENTRY
        assertTrue(PetLaunchPolicy.canOpenVoice(entry, false, false, true))
        assertFalse(PetLaunchPolicy.canOpenVoice(entry, true, false, true))
        assertFalse(PetLaunchPolicy.canOpenVoice(entry, false, true, true))
        assertFalse(PetLaunchPolicy.canOpenVoice(entry, false, false, false))
        assertFalse(PetLaunchPolicy.canOpenVoice("cn.pocket.assistant.MainActivity", false, false, true))
        assertFalse(PetLaunchPolicy.canOpenVoice(null, false, false, true))
    }

    @Test fun inactiveWallpaperAndPreviewDoNotRespondToHiddenGestureArea() {
        assertTrue(PetLaunchPolicy.canInteractWithWallpaper("wallpaper", true, true, false))
        assertFalse(PetLaunchPolicy.canInteractWithWallpaper("overlay", true, true, false))
        assertFalse(PetLaunchPolicy.canInteractWithWallpaper("wallpaper", false, true, false))
        assertFalse(PetLaunchPolicy.canInteractWithWallpaper("wallpaper", true, false, false))
        assertFalse(PetLaunchPolicy.canInteractWithWallpaper("wallpaper", true, true, true))
    }
}
