package cn.pocket.assistant.storage

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Binary/invalid UTF-8 must not silently become replacement characters in a text mutation. */
object Utf8Text {
    fun decode(bytes: ByteArray): String {
        val value = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        require('\u0000' !in value) { "这是二进制或包含NUL的文件，文本工具不读取或追加；可查看文件信息与摘要。" }
        return value
    }
    fun encode(value: String): ByteArray {
        require('\u0000' !in value) { "文本内容不能包含NUL。" }
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        return ByteArray(encoded.remaining()).also { encoded.get(it) }
    }
}
