package cn.pocket.assistant.updates

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Uses the installed APK and isolated synthetic preferences; never contacts an update server. */
@RunWith(AndroidJUnit4::class)
class UpdateInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun release(version: Long = 7) = UpdateManifest("cn.pocket.assistant", version, "0.00$version", 34,
        "https://updates.example/pangdu.apk", "a".repeat(64), 1024, "仅为测试")

    @Test fun realApkSignatureAndIdentityAreReadButInstalledVersionCannotBeReinstalled(): Unit = runBlocking {
        withContext(Dispatchers.IO) {
            val root = File(context.cacheDir, "update-validation-${UUID.randomUUID()}").apply { mkdirs() }
            val copy = File(root, "installed.apk")
            try {
                File(context.applicationInfo.sourceDir).copyTo(copy)
                val runtime = AndroidUpdateRuntime(context)
                val installed = runtime.installed()
                val archive = runtime.archive(copy)
                assertEquals(installed.packageName, archive.packageName)
                assertEquals(installed.versionCode, archive.versionCode)
                assertTrue(installed.signerSha256.isNotEmpty())
                assertEquals(installed.signerSha256, archive.signerSha256)
                val digest = MessageDigest.getInstance("SHA-256")
                copy.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                }
                val manifest = UpdateManifest(installed.packageName, installed.versionCode, installed.versionName, archive.minSdk,
                    "https://updates.example/current.apk", digest.digest().hex(), copy.length())
                try {
                    UpdateClient(root, runtime).verifyDownloaded(DownloadedUpdate(manifest, copy))
                    fail("The currently installed version must be rejected before installer access")
                } catch (error: UpdateException) { assertEquals("not_newer", error.code) }
                try {
                    UpdateClient(root, runtime).verifyDownloaded(DownloadedUpdate(manifest.copy(versionCode = installed.versionCode + 1), copy))
                    fail("Metadata must not relabel the actual installed APK as a newer release")
                } catch (error: UpdateException) { assertEquals("version_mismatch", error.code) }
            } finally { copy.delete(); root.delete() }
        }
    }

    private suspend fun withStore(block: suspend (UpdateStore) -> Unit) {
        val prefs = context.getSharedPreferences("updates-test-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        try { block(UpdateStore(prefs)) } finally { prefs.edit().clear().commit() }
    }

    @Test fun defaultAutomaticWithoutFeedAndDisabledChecksNeverUseNetwork(): Unit = runBlocking {
        withStore { store ->
            var checks = 0; var notices = 0
            val run = DailyUpdateCheck(store, { checks++; UpdateCheck(release(), true) }, { notices++; UpdateNotificationResult.POSTED })
            assertTrue(store.configuration().automatic)
            assertEquals(UpdateStore.DEFAULT_FEED_URL, store.configuration().feedUrl)
            store.configure("", true)
            assertEquals("", store.configuration().feedUrl)
            run.run()
            store.configure("https://updates.example/latest.json", false)
            run.run()
            assertEquals(0, checks); assertEquals(0, notices)
        }
    }

    @Test fun dailyChecksRemindOncePerVersionAndFeedChangeDoesNotInheritAnotherSourcesHighVersion(): Unit = runBlocking {
        withStore { store ->
            store.configure("https://test-updates.example/latest.json", true)
            var version = 500L; var checks = 0; val notices = mutableListOf<Long>()
            val run = DailyUpdateCheck(store, { checks++; UpdateCheck(release(version), true) }, {
                notices += it.versionCode; UpdateNotificationResult.POSTED
            })
            run.run(); run.run()
            assertEquals(listOf(500L), notices)
            store.configure("https://updates.example/latest.json", true)
            version = 7
            run.run(); run.run()
            assertEquals(listOf(500L, 7L), notices)
            assertEquals(4, checks)
            assertEquals(7L, store.status().latest?.versionCode)
        }
    }

    @Test fun disabledNotificationsKeepInAppResultAndDoNotMarkTheVersionAsNotified(): Unit = runBlocking {
        withStore { store ->
            store.configure("https://updates.example/latest.json", true)
            var enabled = false; var calls = 0
            val run = DailyUpdateCheck(store, { UpdateCheck(release(), true) }, {
                calls++; if (enabled) UpdateNotificationResult.POSTED else UpdateNotificationResult.DISABLED
            })
            run.run()
            assertEquals(7L, store.status().latest?.versionCode)
            assertTrue(store.status().notification.contains("未开启"))
            assertEquals(0L, store.preferences.getLong("notified_version", 0))
            enabled = true; run.run(); run.run()
            assertEquals(2, calls)
            assertEquals(7L, store.preferences.getLong("notified_version", 0))
        }
    }

    @Test fun changingFeedDuringARequestDiscardsItsLateResultAndReminder(): Unit = runBlocking {
        withStore { store ->
            store.configure("https://first.example/latest.json", true)
            var notices = 0
            DailyUpdateCheck(store, {
                store.configure("https://second.example/latest.json", true)
                UpdateCheck(release(), true)
            }, { notices++; UpdateNotificationResult.POSTED }).run()
            assertNull(store.status().latest)
            assertEquals(0, notices)
            assertEquals(0L, store.status().checkedAt)
        }
    }

    @Test fun networkFailureIsReportedWithoutErasingAnEarlierAvailableRelease(): Unit = runBlocking {
        withStore { store ->
            store.configure("https://updates.example/latest.json", true)
            store.record(store.configuration(), UpdateCheck(release(), true))
            DailyUpdateCheck(store, { throw UpdateException("network_error", "测试离线") }, { error("No reminder on a failed check") }).run()
            assertEquals("测试离线", store.status().message)
            assertEquals(7L, store.status().latest?.versionCode)
        }
    }
}
