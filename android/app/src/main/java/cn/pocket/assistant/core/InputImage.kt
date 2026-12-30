package cn.pocket.assistant.core

import java.util.Base64

/** Inline image input only: the client never follows an image URL supplied by a model. */
internal data class InputImage(val mimeType: String, val base64: String, val byteCount: Int) {
    companion object {
        const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 8 * 1024 * 1024
        const val MAX_IMAGES = 4
        private const val MAX_ENCODED_CHARS = ((MAX_IMAGE_BYTES + 2) / 3) * 4

        fun parse(dataUrl: String): InputImage {
            val separator = dataUrl.indexOf(',')
            if (separator !in 1..50 || dataUrl.length > MAX_ENCODED_CHARS + 51) invalid()
            val mime = when (dataUrl.substring(0, separator)) {
                "data:image/png;base64" -> "image/png"
                "data:image/jpeg;base64" -> "image/jpeg"
                "data:image/webp;base64" -> "image/webp"
                else -> invalid()
            }
            val encoded = dataUrl.substring(separator + 1)
            if (encoded.isEmpty() || encoded.length > MAX_ENCODED_CHARS || encoded.length % 4 != 0) invalid()
            val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { invalid() }
            if (bytes.size > MAX_IMAGE_BYTES) invalid()
            val formatMatches = when (mime) {
                "image/png" -> bytes.startsWith(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
                "image/jpeg" -> bytes.startsWith(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))
                "image/webp" -> bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP"
                else -> false
            }
            if (!formatMatches) invalid()
            return InputImage(mime, encoded, bytes.size)
        }

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
        private fun invalid(): Nothing = throw RelayException("图片必须为有效的 PNG、JPEG 或 WebP base64 数据，且每张不超过 4 MB。")
    }
}
