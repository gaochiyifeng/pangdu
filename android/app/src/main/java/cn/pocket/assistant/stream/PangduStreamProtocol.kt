package cn.pocket.assistant.stream

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * PangduStream v1 (`PDS1`) clean-room wire protocol, E2EE crypto session,
 * IMA-ADPCM audio decoder, and input/control JSON builders.
 *
 * Follows `PROTOCOL.md` verbatim:
 * - 20-byte Big-Endian frame envelope (`PDS1` magic, type, flags, reserved, uint32 length <= 8 MiB, uint64 timestampUs)
 * - X25519 + SHA-256 salt + HKDF-SHA256 + AES-256-GCM with strictly monotonic 12-byte nonces and 20-byte AAD
 * - HMAC-SHA256 authentication proof (`pds1-auth-v1|<challenge>|<deviceCode>`)
 */
object PangduStreamProtocol {
    const val PROTOCOL_VERSION: Int = 1
    const val DEFAULT_STREAM_PORT: Int = 21128
    const val DEFAULT_SIGNAL_PORT: Int = 21126
    const val DEFAULT_RELAY_PORT: Int = 21127

    const val HEADER_SIZE: Int = 20
    const val MAX_PAYLOAD_BYTES: Int = 8 * 1024 * 1024 // 8,388,608 (8 MiB)

    val MAGIC: ByteArray = byteArrayOf(0x50, 0x44, 0x53, 0x31) // "PDS1"
    const val MAGIC_INT: Int = 0x50445331

    // Frame Types (PROTOCOL.md Section 1)
    const val FRAME_HELLO: Byte = 0x01
    const val FRAME_AUTH: Byte = 0x02
    const val FRAME_ENCRYPTED: Byte = 0x03
    const val FRAME_VIDEO_H264: Byte = 0x10
    const val FRAME_AUDIO_ADPCM: Byte = 0x11
    const val FRAME_INPUT_EVENT: Byte = 0x20
    const val FRAME_CONTROL_CMD: Byte = 0x21
    const val FRAME_CONTROL_EVENT: Byte = 0x22
    const val FRAME_PING: Byte = 0x30
    const val FRAME_PONG: Byte = 0x31

    // Frame Flags
    const val FLAG_NONE: Byte = 0x00
    const val FLAG_VIDEO_KEYFRAME: Byte = 0x01

    // Audio packet header flags (inside AUDIO_ADPCM payload byte 3)
    const val AUDIO_FLAG_IMA_ADPCM: Int = 0x00
    const val AUDIO_FLAG_RAW_PCM16LE: Int = 0x01

    // Crypto constants (PROTOCOL.md Section 2)
    const val X25519_KEY_BYTES: Int = 32
    const val AES_KEY_BYTES: Int = 32
    const val GCM_NONCE_BYTES: Int = 12
    const val GCM_TAG_BITS: Int = 128
    const val GCM_TAG_BYTES: Int = 16

    val SALT_PREFIX: ByteArray = "PDS1-KEY-V1|".toByteArray(Charsets.UTF_8)
    val HKDF_INFO_C2H: ByteArray = "pds1-c2h-aes256gcm".toByteArray(Charsets.UTF_8)
    val HKDF_INFO_H2C: ByteArray = "pds1-h2c-aes256gcm".toByteArray(Charsets.UTF_8)
    val NONCE_PREFIX_C2H: ByteArray = byteArrayOf('C'.code.toByte(), '2'.code.toByte(), 'H'.code.toByte(), 0x00)
    val NONCE_PREFIX_H2C: ByteArray = byteArrayOf('H'.code.toByte(), '2'.code.toByte(), 'C'.code.toByte(), 0x00)

    fun monotonicUs(): Long = System.nanoTime() / 1_000L
}

enum class QualityPreset(
    val id: String,
    val label: String,
    val targetBitrateKbps: Int,
    val targetFps: Int,
    val maxLongEdge: Int
) {
    ULTRA_SMOOTH("ultra_smooth", "极速抗卡", 620, 20, 1280),
    ECO("eco", "省流30F", 1500, 30, 1600),
    BALANCED("balanced", "均衡60F", 4000, 60, 1920),
    ORIGINAL("original", "原画60F", 10000, 60, 0);

    companion object {
        fun fromId(id: String?): QualityPreset =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BALANCED
    }
}

enum class StreamRoute(val wireName: String, val displayLabel: String, val isDirect: Boolean) {
    LAN("lan", "局域网直连", true),
    MESH("mesh", "Mesh直连", true),
    P2P_V6("p2p_v6", "IPv6直连", true),
    P2P("p2p", "P2P直连", true),
    P2P_UDP("p2p_udp", "UDP P2P直连", true),
    RELAY_UDP("relay_udp", "UDP高速中继", false),
    RELAY("relay", "加密中继", false);

    fun defaultInitialPreset(): QualityPreset = when (this) {
        LAN, MESH, P2P_V6, P2P -> QualityPreset.BALANCED
        P2P_UDP -> QualityPreset.ECO
        RELAY_UDP, RELAY -> QualityPreset.ULTRA_SMOOTH
    }

    companion object {
        fun fromWire(value: String?): StreamRoute = when (value?.trim()?.lowercase()) {
            "lan" -> LAN
            "mesh" -> MESH
            "p2p_v6", "ipv6", "v6" -> P2P_V6
            "p2p" -> P2P
            "p2p_udp", "p2p-udp", "udp", "udp_p2p" -> P2P_UDP
            "relay_udp", "udp_relay", "pdur" -> RELAY_UDP
            "relay" -> RELAY
            else -> RELAY
        }
    }
}

data class Pds1Frame(
    val type: Byte,
    val flags: Byte = PangduStreamProtocol.FLAG_NONE,
    val timestampUs: Long = 0L,
    val payload: ByteArray = ByteArray(0)
) {
    val isKeyframe: Boolean
        get() = type == PangduStreamProtocol.FRAME_VIDEO_H264 &&
            ((flags.toInt() and PangduStreamProtocol.FLAG_VIDEO_KEYFRAME.toInt()) != 0)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Pds1Frame) return false
        return type == other.type &&
            flags == other.flags &&
            timestampUs == other.timestampUs &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = type.toInt()
        result = 31 * result + flags.toInt()
        result = 31 * result + timestampUs.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

data class Pds1RawFrame(
    val rawHeader: ByteArray,
    val frame: Pds1Frame
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Pds1RawFrame) return false
        return rawHeader.contentEquals(other.rawHeader) && frame == other.frame
    }

    override fun hashCode(): Int = 31 * rawHeader.contentHashCode() + frame.hashCode()
}

/**
 * Big-Endian 20-byte `PDS1` frame serializer/deserializer.
 */
