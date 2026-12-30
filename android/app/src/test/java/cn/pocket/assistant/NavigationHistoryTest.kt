package cn.pocket.assistant

import org.junit.Assert.*
import org.junit.Test

class NavigationHistoryTest {
    @Test fun backFollowsVisitedParentsIncludingTheModelLibrary() {
        var nav = NavigationHistory().open("library").open("connections").open("vendor:openai")
        nav = nav.back(); assertEquals("connections", nav.current)
        nav = nav.back(); assertEquals("library", nav.current)
        assertEquals("chat", nav.back().current)
    }
    @Test fun samePageDoesNotStackAndRootCannotPop() {
        assertEquals(NavigationHistory(), NavigationHistory().back())
        assertEquals(2, NavigationHistory().open("settings").open("settings").pages.size)
    }
}
