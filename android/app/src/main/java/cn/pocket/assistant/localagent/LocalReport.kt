package cn.pocket.assistant.localagent

import java.io.InputStream
import java.io.OutputStream

/** A read-only scan result. File creation is a separate, explicit system picker action. */
internal data class LocalReport(val title: String, val content: String) {
    fun bytes(): ByteArray {
        require(title.isNotBlank() && content.isNotBlank())
        val bytes = "$title\n\n$content\n".toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_TEXT_BYTES)
        return bytes
    }

    fun saveAndCheck(open: () -> OutputStream?, read: () -> InputStream?) {
        val expected = bytes()
        checkNotNull(open()).use { it.write(expected) }
        checkNotNull(read()).buffered().use { source ->
            for (byte in expected) check(source.read() == (byte.toInt() and 255))
            check(source.read() == -1)
        }
    }
}

internal fun localReportTarget(scheme: String?, provider: String?, id: String): Boolean =
    scheme == "content" && provider == "com.android.externalstorage.documents" &&
        selectedRootAllowed(id) && id.endsWith(".txt", ignoreCase = true) &&
        id.none { it.isISOControl() || it in '\u202a'..'\u202e' }