object Pds1FrameCodec {
    fun buildHeader(
        type: Byte,
        flags: Byte = PangduStreamProtocol.FLAG_NONE,
        payloadLength: Int,
        timestampUs: Long = 0L
    ): ByteArray {
        require(payloadLength in 0..PangduStreamProtocol.MAX_PAYLOAD_BYTES) {
            "PDS1 payload length out of range: $payloadLength"
        }
        val header = ByteArray(PangduStreamProtocol.HEADER_SIZE)
        header[0] = 0x50 // 'P'
        header[1] = 0x44 // 'D'
        header[2] = 0x53 // 'S'
        header[3] = 0x31 // '1'
        header[4] = type
        header[5] = flags
        header[6] = 0x00 // Reserved
        header[7] = 0x00 // Reserved
        writeUInt32BE(header, 8, payloadLength)
        writeInt64BE(header, 12, timestampUs)
        return header
    }

    fun encode(frame: Pds1Frame): ByteArray {
        val len = frame.payload.size
        require(len in 0..PangduStreamProtocol.MAX_PAYLOAD_BYTES) {
            "PDS1 payload exceeds 8 MiB limit: $len"
        }
        val out = ByteArray(PangduStreamProtocol.HEADER_SIZE + len)
        val header = buildHeader(frame.type, frame.flags, len, frame.timestampUs)
        System.arraycopy(header, 0, out, 0, PangduStreamProtocol.HEADER_SIZE)
        if (len > 0) {
            System.arraycopy(frame.payload, 0, out, PangduStreamProtocol.HEADER_SIZE, len)
        }
        return out
    }

    fun decode(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Pds1Frame {
        if (length < PangduStreamProtocol.HEADER_SIZE || offset < 0 || offset + length > bytes.size) {
            throw IOException("Truncated PDS1 frame: length=$length")
        }
        validateMagic(bytes, offset)
        val type = bytes[offset + 4]
        val flags = bytes[offset + 5]
        val payloadLenUnsigned = readUInt32BE(bytes, offset + 8)
        if (payloadLenUnsigned < 0L || payloadLenUnsigned > PangduStreamProtocol.MAX_PAYLOAD_BYTES.toLong()) {
            throw IOException("Invalid PDS1 payload length: $payloadLenUnsigned")
        }
        val payloadLen = payloadLenUnsigned.toInt()
        if (length != PangduStreamProtocol.HEADER_SIZE + payloadLen) {
            throw IOException("PDS1 frame size mismatch: expected ${PangduStreamProtocol.HEADER_SIZE + payloadLen}, got $length")
        }
        val timestampUs = readInt64BE(bytes, offset + 12)
        val payload = if (payloadLen > 0) {
            bytes.copyOfRange(offset + PangduStreamProtocol.HEADER_SIZE, offset + PangduStreamProtocol.HEADER_SIZE + payloadLen)
        } else {
            ByteArray(0)
        }
        return Pds1Frame(type = type, flags = flags, timestampUs = timestampUs, payload = payload)
    }

    fun writeFrame(out: OutputStream, frame: Pds1Frame, flush: Boolean = true) {
        val header = buildHeader(frame.type, frame.flags, frame.payload.size, frame.timestampUs)
        out.write(header)
        if (frame.payload.isNotEmpty()) {
            out.write(frame.payload)
        }
        if (flush) out.flush()
    }

    /**
     * Reads one complete PDS1 frame from [input].
     * Returns `null` ONLY on clean EOF at byte 0 of a frame header.
     * Throws [EOFException] on mid-frame truncation or [IOException] on invalid magic/length.
     */
    fun readFrame(input: InputStream): Pds1Frame? = readRawFrame(input)?.frame

    /**
     * Reads one complete PDS1 frame along with its exact 20-byte wire header
     * (used as exact AAD when decrypting `ENCRYPTED (0x03)` frames).
     */
    fun readRawFrame(input: InputStream): Pds1RawFrame? {
        val header = ByteArray(PangduStreamProtocol.HEADER_SIZE)
        if (!readExact(input, header, allowInitialEof = true)) return null
        validateMagic(header, 0)
        val type = header[4]
        val flags = header[5]
        val payloadLenUnsigned = readUInt32BE(header, 8)
        if (payloadLenUnsigned < 0L || payloadLenUnsigned > PangduStreamProtocol.MAX_PAYLOAD_BYTES.toLong()) {
            throw IOException("Invalid PDS1 payload length: $payloadLenUnsigned")
        }
        val payloadLen = payloadLenUnsigned.toInt()
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) {
            readExact(input, payload, allowInitialEof = false)
        }
        val timestampUs = readInt64BE(header, 12)
        return Pds1RawFrame(
            rawHeader = header,
            frame = Pds1Frame(type = type, flags = flags, timestampUs = timestampUs, payload = payload)
        )
    }

    private fun validateMagic(buf: ByteArray, offset: Int) {
        if (buf[offset] != 0x50.toByte() ||
            buf[offset + 1] != 0x44.toByte() ||
            buf[offset + 2] != 0x53.toByte() ||
            buf[offset + 3] != 0x31.toByte()
        ) {
            throw IOException(
                "Invalid PDS1 magic: %02X %02X %02X %02X".format(
                    buf[offset], buf[offset + 1], buf[offset + 2], buf[offset + 3]
                )
            )
        }
    }

    private fun readExact(input: InputStream, dest: ByteArray, allowInitialEof: Boolean): Boolean {
        var pos = 0
        while (pos < dest.size) {
            val n = input.read(dest, pos, dest.size - pos)
            if (n < 0) {
                if (pos == 0 && allowInitialEof) return false
                throw EOFException("Unexpected EOF while reading PDS1 frame ($pos/${dest.size} bytes)")
            }
            pos += n
        }
        return true
    }

    internal fun writeUInt32BE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    internal fun readUInt32BE(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)

    internal fun writeInt64BE(buf: ByteArray, offset: Int, value: Long) {
        var v = value
        for (i in 7 downTo 0) {
            buf[offset + i] = (v and 0xFFL).toByte()
            v = v ushr 8
        }
    }

    internal fun readInt64BE(buf: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) {
            v = (v shl 8) or (buf[offset + i].toLong() and 0xFFL)
        }
        return v
    }
}

/**
 * Ephemeral X25519 key pair (32-byte raw RFC 7748 Montgomery u-coordinate).
 */
class Pds1X25519KeyPair(
    val privateKey: X25519PrivateKeyParameters,
    val publicKeyRaw: ByteArray
) {
    val publicKeyBase64: String
        get() = Base64.getEncoder().encodeToString(publicKeyRaw)
}

data class Pds1DerivedKeys(
    val salt: ByteArray,
    val c2hKey: ByteArray,
    val h2cKey: ByteArray
) {
    fun zeroize() {
        salt.fill(0)
        c2hKey.fill(0)
        h2cKey.fill(0)
    }
}

