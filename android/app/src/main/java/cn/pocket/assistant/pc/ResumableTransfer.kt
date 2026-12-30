package cn.pocket.assistant.pc

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

internal class TransferIntegrityException(message: String) : IllegalArgumentException(message)

/** Version-2 metadata for a resumable, exactly-sized transfer. */
internal data class ResumableOffer(val name: String, val size: Long, val sha256: String) {
    init {
        validateName(name)
        require(size in 0..MAX) { "invalid transfer size" }
        require(SHA256.matches(sha256)) { "invalid SHA-256" }
    }

    fun header(): String = JSONObject()
        .put("v", 2)
        .put("name", name)
        .put("size", size)
        .put("sha256", sha256)
        .toString() + "\n"

    companion object {
        const val MAX = 8L * 1024 * 1024 * 1024
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val RESERVED = Regex("(?i)(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9¹²³]|LPT[1-9¹²³])")

        fun validateName(name: String) {
            require(name.isNotEmpty() && name.length <= 120 && name == name.trim()) {
                "invalid file name length or whitespace"
            }
            require(name != "." && name != ".." &&
                    !name.startsWith('.') && !name.endsWith('.') && !name.endsWith(' ')) {
                "invalid Windows file name"
            }

            var index = 0
            while (index < name.length) {
                val char = name[index]
                when {
                    Character.isHighSurrogate(char) -> {
                        require(index + 1 < name.length && Character.isLowSurrogate(name[index + 1])) {
                            "unpaired UTF-16 surrogate"
                        }
                        index += 2
                        continue
                    }
                    Character.isLowSurrogate(char) -> throw IllegalArgumentException("unpaired UTF-16 surrogate")
                    else -> index++
                }
                require(!char.isISOControl() && char.category != CharCategory.FORMAT &&
                        char != '\u2028' && char != '\u2029' && char !in "\\/:*?\"<>|" && char != '\u0000') {
                    "invalid Windows file name character"
                }
            }
            val deviceBase = name.substringBefore('.').trimEnd(' ', '.').uppercase(Locale.ROOT)
            require(!RESERVED.matches(deviceBase)) { "reserved Windows device name" }
        }

        fun parse(line: String): ResumableOffer {
            require(line.isNotEmpty() && '\n' !in line && '\r' !in line && !line.startsWith('\uFEFF')) {
                "invalid JSON line"
            }
            requireCanonicalInteger(line, "v")
            requireCanonicalInteger(line, "size")
            val json = JSONObject(line)
            require(json.length() == 4 && json.has("v") && json.has("name") &&
                    json.has("size") && json.has("sha256")) { "invalid offer fields" }
            require(jsonInteger(json.get("v"), "v") == 2L) { "unsupported offer version" }
            val name = json.get("name")
            val hash = json.get("sha256")
            require(name is String && hash is String) { "invalid offer fields" }
            return ResumableOffer(name, jsonInteger(json.get("size"), "size"), hash)
        }

        private fun jsonInteger(value: Any, field: String): Long {
            require(value is Number) { "$field must be an integer" }
            val text = value.toString()
            require(CANONICAL_INTEGER.matches(text)) { "$field must be a canonical integer" }
            return text.toLongOrNull() ?: throw IllegalArgumentException("$field is out of range")
        }

        private fun requireCanonicalInteger(line: String, field: String) {
            val tokens = Regex("\\\"$field\\\"\\s*:\\s*([^,}\\s]+)").findAll(line).toList()
            require(tokens.size == 1 && CANONICAL_INTEGER.matches(tokens.single().groupValues[1])) {
                "$field must use canonical integer syntax"
            }
        }

        private val CANONICAL_INTEGER = Regex("0|[1-9][0-9]*")
    }
}

