package cn.pocket.assistant.pc

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Only the bounded bytes read for this click can become a draft. Never reopen after hashing. */
internal object VerifiedUploadText {
    private const val MAX_BYTES = 32 * 1024L
    private const val MAX_CHARS = 12_000
    private val extensions = setOf("txt", "md", "log", "csv", "json")
    const val CHANGED = "文件与上传时不一致，请核对后重新上传。"
    class Rejected(val hint: String) : IllegalArgumentException(hint)

    fun problem(offer: ResumableOffer): String? = problem(offer.name, offer.size)

    fun problem(name: String, bytes: Long): String? = when {
        name.substringAfterLast('.', "").lowercase() !in extensions ->
            "仅支持使用 TXT、MD、LOG、CSV 或 JSON 文本提问。"
        bytes <= 0L -> "文件为空，无法用于提问。"
        bytes > MAX_BYTES -> "文件超过 32 KiB，无法放入提问草稿。"
        else -> null
    }

    fun read(offer: ResumableOffer, source: InputStream, checkActive: () -> Unit): String {
        problem(offer)?.let { throw Rejected(it) }
        val bytes = ByteArray(offer.size.toInt())
        try {
            var offset = 0
            while (offset < bytes.size) {
                checkActive()
                val count = source.read(bytes, offset, bytes.size - offset)
                if (count <= 0 || count > bytes.size - offset) throw Rejected(CHANGED)
                offset += count
            }
            checkActive()
            if (source.read() != -1) throw Rejected(CHANGED)
            val digest = ResumableTransfer.hash(bytes.inputStream(), offer.size) { checkActive(); true }
            if (digest != offer.sha256) throw Rejected(CHANGED)
            checkActive()
            val body = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
            } catch (_: CharacterCodingException) {
                throw Rejected("文件不是有效的 UTF-8 文本，请转换编码后重新上传。")
            }
            if (body.length > MAX_CHARS) throw Rejected("正文超过 12,000 个字符，未截取内容。请精简后重新上传。")
            if (body.isBlank()) throw Rejected("文件没有可用于提问的正文。")
            if (body.any { (it.isISOControl() && it !in "\t\r\n") || it.category == CharCategory.FORMAT })
                throw Rejected("正文含控制字符或隐藏格式符，请检查文件后重新上传。")
            checkActive()
            return body
        } finally {
            bytes.fill(0)
        }
    }
}
