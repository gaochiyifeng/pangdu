package cn.pocket.assistant.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

class StreamCompatTest {
    @Test
    fun readExactBytes() {
        val input = ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5))
        val result = input.readNBytesCompat(5)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), result)
    }

    @Test
    fun readFewerThanRequestedReturnsAvailable() {
        val input = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        val result = input.readNBytesCompat(10)
        assertArrayEquals(byteArrayOf(1, 2, 3), result)
    }

    @Test
    fun readZeroBytesReturnsEmpty() {
        val input = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        val result = input.readNBytesCompat(0)
        assertEquals(0, result.size)
    }

    @Test
    fun readLargeBufferExpandsCorrectly() {
        val data = ByteArray(20_000) { (it % 128).toByte() }
        val input = ByteArrayInputStream(data)
        val result = input.readNBytesCompat(20_000)
        assertArrayEquals(data, result)
    }
}