/** Length-framed text plus raw bytes. The transport owns the streams and write callbacks. */
internal class ResumableTransfer(
    private val input: InputStream,
    private val write: (String) -> Unit,
    private val binary: (ByteArray, Int, Int) -> Unit,
    private val active: () -> Boolean,
    private val progress: (Int) -> Unit
) {
    private data class Offset(val size: Long, val prefixSha256: String)

    /** First sample is the verified resume point (zero after RESET), then the position after each block. */
    var onPosition: ((Long) -> Unit)? = null

    private fun checkActive() {
        check(active()) { "transfer cancelled" }
    }

    private fun line(): String {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < MAX_LINE_BYTES) {
            checkActive()
            val value = input.read()
            require(value >= 0) { "unexpected end of transfer text" }
            if (value == '\n'.code) {
                val decoded = try {
                    StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                } catch (_: Exception) {
                    throw IllegalArgumentException("invalid UTF-8 line")
                }
                require(!decoded.startsWith('\uFEFF') && '\r' !in decoded) { "invalid UTF-8 line" }
                return decoded
            }
            bytes.write(value)
        }
        throw IllegalArgumentException("transfer line is too long")
    }

    private fun parseOffset(line: String, offer: ResumableOffer): Offset {
        val match = OFFSET.matchEntire(line) ?: throw IllegalArgumentException("invalid resume offset")
        val size = match.groupValues[1].toLongOrNull()
            ?: throw IllegalArgumentException("resume offset is out of range")
        require(size <= offer.size) { "resume offset exceeds file size" }
        return Offset(size, match.groupValues[2])
    }

    fun request(): ResumableOffer {
        checkActive()
        write("REQUEST2\n")
        return ResumableOffer.parse(line())
    }

    /** Sends a source after validating its resumed prefix against the receiver's partial file. */
    fun send(offer: ResumableOffer, open: () -> InputStream) {
        checkActive()
        write(offer.header())
        val offset = parseOffset(line(), offer)
        val emptyHash = digestBytes(ByteArray(0))
        val first = sendFrom(offer, open, offset, offset.prefixSha256)
        val actualHash = if (first == null) {
            checkActive()
            write("RESET\n")
            val reset = sendFrom(offer, open, Offset(0, emptyHash), emptyHash, sendDataMarker = false)
                ?: error("empty resume prefix did not match")
            reset
        } else first
        if (actualHash != offer.sha256) throw TransferIntegrityException("source SHA-256 changed")
        checkActive()
        require(line() == "SAVED ${offer.sha256}") { "receiver did not confirm saved file" }
        progress(100)
    }

    /** Returns null when the local source cannot prove the receiver's advertised prefix. */
    private fun sendFrom(
        offer: ResumableOffer,
        open: () -> InputStream,
        offset: Offset,
        expectedPrefix: String,
        sendDataMarker: Boolean = true
    ): String? {
        val block = ByteArray(BLOCK_BYTES)
        val fileDigest = MessageDigest.getInstance("SHA-256")
        val prefixDigest = MessageDigest.getInstance("SHA-256")
        open().use { source ->
            var position = 0L
            while (position < offset.size) {
                checkActive()
                val count = readSome(source, block, minOf(block.size.toLong(), offset.size - position).toInt())
                if (count < 0) return null
                fileDigest.update(block, 0, count)
                prefixDigest.update(block, 0, count)
                position += count
            }
            if (hex(prefixDigest.digest()) != expectedPrefix) return null

            checkActive()
            if (sendDataMarker) write("DATA\n")
            onPosition?.invoke(position)
            progress(percent(position, offer.size))
            while (position < offer.size) {
                checkActive()
                val count = readSome(source, block, minOf(block.size.toLong(), offer.size - position).toInt())
                require(count > 0) { "source ended before declared size" }
                checkActive()
                binary(block, 0, count)
                fileDigest.update(block, 0, count)
                position += count
                onPosition?.invoke(position)
                progress(percent(position, offer.size))
            }
            checkActive()
            require(readSome(source, block, 1) == -1) { "source exceeds declared size" }
        }
        return hex(fileDigest.digest())
    }

    /** Writes verified bytes into an existing or new partial file and leaves it on failure. */
    fun receive(offer: ResumableOffer, partial: File, save: (File) -> Unit) {
        checkActive()
        if (!partial.exists()) require(partial.createNewFile()) { "could not create partial file" }
        var actualHash: String
        RandomAccessFile(partial, "rw").use { file ->
            val offset = file.length()
            require(offset in 0..offer.size) { "partial file is larger than offer" }
            val prefixHash = FileInputStream(partial).use { hash(it, offset, active) }
            checkActive()
            write("OFFSET $offset $prefixHash\n")
            when (line()) {
                "RESET" -> {
                    checkActive()
                    file.setLength(0)
                    file.fd.sync()
                    file.seek(0)
                    receiveBytes(offer, file, 0)
                }
                "DATA" -> receiveBytes(offer, file, offset)
                else -> throw IllegalArgumentException("expected DATA or RESET")
            }
            checkActive()
            file.fd.sync()
            actualHash = FileInputStream(partial).use { hash(it, offer.size, active) }
        }
        if (actualHash != offer.sha256) throw TransferIntegrityException("received SHA-256 mismatch")
        checkActive()
        save(partial)
        checkActive()
        write("SAVED ${offer.sha256}\n")
        progress(100)
    }

    private fun receiveBytes(offer: ResumableOffer, file: RandomAccessFile, start: Long) {
        var position = start
        var bytesSinceSync = 0
        val block = ByteArray(BLOCK_BYTES)
        file.seek(start)
        onPosition?.invoke(start)
        if (offer.size == 0L) progress(0)
        while (position < offer.size) {
            checkActive()
            val count = readSome(input, block, minOf(block.size.toLong(), offer.size - position).toInt())
            require(count > 0) { "transfer ended before declared size" }
            checkActive()
            file.write(block, 0, count)
            position += count
            bytesSinceSync += count
            if (bytesSinceSync >= SYNC_BYTES) {
                file.fd.sync()
                bytesSinceSync = 0
            }
            onPosition?.invoke(position)
            progress(percent(position, offer.size))
        }
    }

    private fun readSome(source: InputStream, buffer: ByteArray, length: Int): Int {
        checkActive()
        val count = source.read(buffer, 0, length)
        if (count != 0) return count
        checkActive()
        val byte = source.read()
        if (byte < 0) return -1
        buffer[0] = byte.toByte()
        return 1
    }

    private fun percent(done: Long, total: Long): Int =
        if (total == 0L) 0 else ((done * 99) / total).toInt().coerceIn(0, 99)

    companion object {
        private const val BLOCK_BYTES = 32 * 1024
        private const val SYNC_BYTES = 1024 * 1024
        private const val MAX_LINE_BYTES = 8192
        private val OFFSET = Regex("OFFSET (0|[1-9][0-9]*) ([0-9a-f]{64})")

        fun hash(input: InputStream, size: Long, active: () -> Boolean): String {
            require(size in 0..ResumableOffer.MAX) { "invalid hash size" }
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BLOCK_BYTES)
            var remaining = size
            while (remaining > 0) {
                check(active()) { "transfer cancelled" }
                val request = minOf(buffer.size.toLong(), remaining).toInt()
                var count = input.read(buffer, 0, request)
                if (count == 0) {
                    check(active()) { "transfer cancelled" }
                    val byte = input.read()
                    if (byte < 0) count = -1 else {
                        buffer[0] = byte.toByte()
                        count = 1
                    }
                }
                require(count > 0) { "input ended before declared size" }
                digest.update(buffer, 0, count)
                remaining -= count
            }
            check(active()) { "transfer cancelled" }
            require(input.read() == -1) { "input exceeds declared size" }
            check(active()) { "transfer cancelled" }
            return hex(digest.digest())
        }

        private fun digestBytes(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 0x0f])
            }
        }

        private const val HEX = "0123456789abcdef"
    }
}
