package cn.pocket.assistant.attachments

import cn.pocket.assistant.StateJson
import cn.pocket.assistant.StoredState
import cn.pocket.assistant.context.ContextBudget
import cn.pocket.assistant.context.ContextCompactor
import cn.pocket.assistant.context.ContextEstimate
import cn.pocket.assistant.core.Connection
import cn.pocket.assistant.core.ModelInfo
import cn.pocket.assistant.core.Protocol
import cn.pocket.assistant.core.ProtocolCodec
import cn.pocket.assistant.core.RelayException
import cn.pocket.assistant.core.Turn
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64
import java.util.UUID

class AttachmentPayloadsTest {
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVQIHWP4z8DwHwAFgAI/ScLbtAAAAABJRU5ErkJggg==")
    private fun image(name: String = "测试图片.png") = AttachmentRef(UUID.randomUUID().toString(), name, "image/png", AttachmentKind.IMAGE, png.size, AttachmentLimits.sha256(png), 1, 1)
    private fun text(bytes: ByteArray, name: String = "说明.md") = AttachmentRef(UUID.randomUUID().toString(), name, "text/plain", AttachmentKind.TEXT, bytes.size, AttachmentLimits.sha256(bytes))
    private fun connection(protocol: Protocol) = Connection("test", "custom", "测试", "https://example.invalid/v1", "test-only", protocol)

