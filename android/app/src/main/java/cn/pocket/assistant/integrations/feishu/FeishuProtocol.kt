package cn.pocket.assistant.integrations.feishu

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

// Wire fields verified against larksuite/oapi-sdk-java ws/pb/Pbbp2.java (v2_main).
// Independent bounded codec: no reflection, generated server SDK or additional protobuf runtime.
internal data class FeishuFrame(
    val sequence: Long, val logId: Long, val service: Int, val method: Int,
    val headers: List<Pair<String, String>> = emptyList(),
    val payload: ByteArray = byteArrayOf(),
    val payloadEncoding: String? = null, val payloadType: String? = null, val logIdNew: String? = null,
    val unknownFields: List<ByteArray> = emptyList()
) {
    fun header(name: String): String? {
        val entries = headers.filter { it.first == name }
        require(entries.size <= 1) { "飞书协议包含重复的控制字段。" }
        return entries.singleOrNull()?.second
    }
    fun ack(code: Int, elapsedMillis: Long) = copy(
        headers = headers.filterNot { it.first == "biz_rt" } + ("biz_rt" to elapsedMillis.coerceAtLeast(0).toString()),
        payload = JSONObject().put("code", code).toString().toByteArray(Charsets.UTF_8)
    )
}

internal object FeishuFrameCodec {
    const val MAX_FRAME_BYTES = 1024 * 1024
    fun ping(service: Int) = FeishuFrame(0, 0, service, 0, listOf("type" to "ping"))

    fun encode(frame: FeishuFrame): ByteArray = ByteArrayOutputStream().apply {
        require(frame.service >= 0 && frame.method in 0..1 && frame.headers.size <= 64)
        number(1, frame.sequence); number(2, frame.logId); number(3, frame.service.toLong()); number(4, frame.method.toLong())
        frame.headers.forEach { (key, value) ->
            require(key.toByteArray().size <= 128 && value.toByteArray().size <= 4096)
            bytes(5, ByteArrayOutputStream().apply { bytes(1, key.toByteArray()); bytes(2, value.toByteArray()) }.toByteArray())
        }
        frame.payloadEncoding?.let { bytes(6, it.toByteArray()) }
        frame.payloadType?.let { bytes(7, it.toByteArray()) }
        if (frame.payload.isNotEmpty()) bytes(8, frame.payload)
        frame.logIdNew?.let { bytes(9, it.toByteArray()) }
        frame.unknownFields.forEach { write(it) }
        require(size() <= MAX_FRAME_BYTES) { "飞书数据帧过大。" }
    }.toByteArray()

    fun decode(bytes: ByteArray): FeishuFrame {
        require(bytes.size <= MAX_FRAME_BYTES) { "飞书数据帧过大。" }
        val reader = Reader(bytes)
        var sequence: Long? = null; var logId: Long? = null; var service: Int? = null; var method: Int? = null
        val headers = mutableListOf<Pair<String, String>>()
        val unknown = mutableListOf<ByteArray>()
        var payload = byteArrayOf(); var encoding: String? = null; var type: String? = null; var newLog: String? = null
        val seen = mutableSetOf<Int>()
        while (!reader.done) {
            val start = reader.position
            val tag = reader.varint(); require(tag in 1..Int.MAX_VALUE.toLong()) { "飞书帧标记无效。" }
            val field = (tag ushr 3).toInt(); val wire = (tag and 7).toInt()
            require(field > 0)
            if (field in 1..9 && field != 5) require(seen.add(field)) { "飞书帧字段重复。" }
            when (field) {
                1 -> { require(wire == 0); sequence = reader.varint() }
                2 -> { require(wire == 0); logId = reader.varint() }
                3 -> { require(wire == 0); service = reader.varint().also { require(it in 0..Int.MAX_VALUE.toLong()) }.toInt() }
                4 -> { require(wire == 0); method = reader.varint().also { require(it in 0..1) }.toInt() }
                5 -> { require(wire == 2 && headers.size < 64); headers.add(readHeader(reader.bytes(8192))) }
                6 -> { require(wire == 2); encoding = utf8(reader.bytes(128)) }
                7 -> { require(wire == 2); type = utf8(reader.bytes(128)) }
                8 -> { require(wire == 2); payload = reader.bytes(MAX_FRAME_BYTES) }
                9 -> { require(wire == 2); newLog = utf8(reader.bytes(512)) }
                else -> { reader.skip(wire); unknown.add(bytes.copyOfRange(start, reader.position)) }
            }
        }
        return FeishuFrame(requireNotNull(sequence), requireNotNull(logId), requireNotNull(service), requireNotNull(method),
            headers, payload, encoding, type, newLog, unknown)
    }

    private fun readHeader(bytes: ByteArray): Pair<String, String> {
        val reader = Reader(bytes); var key: String? = null; var value: String? = null
        while (!reader.done) {
            val tag = reader.varint(); require(tag in 1..Int.MAX_VALUE.toLong())
            when ((tag ushr 3).toInt()) {
                1 -> { require(tag and 7 == 2L && key == null); key = utf8(reader.bytes(128)) }
                2 -> { require(tag and 7 == 2L && value == null); value = utf8(reader.bytes(4096)) }
                else -> reader.skip((tag and 7).toInt())
            }
        }
        return requireNotNull(key) to requireNotNull(value)
    }

    fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()