/**
 * Clean-room E2EE session implementing `PROTOCOL.md` Section 2:
 * - X25519 key agreement (BouncyCastle)
 * - `salt = SHA256("PDS1-KEY-V1|" + clientPubRaw + hostPubRaw + challengeUtf8)`
 * - `c2hKey` / `h2cKey` via HKDF-SHA256 (`pds1-c2h-aes256gcm` / `pds1-h2c-aes256gcm`)
 * - AES-256-GCM wrapping inner `PDS1` frames inside `ENCRYPTED (0x03)` with
 *   12-byte strictly monotonic nonces (`"C2H\0"` / `"H2C\0"` || 8B big-endian counter)
 *   and 20-byte outer header AAD!
 * - HMAC-SHA256 password proof (`pds1-auth-v1|<challenge>|<deviceCode>`).
 */
class Pds1CryptoSession private constructor(
    val role: Role,
    private val sendKey: ByteArray,
    private val recvKey: ByteArray,
    private val sendPrefix: ByteArray,
    private val recvPrefix: ByteArray
) : Closeable {
    enum class Role { CLIENT, HOST }

    private val sendLock = Any()
    private val recvLock = Any()
    private var sendSeq: Long = 0L
    private var sendExhausted: Boolean = false
    private var hasRecvSeq: Boolean = false
    private var lastRecvSeq: Long = 0L
    @Volatile
    private var closed: Boolean = false

    val nextSendSequence: Long
        get() = synchronized(sendLock) { sendSeq }

    fun encryptFrame(
        inner: Pds1Frame,
        outerFlags: Byte = PangduStreamProtocol.FLAG_NONE,
        outerTimestampUs: Long = inner.timestampUs
    ): Pds1Frame {
        val innerBytes = Pds1FrameCodec.encode(inner)
        val outerPayloadLen = PangduStreamProtocol.GCM_NONCE_BYTES + innerBytes.size + PangduStreamProtocol.GCM_TAG_BYTES
        require(outerPayloadLen <= PangduStreamProtocol.MAX_PAYLOAD_BYTES) {
            "Encrypted PDS1 frame exceeds 8 MiB limit: $outerPayloadLen"
        }
        val outerHeader = Pds1FrameCodec.buildHeader(
            type = PangduStreamProtocol.FRAME_ENCRYPTED,
            flags = outerFlags,
            payloadLength = outerPayloadLen,
            timestampUs = outerTimestampUs
        )

        synchronized(sendLock) {
            if (closed) throw IOException("Pds1CryptoSession is closed")
            if (sendExhausted) throw GeneralSecurityException("AES-GCM nonce sequence exhausted")
            val seq = sendSeq
            if (seq == -1L) {
                sendExhausted = true
            } else {
                sendSeq = seq + 1L
            }

            val nonce = ByteArray(PangduStreamProtocol.GCM_NONCE_BYTES)
            System.arraycopy(sendPrefix, 0, nonce, 0, 4)
            Pds1FrameCodec.writeInt64BE(nonce, 4, seq)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(sendKey, "AES"),
                GCMParameterSpec(PangduStreamProtocol.GCM_TAG_BITS, nonce)
            )
            cipher.updateAAD(outerHeader)
            val ciphertextAndTag = cipher.doFinal(innerBytes)

            val outerPayload = ByteArray(PangduStreamProtocol.GCM_NONCE_BYTES + ciphertextAndTag.size)
            System.arraycopy(nonce, 0, outerPayload, 0, PangduStreamProtocol.GCM_NONCE_BYTES)
            System.arraycopy(ciphertextAndTag, 0, outerPayload, PangduStreamProtocol.GCM_NONCE_BYTES, ciphertextAndTag.size)
            return Pds1Frame(
                type = PangduStreamProtocol.FRAME_ENCRYPTED,
                flags = outerFlags,
                timestampUs = outerTimestampUs,
                payload = outerPayload
            )
        }
    }

    fun decryptFrame(outer: Pds1Frame, rawOuterHeader: ByteArray? = null): Pds1Frame {
        if (outer.type != PangduStreamProtocol.FRAME_ENCRYPTED) {
            throw GeneralSecurityException("Expected ENCRYPTED (0x03) frame, got 0x%02X".format(outer.type))
        }
        val minPayload = PangduStreamProtocol.GCM_NONCE_BYTES +
            PangduStreamProtocol.HEADER_SIZE +
            PangduStreamProtocol.GCM_TAG_BYTES
        if (outer.payload.size < minPayload) {
            throw GeneralSecurityException("Encrypted payload too short: ${outer.payload.size}")
        }
        val aad = if (rawOuterHeader != null) {
            if (rawOuterHeader.size != PangduStreamProtocol.HEADER_SIZE) {
                throw GeneralSecurityException("Outer header AAD must be 20 bytes")
            }
            rawOuterHeader
        } else {
            Pds1FrameCodec.buildHeader(
                type = PangduStreamProtocol.FRAME_ENCRYPTED,
                flags = outer.flags,
                payloadLength = outer.payload.size,
                timestampUs = outer.timestampUs
            )
        }

        val nonce = outer.payload.copyOfRange(0, PangduStreamProtocol.GCM_NONCE_BYTES)
        for (i in 0 until 4) {
            if (nonce[i] != recvPrefix[i]) {
                throw GeneralSecurityException("Invalid encrypted frame direction nonce prefix")
            }
        }
        val seq = Pds1FrameCodec.readInt64BE(nonce, 4)

        val plaintext = synchronized(recvLock) {
            if (closed) throw IOException("Pds1CryptoSession is closed")
            if (hasRecvSeq && java.lang.Long.compareUnsigned(seq, lastRecvSeq) <= 0) {
                throw GeneralSecurityException(
                    "Non-monotonic or replayed nonce counter: seq=${java.lang.Long.toUnsignedString(seq)} <= last=${java.lang.Long.toUnsignedString(lastRecvSeq)}"
                )
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(recvKey, "AES"),
                GCMParameterSpec(PangduStreamProtocol.GCM_TAG_BITS, nonce)
            )
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(
                outer.payload,
                PangduStreamProtocol.GCM_NONCE_BYTES,
                outer.payload.size - PangduStreamProtocol.GCM_NONCE_BYTES
            )
            // Only advance monotonic watermark after GCM authentication succeeds.
            lastRecvSeq = seq
            hasRecvSeq = true
            plain
        }
        return Pds1FrameCodec.decode(plaintext)
    }

    fun decryptRawFrame(raw: Pds1RawFrame): Pds1Frame = decryptFrame(raw.frame, raw.rawHeader)

    override fun close() {
        if (closed) return
        closed = true
        synchronized(sendLock) { sendKey.fill(0) }
        synchronized(recvLock) { recvKey.fill(0) }
    }

    companion object {
        private val defaultRandom = SecureRandom()

        fun generateKeyPair(random: SecureRandom = defaultRandom): Pds1X25519KeyPair {
            val priv = X25519PrivateKeyParameters(random)
            val pub = priv.generatePublicKey().encoded
            return Pds1X25519KeyPair(priv, pub)
        }

        fun keyPairFromPrivateBytes(privateKeyRaw32: ByteArray): Pds1X25519KeyPair {
            require(privateKeyRaw32.size == PangduStreamProtocol.X25519_KEY_BYTES) {
                "X25519 private key must be 32 bytes"
            }
            val priv = X25519PrivateKeyParameters(privateKeyRaw32, 0)
            val pub = priv.generatePublicKey().encoded
            return Pds1X25519KeyPair(priv, pub)
        }

        fun computeSharedSecret(
            privateKey: X25519PrivateKeyParameters,
            peerPublicRaw: ByteArray
        ): ByteArray {
            if (peerPublicRaw.size != PangduStreamProtocol.X25519_KEY_BYTES) {
                throw GeneralSecurityException("X25519 peer public key must be 32 bytes, got ${peerPublicRaw.size}")
            }
            val peerPub = X25519PublicKeyParameters(peerPublicRaw, 0)
            val agreement = X25519Agreement()
            agreement.init(privateKey)
            val secret = ByteArray(agreement.agreementSize)
            try {
                agreement.calculateAgreement(peerPub, secret, 0)
            } catch (e: RuntimeException) {
                throw GeneralSecurityException("Rejected low-order X25519 public key", e)
            }
            var nonZero = 0
            for (b in secret) nonZero = nonZero or (b.toInt() and 0xFF)
            if (nonZero == 0) {
                throw GeneralSecurityException("Rejected low-order X25519 public key (all-zero shared secret)")
            }
            return secret
        }

        fun deriveSalt(
            clientPubRaw: ByteArray,
            hostPubRaw: ByteArray,
            challenge: String
        ): ByteArray {
            require(clientPubRaw.size == PangduStreamProtocol.X25519_KEY_BYTES) { "clientPubRaw must be 32 bytes" }
            require(hostPubRaw.size == PangduStreamProtocol.X25519_KEY_BYTES) { "hostPubRaw must be 32 bytes" }
            val md = MessageDigest.getInstance("SHA-256")
            md.update(PangduStreamProtocol.SALT_PREFIX)
            md.update(clientPubRaw)
            md.update(hostPubRaw)
            md.update(challenge.toByteArray(Charsets.UTF_8))
            return md.digest()
        }

        fun hkdfSha256(
            ikm: ByteArray,
            salt: ByteArray,
            info: ByteArray,
            length: Int = PangduStreamProtocol.AES_KEY_BYTES
        ): ByteArray {
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(ikm, salt, info))
            val out = ByteArray(length)
            hkdf.generateBytes(out, 0, length)
            return out
        }

        fun deriveKeys(
            sharedSecret: ByteArray,
            clientPubRaw: ByteArray,
            hostPubRaw: ByteArray,
            challenge: String
        ): Pds1DerivedKeys {
            val salt = deriveSalt(clientPubRaw, hostPubRaw, challenge)
            val c2hKey = hkdfSha256(sharedSecret, salt, PangduStreamProtocol.HKDF_INFO_C2H, PangduStreamProtocol.AES_KEY_BYTES)
            val h2cKey = hkdfSha256(sharedSecret, salt, PangduStreamProtocol.HKDF_INFO_H2C, PangduStreamProtocol.AES_KEY_BYTES)
            return Pds1DerivedKeys(salt = salt, c2hKey = c2hKey, h2cKey = h2cKey)
        }

        fun createClient(
            clientKeyPair: Pds1X25519KeyPair,
            hostPubRaw: ByteArray,
            challenge: String
        ): Pds1CryptoSession {
            val shared = computeSharedSecret(clientKeyPair.privateKey, hostPubRaw)
            return try {
                val keys = deriveKeys(shared, clientKeyPair.publicKeyRaw, hostPubRaw, challenge)
                keys.salt.fill(0)
                Pds1CryptoSession(
                    role = Role.CLIENT,
                    sendKey = keys.c2hKey,
                    recvKey = keys.h2cKey,
                    sendPrefix = PangduStreamProtocol.NONCE_PREFIX_C2H,
                    recvPrefix = PangduStreamProtocol.NONCE_PREFIX_H2C
                )
            } finally {
                shared.fill(0)
            }
        }

        fun createHost(
            hostKeyPair: Pds1X25519KeyPair,
            clientPubRaw: ByteArray,
            challenge: String
        ): Pds1CryptoSession {
            val shared = computeSharedSecret(hostKeyPair.privateKey, clientPubRaw)
            return try {
                val keys = deriveKeys(shared, clientPubRaw, hostKeyPair.publicKeyRaw, challenge)
                keys.salt.fill(0)
                Pds1CryptoSession(
                    role = Role.HOST,
                    sendKey = keys.h2cKey,
                    recvKey = keys.c2hKey,
                    sendPrefix = PangduStreamProtocol.NONCE_PREFIX_H2C,
                    recvPrefix = PangduStreamProtocol.NONCE_PREFIX_C2H
                )
            } finally {
                shared.fill(0)
            }
        }

        /**
         * Computes `hex(HMAC-SHA256(key=utf8(accessPassword), msg='pds1-auth-v1|' + challenge + '|' + deviceCode))`.
         */
        fun computeAuthProof(accessPassword: String, challenge: String, deviceCode: String): String {
            val keyBytes = accessPassword.toByteArray(Charsets.UTF_8)
            // Per RFC 2104, an empty key hashes identically to a single 0x00 byte (zero-padded to block size 64B).
            val effectiveKey = if (keyBytes.isEmpty()) ByteArray(1) else keyBytes
            val msgBytes = "pds1-auth-v1|$challenge|$deviceCode".toByteArray(Charsets.UTF_8)
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(effectiveKey, "HmacSHA256"))
            val digest = mac.doFinal(msgBytes)
            return bytesToLowerHex(digest)
        }

        fun verifyAuthProof(
            accessPassword: String,
            challenge: String,
            deviceCode: String,
            proofHex: String
        ): Boolean {
            val expected = computeAuthProof(accessPassword, challenge, deviceCode).toByteArray(Charsets.US_ASCII)
            val actual = proofHex.trim().lowercase().toByteArray(Charsets.US_ASCII)
            return expected.size == actual.size && MessageDigest.isEqual(expected, actual)
        }

        fun randomChallengeHex(byteLength: Int = 32, random: SecureRandom = defaultRandom): String {
            val bytes = ByteArray(byteLength)
            random.nextBytes(bytes)
            return bytesToLowerHex(bytes)
        }

        private fun bytesToLowerHex(bytes: ByteArray): String {
            val hexChars = CharArray(bytes.size * 2)
            val alphabet = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                hexChars[i * 2] = alphabet[v ushr 4]
                hexChars[i * 2 + 1] = alphabet[v and 0x0F]
            }
            return String(hexChars)
        }
    }
}

