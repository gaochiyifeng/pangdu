package cn.pocket.assistant.updates

import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.BuildConfig
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Standalone public-internet acceptance test: run this class explicitly on the dedicated QA emulator.
 * Uses the real client to read public metadata; never downloads, installs, or writes preferences.
 * The production check may clean its expired download-cache files. Reported APK hashes are metadata
 * declarations only; this test does not verify APK bytes.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class UpdateLiveFeedInstrumentedTest {
    @Test
    fun publicFeedMatchesInstalledApplicationAndReportsAvailability(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installed = context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
        val reportDirectory = File(context.filesDir, "qa-v006")
        assertTrue("The private QA report directory must be available", reportDirectory.isDirectory || reportDirectory.mkdirs())
        val reportFile = File(reportDirectory, "live-update-check.json")
        val startedAt = SystemClock.elapsedRealtime()
        val report = JSONObject()
            .put("test", "UpdateLiveFeedInstrumentedTest")
            .put("feedUrl", UpdateStore.DEFAULT_FEED_URL)
            .put("startedAtEpochMillis", System.currentTimeMillis())
            .put("scope", "public_update_metadata_only")
            .put("apkDownloaded", false)
            .put("apkBytesVerified", false)
            .put("installationRequested", false)
            .put("preferencesWritten", false)
            .put("installed", JSONObject()
                .put("packageName", installed.packageName)
                .put("versionCode", installed.longVersionCode)
                .put("versionName", installed.versionName)
                .put("minSdk", context.applicationInfo.minSdkVersion))
            .put("device", JSONObject()
                .put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("fingerprint", Build.FINGERPRINT))
            .put("validationPassed", false)

        try {
            val result = withTimeout(45_000) { UpdateClient(context).check(UpdateStore.DEFAULT_FEED_URL) }
            val manifest = result.manifest
            val expectedAvailable = manifest.versionCode > BuildConfig.VERSION_CODE.toLong()
            report.put("manifest", manifest.toJson())
                .put("available", result.available)
                .put("expectedAvailable", expectedAvailable)

            assertEquals(BuildConfig.APPLICATION_ID, context.packageName)
            assertEquals(BuildConfig.APPLICATION_ID, installed.packageName)
            assertEquals(BuildConfig.VERSION_CODE.toLong(), installed.longVersionCode)
            assertEquals(BuildConfig.VERSION_NAME, installed.versionName)
            assertEquals(BuildConfig.APPLICATION_ID, manifest.packageName)
            assertTrue("The public feed must not be older than this build", manifest.versionCode >= BuildConfig.VERSION_CODE.toLong())
            assertTrue("The public release must support the QA device", manifest.minSdk <= Build.VERSION.SDK_INT)
            assertEquals("Only a higher version is available as an update", expectedAvailable, result.available)
            if (manifest.versionCode == BuildConfig.VERSION_CODE.toLong()) {
                assertEquals(BuildConfig.VERSION_NAME, manifest.versionName)
                assertEquals(context.applicationInfo.minSdkVersion, manifest.minSdk)
            }
            report.put("validationPassed", true)
        } catch (error: Throwable) {
            report.put("errorType", error.javaClass.name)
                .put("errorMessage", error.message ?: error.toString())
            if (error is UpdateException) report.put("errorCode", error.code)
            throw error
        } finally {
            report.put("finishedAtEpochMillis", System.currentTimeMillis())
                .put("durationMillis", SystemClock.elapsedRealtime() - startedAt)
            reportFile.writeText(report.toString(2) + "\n", Charsets.UTF_8)
        }
    }
}