    private class Reader(private val data: ByteArray) {
        var position = 0; private set
        val done get() = position == data.size
        fun varint(): Long {
            var value = 0L
            for (index in 0..9) {
                require(position < data.size) { "飞书帧不完整。" }
                val current = data[position++].toInt() and 255
                if (index == 9) require(current <= 1) { "飞书整数编码溢出。" }
                value = value or ((current and 127).toLong() shl (index * 7))
                if (current and 128 == 0) return value
            }
            error("飞书整数编码无效。")
        }
        fun bytes(limit: Int): ByteArray {
            val length = varint(); require(length in 0..limit.toLong() && length <= data.size - position) { "飞书数据长度无效。" }
            return data.copyOfRange(position, position + length.toInt()).also { position += length.toInt() }
        }
        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> { require(data.size - position >= 8); position += 8 }
                2 -> bytes(MAX_FRAME_BYTES)
                5 -> { require(data.size - position >= 4); position += 4 }
                else -> error("飞书帧使用未支持的编码。")
            }
        }
    }
    private fun ByteArrayOutputStream.varint(input: Long) {
        var value = input
        while (value and -128L != 0L) { write(((value and 127) or 128).toInt()); value = value ushr 7 }
        write(value.toInt())
    }
    private fun ByteArrayOutputStream.number(field: Int, value: Long) { varint((field shl 3).toLong()); varint(value) }
    private fun ByteArrayOutputStream.bytes(field: Int, value: ByteArray) { varint(((field shl 3) or 2).toLong()); varint(value.size.toLong()); write(value) }
}

/** Matches the SDK's sum/seq (zero-based) packet assembly, with bounded memory and expiry. */
internal class FeishuFrameAssembler {
    private data class Parts(val service: Int, val type: String, val timestamp: Long, val parts: Array<ByteArray?>)
    private val pending = linkedMapOf<String, Parts>()
    fun accept(frame: FeishuFrame, now: Long): FeishuFrame? {
        require(frame.method == 1)
        pending.entries.removeAll { now - it.value.timestamp > 60_000 }
        val id = frame.header("message_id")?.takeIf { it.length in 1..200 } ?: error("飞书事件缺少标识。")
        val type = frame.header("type") ?: error("飞书事件缺少类型。")
        val sum = frame.header("sum")?.toIntOrNull() ?: error("飞书分片数量无效。")
        val seq = frame.header("seq")?.toIntOrNull() ?: error("飞书分片编号无效。")
        require(sum in 1..64 && seq in 0 until sum)
        if (sum == 1) return frame
        val parts = pending[id] ?: run {
            require(pending.size < 16) { "飞书未完成分片过多。" }
            Parts(frame.service, type, now, arrayOfNulls(sum)).also { pending[id] = it }
        }
        require(parts.parts.size == sum && parts.service == frame.service && parts.type == type)
        parts.parts[seq]?.let { require(it.contentEquals(frame.payload)) { "飞书重复分片内容不一致。" } }
        parts.parts[seq] = frame.payload
        require(parts.parts.sumOf { it?.size ?: 0 } <= FeishuFrameCodec.MAX_FRAME_BYTES)
        require(pending.values.sumOf { row -> row.parts.sumOf { it?.size ?: 0 } } <= 4 * FeishuFrameCodec.MAX_FRAME_BYTES)
        if (parts.parts.any { it == null }) return null
        pending.remove(id)
        val all = ByteArrayOutputStream().apply { parts.parts.forEach { write(it!!) } }.toByteArray()
        return frame.copy(payload = all)
    }
}

data class FeishuInboundMessage(
    val eventId: String, val messageId: String, val chatId: String, val chatType: String,
    val messageType: String, val text: String, val senderOpenId: String, val senderType: String,
    val createTimeMillis: Long
) {
    override fun toString() = "FeishuInboundMessage(content=[redacted])"
}

internal object FeishuEventParser {
    fun parse(payload: ByteArray, expectedAppId: String): FeishuInboundMessage? {
        val root = JSONObject(FeishuFrameCodec.utf8(payload))
        if (root.opt("schema") != "2.0") return null
        val header = root.optJSONObject("header") ?: return null
        if (header.optString("event_type") != "im.message.receive_v1") return null
        require(expectedAppId.isNotBlank() && header.opt("app_id") == expectedAppId) { "飞书事件不属于当前应用。" }
        val event = root.getJSONObject("event"); val message = event.getJSONObject("message"); val sender = event.getJSONObject("sender")
        val chatType = message.optString("chat_type"); val messageType = message.optString("message_type"); val senderType = sender.optString("sender_type")
        // This transport deliberately supports only a human's direct text message.
        if (chatType != "p2p" || messageType != "text" || senderType != "user") return null
        val raw = message.opt("content") as? String ?: return null
        val text = JSONObject(raw).opt("text") as? String ?: return null
        if (text.isBlank() || text.length > 16_000 || text.toByteArray().size > 64 * 1024) return null
        val created = message.getString("create_time").toLongOrNull() ?: error("飞书消息时间无效。")
        require(created > 0)
        return FeishuInboundMessage(identifier(header, "event_id"), identifier(message, "message_id"), identifier(message, "chat_id"),
            chatType, messageType, text, identifier(sender.getJSONObject("sender_id"), "open_id"), senderType, created)
    }
    private fun identifier(value: JSONObject, field: String): String = requireNotNull(value.opt(field) as? String).also {
        require(Regex("[A-Za-z0-9_-]{1,200}").matches(it)) { "飞书消息标识无效。" }
    }
}