// ============================================================================
// Handshake, Monitor, Control & Telemetry Models + JSON Builders
// ============================================================================

data class StreamMonitorInfo(
    val index: Int,
    val name: String,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val primary: Boolean
) {
    fun toJson(): JSONObject = JSONObject()
        .put("index", index)
        .put("name", name)
        .put("x", x)
        .put("y", y)
        .put("w", width)
        .put("h", height)
        .put("primary", primary)

    companion object {
        fun fromJson(obj: JSONObject, fallbackIndex: Int = 0): StreamMonitorInfo = StreamMonitorInfo(
            index = obj.optInt("index", fallbackIndex),
            name = obj.optString("name", "DISPLAY${fallbackIndex + 1}"),
            x = obj.optInt("x", 0),
            y = obj.optInt("y", 0),
            width = obj.optInt("w", 1920),
            height = obj.optInt("h", 1080),
            primary = obj.optBoolean("primary", fallbackIndex == 0)
        )

        fun parseList(array: JSONArray?): List<StreamMonitorInfo> {
            if (array == null) return emptyList()
            val out = ArrayList<StreamMonitorInfo>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                out.add(fromJson(obj, i))
            }
            return out
        }
    }
}

data class ClientHelloMessage(
    val version: Int = PangduStreamProtocol.PROTOCOL_VERSION,
    val clientPubBase64: String,
    val clientName: String,
    val wantAudio: Boolean = true,
    val initialPreset: String = QualityPreset.BALANCED.id
) {
    fun toJson(): JSONObject = JSONObject()
        .put("v", version)
        .put("clientPub", clientPubBase64)
        .put("clientName", clientName)
        .put("wantAudio", wantAudio)
        .put("initialPreset", initialPreset)

    fun toFrame(timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        Pds1Frame(
            type = PangduStreamProtocol.FRAME_HELLO,
            timestampUs = timestampUs,
            payload = toJson().toString().toByteArray(Charsets.UTF_8)
        )
}

data class HostHelloMessage(
    val version: Int,
    val hostPubRaw: ByteArray,
    val hostName: String,
    val deviceCode: String,
    val challenge: String,
    val monitors: List<StreamMonitorInfo>
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HostHelloMessage) return false
        return version == other.version &&
            hostPubRaw.contentEquals(other.hostPubRaw) &&
            hostName == other.hostName &&
            deviceCode == other.deviceCode &&
            challenge == other.challenge &&
            monitors == other.monitors
    }

    override fun hashCode(): Int {
        var r = version
        r = 31 * r + hostPubRaw.contentHashCode()
        r = 31 * r + hostName.hashCode()
        r = 31 * r + deviceCode.hashCode()
        r = 31 * r + challenge.hashCode()
        r = 31 * r + monitors.hashCode()
        return r
    }

    companion object {
        fun parse(payload: ByteArray): HostHelloMessage {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            val v = json.optInt("v", 0)
            if (v != PangduStreamProtocol.PROTOCOL_VERSION) {
                throw IOException("Unsupported PDS1 version: $v")
            }
            val pubB64 = json.optString("hostPub", "").trim()
            val pubRaw = try {
                Base64.getDecoder().decode(pubB64)
            } catch (e: IllegalArgumentException) {
                throw IOException("Invalid hostPub Base64", e)
            }
            if (pubRaw.size != PangduStreamProtocol.X25519_KEY_BYTES) {
                throw IOException("Invalid hostPub length: ${pubRaw.size}")
            }
            val challenge = json.optString("challenge", "")
            if (challenge.isBlank()) {
                throw IOException("Missing challenge in host HELLO")
            }
            return HostHelloMessage(
                version = v,
                hostPubRaw = pubRaw,
                hostName = json.optString("hostName", ""),
                deviceCode = json.optString("deviceCode", ""),
                challenge = challenge,
                monitors = StreamMonitorInfo.parseList(json.optJSONArray("monitors"))
            )
        }
    }
}

