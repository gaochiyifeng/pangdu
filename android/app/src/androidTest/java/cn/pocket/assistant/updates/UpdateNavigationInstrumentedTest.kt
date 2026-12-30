package cn.pocket.assistant.updates

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import cn.pocket.assistant.BuildConfig
import cn.pocket.assistant.MainActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Production navigation only. No check/download button is pressed; installation Intents are blocked. */
@RunWith(AndroidJUnit4::class)
class UpdateNavigationInstrumentedTest {
    // ActivityScenario matches lifecycle callbacks against the launch Intent's filter fields.
    // Keep these aligned with the notification Intent, which MainActivity retains via setIntent.
    @get:Rule
    val ui = AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>(
        activityRule = ActivityScenarioRule(
            Intent(InstrumentationRegistry.getInstrumentation().targetContext, MainActivity::class.java)
        ),
        activityProvider = { rule ->
            var activity: MainActivity? = null
            rule.scenario.onActivity { activity = it }
            checkNotNull(activity)
        }
    )
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private lateinit var store: UpdateStore
    private var savedPreferences: Map<String, *> = emptyMap<String, Any>()
    private val installationAttempts = AtomicInteger()
    private val installationMonitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            @Suppress("DEPRECATION")
            val installation = intent.action == Intent.ACTION_INSTALL_PACKAGE ||
                (intent.action == Intent.ACTION_VIEW && intent.type == "application/vnd.android.package-archive")
            if (!installation) return null
            installationAttempts.incrementAndGet()
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    @Before fun prepareWithoutNetworkWork() {
        store = UpdateStore(context)
        savedPreferences = store.preferences.all.toMap()
        // Keep the real default URL visible while preventing an unrelated scheduled check.
        WorkManager.getInstance(context).cancelUniqueWork(UpdateScheduler.WORK_NAME).result.get(10, TimeUnit.SECONDS)
        assertTrue(store.preferences.edit().clear().commit())
        installationAttempts.set(0)
        instrumentation.addMonitor(installationMonitor)
    }

    @After fun restoreConfiguration() {
        instrumentation.removeMonitor(installationMonitor)
        if (!::store.isInitialized) return
        val edit = store.preferences.edit().clear()
        savedPreferences.forEach { (key, value) -> when (value) {
            is String -> edit.putString(key, value)
            is Boolean -> edit.putBoolean(key, value)
            is Long -> edit.putLong(key, value)
            is Int -> edit.putInt(key, value)
            is Float -> edit.putFloat(key, value)
            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
        } }
        assertTrue(edit.commit())
        UpdateScheduler.reconcile(context)
    }

    private fun assertDefaultUpdatePage() {
        ui.onNode(hasText("检查更新") and !hasClickAction()).assertIsDisplayed()
        ui.onNodeWithText("胖嘟 ${BuildConfig.VERSION_NAME}").assertIsDisplayed()
        ui.onNodeWithText(UpdateStore.DEFAULT_FEED_URL).assertDoesNotExist()
        ui.onNodeWithText("每天自动检查更新").performScrollTo().assertIsDisplayed()
        ui.onNode(isToggleable()).assertIsOn()
        ui.onNode(hasText("检查更新") and hasClickAction()).assertExists().assertIsEnabled()
        ui.onNodeWithText("安装更新").assertDoesNotExist()
        assertEquals(0, installationAttempts.get())
        assertEquals("Navigation must not perform a version request", 0L, store.status().checkedAt)
        assertNull(store.status().latest)
    }

    private fun screenshot(name: String) {
        val directory = File(context.filesDir, "qa-v007").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use {
            ui.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    @Test fun legacyCustomSourceMigratesToManagedChannelWithoutEnablingAutomaticChecks() {
        store.configure("https://example.invalid/old-release.json", false)
        val migrated = UpdateStore(context).configuration()
        assertEquals(UpdateStore.DEFAULT_FEED_URL, migrated.feedUrl)
        assertFalse(migrated.automatic)
        assertNull(store.status().latest)
        assertEquals(0L, store.status().checkedAt)
    }

    @Test fun settingsEntryShowsDefaultFeedAndDailySwitchWithoutCheckingOrInstalling() {
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开角色侧栏").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithContentDescription("打开角色侧栏").performClick()
        ui.onNodeWithText("设置").performScrollTo().performClick()
        ui.onNodeWithText("版本更新").performScrollTo().performClick()
        assertDefaultUpdatePage()
        screenshot("updates-settings-navigation")
    }

    @Test fun notificationExtraOpensOnlyUpdatePageOnExistingAndRecreatedActivity() {
        ui.waitUntil(15_000) { ui.onAllNodesWithContentDescription("打开角色侧栏").fetchSemanticsNodes().isNotEmpty() }
        val originalActivity = ui.activity
        val open = Intent(context, MainActivity::class.java)
            .putExtra(UpdateScheduler.OPEN_PAGE_EXTRA, "updates")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        ui.runOnIdle { context.startActivity(open) }
        ui.waitUntil(10_000) { ui.onAllNodesWithText("每天自动检查更新").fetchSemanticsNodes().isNotEmpty() }
        ui.activityRule.scenario.onActivity { activity ->
            assertSame("The notification must reuse the existing Activity", originalActivity, activity)
            assertEquals("updates", activity.intent.getStringExtra(UpdateScheduler.OPEN_PAGE_EXTRA))
        }
        assertDefaultUpdatePage()
        ui.activityRule.scenario.recreate()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("每天自动检查更新").fetchSemanticsNodes().isNotEmpty() }
        ui.activityRule.scenario.onActivity { activity ->
            assertNotSame("Recreation must create a new Activity", originalActivity, activity)
            assertEquals("updates", activity.intent.getStringExtra(UpdateScheduler.OPEN_PAGE_EXTRA))
        }
        assertDefaultUpdatePage()
        screenshot("updates-notification-navigation")
    }
}
