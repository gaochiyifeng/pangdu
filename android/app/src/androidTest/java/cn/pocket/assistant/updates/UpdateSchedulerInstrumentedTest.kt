package cn.pocket.assistant.updates

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** Real WorkManager database/scheduling; all test work is delayed 24h and never contacts a feed. */
@RunWith(AndroidJUnit4::class)
class UpdateSchedulerInstrumentedTest {
    @Test fun uniqueDailyWorkHasNetworkConstraintAndRespectsExplicitDisable(): Unit = runBlocking {
        assumeTrue("Use a dedicated emulator only", Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk", true) || Build.MODEL.contains("emulator", true))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = UpdateStore(context)
        val original = store.configuration()
        val hadFeed = store.preferences.contains("feed")
        val manager = WorkManager.getInstance(context)
        suspend fun infos(): List<WorkInfo> = withContext(Dispatchers.IO) {
            manager.getWorkInfosForUniqueWork(UpdateScheduler.WORK_NAME).get(10, TimeUnit.SECONDS)
        }
        suspend fun awaitActive(count: Int): List<WorkInfo> = withTimeout(10_000) {
            var result = infos().filter { !it.state.isFinished }
            while (result.size != count) { delay(50); result = infos().filter { !it.state.isFinished } }
            result
        }
        try {
            withContext(Dispatchers.IO) { manager.cancelUniqueWork(UpdateScheduler.WORK_NAME).result.get(10, TimeUnit.SECONDS) }
            store.configure("https://updates.example/latest.json", true)
            UpdateScheduler.reconcile(context)
            val first = awaitActive(1).single()
            assertEquals(TimeUnit.HOURS.toMillis(24), first.periodicityInfo?.repeatIntervalMillis)
            assertEquals(TimeUnit.HOURS.toMillis(24), first.initialDelayMillis)
            assertEquals(NetworkType.CONNECTED, first.constraints.requiredNetworkType)
            assertEquals(0, first.runAttemptCount)
            UpdateScheduler.reconcile(context)
            delay(100)
            assertEquals("Reopening the app must not enqueue a second daily job", first.id, awaitActive(1).single().id)
            store.configure("https://updates.example/latest.json", false)
            UpdateScheduler.reconcile(context)
            awaitActive(0)
            store.configure("", true)
            UpdateScheduler.reconcile(context)
            // A legacy blank/custom source now migrates to the managed channel. The explicit
            // automatic switch, rather than an editable/empty URL, controls daily scheduling.
            val restored = awaitActive(1).single()
            assertEquals(UpdateStore.DEFAULT_FEED_URL, UpdateStore(context).configuration().feedUrl)
            assertEquals(TimeUnit.HOURS.toMillis(24), restored.initialDelayMillis)
            assertEquals(0, restored.runAttemptCount)
        } finally {
            store.configure(original.feedUrl, original.automatic)
            if (!hadFeed) store.preferences.edit().remove("feed").commit()
            UpdateScheduler.reconcile(context)
        }
    }
}
