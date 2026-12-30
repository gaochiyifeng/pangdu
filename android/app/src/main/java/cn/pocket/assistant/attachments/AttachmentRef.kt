package cn.pocket.assistant.attachments

import cn.pocket.assistant.core.Turn
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

enum class AttachmentKind { IMAGE, TEXT }

/** Only these references are persisted in the encrypted conversation store. No URI or payload. */
data class AttachmentRef(
    val id: String,
    val name: String,
    val mimeType: String,
    val kind: AttachmentKind,
    val sizeBytes: Int,
    val sha256: String,
    val width: Int = 0,
    val height: Int = 0
) {
    fun requireValid(): AttachmentRef {
        require(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) { "附件标识无效" }
        require(name.isNotBlank() && name.length <= 160 && name.none { it.isISOControl() || it == '/' || it == '\\' }) { "附件名称无效" }
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "附件校验信息无效" }
        when (kind) {
            AttachmentKind.IMAGE -> {
                require(mimeType in setOf("image/png", "image/jpeg", "image/webp") && sizeBytes in 1..AttachmentLimits.MAX_IMAGE_BYTES) { "图片附件格式或大小无效" }
                require(width in 1..AttachmentLimits.MAX_IMAGE_SIDE && height in 1..AttachmentLimits.MAX_IMAGE_SIDE) { "图片附件尺寸无效" }
            }
            AttachmentKind.TEXT -> require(mimeType == "text/plain" && sizeBytes in 1..AttachmentLimits.MAX_TEXT_BYTES && width == 0 && height == 0) { "文本附件格式或大小无效" }
        }
        return this
    }
}

object AttachmentLimits {
    const val MAX_FILES = 4
    const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    const val MAX_ORIGINAL_IMAGE_BYTES = 16 * 1024 * 1024
    const val MAX_TEXT_BYTES = 128 * 1024
    const val MAX_IMAGE_SIDE = 2048
    val TEXT_EXTENSIONS = setOf("txt", "md", "csv", "json", "log", "yaml", "yml", "xml")

    fun requireSelection(existing: List<AttachmentRef>, additionalCount: Int) {
        require(additionalCount >= 0 && existing.size + additionalCount <= MAX_FILES) { "每条消息最多添加 4 个附件，请减少选择后重试。" }
        existing.forEach { it.requireValid() }
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun imageMime(bytes: ByteArray): String? = when {
        bytes.size >= 8 && bytes.take(8).toByteArray().contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) -> "image/png"
        bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
        bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        else -> null
    }

    fun decodeText(bytes: ByteArray): String {
        require(bytes.isNotEmpty() && bytes.size <= MAX_TEXT_BYTES) { "文本附件必须为非空 UTF-8 文本，且不超过 128 KB。" }
        require(!(bytes.size >= 5 && String(bytes, 0, 5, Charsets.US_ASCII) == "%PDF-")) { "检测到 PDF 文件，请用 .pdf 扩展名重新添加。" }
        val decoded = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (_: Exception) { throw IllegalArgumentException("文本附件不是有效的 UTF-8 编码，请先另存为 UTF-8。") }
        require(decoded.isNotBlank() && decoded.none { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) { "未读取到有效的 UTF-8 正文，请核对文件内容和扩展名。" }
        return decoded
    }
}

/** Attachments stay in their owning user turn; transient screenshots use imageDataUrl separately. */
fun Turn.requestText(): String = listOf(text, attachmentText.orEmpty()).filter { it.isNotEmpty() }.joinToString("\n\n")
fun Turn.requestImages(): List<String> = listOfNotNull(imageDataUrl) + attachmentImageDataUrls
