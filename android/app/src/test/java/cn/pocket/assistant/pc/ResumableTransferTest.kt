package cn.pocket.assistant.pc

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ResumableTransferTest {
    private val bytes = ByteArray(92_317) { (it * 19 + 7).toByte() }
    private val hash = sha(bytes)
    private val offer = ResumableOffer("传输-🙂.bin", bytes.size.toLong(), hash)

    private fun sha(value: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(value).joinToString("") { "%02x".format(it) }

    private fun prefixHash(value: ByteArray, length: Int) = sha(value.copyOfRange(0, length))

    private class Wire(inputBytes: ByteArray, private val enabled: () -> Boolean = { true }) {
        val text = ByteArrayOutputStream()
        val binary = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        val positions = mutableListOf<Long>()
        val transfer = ResumableTransfer(
            ByteArrayInputStream(inputBytes),
            { text.write(it.toByteArray(Charsets.UTF_8)) },
            { block, offset, size ->
                assertTrue("wire block must respect the SSH write limit", size in 1..32768)
                binary.write(block, offset, size)
            }, enabled, progress::add
        ).apply { onPosition = { positions.add(it) } }
    }

    private fun offerLine() = offer.header().toByteArray(Charsets.UTF_8)
    private fun emptyHash() = sha(byteArrayOf())

    @Test fun v2OfferUsesExactFieldsAndStrictCanonicalTypes() {
        assertEquals("\n", offer.header().takeLast(1))
        assertFalse(offer.header().startsWith('\uFEFF'))
        assertEquals(offer, ResumableOffer.parse(offer.header().dropLast(1)))
        assertEquals(ResumableOffer.MAX, ResumableOffer("max.bin", ResumableOffer.MAX, hash).size)
        assertThrows(IllegalArgumentException::class.java) {
            ResumableOffer.parse("""{"v":2,"name":"x","size":1.0,"sha256":"$hash"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResumableOffer.parse("""{"v":2,"name":"x","size":1e0,"sha256":"$hash"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResumableOffer.parse("""{"v":2,"name":"x","size":01,"sha256":"$hash"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResumableOffer.parse("""{"v":2,"name":"x","size":1,"sha256":"${hash.uppercase()}"}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResumableOffer.parse("""{"v":2,"name":"x","size":1,"sha256":"$hash","path":"x"}""")
        }
    }

    @Test fun rejectsMalformedUtf16AndWindowsDeviceOrPathNames() {
        val invalid = listOf("", ".", "..", "../x", "a/b", "a\\b", "a:b", "x.", "x ",
            "CON", "con.txt", "NUL .bin", "COM1", "LPT9.dat", "CONIN$", "CONOUT$.txt",
            "a\nname", "b\u202Etxt", "x".repeat(121), String(charArrayOf(0xd800.toChar())),
            String(charArrayOf(0xdc00.toChar())))
        for (name in invalid) {
            assertThrows(name, IllegalArgumentException::class.java) {
                ResumableOffer.validateName(name)
            }
        }
        assertTrue(ResumableOffer("ok-🙂.txt", 0, emptyHash()).name.isNotEmpty())
        assertThrows(IllegalArgumentException::class.java) { ResumableOffer("x", -1, hash) }
        assertThrows(IllegalArgumentException::class.java) {
            ResumableOffer("x", ResumableOffer.MAX + 1, hash)
        }
        assertThrows(IllegalArgumentException::class.java) { ResumableOffer("x", 1, "g".repeat(64)) }
    }

    @Test fun requestUsesRequest2AndReadsUtf8OfferLine() {
        val wire = Wire(offerLine())
        assertEquals(offer, wire.transfer.request())
        assertEquals("REQUEST2\n", wire.text.toString("UTF-8"))
    }

    @Test fun sendStartsAtZeroAndRequiresSavedReceiptBeforeHundredPercent() {
        val input = "OFFSET 0 ${emptyHash()}\nSAVED $hash\n".toByteArray() // response follows later in the peer stream
        // In this duplex test the input stream contains the receiver's OFFSET and SAVED lines.
        val wire = Wire(input)
        wire.transfer.send(offer) { bytes.inputStream() }
        assertEquals(offer.header() + "DATA\n", wire.text.toString("UTF-8"))
        assertArrayEquals(bytes, wire.binary.toByteArray())
        assertTrue(wire.progress.isNotEmpty())
        assertTrue(wire.progress.dropLast(1).all { it in 0..99 })
        assertEquals(100, wire.progress.last())
    }

    @Test fun sendResumesOnlyAfterPrefixHashMatches() {
        val prefix = 12_345
        val wire = Wire("OFFSET $prefix ${prefixHash(bytes, prefix)}\nSAVED $hash\n".toByteArray())
        wire.transfer.send(offer) { bytes.inputStream() }
        assertEquals(offer.header() + "DATA\n", wire.text.toString("UTF-8"))
        assertArrayEquals(bytes.copyOfRange(prefix, bytes.size), wire.binary.toByteArray())
        assertEquals(prefix.toLong(), wire.positions.first())
        assertEquals(offer.size, wire.positions.last())
    }

    @Test fun changedSourceIsNotSuccessfulEvenWithAMatchingPeerReceipt() {
        val wire = Wire("OFFSET 0 ${emptyHash()}\nSAVED $hash\n".toByteArray())
        val changed = bytes.clone().also { it[0] = 0 }
        assertThrows(TransferIntegrityException::class.java) {
            wire.transfer.send(offer) { changed.inputStream() }
        }
        assertFalse(wire.progress.contains(100))
    }

    @Test fun sendResetsBadPrefixAndReopensSourceFromZero() {
        val prefix = 1000
        val wire = Wire("OFFSET $prefix ${"0".repeat(64)}\nSAVED $hash\n".toByteArray())
        var opens = 0
        wire.transfer.send(offer) { opens++; bytes.inputStream() }
        assertEquals(2, opens)
        assertEquals(offer.header() + "RESET\n", wire.text.toString("UTF-8"))
        assertEquals(0L, wire.positions.first())
        assertArrayEquals(bytes, wire.binary.toByteArray())
    }

    @Test fun sendRejectsNoncanonicalOrOversizedOffsetsBeforeOpeningSource() {
        for (line in listOf("OFFSET 01 ${emptyHash()}\n", "OFFSET ${offer.size + 1} ${emptyHash()}\n",
                "OFFSET 1 ${"A".repeat(64)}\n", "OFFSET +1 ${emptyHash()}\n")) {
            val wire = Wire(line.toByteArray())
            var opened = false
            assertThrows(IllegalArgumentException::class.java) {
                wire.transfer.send(offer) { opened = true; bytes.inputStream() }
            }
            assertFalse(opened)
        }
    }

    @Test fun receiveAppendsToPartialAndOnlySavesAfterFullHashVerification() {
        val offset = 17_123
        val partial = Files.createTempFile("resumable-", ".part").toFile()
        try {
            partial.writeBytes(bytes.copyOfRange(0, offset))
            val wire = Wire("DATA\n".toByteArray() + bytes.copyOfRange(offset, bytes.size))
            var saved = false
            wire.transfer.receive(offer, partial) {
                assertArrayEquals(bytes, it.readBytes())
                saved = true
            }
            assertTrue(saved)
            assertEquals(offset.toLong(), wire.positions.first())
            assertEquals(offer.size, wire.positions.last())
            assertEquals("OFFSET $offset ${prefixHash(bytes, offset)}\nSAVED $hash\n",
                wire.text.toString("UTF-8"))
            assertArrayEquals(bytes, partial.readBytes())
            assertEquals(100, wire.progress.last())
            assertTrue(wire.progress.dropLast(1).all { it in 0..99 })
        } finally {
            partial.delete()
        }
    }

    @Test fun receiveHonorsResetAndReplacesCorruptPartialFromZero() {
        val partial = Files.createTempFile("resumable-", ".part").toFile()
        try {
            partial.writeBytes(byteArrayOf(5, 4, 3))
            val wire = Wire("RESET\n".toByteArray() + bytes)
            wire.transfer.receive(offer, partial) { assertArrayEquals(bytes, it.readBytes()) }
            assertEquals(0L, wire.positions.first())
            assertEquals("OFFSET 3 ${sha(byteArrayOf(5, 4, 3))}\nSAVED $hash\n",
                wire.text.toString("UTF-8"))
            assertArrayEquals(bytes, partial.readBytes())
        } finally {
            partial.delete()
        }
    }

    @Test fun receiveKeepsPartialAndNeverSavesOnBadHashOrTruncation() {
        val partial = Files.createTempFile("resumable-", ".part").toFile()
        try {
            val badOffer = ResumableOffer(offer.name, offer.size, "0".repeat(64))
            val bad = Wire("DATA\n".toByteArray() + bytes)
            var saved = false
            assertThrows(TransferIntegrityException::class.java) {
                bad.transfer.receive(badOffer, partial) { saved = true }
            }
            assertFalse(saved)
            assertEquals("OFFSET 0 ${emptyHash()}\n", bad.text.toString("UTF-8"))
            assertArrayEquals(bytes, partial.readBytes())

            partial.writeBytes(byteArrayOf(11, 12, 13))
            val cut = ByteArrayInputStream("DATA\n".toByteArray() + byteArrayOf(21, 22))
            val truncated = ResumableTransfer(cut, { bad.text.write(it.toByteArray()) },
                { _, _, _ -> fail("truncated peer has no remaining bytes") }, { true }, {})
            assertThrows(IllegalArgumentException::class.java) { truncated.receive(offer, partial) { saved = true } }
            assertFalse(saved)
            assertArrayEquals(byteArrayOf(11, 12, 13, 21, 22), partial.readBytes())
            assertFalse(bad.text.toString("UTF-8").contains("SAVED"))
        } finally {
            partial.delete()
        }
    }

    @Test fun zeroByteTransferUsesEmptyPrefixHashAndCompletesAtOneHundredOnlyAfterSave() {
        val emptyOffer = ResumableOffer("empty.bin", 0, emptyHash())
        val wire = Wire("DATA\n".toByteArray())
        val partial = Files.createTempFile("resumable-", ".part").toFile()
        try {
            wire.transfer.receive(emptyOffer, partial) { assertEquals(0, it.length()) }
            assertEquals(listOf(0L), wire.positions)
            assertEquals("OFFSET 0 ${emptyHash()}\nSAVED ${emptyHash()}\n", wire.text.toString("UTF-8"))
            assertEquals(100, wire.progress.last())
        } finally {
            partial.delete()
        }
    }

    @Test fun hashConsumesExactlyDeclaredBytesAndChecksCancellation() {
        val input = ByteArrayInputStream(bytes + byteArrayOf(99))
            assertEquals(hash, ResumableTransfer.hash(ByteArrayInputStream(bytes), bytes.size.toLong()) { true })
        assertEquals(emptyHash(), ResumableTransfer.hash(ByteArrayInputStream(byteArrayOf()), 0) { true })
        assertThrows(IllegalArgumentException::class.java) {
            ResumableTransfer.hash(ByteArrayInputStream(byteArrayOf(1)), 2) { true }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ResumableTransfer.hash(ByteArrayInputStream(bytes + byteArrayOf(99)), bytes.size.toLong()) { true }
        }
        assertThrows(IllegalStateException::class.java) {
            ResumableTransfer.hash(ByteArrayInputStream(bytes), bytes.size.toLong()) { false }
        }
    }

    @Test fun cancellationLeavesDownloadedBytesAndDoesNotCommitOrReceipt() {
        val partial = Files.createTempFile("resumable-", ".part").toFile()
        try {
            var active = true
            val wire = ResumableTransfer(
                ByteArrayInputStream("DATA\n".toByteArray() + bytes),
                { wireText.write(it.toByteArray()) },
                { block, offset, count -> binaryCapture.write(block, offset, count) },
                { active },
                { value -> if (value >= 10) active = false }
            )
            assertThrows(IllegalStateException::class.java) { wire.receive(offer, partial) { fail("cancelled") } }
            assertTrue(partial.length() > 0)
            assertTrue(partial.length() < bytes.size)
            assertFalse(wireText.toString("UTF-8").contains("SAVED"))
        } finally {
            partial.delete()
            wireText.reset()
            binaryCapture.reset()
        }
    }

    private val wireText = ByteArrayOutputStream()
    private val binaryCapture = ByteArrayOutputStream()
}
