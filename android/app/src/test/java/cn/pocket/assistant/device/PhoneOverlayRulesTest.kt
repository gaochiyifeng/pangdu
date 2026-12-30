package cn.pocket.assistant.device

import org.junit.Assert.*
import org.junit.Test

class PhoneOverlayRulesTest {
    private val screen = PrimaryWindowRules.Bounds(0, 0, 1080, 2400)
    private val app = PrimaryWindowRules.Candidate(10, 1, "fixture.target", true, false, false, true, true, screen)
    private fun banner(active: Boolean = true) = PrimaryWindowRules.Candidate(20, 3, "com.android.systemui",
        false, true, false, active, active, PrimaryWindowRules.Bounds(180, 60, 900, 240))

    @Test fun smallSystemTripBannerCanOwnFocusWithoutChangingTheExplicitTarget() {
        val underBanner = app.copy(active = false, focused = false)
        assertEquals(app.id, PrimaryWindowRules.selectExpected(app.packageName!!, listOf(underBanner, banner())))
        assertTrue(PrimaryWindowRules.blockingWindows(underBanner, listOf(underBanner, banner())).isEmpty())
    }

    @Test fun centralPermissionDialogAndExpandedShadeBlockTheUnderlyingApp() {
        val dialog = banner().copy(bounds = PrimaryWindowRules.Bounds(120, 900, 960, 1400))
        val shade = banner().copy(bounds = screen)
        for (modal in listOf(dialog, shade)) {
            assertNull(PrimaryWindowRules.selectExpected(app.packageName!!, listOf(app, modal)))
            assertEquals(listOf(modal), PrimaryWindowRules.blockingWindows(app, listOf(app, modal)))
        }
    }

    @Test fun aSmallUntrustedApplicationCannotMasqueradeAsASystemBanner() {
        val popup = banner().copy(packageName = "other.app", application = true, systemSurface = false)
        assertNull(PrimaryWindowRules.selectExpected(app.packageName!!, listOf(app, popup)))
    }

    @Test fun normalAppSwitchAndSplitScreenFocusNeverSelectThePreviousApp() {
        val nextApp = app.copy(id = 30, layer = 2, packageName = "fixture.other")
        val old = app.copy(active = false, focused = false)
        assertNull(PrimaryWindowRules.selectExpected(app.packageName!!, listOf(old, nextApp)))
        val left = old.copy(bounds = PrimaryWindowRules.Bounds(0, 0, 500, 2400))
        val right = nextApp.copy(bounds = PrimaryWindowRules.Bounds(580, 0, 1080, 2400))
        assertNull(PrimaryWindowRules.selectExpected(app.packageName!!, listOf(left, right)))
    }

    @Test fun inactiveWindowWithNoActualAccessoryOwnerIsNotAHiddenFallback() {
        assertNull(PrimaryWindowRules.selectExpected(app.packageName!!,
            listOf(app.copy(active = false, focused = false), banner(active = false))))
        assertNull(PrimaryWindowRules.selectExpected("missing.app", listOf(app, banner())))
    }

    @Test fun tripBannerContentRefreshDoesNotInvalidateTheTargetButItsMovementDoes() {
        val layout = PrimaryWindowRules.relevantLayout(app, listOf(app, banner()))
        assertFalse(PrimaryWindowRules.eventAffectsTarget(20, "com.android.systemui", app.id, app.packageName!!, layout, layout))
        val moved = PrimaryWindowRules.relevantLayout(app,
            listOf(app, banner().copy(bounds = PrimaryWindowRules.Bounds(180, 60, 900, 340))))
        assertTrue(PrimaryWindowRules.eventAffectsTarget(20, "com.android.systemui", app.id, app.packageName!!, layout, moved))
        assertTrue(PrimaryWindowRules.eventAffectsTarget(20, "com.android.systemui", app.id, app.packageName!!, layout, listOf(app)))
    }

    @Test fun targetContentAndNavigationRemainRelevantEvenWithAnUnchangedWindowLayout() {
        val layout = listOf(app, banner())
        assertTrue(PrimaryWindowRules.eventAffectsTarget(app.id, app.packageName, app.id, app.packageName!!, layout, layout))
        assertTrue(PrimaryWindowRules.eventAffectsTarget(-1, app.packageName, app.id, app.packageName!!, layout, layout))
        assertTrue(PrimaryWindowRules.eventAffectsTarget(-1, null, app.id, app.packageName!!, layout, emptyList()))
        assertFalse(PrimaryWindowRules.eventAffectsTarget(-1, "other.app", app.id, app.packageName!!, layout, layout))
    }

    @Test fun continuousSwipeCheckCatchesAThinOverlayBetweenTheOldSamplePoints() {
        val thin = PrimaryWindowRules.Bounds(24, 0, 25, 100)
        assertTrue(PrimaryWindowRules.segmentIntersects(thin, 0.0, 50.0, 1000.0, 50.0))
        assertTrue(PrimaryWindowRules.segmentIntersects(thin, 1000.0, 50.0, 0.0, 50.0))
        assertTrue(PrimaryWindowRules.segmentIntersects(thin, 24.5, 50.0, 24.5, 50.0))
        assertFalse(PrimaryWindowRules.segmentIntersects(thin, 0.0, 120.0, 1000.0, 120.0))
        assertFalse(PrimaryWindowRules.segmentIntersects(thin, 0.0, 50.0, 20.0, 50.0))
    }

    @Test fun keyboardAndKnownSmallPassivePetKeepTheAppButTheirRegionsStayOccluded() {
        val keyboard = banner().copy(systemSurface = false, inputMethod = true, bounds = PrimaryWindowRules.Bounds(0, 1600, 1080, 2400))
        val pet = banner(active = false).copy(systemSurface = false, bounds = PrimaryWindowRules.Bounds(100, 900, 300, 1200), ownPassiveOverlay = true)
        for (accessory in listOf(keyboard, pet)) {
            assertEquals(app.id, PrimaryWindowRules.selectExpected(app.packageName!!, listOf(app, accessory)))
            assertTrue(accessory.bounds.intersects(screen))
        }
        assertFalse(PrimaryWindowRules.isAccessory(app, pet.copy(focused = true)))
        assertFalse(PrimaryWindowRules.isAccessory(app, pet.copy(bounds = screen)))
    }

    @Test fun ambiguousWindowsAndUnknownOcclusionGeometryFailClosed() {
        assertNull(PrimaryWindowRules.selectExpected(app.packageName!!, listOf(app, app.copy(id = 11))))
        val unknown = banner().copy(bounds = PrimaryWindowRules.Bounds(0, 0, 0, 0))
        assertEquals(listOf(unknown), PrimaryWindowRules.blockingWindows(app, listOf(app, unknown)))
    }

    @Test fun edgeToEdgeNavigationBarIsAnOccludedStripWhileABottomSheetIsBlocking() {
        val navigation = banner(active = false).copy(bounds = PrimaryWindowRules.Bounds(0, 2300, 1080, 2400))
        assertEquals(app.id, PrimaryWindowRules.selectExpected(app.packageName!!, listOf(app, navigation)))
        assertNull(PrimaryWindowRules.selectExpected(app.packageName!!,
            listOf(app, navigation.copy(bounds = PrimaryWindowRules.Bounds(0, 1600, 1080, 2400)))))
        assertNull(PrimaryWindowRules.selectExpected(app.packageName!!, listOf(app, navigation.copy(focused = true))))
    }
}