data class AuthResponseMessage(
    val ok: Boolean,
    val route: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val code: String = "",
    val message: String = ""
) {
    companion object {
        fun parse(payload: ByteArray): AuthResponseMessage {
            val json = JSONObject(String(payload, Charsets.UTF_8))
            return AuthResponseMessage(
                ok = json.optBoolean("ok", false),
                route = json.optString("route", ""),
                width = json.optInt("width", 0),
                height = json.optInt("height", 0),
                fps = json.optInt("fps", 0),
                code = json.optString("code", ""),
                message = json.optString("message", "")
            )
        }
    }
}

data class PongPayload(
    val sendTimeUs: Long,
    val hostFpsX10: Int,
    val hostBitrateKbps: Int
) {
    val hostFps: Double get() = hostFpsX10 / 10.0

    companion object {
        fun encodePing(sendTimeUs: Long): Pds1Frame {
            val payload = ByteArray(8)
            Pds1FrameCodec.writeInt64BE(payload, 0, sendTimeUs)
            return Pds1Frame(
                type = PangduStreamProtocol.FRAME_PING,
                timestampUs = sendTimeUs,
                payload = payload
            )
        }

        fun decodePing(payload: ByteArray): Long {
            if (payload.size < 8) throw IOException("PING payload must be >= 8 bytes")
            return Pds1FrameCodec.readInt64BE(payload, 0)
        }

        fun encodePong(sendTimeUs: Long, hostFpsX10: Int, hostBitrateKbps: Int): Pds1Frame {
            val payload = ByteArray(16)
            Pds1FrameCodec.writeInt64BE(payload, 0, sendTimeUs)
            Pds1FrameCodec.writeUInt32BE(payload, 8, hostFpsX10.coerceAtLeast(0))
            Pds1FrameCodec.writeUInt32BE(payload, 12, hostBitrateKbps.coerceAtLeast(0))
            return Pds1Frame(
                type = PangduStreamProtocol.FRAME_PONG,
                timestampUs = PangduStreamProtocol.monotonicUs(),
                payload = payload
            )
        }

        fun decodePong(payload: ByteArray): PongPayload {
            if (payload.size < 16) throw IOException("PONG payload must be 16 bytes, got ${payload.size}")
            return PongPayload(
                sendTimeUs = Pds1FrameCodec.readInt64BE(payload, 0),
                hostFpsX10 = Pds1FrameCodec.readUInt32BE(payload, 8).toInt(),
                hostBitrateKbps = Pds1FrameCodec.readUInt32BE(payload, 12).toInt()
            )
        }
    }
}

/**
 * Parsed `CONTROL_EVENT (0x22)` messages from Host -> Client.
 */
sealed class StreamControlEvent {
    data class VideoMeta(
        val width: Int,
        val height: Int,
        val monitorIndex: Int,
        val encoder: String,
        val preset: String
    ) : StreamControlEvent()

    data class Monitors(val list: List<StreamMonitorInfo>) : StreamControlEvent()
    data class ClipboardData(val text: String) : StreamControlEvent()
    data class RouteInfo(val route: String, val endpoint: String) : StreamControlEvent()
    data class HostError(val code: String, val message: String) : StreamControlEvent()
    data class Unknown(val eventName: String, val rawJson: String) : StreamControlEvent()

