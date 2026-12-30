package cn.pocket.assistant

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import cn.pocket.assistant.pc.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

/** Private temporary files and an emulator-only test transport. No file picker or personal data. */
class FileResumeLinkInstrumentedTest {
    @Test(timeout=240000) fun interruptedWindowsTransfersResumeBothWays() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && Build.MODEL.contains("sdk") && args.containsKey("resume_fixture"))
        val key = UUID.fromString(args.getString("resume_id")).toString()
        val step = args.getString("resume_step")!!.toInt().also { require(it in 0..3) }
        val pc = Computer(id=key,name="Fixture", host="10.0.2.2", user="qa",
            port=args.getString("resume_fixture")!!.toInt(),fingerprint=args.getString("resume_pin")!!,
            pairedPhone="a".repeat(64))
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(cache, "transfer-fixture-$key")
        if (step==0) check(root.mkdir())
        check(root.isDirectory && root.canonicalFile.parentFile == cache.canonicalFile)
        val previous = File(root,"previous")
        if(step>0) {
            val (round,pid)=previous.readText().split(' ')
            assertEquals(step-1,round.toInt())
            assertNotEquals(pid.toInt(),android.os.Process.myPid())
        }
        val source = File(root,"续传-测试.bin")
        val stage = ReceiveStaging(root)
        val folder = "synthetic-test-directory"
        try {
            if(step==0) source.outputStream().use { out ->
                val block = ByteArray(32768) { (it * 31 + 7).toByte() }
                repeat(544) { out.write(block) }
                out.write(block,0,23)
            }
            val hash = source.inputStream().use { ResumableTransfer.hash(it,source.length()){true} }
            val offer = ResumableOffer(source.name,source.length(),hash)
            fun exercise(upload:Boolean, interrupt:Boolean) {
                PcTerminal().use { ssh ->
                    ssh.connect(pc.copy(pairedPhone=""),null,PhoneKey.get(key,step==0))
                    var bytes=0L
                    var offset=-1L
                    var saved=false
                    var last=-1
                    val checkPoint = 1024*1024L
                    val wire=ResumableTransfer(ssh.fileTransfer().buffered(), { line ->
                        if(line.startsWith("OFFSET "))offset=line.split(' ')[1].toLong()
                        ssh.write(line)
                    }, { b, start, count ->
                        if(interrupt && bytes>=checkPoint)throw IOException("fixture-stop")
                        ssh.writeFileBlock(b,start,count)
                        bytes+=count
                    }, { true }) { percent ->
                        last=percent
                        if(!upload && interrupt && percent>=8)throw IOException("fixture-stop")
                    }
                    try {
                        val retry = if (interrupt) null else stage.pending(pc).single()
                        if (upload) stage.send(pc,"selected-upload",offer,wire,retry){source.inputStream()}
                        else {
                            val received=wire.request()
                            assertEquals(offer,received)
                            stage.receive(pc,folder,offer,wire,retry){ f ->
                                assertEquals(hash,f.inputStream().use { ResumableTransfer.hash(it,f.length()){true} })
                                saved=true
                            }
                        }
                        assertFalse(interrupt)
                        assertEquals(100,last)
                        if(upload)assertTrue("sender replayed full file",bytes in 1 until offer.size)
                        else {
                            assertTrue(saved)
                            assertTrue("receiver did not resume",offset in 1 until offer.size)
                            assertFalse(stage.part(pc,folder,offer).exists())
                        }
                    } catch (e:IOException) {
                        if(!interrupt || e.message!="fixture-stop")throw e
                        assertTrue(last<100)
                        if(!upload) {
                            assertFalse(saved)
                            assertTrue(stage.part(pc,folder,offer).length() in 1 until offer.size)
                        }
                    }
                }
            }
            val interrupt=step%2==0
            exercise(step<2,interrupt)
            val pending=stage.pending(pc)
            if(interrupt) {
                val saved=pending.single()
                assertEquals(step==0,saved.sending)
                assertTrue(saved.position in 1 until offer.size)
                assertTrue(stage.pending(pc.copy(port=1)).isEmpty())
            } else assertTrue(pending.isEmpty())
            previous.writeText("$step "+android.os.Process.myPid())
        } finally {
            if(step==3) {
                PhoneKey.remove(key)
                check(root.canonicalFile==File(cache.canonicalFile,"transfer-fixture-$key"))
                root.deleteRecursively()
            }
        }
    }
}
