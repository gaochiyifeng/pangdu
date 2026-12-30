package cn.pocket.assistant.pc

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class VerifiedUploadTextTest {
    private fun offer(bytes: ByteArray, name: String = "资料.txt"): ResumableOffer {
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return ResumableOffer(name, bytes.size.toLong(), sha)
    }

    private fun read(bytes: ByteArray, original: ResumableOffer = offer(bytes)): String =
        VerifiedUploadText.read(original, bytes.inputStream()) {}

    @Test fun supportedNamesAndOptionalBomPreserveTheCompleteBody() {
        val body = "  预算\t项目🙂\r\n下一行\n"
        for (name in listOf("第一版.TXT", "notes.Md", "a.b.log", "清单.CSV", "data.json")) {
            for (prefix in listOf("", "\uFEFF")) {
                val bytes = (prefix + body).toByteArray()
                assertEquals(body, read(bytes, offer(bytes, name)))
            }
        }
    }

    @Test fun rejectsUnsupportedOrOversizeMetadataBeforeReading() {
        val small = "ordinary text".toByteArray()
        val ineligible = listOf(offer(small, "资料"), offer(small, "报告.pdf"), offer(small, "log.txt.exe"),
            offer(byteArrayOf()), offer(ByteArray(32 * 1024 + 1)))
        for (entry in ineligible) {
            val stream = small.inputStream()
            assertNotNull(VerifiedUploadText.problem(entry))
            assertThrows(VerifiedUploadText.Rejected::class.java) { VerifiedUploadText.read(entry, stream) {} }
            assertEquals(small.size, stream.available())
        }
    }

    @Test fun appliesByteAndUtf16LimitsSeparatelyWithoutTruncation() {
        val exact = "中".repeat(10_922) + "xx"
        assertEquals(32 * 1024, exact.toByteArray().size)
        assertEquals(exact, read(exact.toByteArray()))
        assertThrows(VerifiedUploadText.Rejected::class.java) { read((exact + "y").toByteArray()) }
        val full = "🙂".repeat(6000)
        assertEquals(12_000, full.length)
        assertEquals(full, read(("\uFEFF" + full).toByteArray()))
        assertThrows(VerifiedUploadText.Rejected::class.java) { read((full + "x").toByteArray()) }
    }

    @Test fun cannotDraftFromAChangedShortOrGrowingSource() {
        val original = offer("abc".toByteArray())
        for (input in listOf("xyz", "ab", "abcd")) {
            val failure = assertThrows(VerifiedUploadText.Rejected::class.java) { read(input.toByteArray(), original) }
            assertEquals(VerifiedUploadText.CHANGED, failure.hint)
        }
        val extra = ByteArray(65_536).inputStream()
        assertThrows(VerifiedUploadText.Rejected::class.java) { VerifiedUploadText.read(original, extra) {} }
        assertEquals(65_536 - 4, extra.available()) // exact size plus one EOF probe
    }

    @Test fun rejectsMalformedUtf8ControlsAndEmptyBodies() {
        val invalid = listOf(byteArrayOf(0xc0.toByte(), 0x80.toByte()), byteArrayOf(0xe4.toByte(), 0xb8.toByte())) +
            listOf(" \n\t", "\uFEFF", "\uFEFF\u3000", "a\u0000b", "a\u001bb", "a\u007fb",
                "a\u0085b", "a\u202eb", "\uFEFF\uFEFFa").map { it.toByteArray() }
        for (bytes in invalid) assertThrows(VerifiedUploadText.Rejected::class.java) { read(bytes) }
    }

    @Test fun rechecksCancellationBetweenShortReads() {
        val bytes = "example".toByteArray()
        val stream = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(1, len))
        }
        assertThrows(CancellationException::class.java) {
            VerifiedUploadText.read(offer(bytes), stream) {
                if (stream.available() < bytes.size) throw CancellationException()
            }
        }
        assertEquals(bytes.size - 1, stream.available())
    }
}
