package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ReceiveStagingTest {
    @get:Rule val tmp=TemporaryFolder()
    private val pc=Computer(fingerprint="fixture-host",user="tester",pairedPhone="a".repeat(64))
    private val bytes=ByteArray(83149){(it*19).toByte()}
    private val offer=ResumableOffer("收件.bin",bytes.size.toLong(),
        ResumableTransfer.hash(bytes.inputStream(),bytes.size.toLong()){true})
    @Test fun receivingRequiresSameDeviceAccountDirectoryNameAndContent() {
        val staging=ReceiveStaging(tmp.root)
        val part=staging.part(pc,"one",offer)
        assertNotEquals(part,staging.part(pc,"two",offer))
        assertNotEquals(part,staging.part(pc.copy(user="different"),"one",offer))
        assertNotEquals(part,staging.part(pc.copy(fingerprint="new"),"one",offer))
        assertNotEquals(part,staging.part(pc.copy(pairedPhone="new"),"one",offer))
        assertNotEquals(part,staging.part(pc,"one",offer.copy(sha256="f".repeat(64))))
        assertNotEquals(part,staging.part(pc,"one",offer.copy(name="different.bin")))
        assertFalse(part.name.contains(offer.name))
    }
    @Test fun retryAfterFailedSavePreservesVerifiedBytesAndNoReceiptBeforeCommit() {
        val staging=ReceiveStaging(tmp.root)
        val sent=mutableListOf<String>()
        fun peer(b:ByteArray)=ResumableTransfer(("DATA\n".toByteArray()+b).inputStream(),
            {sent.add(it)},{_,_,_->error("unexpected")},{true},{})
        assertThrows(IOException::class.java) {
            staging.receive(pc,"dir",offer,peer(bytes)){throw IOException("disk")}
        }
        assertTrue(sent.none{it.startsWith("SAVED")})
        assertEquals(offer.size,staging.part(pc,"dir",offer).length())
        staging.receive(pc,"dir",offer,peer(byteArrayOf())) { file ->
            assertThrows(IllegalStateException::class.java) {
                staging.receive(pc,"dir",offer,peer(byteArrayOf())){error("second receiver")}
            }
            assertArrayEquals(bytes,file.readBytes())
        }
        assertTrue(sent[1].startsWith("OFFSET "+bytes.size+" "))
        assertTrue(sent.last().startsWith("SAVED "))
        assertFalse(staging.part(pc,"dir",offer).exists())
    }
    @Test fun removesOnlyExpiredPrivateParts() {
        val staging=ReceiveStaging(tmp.root)
        val part=staging.part(pc,"dir",offer)
        check(part.parentFile!!.mkdirs())
        val near=File(part.parentFile,"unrelated.part")
        part.writeText("a");near.writeText("b")
        staging.prune()
        assertTrue(part.isFile)
        staging.prune(System.currentTimeMillis()+ReceiveStaging.RETENTION+1000)
        assertFalse(part.exists())
        assertTrue(near.isFile)
    }
}