    @Test fun utf8DocumentsRequireRealTextAndBoundedBytes() {
        assertEquals("中文\n🧋", AttachmentLimits.decodeText("\uFEFF中文\n🧋".toByteArray()))
        listOf(byteArrayOf(0xc3.toByte(), 0x28), "binary\u0000data".toByteArray(), "%PDF-1.7\nASCII PDF renamed to txt".toByteArray(), ByteArray(AttachmentLimits.MAX_TEXT_BYTES + 1) { 65 }, byteArrayOf()).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { AttachmentLimits.decodeText(invalid) }
        }
    }

    @Test fun excessiveSelectionFailsBeforeOpeningAnyFiles() {
        assertThrows(IllegalArgumentException::class.java) { AttachmentLimits.requireSelection(emptyList(), 10) }
        assertThrows(IllegalArgumentException::class.java) { AttachmentLimits.requireSelection(listOf(image(), image()), 3) }
        AttachmentLimits.requireSelection(listOf(image()), 3)
    }

    @Test fun forgedFilePathsAndOversizedMetadataAreRejected() {
        val valid = image()
        assertThrows(IllegalArgumentException::class.java) { valid.copy(id = "../../secret").requireValid() }
        assertThrows(IllegalArgumentException::class.java) { valid.copy(name = "../secret.png").requireValid() }
        assertThrows(IllegalArgumentException::class.java) { valid.copy(sha256 = "bad").requireValid() }
        assertThrows(IllegalArgumentException::class.java) { valid.copy(sizeBytes = AttachmentLimits.MAX_IMAGE_BYTES + 1).requireValid() }
    }

    @Test fun mixedAttachmentsArePreparedInTheirOriginalUserTurnWithoutMutation() {
        val document = "这里是附件正文\n请比较图片".toByteArray()
        val picture = image()
        val note = text(document)
        val canonical = Turn("user", "请分析", attachments = listOf(picture, note))
        val prepared = AttachmentPayloads.hydrate(listOf(canonical)) { if (it.kind == AttachmentKind.IMAGE) png else document }.single()
        assertEquals("请分析", prepared.text)
        assertEquals(canonical.attachments, prepared.attachments)
        assertTrue(prepared.requestText().contains("这里是附件正文"))
        assertEquals(1, prepared.requestImages().size)
        assertNull(canonical.attachmentText)
        assertNull(prepared.imageDataUrl)
        assertFalse(prepared.requestText().contains(Base64.getEncoder().encodeToString(png)))
    }

    @Test fun oldestImagesStayInHistoryWithExplicitOmissionWhileNewestFourAreSent() {
        val originals = (1..6).map { Turn("user", "第 $it 条", attachments = listOf(image("$it.png"))) }
        val opened = mutableListOf<String>()
        val prepared = AttachmentPayloads.hydrate(originals) { opened += it.name; png }
        assertEquals(6, prepared.size)
        assertEquals(listOf("3.png", "4.png", "5.png", "6.png"), opened)
        assertTrue(prepared.first().attachmentText!!.contains("历史图片未重传"))
        assertEquals(originals.first().attachments, prepared.first().attachments)
        assertEquals(4, prepared.sumOf { it.requestImages().size })
        assertTrue(prepared.last().attachmentImageDataUrls.isNotEmpty())
    }

    @Test fun screenshotsReserveBothImageCountAndBytesWithoutDeletingUploadedTurns() {
        val original = Turn("user", "四张图", attachments = (1..4).map { image("$it.png") })
        val screenshot = Turn("user", "临时截图", imageDataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(png))
        val prepared = AttachmentPayloads.hydrate(listOf(original, screenshot)) { png }
        assertEquals(4, prepared.sumOf { it.requestImages().size })
        assertEquals(4, prepared.first().attachments.size)
        assertTrue(prepared.first().attachmentText!!.contains("1.png；受本次"))
        assertTrue(prepared.first().attachmentText!!.contains("本轮因截图预算未重传，原附件保留"))
        assertEquals(screenshot, prepared.last())
    }

    @Test fun imageBudgetCountsBytesNotJustNumberOfPictures() {
        val largeScreenshot = ByteArray(4 * 1024 * 1024)
        png.copyInto(largeScreenshot)
        val imageBytes = ByteArray(2 * 1024 * 1024)
        png.copyInto(imageBytes)
        val refs = (1..3).map { image("$it.png").copy(sizeBytes = imageBytes.size, sha256 = AttachmentLimits.sha256(imageBytes)) }
        val turns = listOf(Turn("user", "图片", attachments = refs), Turn("user", "截图", imageDataUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(largeScreenshot)))
        val prepared = AttachmentPayloads.hydrate(turns) { imageBytes }
        assertEquals(2, prepared.first().attachmentImageDataUrls.size)
        assertTrue(prepared.first().attachmentText!!.contains("本轮因截图预算未重传"))
    }

    @Test fun corruptionAndDuplicateReferencesFailInsteadOfSendingPartialUserMessage() {
        val ref = image()
        assertThrows(IllegalArgumentException::class.java) { AttachmentPayloads.hydrate(listOf(Turn("user", "保留", attachments = listOf(ref)))) { ByteArray(png.size) } }
        assertThrows(IllegalArgumentException::class.java) { AttachmentPayloads.hydrate(listOf(Turn("user", "", attachments = listOf(ref, ref)))) { png } }
    }

    @Test fun persistenceKeepsMetadataButNeverInlineImagesOrHydratedText() {
        val noteBytes = "private-document-body".toByteArray()
        val canonical = Turn("user", "", attachments = listOf(image(), text(noteBytes)))
        val hydrated = AttachmentPayloads.hydrate(listOf(canonical)) { if (it.kind == AttachmentKind.IMAGE) png else noteBytes }.single()
        val state = StoredState(sessions = mapOf("one" to listOf(hydrated), "two" to listOf(Turn("user", "第二个会话"))))
        val encoded = StateJson.encode(state)
        assertFalse(encoded.contains("private-document-body"))
        assertFalse(encoded.contains("data:image"))
        assertFalse(encoded.contains(Base64.getEncoder().encodeToString(png)))
        val restored = StateJson.decode(encoded)
        assertEquals(canonical, restored.sessions.getValue("one").single())
        assertTrue(restored.sessions.getValue("two").single().attachments.isEmpty())
        val old = JSONObject(encoded).put("version", 3)
        old.getJSONObject("sessions").getJSONArray("one").getJSONObject(0).remove("attachments")
        assertTrue(StateJson.decode(old.toString()).sessions.getValue("one").single().attachments.isEmpty())
    }

    @Test fun allFourProtocolsReceiveRealMultipleImageBlocksAndDocumentText() {
        val document = "attachment-body-marker".toByteArray()
        val turn = AttachmentPayloads.hydrate(listOf(Turn("user", "比较", attachments = listOf(image(), image(), text(document))))) { if (it.kind == AttachmentKind.IMAGE) png else document }.single()
        Protocol.entries.forEach { protocol ->
            val payload = ProtocolCodec.request(connection(protocol), "test-model", listOf(turn), emptyList(), "auto")
            val content = when (protocol) {
                Protocol.CHAT_COMPLETIONS, Protocol.ANTHROPIC -> payload.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                Protocol.RESPONSES -> payload.getJSONArray("input").getJSONObject(0).getJSONArray("content")
                Protocol.GEMINI -> payload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            }
            val imageCount = (0 until content.length()).count { i -> content.getJSONObject(i).let {
                it.optString("type") in setOf("image", "image_url", "input_image") || it.has("inlineData")
            } }
            assertEquals(protocol.name, 2, imageCount)
            val texts = (0 until content.length()).map { content.getJSONObject(it).optString("text") }.joinToString("\n")
            assertTrue(protocol.name, texts.contains("attachment-body-marker"))
            assertFalse(protocol.name, texts.contains(Base64.getEncoder().encodeToString(png)))
        }
    }

    @Test fun unresolvedReferencesAreRejectedByEveryProtocol() {
        Protocol.entries.forEach { protocol ->
            assertThrows(RelayException::class.java) { ProtocolCodec.request(connection(protocol), "model", listOf(Turn("user", "", attachments = listOf(image()))), emptyList(), "auto") }
        }
    }

    @Test fun contextBudgetIncludesImagesAndDocumentBeforeAndAfterHydration() {
        val document = "中文资料".repeat(200).toByteArray()
        val canonical = Turn("user", "", attachments = listOf(image(), image(), text(document)))
        val prepared = AttachmentPayloads.hydrate(listOf(canonical)) { if (it.kind == AttachmentKind.IMAGE) png else document }.single()
        val actual = ContextEstimate.turn(prepared)
        assertTrue(actual >= ContextEstimate.IMAGE_RESERVE * 2 + document.size)
        assertTrue(ContextEstimate.turn(canonical) >= actual)
        val plan = ContextBudget.resolve(connection(Protocol.RESPONSES), ModelInfo("test-model", "Test", 12_000))
        val window = ContextCompactor().deterministicWindow(listOf(prepared), "读附件", plan)
        assertNotNull(window.blockedReason)
        assertEquals(3, canonical.attachments.size)
    }
}
