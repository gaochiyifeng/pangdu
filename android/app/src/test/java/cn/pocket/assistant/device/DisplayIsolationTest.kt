package cn.pocket.assistant.device

import org.junit.Assert.*
import org.junit.Test

class DisplayIsolationTest {
    private fun window(id: Int, display: Int = 7, focused: Boolean = false, active: Boolean = false, application: Boolean = true) =
        DisplayWindowRules.Candidate(id, display, application, focused, active)

    @Test fun missingBackgroundWindowNeverSelectsMainScreenOrAnInactiveWindow() {
        val windows = listOf(window(1, display = 0, focused = true, active = true), window(2))
        assertNull(DisplayWindowRules.selectWindow(7, windows))
        assertNull(DisplayWindowRules.selectWindow(8, windows))
        assertNull(DisplayWindowRules.selectWindow(0, windows))
        assertNull(DisplayWindowRules.selectWindow(-1, windows))
    }

    @Test fun currentFocusedApplicationWinsOverAnActiveBackgroundCandidate() {
        val windows = listOf(window(1, display = 0, focused = true), window(2, active = true), window(3, focused = true))
        assertEquals(3, DisplayWindowRules.selectWindow(7, windows))
    }

    @Test fun duplicateFocusedWindowsFailClosedInsteadOfPickingAnAllowedWindowBehindThem() {
        val windows = listOf(window(2, focused = true), window(3, focused = true), window(4, active = true))
        assertNull(DisplayWindowRules.selectWindow(7, windows))
    }

    @Test fun aUniqueActiveApplicationIsAcceptedWhenThereIsNoFocusedApplication() {
        val windows = listOf(window(2, application = false, focused = true), window(3, active = true), window(4))
        assertEquals(3, DisplayWindowRules.selectWindow(7, windows))
    }

    @Test fun multipleActiveApplicationsAndNonApplicationWindowsCannotSupplyTheTarget() {
        assertNull(DisplayWindowRules.selectWindow(7, listOf(window(1, active = true), window(2, active = true))))
        assertNull(DisplayWindowRules.selectWindow(7, listOf(window(1, active = true, focused = true, application = false))))
    }

    @Test fun mainScreenEventsDoNotChangeBackgroundRevisionOrQuietPeriod() {
        val state = DisplayUiState()
        state.record(7, 1_000)
        state.record(0, 1_160)
        state.record(0, 1_170)
        assertEquals(1L, state.revision(7))
        assertEquals(2L, state.revision(0))
        assertTrue(state.isQuiet(7, 1_180, 180))
        assertFalse(state.isQuiet(0, 1_180, 180))
    }

    @Test fun backgroundChangesExpireOnlyThatDisplaysQuietPeriod() {
        val state = DisplayUiState()
        state.record(0, 1_000)
        state.record(7, 1_100)
        state.record(7, 1_200)
        assertEquals(1L, state.revision(0))
        assertEquals(2L, state.revision(7))
        assertTrue(state.isQuiet(0, 1_210, 180))
        assertFalse(state.isQuiet(7, 1_210, 180))
        assertTrue(state.isQuiet(7, 1_380, 180))
    }

    @Test fun unknownDisplaysAreNotAttributedToPrimaryAndFutureTimesAreNotQuiet() {
        val state = DisplayUiState()
        state.record(-1, 1_000)
        assertEquals(0L, state.revision(0))
        assertEquals(0L, state.revision(-1))
        state.record(7, 1_000)
        assertFalse(state.isQuiet(7, 900, 180))
        assertTrue(state.isQuiet(8, 900, 180))
    }
}
