// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Clean-room PDSR1 (PangduStream Reverse v1) E2EE framing for PC -> Phone remote control.

package cn.pocket.assistant.stream

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal object PhoneMirrorProtocol {
    val MAGIC = "PDSR1".toByteArray(Charsets.US_ASCII)
    const val DEFAULT_PORT = 21130
    const val MAX_FRAME_BYTES = 8 * 1024 * 1024

    const val MSG_HELLO: Byte = 0x01
    const val MSG_JPEG: Byte = 0x02
    const val MSG_CONTROL: Byte = 0x03
    const val MSG_PING: Byte = 0x04
    const val MSG_PONG: Byte = 0x05
    const val MSG_STATUS: Byte = 0x06

    const val DIR_PHONE_TO_PC: Byte = 0x01
    const val DIR_PC_TO_PHONE: Byte = 0x02

    private val random = SecureRandom()

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { random.nextBytes(it) }

    private fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (p in parts) mac.update(p)
        return mac.doFinal()
    }

    fun computeAuthMac(password: String, hostNonce: ByteArray, clientNonce: ByteArray): ByteArray {
        return hmacSha256(
            password.toByteArray(Charsets.UTF_8),
            "PDSR1-AUTH".toByteArray(Charsets.US_ASCII),
            hostNonce,
            clientNonce
        )
    }

    fun deriveSessionKeys(password: String, hostNonce: ByteArray, clientNonce: ByteArray): Pair<ByteArray, ByteArray> {
        val keyBytes = password.toByteArray(Charsets.UTF_8)
        val encKey = hmacSha256(keyBytes, "PDSR1-ENC".toByteArray(Charsets.US_ASCII), hostNonce, clientNonce)
        val macKey = hmacSha256(keyBytes, "PDSR1-MAC".toByteArray(Charsets.US_ASCII), hostNonce, clientNonce)
        return encKey to macKey
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    class PdsrCipher(private val encKey: ByteArray, private val macKey: ByteArray) {
        private val aesKeySpec = SecretKeySpec(encKey, "AES")

        fun encryptFrame(direction: Byte, seq: Long, msgType: Byte, payload: ByteArray): ByteArray {
            val plain = ByteArray(1 + payload.size)
            plain[0] = msgType
            if (payload.isNotEmpty()) System.arraycopy(payload, 0, plain, 1, payload.size)

            val iv = randomBytes(16)
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKeySpec, IvParameterSpec(iv))
            val ct = cipher.doFinal(plain)

            val hdr = ByteBuffer.allocate(9).putLong(seq).put(direction).array()
            val tag = hmacSha256(macKey, hdr, iv, ct)

            val out = ByteArray(16 + ct.size + 32)
            System.arraycopy(iv, 0, out, 0, 16)
            System.arraycopy(ct, 0, out, 16, ct.size)
            System.arraycopy(tag, 0, out, 16 + ct.size, 32)
            return out
        }

        fun decryptFrame(expectedDirection: Byte, expectedSeq: Long, body: ByteArray): Pair<Byte, ByteArray> {
            if (body.size < 16 + 16 + 32) throw IOException("PDSR1 frame too short")
            val iv = body.copyOfRange(0, 16)
            val ctLen = body.size - 16 - 32
            val ct = body.copyOfRange(16, 16 + ctLen)
            val tag = body.copyOfRange(16 + ctLen, body.size)

            val hdr = ByteBuffer.allocate(9).putLong(expectedSeq).put(expectedDirection).array()
            val expectedTag = hmacSha256(macKey, hdr, iv, ct)
            if (!constantTimeEquals(tag, expectedTag)) {
                throw IOException("PDSR1 HMAC mismatch (tampered or out-of-sync frame)")
            }

            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, aesKeySpec, IvParameterSpec(iv))
            val plain = cipher.doFinal(ct)
            if (plain.isEmpty()) throw IOException("PDSR1 empty plaintext")
            val msgType = plain[0]
            val payload = if (plain.size > 1) plain.copyOfRange(1, plain.size) else ByteArray(0)
            return msgType to payload
        }

        fun writeFrame(out: DataOutputStream, direction: Byte, seq: Long, msgType: Byte, payload: ByteArray) {
            val body = encryptFrame(direction, seq, msgType, payload)
            out.writeInt(body.size)
            out.write(body)
            out.flush()
        }

        fun readFrame(inp: DataInputStream, expectedDirection: Byte, expectedSeq: Long): Pair<Byte, ByteArray> {
            val len = inp.readInt()
            if (len < 64 || len > MAX_FRAME_BYTES) throw IOException("PDSR1 invalid frame length: $len")
            val body = ByteArray(len)
            inp.readFully(body)
            return decryptFrame(expectedDirection, expectedSeq, body)
        }
    }

    fun packJpegPayload(width: Int, height: Int, jpegBytes: ByteArray): ByteArray {
        val out = ByteArray(4 + jpegBytes.size)
        out[0] = ((width ushr 8) and 0xFF).toByte()
        out[1] = (width and 0xFF).toByte()
        out[2] = ((height ushr 8) and 0xFF).toByte()
        out[3] = (height and 0xFF).toByte()
        System.arraycopy(jpegBytes, 0, out, 4, jpegBytes.size)
        return out
    }

    fun readExact(inp: DataInputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        try {
            inp.readFully(buf)
        } catch (e: EOFException) {
            throw e
        }
        return buf
    }
}