    companion object {
        fun parse(payload: ByteArray): StreamControlEvent {
            val raw = String(payload, Charsets.UTF_8)
            val json = JSONObject(raw)
            return when (val ev = json.optString("ev", "")) {
                "video_meta" -> VideoMeta(
                    width = json.optInt("w", 0),
                    height = json.optInt("h", 0),
                    monitorIndex = json.optInt("monitor", 0),
                    encoder = json.optString("encoder", ""),
                    preset = json.optString("preset", "")
                )
                "monitors" -> Monitors(StreamMonitorInfo.parseList(json.optJSONArray("list")))
                "clipboard_data" -> ClipboardData(json.optString("text", ""))
                "route_info" -> RouteInfo(
                    route = json.optString("route", ""),
                    endpoint = json.optString("endpoint", "")
                )
                "error" -> HostError(
                    code = json.optString("code", "error"),
                    message = json.optString("message", "")
                )
                else -> Unknown(ev, raw)
            }
        }
    }
}

/**
 * Clean `INPUT_EVENT (0x20)`, `CONTROL_CMD (0x21)`, and `AUTH (0x02)` JSON builders
 * matching `PROTOCOL.md` Section 2 & Section 4 verbatim.
 */
object Pds1Messages {
    fun authPasswordJson(proofHex: String): JSONObject = JSONObject()
        .put("mode", "password")
        .put("proof", proofHex)

    fun authPasswordFrame(
        proofHex: String,
        timestampUs: Long = PangduStreamProtocol.monotonicUs()
    ): Pds1Frame = Pds1Frame(
        type = PangduStreamProtocol.FRAME_AUTH,
        timestampUs = timestampUs,
        payload = authPasswordJson(proofHex).toString().toByteArray(Charsets.UTF_8)
    )

    // --- INPUT_EVENT (0x20) ---

    fun mouseMoveAbsJson(x: Double, y: Double): JSONObject = JSONObject()
        .put("t", "mm")
        .put("x", x.coerceIn(0.0, 1.0))
        .put("y", y.coerceIn(0.0, 1.0))

