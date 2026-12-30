package cn.pocket.assistant

import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SecureStoreInstrumentedTest {
    @Test fun independentReaderWaitsForAnInFlightReplacement(): Unit = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val target = File(cache, "secure-store-${UUID.randomUUID()}.bin")
        val reader = SecureStore(AtomicFile(target))
        val staged = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = SecureStore(object : AtomicFile(target) {
            override fun startWrite(): FileOutputStream {
                val stream = super.startWrite()
                staged.countDown()
                try {
                    check(release.await(10, TimeUnit.SECONDS)) { "Reader did not reach the pending write" }
                    return stream
                } catch (error: Throwable) {
                    super.failWrite(stream)
                    throw error
                }
            }
        })
        val read = FutureTask { reader.load() }
        val readerThread = Thread(read, "secure-store-concurrent-read")
        try {
            // With an existing base file, an unguarded AtomicFile.openRead deletes the
            // replacement between startWrite and finishWrite on Android 15.
            reader.save(StoredState(selectedModel = "before"))
            val write = async(Dispatchers.IO) { writer.save(StoredState(selectedModel = "after")) }
            try {
                assertTrue(staged.await(10, TimeUnit.SECONDS))
                readerThread.start()
                withTimeout(10_000) {
                    while (!read.isDone && readerThread.state != Thread.State.BLOCKED) delay(5)
                }
                assertFalse("Reader returned before the replacement committed", read.isDone)
            } finally {
                release.countDown()
                write.await()
            }
            assertEquals("after", read.get(10, TimeUnit.SECONDS).selectedModel)
            assertEquals("after", SecureStore(AtomicFile(target)).load().selectedModel)
        } finally {
            release.countDown()
            readerThread.join(10_000)
            AtomicFile(target).delete()
        }
    }
}
