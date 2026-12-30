package cn.pocket.assistant.pc

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class TransferReminderTest {
    @get:Rule val tmp = TemporaryFolder()
    private val pc = Computer(user = "private-user", fingerprint = "test-server", pairedPhone = "e".repeat(64))
    private val folder = "content://private/hidden-folder"
    private val source = "content://private/example-source"
    private val bytes = ByteArray(98371) { (it * 23 + 7).toByte() }
    private fun hash(data: ByteArray) = ResumableTransfer.hash(data.inputStream(), data.size.toLong()) { true }
    private val offer = ResumableOffer("临时-private.bin", bytes.size.toLong(), hash(bytes))
    private val store get() = ReceiveStaging(tmp.root)
    private fun receiver(data: ByteArray, write: (String) -> Unit = {}) = ResumableTransfer(
        ("DATA\n".toByteArray() + data).inputStream(), write, { _, _, _ -> error("unexpected body") }, { true }, {})

    private fun stopped(position: Int = 1200): TransferReminder {
        assertThrows(IllegalArgumentException::class.java) {
            store.receive(pc, folder, offer, receiver(bytes.copyOf(position))) { fail("partial was saved") }
        }
        return store.pending(pc).single()
    }

    @Test fun restartRecoversPositionRequiresSameSelectionAndRejectsOtherAccount() {
        val hint = stopped()
        assertFalse(hint.sending)
        assertEquals(1200L, hint.position)
        assertEquals(offer.size, hint.total)
        assertTrue(hint.selected(pc, false, folder))
        assertFalse(hint.selected(pc, true, folder))
        assertFalse(hint.selected(pc, false, "$folder/other"))
        listOf(pc.copy(id = "other"), pc.copy(port = 2200), pc.copy(fingerprint = "new"),
            pc.copy(user = "other"), pc.copy(pairedPhone = "b".repeat(64))).forEach {
            assertTrue(store.pending(it).isEmpty())
            assertFalse(store.discard(it, hint))
        }
        val marker = File(store.part(pc, folder, offer).parentFile, hint.filename)
        for (field in listOf(pc.id, pc.user, pc.fingerprint, pc.pairedPhone, folder, offer.name, offer.sha256))
            assertFalse((marker.name + marker.readText()).contains(field))
        var instructions = 0
        val wire = receiver(bytes.drop(1200).toByteArray()) { instructions++ }
        for (different in listOf(offer.copy(name = "other.bin"), offer.copy(sha256 = "0".repeat(64)),
                offer.copy(size = 12))) {
            assertThrows(TransferMismatchException::class.java) {
                store.receive(pc, folder, different, wire, hint) { fail() }
            }
        }
        assertThrows(TransferMismatchException::class.java) {
            store.receive(pc, "$folder/new", offer, wire, hint) { fail() }
        }
        assertEquals(0, instructions)
        assertEquals(hint, store.pending(pc).single())
        store.receive(pc, folder, offer, wire, hint) { assertArrayEquals(bytes, it.readBytes()) }
        assertEquals(2, instructions)
        assertTrue(store.pending(pc).isEmpty())
    }

    @Test fun staleConfirmationAndActiveReceiveCannotDeleteReplacedOrUnrelatedParts() {
        val old = stopped()
        val file = store.part(pc, folder, offer)
        val unrelated = File(file.parentFile, "unrelated.part").apply { writeText("keep") }
        assertThrows(IOException::class.java) {
            store.receive(pc, folder, offer, receiver(bytes.copyOfRange(1200, bytes.size)), old) {
                assertTrue(store.pending(pc).isEmpty())
                assertFalse(store.discard(pc, old))
                store.prune(System.currentTimeMillis() + ReceiveStaging.RETENTION + 6000)
                assertTrue(file.isFile)
                throw IOException("disk")
            }
        }
        val latest = store.pending(pc).single()
        assertEquals(offer.size, latest.position)
        assertNotEquals(old.revision, latest.revision)
        assertFalse(store.discard(pc, old))
        assertFalse(store.discard(pc, latest.copy(id = "../unrelated")))
        assertTrue(store.discard(pc, latest))
        assertFalse(store.discard(pc, latest))
        assertTrue(store.pending(pc).isEmpty())
        assertFalse(file.exists())
        assertEquals("keep", unrelated.readText())
    }

    @Test fun expiryDropsInactiveDataAndHintsOnly() {
        val entry = stopped()
        val file = store.part(pc, folder, offer)
        val marker = File(file.parentFile, entry.filename)
        store.prune(System.currentTimeMillis() + ReceiveStaging.RETENTION + 1000)
        assertFalse(file.exists())
        assertFalse(marker.exists())
        assertTrue(store.pending(pc).isEmpty())
    }

    @Test fun savedToDestinationButReceiptLostNeverInvitesDuplicateSave() {
        var saved = 0
        assertThrows(IOException::class.java) {
            val wire = receiver(bytes) { if (it.startsWith("SAVED ")) throw IOException("no receipt") }
            store.receive(pc, folder, offer, wire) { saved++; assertArrayEquals(bytes, it.readBytes()) }
        }
        assertEquals(1, saved)
        assertFalse(store.part(pc, folder, offer).exists())
        assertTrue(store.pending(pc).isEmpty())
    }

    @Test fun noCorruptPartOrPromptLeftForIntegrityFailureOrEofAtZero() {
        val messages = mutableListOf<String>()
        assertThrows(TransferIntegrityException::class.java) {
            store.receive(pc, folder, offer, receiver(ByteArray(bytes.size), messages::add)) { fail() }
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.receive(pc, folder, offer, receiver(byteArrayOf(), messages::add)) { fail() }
        }
        assertFalse(store.part(pc, folder, offer).exists())
        assertTrue(store.pending(pc).isEmpty())
        assertTrue(messages.none { it.startsWith("SAVED ") })
    }

    @Test fun spaceCheckIncludesRemainingPartAndDestinationCopyAndRechecksBeforeCommit() {
        val hint = stopped()
        var instructions = 0
        val minimum = 2 * offer.size - hint.position + ReceiveStaging.RESERVE
        val limited = ReceiveStaging(tmp.root) { minimum - 1 }
        val wire = receiver(bytes.copyOfRange(1200, bytes.size)) { instructions++ }
        val error = assertThrows(TransferSpaceException::class.java) {
            limited.receive(pc, folder, offer, wire, hint, localCopy = true) { fail() }
        }
        assertEquals(1L, error.missing)
        assertEquals(0, instructions)
        assertEquals(hint, store.pending(pc).single())
        var checks = 0
        val changing = ReceiveStaging(tmp.root) {
            if (checks++ == 0) minimum else offer.size + ReceiveStaging.RESERVE - 10
        }
        val late = assertThrows(TransferSpaceException::class.java) {
            changing.receive(pc, folder, offer, wire, hint, localCopy = true) { fail() }
        }
        assertEquals(10L, late.missing)
        assertEquals(1, instructions)
        assertEquals(offer.size, store.pending(pc).single().position)
    }

    private fun sender(offset: Int, ack: Boolean = true, binary: (ByteArray, Int, Int) -> Unit): ResumableTransfer {
        val response = "OFFSET $offset " + hash(bytes.copyOf(offset)) + "\n" +
            if (ack) "SAVED " + offer.sha256 + "\n" else ""
        return ResumableTransfer(response.byteInputStream(), {}, binary, { true }, {})
    }

    @Test fun outgoingResumeKeepsOnlyOpaqueHintAndRequiresRemoteOffsetBeforeSending() {
        var sent = 0
        val first = sender(0) { _, _, count ->
            if (sent > 0) throw IOException("offline")
            sent += count
        }
        assertThrows(IOException::class.java) {
            store.send(pc, source, offer, first) { bytes.inputStream() }
        }
        val hint = store.pending(pc).single()
        assertTrue(hint.sending)
        assertEquals(sent.toLong(), hint.position)
        assertTrue(hint.selected(pc, true, source))
        val files = store.part(pc, folder, offer).parentFile!!.listFiles()!!
        assertEquals(hint.filename, files.single().name)
        assertFalse(files.single().readText().contains(source))
        val output = ByteArrayOutputStream()
        assertThrows(TransferMismatchException::class.java) {
            store.send(pc, "$source/other", offer, sender(0, binary = output::write), hint) { error("read") }
        }
        assertThrows(TransferMismatchException::class.java) {
            store.send(pc, source, offer.copy(sha256 = "b".repeat(64)), sender(0, binary = output::write), hint) { error("read") }
        }
        assertThrows(TransferResumeUnavailable::class.java) {
            store.send(pc, source, offer, sender(0, binary = output::write), hint) { bytes.inputStream() }
        }
        assertEquals(0, output.size())
        assertEquals(hint, store.pending(pc).single())
        store.send(pc, source, offer, sender(sent, binary = output::write), hint) { bytes.inputStream() }
        assertArrayEquals(bytes.copyOfRange(sent, bytes.size), output.toByteArray())
        assertTrue(store.pending(pc).isEmpty())
    }

    @Test fun missingOutgoingReceiptLeavesUnconfirmedHintAndClearingOnlyRemovesHint() {
        assertThrows(IllegalArgumentException::class.java) {
            store.send(pc, source, offer, sender(0, ack = false) { _, _, _ -> }) { bytes.inputStream() }
        }
        val hint = store.pending(pc).single()
        assertTrue(hint.sending)
        assertEquals(hint.total, hint.position)
        assertTrue(store.discard(pc, hint))
        assertTrue(store.pending(pc).isEmpty())
    }

    @Test fun randomPrefixAndLongUnicodeNamesStayInsideProviderLimit() {
        val name = "报告".repeat(48) + "🙂".repeat(9) + ".docx"
        val output = receivedName("abcdef12345-", name)
        assertTrue(output.toByteArray().size <= 240)
        assertEquals(output, output.toByteArray().decodeToString())
        assertTrue(output.endsWith(".docx"))
        assertTrue(output.startsWith("abcdef12345-"))
        assertNotEquals(receivedName("ab-", "same.txt"), receivedName("cd-", "same.txt"))
        assertThrows(IllegalArgumentException::class.java) { receivedName("abc-", "../bad.txt") }
    }
}
