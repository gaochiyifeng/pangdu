// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).

package cn.pocket.assistant.stream

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

class PhoneMirrorProtocolTest {
    @Test
    fun authAndEncryptedFrameRoundTrip() {
        val pw = "ab3k9m"
        val hostNonce = ByteArray(32) { (it + 1).toByte() }
        val clientNonce = ByteArray(32) { (it + 33).toByte() }

        val mac1 = PhoneMirrorProtocol.computeAuthMac(pw, hostNonce, clientNonce)
        val mac2 = PhoneMirrorProtocol.computeAuthMac(pw, hostNonce, clientNonce)
        val badMac = PhoneMirrorProtocol.computeAuthMac("wrong1", hostNonce, clientNonce)

        assertTrue(PhoneMirrorProtocol.constantTimeEquals(mac1, mac2))
        assertFalse(PhoneMirrorProtocol.constantTimeEquals(mac1, badMac))

        val (encKey, macKey) = PhoneMirrorProtocol.deriveSessionKeys(pw, hostNonce, clientNonce)
        val cipher = PhoneMirrorProtocol.PdsrCipher(encKey, macKey)

        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)
        val payload = "{\"cmd\":\"tap\",\"x\":0.5,\"y\":0.5}".toByteArray(Charsets.UTF_8)
        cipher.writeFrame(dos, PhoneMirrorProtocol.DIR_PC_TO_PHONE, 0L, PhoneMirrorProtocol.MSG_CONTROL, payload)
        val jpegPacked = PhoneMirrorProtocol.packJpegPayload(540, 1200, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02))
        cipher.writeFrame(dos, PhoneMirrorProtocol.DIR_PHONE_TO_PC, 0L, PhoneMirrorProtocol.MSG_JPEG, jpegPacked)

        val dis = DataInputStream(ByteArrayInputStream(baos.toByteArray()))
        val (t1, p1) = cipher.readFrame(dis, PhoneMirrorProtocol.DIR_PC_TO_PHONE, 0L)
        assertEquals(PhoneMirrorProtocol.MSG_CONTROL, t1)
        assertArrayEquals(payload, p1)

        val (t2, p2) = cipher.readFrame(dis, PhoneMirrorProtocol.DIR_PHONE_TO_PC, 0L)
        assertEquals(PhoneMirrorProtocol.MSG_JPEG, t2)
        assertArrayEquals(jpegPacked, p2)
    }

    @Test(expected = IOException::class)
    fun tamperedCiphertextIsRejected() {
        val (encKey, macKey) = PhoneMirrorProtocol.deriveSessionKeys("secret", ByteArray(32), ByteArray(32))
        val cipher = PhoneMirrorProtocol.PdsrCipher(encKey, macKey)
        val body = cipher.encryptFrame(PhoneMirrorProtocol.DIR_PHONE_TO_PC, 1L, PhoneMirrorProtocol.MSG_HELLO, "hi".toByteArray())
        body[20] = (body[20].toInt() xor 0xFF).toByte()
        cipher.decryptFrame(PhoneMirrorProtocol.DIR_PHONE_TO_PC, 1L, body)
    }
}