    fun mouseMoveAbs(x: Double, y: Double, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        inputFrame(mouseMoveAbsJson(x, y), timestampUs)

    fun mouseMoveRelJson(dx: Int, dy: Int): JSONObject = JSONObject()
        .put("t", "mr")
        .put("dx", dx)
        .put("dy", dy)

    fun mouseMoveRel(dx: Int, dy: Int, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        inputFrame(mouseMoveRelJson(dx, dy), timestampUs)

    fun mouseButtonJson(button: String, down: Boolean, x: Double? = null, y: Double? = null): JSONObject {
        val normalized = when (button.lowercase()) {
            "left", "right", "middle" -> button.lowercase()
            else -> throw IllegalArgumentException("Unsupported mouse button: $button")
        }
        return JSONObject()
            .put("t", "mb")
            .put("b", normalized)
            .put("d", down)
            .apply {
                if (x != null && y != null) {
                    put("x", x.coerceIn(0.0, 1.0))
                    put("y", y.coerceIn(0.0, 1.0))
                }
            }
    }

    fun mouseButton(
        button: String,
        down: Boolean,
        x: Double,
        y: Double,
        timestampUs: Long = PangduStreamProtocol.monotonicUs()
    ): Pds1Frame = inputFrame(mouseButtonJson(button, down, x, y), timestampUs)

    fun mouseButtonRelative(
        button: String,
        down: Boolean,
        timestampUs: Long = PangduStreamProtocol.monotonicUs()
    ): Pds1Frame = inputFrame(mouseButtonJson(button, down, null, null), timestampUs)

    fun mouseWheelJson(dx: Int, dy: Int): JSONObject = JSONObject()
        .put("t", "mw")
        .put("dx", dx)
        .put("dy", dy)

    fun mouseWheel(dx: Int, dy: Int, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        inputFrame(mouseWheelJson(dx, dy), timestampUs)

    fun virtualKeyJson(
        code: String,
        down: Boolean,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        win: Boolean = false
    ): JSONObject = JSONObject()
        .put("t", "vk")
        .put("code", code)
        .put("d", down)
        .put("ctrl", ctrl)
        .put("alt", alt)
        .put("shift", shift)
        .put("win", win)

    fun virtualKey(
        code: String,
        down: Boolean,
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
        win: Boolean = false,
        timestampUs: Long = PangduStreamProtocol.monotonicUs()
    ): Pds1Frame = inputFrame(virtualKeyJson(code, down, ctrl, alt, shift, win), timestampUs)

    fun unicodeTextJson(text: String): JSONObject = JSONObject()
        .put("t", "txt")
        .put("s", text)

    fun unicodeText(text: String, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        inputFrame(unicodeTextJson(text), timestampUs)

    // --- CONTROL_CMD (0x21) ---

    fun setQualityJson(preset: String): JSONObject = JSONObject()
        .put("cmd", "set_quality")
        .put("preset", preset)

    fun setQuality(preset: QualityPreset, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(setQualityJson(preset.id), timestampUs)

    fun setQuality(presetId: String, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(setQualityJson(presetId), timestampUs)

    fun requestIdrJson(): JSONObject = JSONObject().put("cmd", "request_idr")

    fun requestIdr(timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(requestIdrJson(), timestampUs)

    fun listMonitorsJson(): JSONObject = JSONObject().put("cmd", "list_monitors")

    fun listMonitors(timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(listMonitorsJson(), timestampUs)

    fun selectMonitorJson(index: Int): JSONObject = JSONObject()
        .put("cmd", "select_monitor")
        .put("index", index.coerceAtLeast(0))

    fun selectMonitor(index: Int, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(selectMonitorJson(index), timestampUs)

    fun audioMuteJson(muted: Boolean): JSONObject = JSONObject()
        .put("cmd", "audio_mute")
        .put("muted", muted)

    fun audioMute(muted: Boolean, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(audioMuteJson(muted), timestampUs)

    fun clipboardGetJson(): JSONObject = JSONObject().put("cmd", "clipboard_get")

    fun clipboardGet(timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(clipboardGetJson(), timestampUs)

    fun clipboardSetJson(text: String): JSONObject = JSONObject()
        .put("cmd", "clipboard_set")
        .put("text", text)

    fun clipboardSet(text: String, timestampUs: Long = PangduStreamProtocol.monotonicUs()): Pds1Frame =
        controlFrame(clipboardSetJson(text), timestampUs)

    private fun inputFrame(json: JSONObject, timestampUs: Long): Pds1Frame = Pds1Frame(
        type = PangduStreamProtocol.FRAME_INPUT_EVENT,
        timestampUs = timestampUs,
        payload = json.toString().toByteArray(Charsets.UTF_8)
    )

    private fun controlFrame(json: JSONObject, timestampUs: Long): Pds1Frame = Pds1Frame(
        type = PangduStreamProtocol.FRAME_CONTROL_CMD,
        timestampUs = timestampUs,
        payload = json.toString().toByteArray(Charsets.UTF_8)
    )
}

// ============================================================================
// Pure-Kotlin Stereo/Mono IMA-ADPCM Decoder (+ Raw PCM16LE Fallback)
// ============================================================================

data class DecodedAudioPacket(
    val sampleRate: Int,
    val channels: Int,
    val pcm16: ShortArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedAudioPacket) return false
        return sampleRate == other.sampleRate && channels == other.channels && pcm16.contentEquals(other.pcm16)
    }

    override fun hashCode(): Int {
        var r = sampleRate
        r = 31 * r + channels
        r = 31 * r + pcm16.contentHashCode()
        return r
    }
}

/**
 * Pure-Kotlin IMA-ADPCM (Intel/DVI ADPCM) decoder + raw PCM16LE fallback for `AUDIO_ADPCM (0x11)`.
 *
 * Packet layout (`PROTOCOL.md` Section 1):
 * - Bytes `0..1`: `sampleRate` (uint16 Big-Endian, e.g. `48000`)
 * - Byte  `2`:    `channels` (`1` = mono, `2` = stereo)
 * - Byte  `3`:    `flags` (`0x00` = IMA-ADPCM block, `0x01` = raw PCM16LE fallback)
 * - Bytes `4..N`: Audio data:
 *   - Raw PCM16LE (`flags & 0x01 != 0`): interleaved little-endian signed 16-bit samples.
 *   - Mono IMA-ADPCM: 4-byte block header (`int16 LE predictor`, `uint8 stepIndex`, `uint8 reserved`)
 *     followed by packed nibbles (low nibble first, high nibble second).
 *   - Stereo IMA-ADPCM: two 4-byte channel headers (Left 4B, Right 4B) followed by
 *     interleaved stereo nibble bytes (`low nibble = Left`, `high nibble = Right`), OR
 *     WAV-style 4-byte channel words if `flags & 0x02 != 0`.
 */
object ImaAdpcmDecoder {
    const val AUDIO_FLAG_WAV_WORD_INTERLEAVE: Int = 0x02

    val INDEX_TABLE: IntArray = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    val STEP_TABLE: IntArray = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    class ChannelState(var predictor: Int = 0, var stepIndex: Int = 0) {
        fun decodeNibble(nibbleRaw: Int): Short {
            val nibble = nibbleRaw and 0x0F
            val idx = stepIndex.coerceIn(0, 88)
            val step = STEP_TABLE[idx]
            var diff = step shr 3
            if ((nibble and 4) != 0) diff += step
            if ((nibble and 2) != 0) diff += step shr 1
            if ((nibble and 1) != 0) diff += step shr 2
            predictor = if ((nibble and 8) != 0) predictor - diff else predictor + diff
            predictor = predictor.coerceIn(-32768, 32767)
            stepIndex = (idx + INDEX_TABLE[nibble]).coerceIn(0, 88)
            return predictor.toShort()
        }

        fun encodeSample(sample: Short): Int {
            val idx = stepIndex.coerceIn(0, 88)
            val step = STEP_TABLE[idx]
            var diff = sample.toInt() - predictor
            var nibble = 0
            if (diff < 0) {
                nibble = 8
                diff = -diff
            }
            var delta = step shr 3
            if (diff >= step) {
                nibble = nibble or 4
                diff -= step
                delta += step
            }
            if (diff >= (step shr 1)) {
                nibble = nibble or 2
                diff -= (step shr 1)
                delta += (step shr 1)
            }
            if (diff >= (step shr 2)) {
                nibble = nibble or 1
                delta += (step shr 2)
            }
            predictor = if ((nibble and 8) != 0) predictor - delta else predictor + delta
            predictor = predictor.coerceIn(-32768, 32767)
            stepIndex = (idx + INDEX_TABLE[nibble]).coerceIn(0, 88)
            return nibble
        }
    }

    /**
     * Decodes a complete `AUDIO_ADPCM (0x11)` payload into signed 16-bit interleaved PCM samples.
     * Returns `null` if the packet is malformed or too short.
     */
    fun decodePacket(payload: ByteArray, offset: Int = 0, length: Int = payload.size - offset): DecodedAudioPacket? {
        if (length < 4 || offset < 0 || offset + length > payload.size) return null
        val sampleRate = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
        val channels = payload[offset + 2].toInt() and 0xFF
        val flags = payload[offset + 3].toInt() and 0xFF
        if (sampleRate !in 8000..192000 || channels !in 1..2) return null

        val bodyOffset = offset + 4
        val bodyLen = length - 4
        if (bodyLen <= 0) return DecodedAudioPacket(sampleRate, channels, ShortArray(0))

        // Raw PCM16LE fallback (flags=0x01)
        if ((flags and PangduStreamProtocol.AUDIO_FLAG_RAW_PCM16LE) != 0) {
            val sampleCount = bodyLen / 2
            val out = ShortArray(sampleCount)
            for (i in 0 until sampleCount) {
                val lo = payload[bodyOffset + i * 2].toInt() and 0xFF
                val hi = payload[bodyOffset + i * 2 + 1].toInt()
                out[i] = ((hi shl 8) or lo).toShort()
            }
            return DecodedAudioPacket(sampleRate, channels, out)
        }

        val pcm = when (channels) {
            1 -> decodeMonoBlock(payload, bodyOffset, bodyLen)
            2 -> if ((flags and AUDIO_FLAG_WAV_WORD_INTERLEAVE) != 0) {
                decodeStereoWavBlock(payload, bodyOffset, bodyLen)
            } else {
                decodeStereoBlock(payload, bodyOffset, bodyLen)
            }
            else -> return null
        } ?: return null

        return DecodedAudioPacket(sampleRate, channels, pcm)
    }

    fun decodeMonoBlock(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ShortArray? {
        if (length < 4) return null
        val predictor = readInt16LE(data, offset)
        val stepIndex = (data[offset + 2].toInt() and 0xFF).coerceIn(0, 88)
        val padFlag = data[offset + 3].toInt() and 0x01
        val state = ChannelState(predictor, stepIndex)
        val nibbleBytes = length - 4
        val remainingSamples = (nibbleBytes * 2 - padFlag).coerceAtLeast(0)
        val out = ShortArray(1 + remainingSamples)
        out[0] = predictor.toShort()
        for (i in 0 until remainingSamples) {
            val b = data[offset + 4 + (i ushr 1)].toInt() and 0xFF
            val nibble = if ((i and 1) == 0) (b and 0x0F) else ((b ushr 4) and 0x0F)
            out[1 + i] = state.decodeNibble(nibble)
        }
        return out
    }

    /**
     * Decodes a stereo IMA-ADPCM block:
     * - Bytes 0..3: Left channel header (`int16 LE predictor`, `uint8 stepIndex`, `uint8 reserved`)
     * - Bytes 4..7: Right channel header (`int16 LE predictor`, `uint8 stepIndex`, `uint8 reserved`)
     * - Bytes 8..N: 1 byte per stereo sample frame (`low nibble = Left`, `high nibble = Right`).
     */
    fun decodeStereoBlock(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ShortArray? {
        if (length < 8) return null
        val leftPred = readInt16LE(data, offset)
        val leftIdx = (data[offset + 2].toInt() and 0xFF).coerceIn(0, 88)
        val rightPred = readInt16LE(data, offset + 4)
        val rightIdx = (data[offset + 6].toInt() and 0xFF).coerceIn(0, 88)

        val left = ChannelState(leftPred, leftIdx)
        val right = ChannelState(rightPred, rightIdx)
        val nibbleBytes = length - 8
        val out = ShortArray((1 + nibbleBytes) * 2)
        out[0] = leftPred.toShort()
        out[1] = rightPred.toShort()
        var outPos = 2
        for (i in 0 until nibbleBytes) {
            val b = data[offset + 8 + i].toInt() and 0xFF
            out[outPos++] = left.decodeNibble(b and 0x0F)
            out[outPos++] = right.decodeNibble((b ushr 4) and 0x0F)
        }
        return out
    }

    /**
     * Decodes a standard Microsoft/WAV 4-byte-word-interleaved stereo IMA-ADPCM block:
     * - Bytes 0..3: Left header, Bytes 4..7: Right header
     * - Repeating 8-byte groups: 4 bytes (8 nibbles) Left, then 4 bytes (8 nibbles) Right.
     */
    fun decodeStereoWavBlock(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ShortArray? {
        if (length < 8) return null
        val left = ChannelState(readInt16LE(data, offset), (data[offset + 2].toInt() and 0xFF).coerceIn(0, 88))
        val right = ChannelState(readInt16LE(data, offset + 4), (data[offset + 6].toInt() and 0xFF).coerceIn(0, 88))
        val groups = (length - 8) / 8
        val out = ShortArray((1 + groups * 8) * 2)
        out[0] = left.predictor.toShort()
        out[1] = right.predictor.toShort()
        var outPos = 2
        var pos = offset + 8
        val tmpL = ShortArray(8)
        val tmpR = ShortArray(8)
        for (g in 0 until groups) {
            for (k in 0 until 4) {
                val b = data[pos + k].toInt() and 0xFF
                tmpL[k * 2] = left.decodeNibble(b and 0x0F)
                tmpL[k * 2 + 1] = left.decodeNibble((b ushr 4) and 0x0F)
            }
            for (k in 0 until 4) {
                val b = data[pos + 4 + k].toInt() and 0xFF
                tmpR[k * 2] = right.decodeNibble(b and 0x0F)
                tmpR[k * 2 + 1] = right.decodeNibble((b ushr 4) and 0x0F)
            }
            for (s in 0 until 8) {
                out[outPos++] = tmpL[s]
                out[outPos++] = tmpR[s]
            }
            pos += 8
        }
        return out
    }

    /** Encodes mono PCM16 into a full `AUDIO_ADPCM (0x11)` packet (used by unit tests & diagnostics). */
    fun encodeMonoPacket(sampleRate: Int, pcm16: ShortArray): ByteArray {
        val out = ByteArrayOutputStream(4 + 4 + (pcm16.size / 2) + 1)
        out.write((sampleRate ushr 8) and 0xFF)
        out.write(sampleRate and 0xFF)
        out.write(1)
        out.write(PangduStreamProtocol.AUDIO_FLAG_IMA_ADPCM)
        if (pcm16.isEmpty()) return out.toByteArray()

        val state = ChannelState(pcm16[0].toInt(), 0)
        val rem = pcm16.size - 1
        val padFlag = if ((rem and 1) == 1) 1 else 0
        writeBlockHeader(out, state.predictor, state.stepIndex, padFlag)
        var i = 1
        while (i < pcm16.size) {
            val lo = state.encodeSample(pcm16[i])
            val hi = if (i + 1 < pcm16.size) state.encodeSample(pcm16[i + 1]) else 0
            out.write((hi shl 4) or lo)
            i += 2
        }
        return out.toByteArray()
    }

    /** Encodes stereo interleaved PCM16 `[L0, R0, L1, R1, ...]` into a full `AUDIO_ADPCM (0x11)` packet. */
    fun encodeStereoPacket(sampleRate: Int, interleavedPcm16: ShortArray): ByteArray {
        require(interleavedPcm16.size % 2 == 0) { "Stereo PCM array must have even length" }
        val frames = interleavedPcm16.size / 2
        val out = ByteArrayOutputStream(4 + 8 + frames)
        out.write((sampleRate ushr 8) and 0xFF)
        out.write(sampleRate and 0xFF)
        out.write(2)
        out.write(PangduStreamProtocol.AUDIO_FLAG_IMA_ADPCM)
        if (frames == 0) return out.toByteArray()

        val left = ChannelState(interleavedPcm16[0].toInt(), 0)
        val right = ChannelState(interleavedPcm16[1].toInt(), 0)
        writeBlockHeader(out, left.predictor, left.stepIndex)
        writeBlockHeader(out, right.predictor, right.stepIndex)
        for (f in 1 until frames) {
            val lNibble = left.encodeSample(interleavedPcm16[f * 2])
            val rNibble = right.encodeSample(interleavedPcm16[f * 2 + 1])
            out.write((rNibble shl 4) or lNibble)
        }
        return out.toByteArray()
    }

    /** Encodes raw PCM16LE fallback packet (`flags = 0x01`). */
    fun encodeRawPcm16Packet(sampleRate: Int, channels: Int, pcm16: ShortArray): ByteArray {
        val out = ByteArray(4 + pcm16.size * 2)
        out[0] = ((sampleRate ushr 8) and 0xFF).toByte()
        out[1] = (sampleRate and 0xFF).toByte()
        out[2] = (channels and 0xFF).toByte()
        out[3] = PangduStreamProtocol.AUDIO_FLAG_RAW_PCM16LE.toByte()
        for (i in pcm16.indices) {
            val v = pcm16[i].toInt()
            out[4 + i * 2] = (v and 0xFF).toByte()
            out[4 + i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun writeBlockHeader(out: ByteArrayOutputStream, predictor: Int, stepIndex: Int, padFlag: Int = 0) {
        out.write(predictor and 0xFF)
        out.write((predictor ushr 8) and 0xFF)
        out.write(stepIndex and 0xFF)
        out.write(padFlag and 0xFF)
    }

    private fun readInt16LE(buf: ByteArray, offset: Int): Int {
        val lo = buf[offset].toInt() and 0xFF
        val hi = buf[offset + 1].toInt()
        return (hi shl 8) or lo
    }
}
