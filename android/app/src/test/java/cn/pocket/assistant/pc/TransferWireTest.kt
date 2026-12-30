package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

class TransferWireTest {
    private val bytes=ByteArray(70883){(31*it).toByte()}
    private val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private val offer=TransferOffer("测试.bin",bytes.size)
    private val output=ByteArrayOutputStream()
    private val steps=mutableListOf<Int>()
    private var active=true
    private fun peer(input:ByteArray)=TransferWire(input.inputStream(),{output.write(it.toByteArray())},
        {b,o,n->output.write(b,o,n)},{active},{steps.add(it)})
    @Test fun exactBinaryDataAndFinalReceipt(){
        peer("ACCEPT\nSAVED $hash\n".toByteArray()).send(offer,bytes.inputStream())
        assertArrayEquals(offer.header().toByteArray()+bytes+"$hash\n".toByteArray(),output.toByteArray())
        assertEquals(100,steps.last())
        assertTrue(steps.dropLast(1).all { it < 100 })
        assertTrue(steps.size>2)
    }
    @Test fun bodyAloneIsNotAReceiptInEitherDirection() {
        val positions = mutableListOf<Long>()
        val sender = peer("ACCEPT\nNO\n".toByteArray())
        sender.onPosition = { positions.add(it) }
        assertThrows(IllegalArgumentException::class.java) { sender.send(offer, bytes.inputStream()) }
        assertEquals(0L, positions.first())
        assertEquals(bytes.size.toLong(), positions.last())
        val receiver = peer(bytes + "$hash\n".toByteArray())
        assertThrows(IllegalStateException::class.java) { receiver.receive(offer) { active = false } }
        assertTrue(steps.all { it in 0..99 })
        assertFalse(output.toString("UTF-8").contains("SAVED"))
    }
    @Test fun receiveDoesNotAcceptUntilExplicitlyConfirmed(){
        val wire=peer(offer.header().toByteArray()+bytes+"$hash\n".toByteArray())
        assertEquals(offer,wire.request())
        assertEquals("REQUEST\n",output.toString("UTF-8"))
        var committed=false
        wire.receive(offer){assertArrayEquals(bytes,it);committed=true}
        assertTrue(committed)
        assertEquals("REQUEST\nACCEPT\nSAVED $hash\n",output.toString("UTF-8"))
    }
    @Test fun rejectedUploadAndCancellationSendNoBytes(){
        assertThrows(IllegalArgumentException::class.java){peer("NO\n".toByteArray()).send(offer,bytes.inputStream())}
        assertEquals(offer.header(),output.toString("UTF-8"))
        active=false
        assertThrows(IllegalStateException::class.java){peer(byteArrayOf()).receive(offer){fail()}}
        assertEquals(offer.header(),output.toString("UTF-8"))
    }
    @Test fun refusesCorruptOrTruncatedFiles(){
        for(stream in listOf(bytes.copyOf(33),bytes+"wrong\n".toByteArray())){
            assertThrows(IllegalArgumentException::class.java){peer(stream).receive(offer){fail()}}
        }
        assertFalse(output.toString("UTF-8").contains("SAVED"))
    }
    @Test fun noPathsOrBadMetadata(){
        for(name in listOf("..","../a","a\\b","a:b","d.","a\nc","n\u202em","CON.txt","aux","x".repeat(121)))
            assertThrows(IllegalArgumentException::class.java){TransferOffer(name,4)}
        assertThrows(IllegalArgumentException::class.java){TransferOffer("x",-1)}
        assertThrows(IllegalArgumentException::class.java){TransferOffer("x",TransferOffer.MAX+1)}
        assertThrows(IllegalArgumentException::class.java){TransferOffer.parse("""{"size":1,"name":"x","path":"a"}""")}
        assertEquals(TransferOffer.MAX,TransferOffer("x",TransferOffer.MAX).size)
    }
}
