package cn.pocket.assistant

import android.os.Build
import android.os.Bundle
import android.os.SystemClock.elapsedRealtimeNanos
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.pc.Computer
import cn.pocket.assistant.pc.PcTerminal
import cn.pocket.assistant.pc.PhoneKey
import cn.pocket.assistant.pc.ResumableOffer
import cn.pocket.assistant.pc.ResumableTransfer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong

/** One persistent PTY and two independent full transfers on the dedicated emulator fixtures. */
class ParallelFileEchoInstrumentedTest {
    private val size = 17_825_815L
    private val threshold = 1_048_576L
    private val digest = "5c5cfd88cb0da19695067393415bc044ebc000897c5920779c5204a5de023f0e"

    private fun hash(file: File): String {
        assertEquals(size, file.length())
        return file.inputStream().use { ResumableTransfer.hash(it, size) { !Thread.currentThread().isInterrupted } }
    }

    private fun report(line: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("stream", "\n$line\n")
        })
    }

    private data class Samples(val micros: LongArray, val first: Long, val last: Long)

    private fun sample(terminal: PcTerminal, input: DataInputStream, label: String, position: AtomicLong? = null): Samples {
        val micros = LongArray(100)
        var first = -1L
        var last = -1L
        for (i in micros.indices) {
            val request = "$label-$i\n"
            val expected = "pong-$request".toByteArray()
            val reply = ByteArray(expected.size)
            val before = position?.get() ?: -1L
            val start = elapsedRealtimeNanos()
            terminal.write(request)
            input.readFully(reply)
            val elapsed = elapsedRealtimeNanos() - start
            last = position?.get() ?: -1L
            assertArrayEquals(expected, reply)
            micros[i] = elapsed / 1_000L
            check(micros[i] > 0)
            if (i == 0) first = before
            if (position != null) check(before >= threshold && last >= before && last < size) {
                "$label-$i outside active transfer: $before..$last of $size"
            }
        }
        if (position != null) check(last > first) { "$label transfer did not advance during samples: $first..$last" }
        return Samples(micros, first, last)
    }

    private fun transfer(ssh: PcTerminal, source: File, upload: Boolean, position: AtomicLong, ready: CountDownLatch): Long {
        val offer = ResumableOffer(source.name, size, digest)
        var progress = -1
        var saved = false
        var sent = 0L
        val wire = ResumableTransfer(ssh.fileTransfer().buffered(), { line ->
            ssh.write(line)
            if (line == "SAVED $digest\n") saved = true
        }, { bytes, offset, count ->
            ssh.writeFileBlock(bytes, offset, count)
            sent += count
        }, { !Thread.currentThread().isInterrupted }) { progress = it }
        wire.onPosition = { bytes ->
            val previous = position.getAndSet(bytes)
            if (previous < 0) assertEquals("must transfer from zero", 0L, bytes)
            else check(bytes > previous && bytes <= size)
            if (previous < threshold && bytes >= threshold) ready.countDown()
        }
        val start = elapsedRealtimeNanos()
        if (upload) {
            // send checks the source digest and the peer's matching SAVED receipt before 100%.
            wire.send(offer) { source.inputStream() }
            assertEquals(size, sent)
        } else {
            assertEquals(offer, wire.request())
            val target = File(source.parentFile, "download.part")
            check(!target.exists())
            wire.receive(offer, target) { assertEquals(digest, hash(it)) }
            assertTrue("missing download receipt", saved)
        }
        val elapsed = (elapsedRealtimeNanos() - start) / 1_000L
        assertEquals(100, progress)
        assertEquals(size, position.get())
        return elapsed
    }

    @Test(timeout = 240_000)
    fun fixedPtyDuringFullUploadAndDownload() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk") &&
            args.containsKey("echo_port") && args.containsKey("resume_fixture"))
        fun arg(name: String) = requireNotNull(args.getString(name)) { "missing $name" }.also { require(it.isNotBlank()) }
        val resumeId = arg("resume_id")
        require(UUID.fromString(resumeId).toString().equals(resumeId, ignoreCase = true))
        val echo = Computer(name = "QA echo", host = "10.0.2.2", user = "qa",
            port = arg("echo_port").toInt(), fingerprint = arg("echo_pin")).checked()
        val files = Computer(id = resumeId, name = "QA files", host = "10.0.2.2", user = "qa",
            port = arg("resume_fixture").toInt(), fingerprint = arg("resume_pin")).checked()
        require(echo.port != files.port)

        val keyId = UUID.randomUUID().toString()
        check(!PhoneKey.exists(keyId))
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.canonicalFile
        val root = File(cache, "parallel-file-echo-$keyId")
        check(root.mkdir() && root.canonicalFile == root)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val identity = PhoneKey.get(keyId, true) // Android Keystore RSA-3072
            val source = File(root, "续传-测试.bin")
            source.outputStream().use { out ->
                val block = ByteArray(32768) { (it * 31 + 7).toByte() }
                repeat(544) { out.write(block) }
                out.write(block, 0, 23)
            }
            assertEquals(digest, hash(source))
            PcTerminal().use { terminal ->
                assertEquals(echo.host, terminal.connect(echo, null, identity))
                val input = DataInputStream(terminal.shell(96, 32).buffered())
                val idle = workers.submit<Samples> { sample(terminal, input, "idle") }.get(30, SECONDS)
                report("idle_us=" + idle.micros.joinToString(","))

                for (label in listOf("up", "down")) {
                    PcTerminal().use { ssh ->
                        assertEquals(files.host, ssh.connect(files, null, identity))
                        val position = AtomicLong(-1L)
                        val ready = CountDownLatch(1)
                        val job = workers.submit<Long> {
                            try { transfer(ssh, source, label == "up", position, ready) }
                            finally { ready.countDown() } // wake the caller on early protocol failure
                        }
                        check(ready.await(35, SECONDS)) { "$label did not reach 1 MiB" }
                        if (position.get() < threshold) job.get(5, SECONDS)
                        val samples = workers.submit<Samples> { sample(terminal, input, label, position) }.get(30, SECONDS)
                        val elapsed = job.get(60, SECONDS)
                        report("${label}_us=" + samples.micros.joinToString(","))
                        report("${label}_transfer_us=$elapsed ${label}_first_bytes=${samples.first} ${label}_last_bytes=${samples.last}")
                    }
                }
            }
        } finally {
            workers.shutdownNow()
            try {
                workers.awaitTermination(5, SECONDS)
            } finally {
                try { PhoneKey.remove(keyId) }
                finally { check(root.canonicalFile == root && root.deleteRecursively()) }
            }
        }
    }
}
