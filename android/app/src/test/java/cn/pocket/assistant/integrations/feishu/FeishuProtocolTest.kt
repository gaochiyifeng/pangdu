package cn.pocket.assistant.integrations.feishu

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FeishuProtocolTest {
    private fun rejects(block: () -> Unit) { try { block(); fail("must reject malformed protocol") } catch (_: Exception) { } }
    private fun frame(payload: String = "{}", sum: Int = 1, seq: Int = 0) = FeishuFrame(12, 45, 7, 1,
        listOf("type" to "event", "message_id" to "packet_one", "trace_id" to "trace", "sum" to "$sum", "seq" to "$seq"), payload.toByteArray())

    @Test fun pingMatchesIndependentProtobufWireVectorFromOfficialFieldNumbers() {
        val expected = "08001000182a20002a0c0a0474797065120470696e67".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, FeishuFrameCodec.encode(FeishuFrameCodec.ping(42)))
        val parsed = FeishuFrameCodec.decode(expected)
        assertEquals(42, parsed.service); assertEquals(0, parsed.method); assertEquals("ping", parsed.header("type"))
    }
    @Test fun ackKeepsIdentityAndHeadersButReplacesPayloadWithStatus() {
        val original = frame("secret text").copy(sequence = -1L, logId = Long.MIN_VALUE, logIdNew = "newlog")
        val result = FeishuFrameCodec.decode(FeishuFrameCodec.encode(original.ack(200, 23)))
        assertEquals(-1L, result.sequence); assertEquals(Long.MIN_VALUE, result.logId)
        assertEquals("packet_one", result.header("message_id")); assertEquals("23", result.header("biz_rt"))
        assertEquals("newlog", result.logIdNew)
        assertEquals(200, JSONObject(String(result.payload)).getInt("code"))
        assertFalse(String(result.payload).contains("secret"))
    }
    @Test fun unknownFutureFieldIsPreservedInAcknowledgement() {
        val extra = byteArrayOf(0x50, 0x7f) // field 10, varint 127
        val parsed = FeishuFrameCodec.decode(FeishuFrameCodec.encode(frame()) + extra)
        val ack = FeishuFrameCodec.decode(FeishuFrameCodec.encode(parsed.ack(200, 0)))
        assertArrayEquals(extra, ack.unknownFields.single())
    }
    @Test fun missingRequiredFieldsTruncationOverflowAndDuplicateControlFieldsAreRejected() {
        rejects { FeishuFrameCodec.decode(byteArrayOf()) }
        rejects { FeishuFrameCodec.decode(byteArrayOf(8, 0, 16, 0, 24, 1)) }
        rejects { FeishuFrameCodec.decode(byteArrayOf(8) + ByteArray(11) { 0xff.toByte() }) }
        rejects { FeishuFrameCodec.decode(FeishuFrameCodec.encode(frame()) + byteArrayOf(8, 1)) }
        rejects { frame().copy(headers = listOf("type" to "event", "type" to "ping")).header("type") }
    }
    @Test fun oversizedAndInvalidUtf8FieldsAreRejected() {
        rejects { FeishuFrameCodec.decode(ByteArray(FeishuFrameCodec.MAX_FRAME_BYTES + 1)) }
        rejects { FeishuFrameCodec.utf8(byteArrayOf(0xc3.toByte(), 0x28)) }
    }
    @Test fun outOfOrderFragmentsAssembleOnceAllArePresent() {
        val assembler = FeishuFrameAssembler()
        assertNull(assembler.accept(frame("world", 2, 1), 100))
        assertNull(assembler.accept(frame("world", 2, 1), 101))
        val complete = assembler.accept(frame("hello ", 2, 0), 102)!!
        assertEquals("hello world", String(complete.payload))
        assertEquals("0", complete.header("seq")) // ACK the completing frame, as the official SDK does.
    }
    @Test fun invalidIndicesOrConflictingDuplicateFragmentsAreRejected() {
        val assembler = FeishuFrameAssembler()
        rejects { assembler.accept(frame("x", 0), 0) }
        rejects { assembler.accept(frame("x", 2, 2), 0) }
        assertNull(assembler.accept(frame("x", 2, 0), 0))
        rejects { assembler.accept(frame("y", 2, 0), 0) }
    }
    @Test fun expiredFragmentCannotBeCombinedWithNewDelivery() {
        val assembler = FeishuFrameAssembler()
        assertNull(assembler.accept(frame("old", 2, 0), 0))
        assertNull(assembler.accept(frame("second", 2, 1), 60_001))
        assertEquals("newsecond", String(assembler.accept(frame("new", 2, 0), 60_002)!!.payload))
    }
    @Test fun unrelatedEventTypesAndNonTextOrBotOrGroupMessagesAreIgnored() {
        val fixture = fixture()
        assertNotNull(FeishuEventParser.parse(fixture.toString().toByteArray(), "cli_test"))
        val other = JSONObject(fixture.toString()).apply { getJSONObject("header").put("event_type", "other") }
        assertNull(FeishuEventParser.parse(other.toString().toByteArray(), "cli_test"))
        listOf("chat_type" to "group", "message_type" to "image").forEach { (key, value) ->
            val item = JSONObject(fixture.toString()).apply { getJSONObject("event").getJSONObject("message").put(key, value) }
            assertNull(FeishuEventParser.parse(item.toString().toByteArray(), "cli_test"))
        }
        fixture.getJSONObject("event").getJSONObject("sender").put("sender_type", "bot")
        assertNull(FeishuEventParser.parse(fixture.toString().toByteArray(), "cli_test"))
    }
    @Test fun eventForOtherAppAndPathInjectionIdsCannotEnterReplyContext() {
        rejects { FeishuEventParser.parse(fixture().toString().toByteArray(), "cli_other") }
        val item = fixture().apply { getJSONObject("event").getJSONObject("message").put("message_id", "../other") }
        rejects { FeishuEventParser.parse(item.toString().toByteArray(), "cli_test") }
    }
    @Test fun textAndSenderAreParsedWithoutTreatingTheTextAsAuthorization() {
        val message = FeishuEventParser.parse(fixture().toString().toByteArray(), "cli_test")!!
        assertEquals("hello 胖嘟", message.text); assertEquals("ou_owner", message.senderOpenId)
        assertEquals("om_original", message.messageId); assertEquals(1700000000000L, message.createTimeMillis)
        assertFalse(message.toString().contains("hello"))
    }
    @Test fun oversizedMessageIsIgnoredBeforeBusinessQueue() {
        val item = fixture().apply { getJSONObject("event").getJSONObject("message").put("content", JSONObject().put("text", "x".repeat(16_001)).toString()) }
        assertNull(FeishuEventParser.parse(item.toString().toByteArray(), "cli_test"))
    }

    companion object {
        fun fixture() = JSONObject("""{"schema":"2.0","header":{"event_id":"event_test","event_type":"im.message.receive_v1","app_id":"cli_test"},"event":{"sender":{"sender_id":{"open_id":"ou_owner"},"sender_type":"user"},"message":{"message_id":"om_original","chat_id":"oc_private","chat_type":"p2p","message_type":"text","create_time":"1700000000000","content":"{\"text\":\"hello 胖嘟\"}"}}}""")
        internal fun eventFrame() = FeishuFrame(1, 2, 7, 1, listOf("type" to "event", "message_id" to "packet_test", "trace_id" to "trace_test", "sum" to "1", "seq" to "0"), fixture().toString().toByteArray())
    }
}
