package cn.pocket.assistant.auth.external

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

/** Synthetic legacy file and in-memory test key. Never opens the Android credential stores. */
class ExternalAccountStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val one = ExternalAccount("ext_openrouter_1", ExternalProvider.OPENROUTER, "one", "synthetic-token-one")
    private val two = ExternalAccount("ext_chatgpt_2", ExternalProvider.CHATGPT, "two", "synthetic-token-two", "synthetic-refresh")

    @Test fun onlyConfirmedRecordIsRemovedAndMissingIdsAreIdempotent() {
        val file = File(temporary.root, "accounts.bin")
        val writes = mutableListOf<Boolean>()
        val store = ExternalAccountStore(file) { allowCreate -> writes.add(allowCreate); key }
        assertTrue(store.readAccounts().getOrThrow().isEmpty())
        assertFalse(file.exists())
        assertTrue(writes.isEmpty())
        store.save(one)
        store.save(two)
        assertEquals(listOf(one, two), store.readAccounts().getOrThrow())
        assertFalse(file.readText().contains(one.accessToken))
        assertFalse(file.readText().contains(two.refreshToken!!))
        val before = file.readBytes()
        assertTrue(store.removeConfirmed("").isFailure)
        assertTrue(store.removeConfirmed("missing").isSuccess)
        assertArrayEquals(before, file.readBytes())
        assertTrue(store.removeConfirmed(one.id).isSuccess)
        val restored = ExternalAccountStore(file) { key }
        assertEquals(listOf(two), restored.readAccounts().getOrThrow())
        assertTrue(store.removeConfirmed(one.id).isSuccess)
        assertEquals(listOf(two), restored.readAccounts().getOrThrow())
        assertTrue(store.removeConfirmed(two.id).isSuccess)
        assertTrue(restored.readAccounts().getOrThrow().isEmpty())
        assertEquals(1, writes.count { it })
    }

    @Test fun unreadableFileCannotBeReportedAsEmptyOrOverwritten() {
        val file = temporary.newFile("truncated.bin").apply { writeBytes(ByteArray(12)) }
        val before = file.readBytes()
        val store = ExternalAccountStore(file) { key }
        assertTrue(store.readAccounts().isFailure)
        assertTrue(store.removeConfirmed(one.id).isFailure)
        assertThrows(IllegalStateException::class.java) { store.save(one) }
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun missingLocalKeyNeverGeneratesAReplacementOrLeaksTheOriginalDiagnostic() {
        val file = File(temporary.root, "locked.bin")
        val working = ExternalAccountStore(file) { key }
        working.save(one)
        val before = file.readBytes()
        val locked = ExternalAccountStore(file) { allowCreate ->
            assertFalse(allowCreate)
            error("private diagnostic ${one.accessToken}")
        }
        val error = locked.readAccounts().exceptionOrNull()
        assertEquals("历史账号无法读取，已保留原文件。", error?.message)
        assertNull(error?.cause)
        assertTrue(locked.removeConfirmed(one.id).isFailure)
        assertThrows(IllegalStateException::class.java) { locked.save(two) }
        assertArrayEquals(before, file.readBytes())
        assertEquals(listOf(one), working.readAccounts().getOrThrow())
    }

    @Test fun failedWriteAfterSuccessfulReadLeavesAllOtherRecordsIntact() {
        val file = File(temporary.root, "write.bin")
        val working = ExternalAccountStore(file) { key }
        working.save(one)
        working.save(two)
        val before = file.readBytes()
        var calls = 0
        val failing = ExternalAccountStore(file) {
            if (++calls == 2) error("simulated storage failure")
            key
        }
        assertTrue(failing.removeConfirmed(one.id).isFailure)
        assertArrayEquals(before, file.readBytes())
        assertEquals(listOf(one, two), working.readAccounts().getOrThrow())
    }
}
