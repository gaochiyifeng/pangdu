package cn.pocket.assistant.pc

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal interface TunnelFramePipe : Closeable {
    fun sendFrame(type: Byte, payload: ByteArray)
    fun receiveFrame(): Pair<Byte, ByteArray>?
}

internal class StreamTunnelFramePipe(
    private val input: InputStream,
    private val output: OutputStream,
    private val closeable: Closeable
) : TunnelFramePipe {
    private val writeLock = Any()
    @Volatile private var closed = false

    override fun sendFrame(type: Byte, payload: ByteArray) {
        require(payload.size <= TunnelCrypto.MAX_PAYLOAD) { "Frame exceeds limit" }
        val header = byteArrayOf(
            type,
            (payload.size ushr 24).toByte(),
            (payload.size ushr 16).toByte(),
            (payload.size ushr 8).toByte(),
            payload.size.toByte()
        )
        synchronized(writeLock) {
            if (closed) throw IOException("Pipe closed")
            output.write(header)
            if (payload.isNotEmpty()) output.write(payload)
            output.flush()
        }
    }

    private fun readExact(buf: ByteArray, allowInitialEof: Boolean): Boolean {
        var pos = 0
        while (pos < buf.size) {
            val n = input.read(buf, pos, buf.size - pos)
            if (n < 0) {
                if (pos == 0 && allowInitialEof) return false
                throw EOFException()
            }
            pos += n
        }
        return true
    }

    override fun receiveFrame(): Pair<Byte, ByteArray>? {
        val header = ByteArray(5)
        if (!readExact(header, true)) return null
        val type = header[0]
        val len = ((header[1].toInt() and 0xFF) shl 24) or
            ((header[2].toInt() and 0xFF) shl 16) or
            ((header[3].toInt() and 0xFF) shl 8) or
            (header[4].toInt() and 0xFF)
        if (len !in 0..TunnelCrypto.MAX_PAYLOAD) throw IOException("Invalid frame length")
        val body = ByteArray(len)
        if (len > 0) readExact(body, false)
        return type to body
    }

    override fun close() {
        closed = true
        runCatching { closeable.close() }
    }
}

/** Standard pangdu-tunnel-v1 E2EE wire crypto aligned byte-for-byte with Windows pangdu-link. */
internal object TunnelCrypto {
    const val MAX_PAYLOAD = 131072
    const val FRAME_CLIENT_HELLO: Byte = 0x01
    const val FRAME_SERVER_HELLO: Byte = 0x02
    const val FRAME_ENCRYPTED: Byte = 0x03

    const val INNER_DATA: Byte = 0x10
    const val INNER_OPEN: Byte = 0x11
    const val INNER_CLOSE: Byte = 0x12
    const val INNER_RESIZE: Byte = 0x13
    const val INNER_PING: Byte = 0x15
    const val INNER_PONG: Byte = 0x16

    private val random = SecureRandom()
    private val p256Params: ECParameterSpec by lazy {
        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }.generateKeyPair()
        (kp.public as ECPublicKey).params
    }

    private fun copyUnsigned32(value: BigInteger, dest: ByteArray, offset: Int) {
        val raw = value.toByteArray()
        val srcOff = if (raw.size > 32 && raw[0] == 0.toByte()) raw.size - 32 else 0
        val len = raw.size - srcOff
        require(len in 1..32)
        System.arraycopy(raw, srcOff, dest, offset + (32 - len), len)
    }

    fun encodePoint(pub: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        copyUnsigned32(pub.w.affineX, out, 1)
        copyUnsigned32(pub.w.affineY, out, 33)
        return out
    }

    fun decodePoint(point65: ByteArray): ECPublicKey {
        require(point65.size == 65 && point65[0] == 0x04.toByte()) { "Invalid P-256 public point" }
        val x = BigInteger(1, point65.copyOfRange(1, 33))
        val y = BigInteger(1, point65.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), p256Params)) as ECPublicKey
    }

    fun fingerprintFromPoint(point65: ByteArray): String {
        require(point65.size == 65 && point65[0] == 0x04.toByte())
        val out = ByteArrayOutputStream(104)
        fun writePart(bytes: ByteArray) {
            out.write((bytes.size ushr 24) and 0xFF)
            out.write((bytes.size ushr 16) and 0xFF)
            out.write((bytes.size ushr 8) and 0xFF)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        writePart("ecdsa-sha2-nistp256".toByteArray(Charsets.US_ASCII))
        writePart("nistp256".toByteArray(Charsets.US_ASCII))
        writePart(point65)
        return Computer.fingerprint(out.toByteArray())
    }

    fun p1363ToDer(sig64: ByteArray): ByteArray {
        require(sig64.size == 64)
        fun encodeInt(raw32: ByteArray): ByteArray {
            var start = 0
            while (start < 31 && raw32[start] == 0.toByte()) start++
            val needZero = (raw32[start].toInt() and 0x80) != 0
            val len = (32 - start) + if (needZero) 1 else 0
            val out = ByteArray(2 + len)
            out[0] = 0x02
            out[1] = len.toByte()
            var dst = 2
            if (needZero) out[dst++] = 0x00
            System.arraycopy(raw32, start, out, dst, 32 - start)
            return out
        }
        val r = encodeInt(sig64.copyOfRange(0, 32))
        val s = encodeInt(sig64.copyOfRange(32, 64))
        val seq = ByteArray(2 + r.size + s.size)
        seq[0] = 0x30
        seq[1] = (r.size + s.size).toByte()
        System.arraycopy(r, 0, seq, 2, r.size)
        System.arraycopy(s, 0, seq, 2 + r.size, s.size)
        return seq
    }

    fun verifyEcdsaP1363(point65: ByteArray, data: ByteArray, sig64: ByteArray): Boolean {
        if (point65.size != 65 || sig64.size != 64) return false
        return try {
            val pub = decodePoint(point65)
            val der = p1363ToDer(sig64)
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(pub)
                update(data)
                verify(der)
            }
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    fun buildTranscript(cPub: ByteArray, sPub: ByteArray, cNonce: String, sNonce: String, hostPub: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(276)
        out.write("pangdu-tunnel-v1\n".toByteArray(Charsets.US_ASCII))
        out.write(cPub)
        out.write(sPub)
        out.write(cNonce.toByteArray(Charsets.US_ASCII))
        out.write(sNonce.toByteArray(Charsets.US_ASCII))
        out.write(hostPub)
        return out.toByteArray()
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray, offset: Int = 0, len: Int = data.size): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(data, offset, len)
        return mac.doFinal()
    }

    private fun hkdfExpand(prk: ByteArray, info: String): ByteArray {
        val infoBytes = info.toByteArray(Charsets.US_ASCII)
        val input = ByteArray(infoBytes.size + 1)
        System.arraycopy(infoBytes, 0, input, 0, infoBytes.size)
        input[infoBytes.size] = 0x01
        return hmacSha256(prk, input)
    }

    fun randomHex32(): String {
        val b = ByteArray(16)
        random.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun pairHash(inviteCode: String): String {
        require(inviteCode.matches(Regex("[0-9a-f]{32}")))
        return MessageDigest.getInstance("SHA-256")
            .digest(("pangdu-relay-pair-v1|$inviteCode").toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
    }

    fun accessHash(deviceCode: String, password: String): String {
        val code = deviceCode.filter { it.isDigit() }
        val pw = password.trim()
        if (code.length != 9 || pw.length < 4) return ""
        return MessageDigest.getInstance("SHA-256")
            .digest(("pangdu-relay-access-v1|$code|$pw").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun connectClient(pipe: TunnelFramePipe, expectedFingerprint: String): AndroidTunnelSession =
        connectClientCore(pipe, expectedFingerprint, allowUnpinned = false)

    fun connectClientUnpinned(pipe: TunnelFramePipe): AndroidTunnelSession =
        connectClientCore(pipe, "", allowUnpinned = true)

    private fun connectClientCore(
        pipe: TunnelFramePipe,
        expectedFingerprint: String,
        allowUnpinned: Boolean
    ): AndroidTunnelSession {
        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"), random)
        }.generateKeyPair()
        val cPub = encodePoint(kp.public as ECPublicKey)
        val cNonce = randomHex32()
        val b64 = Base64.getEncoder()
        val hello = JSONObject()
            .put("v", 1)
            .put("cPub", b64.encodeToString(cPub))
            .put("cNonce", cNonce)
            .toString()
        pipe.sendFrame(FRAME_CLIENT_HELLO, hello.toByteArray(Charsets.UTF_8))

        val (type, raw) = pipe.receiveFrame() ?: throw EOFException("Server closed during handshake")
        if (type != FRAME_SERVER_HELLO || raw.size > 1024) throw IOException("Expected SERVER_HELLO")
        val reply = JSONObject(String(raw, Charsets.UTF_8))
        if (reply.getInt("v") != 1) throw IOException("Unsupported tunnel version")
        val sNonce = reply.getString("sNonce")
        if (!sNonce.matches(Regex("[0-9a-f]{32}"))) throw IOException("Invalid sNonce")
        val dec = Base64.getDecoder()
        val sPub = dec.decode(reply.getString("sPub"))
        val hostPub = dec.decode(reply.getString("hostPub"))
        val hostSig = dec.decode(reply.getString("hostSig"))

        val actual = fingerprintFromPoint(hostPub)
        if (!allowUnpinned) {
            if (expectedFingerprint.isEmpty()) throw IdentityReview(actual, false)
            if (actual != expectedFingerprint) throw IdentityReview(actual, true)
        } else if (expectedFingerprint.isNotEmpty() && actual != expectedFingerprint) {
            throw IdentityReview(actual, true)
        }

        val transcript = buildTranscript(cPub, sPub, cNonce, sNonce, hostPub)
        if (!verifyEcdsaP1363(hostPub, transcript, hostSig)) {
            throw GeneralSecurityException("Invalid computer identity signature")
        }

        val sharedRaw = KeyAgreement.getInstance("ECDH").run {
            init(kp.private)
            doPhase(decodePoint(sPub), true)
            generateSecret()
        }
        val sharedHash = MessageDigest.getInstance("SHA-256").digest(sharedRaw)
        sharedRaw.fill(0)

        val salt = MessageDigest.getInstance("SHA-256").digest(transcript)
        val prk = hmacSha256(salt, sharedHash)
        sharedHash.fill(0)
        return try {
            AndroidTunnelSession(
                pipe = pipe,
                hostFingerprint = actual,
                sendEnc = hkdfExpand(prk, "pangdu-c2s-enc"),
                sendMac = hkdfExpand(prk, "pangdu-c2s-mac"),
                recvEnc = hkdfExpand(prk, "pangdu-s2c-enc"),
                recvMac = hkdfExpand(prk, "pangdu-s2c-mac")
            )
        } finally {
            prk.fill(0)
        }
    }
}

internal class AndroidTunnelSession(
    private val pipe: TunnelFramePipe,
    val hostFingerprint: String,
    private val sendEnc: ByteArray,
    private val sendMac: ByteArray,
    private val recvEnc: ByteArray,
    private val recvMac: ByteArray
) : Closeable {
    private val sendLock = Any()
    private val streamLock = Any()
    private val streams = mutableMapOf<Int, AndroidTunnelStream>()
    private val random = SecureRandom()
    private var nextStreamId = 1
    private var sendSeq = 0L
    private var recvSeq = 0L
    @Volatile private var closed = false
    val connected: Boolean get() = !closed

    init {
        Thread({ readLoop() }, "PangduTunnelRead").apply { isDaemon = true }.start()
    }

    private fun writeInt64BE(buf: ByteArray, offset: Int, value: Long) {
        var v = value
        for (i in 7 downTo 0) {
            buf[offset + i] = (v and 0xFF).toByte()
            v = v ushr 8
        }
    }

    private fun readInt64BE(buf: ByteArray, offset: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (buf[offset + i].toLong() and 0xFF)
        return v
    }

    private fun writeInt32BE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    private fun readInt32BE(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    internal fun sendInner(innerType: Byte, streamId: Int, body: ByteArray, offset: Int = 0, count: Int = body.size - offset) {
        require(count in 0..65536)
        val plain = ByteArray(5 + count)
        plain[0] = innerType
        writeInt32BE(plain, 1, streamId)
        if (count > 0) System.arraycopy(body, offset, plain, 5, count)

        synchronized(sendLock) {
            if (closed) throw IOException("Tunnel closed")
            if (sendSeq == Long.MAX_VALUE) throw IOException("Sequence exhausted")
            val seq = sendSeq++
            val iv = ByteArray(16).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(sendEnc, "AES"), IvParameterSpec(iv))
                doFinal(plain)
            }
            val record = ByteArray(8 + 16 + cipher.size + 32)
            writeInt64BE(record, 0, seq)
            System.arraycopy(iv, 0, record, 8, 16)
            System.arraycopy(cipher, 0, record, 24, cipher.size)
            val mac = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(sendMac, "HmacSHA256"))
                update(record, 0, 24 + cipher.size)
                doFinal()
            }
            System.arraycopy(mac, 0, record, 24 + cipher.size, 32)
            pipe.sendFrame(TunnelCrypto.FRAME_ENCRYPTED, record)
        }
    }

    private fun receiveInner(): Triple<Byte, Int, ByteArray>? {
        val (frameType, record) = pipe.receiveFrame() ?: return null
        if (frameType != TunnelCrypto.FRAME_ENCRYPTED || record.size < 8 + 16 + 16 + 32) {
            throw IOException("Invalid encrypted record")
        }
        val cipherLen = record.size - 8 - 16 - 32
        if ((cipherLen and 15) != 0) throw IOException("Unaligned ciphertext")
        val seq = readInt64BE(record, 0)
        if (seq != recvSeq) throw GeneralSecurityException("Sequence mismatch")
        val expectedMac = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(recvMac, "HmacSHA256"))
            update(record, 0, 24 + cipherLen)
            doFinal()
        }
        val actualMac = record.copyOfRange(24 + cipherLen, record.size)
        if (!MessageDigest.isEqual(expectedMac, actualMac)) {
            throw GeneralSecurityException("MAC check failed")
        }
        recvSeq++

        val iv = record.copyOfRange(8, 24)
        val plain = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(recvEnc, "AES"), IvParameterSpec(iv))
            doFinal(record, 24, cipherLen)
        }
        if (plain.size < 5) throw IOException("Short inner frame")
        val innerType = plain[0]
        val streamId = readInt32BE(plain, 1)
        val body = if (plain.size > 5) plain.copyOfRange(5, plain.size) else ByteArray(0)
        return Triple(innerType, streamId, body)
    }

    fun openStream(channel: String, cols: Int = 80, rows: Int = 24): AndroidTunnelStream {
        val stream = synchronized(streamLock) {
            check(!closed) { "Tunnel closed" }
            val id = nextStreamId++
            AndroidTunnelStream(this, id).also { streams[id] = it }
        }
        val json = JSONObject().put("channel", channel).put("cols", cols).put("rows", rows).toString()
        sendInner(TunnelCrypto.INNER_OPEN, stream.streamId, json.toByteArray(Charsets.UTF_8))
        return stream
    }

    fun resize(streamId: Int, cols: Int, rows: Int) {
        if (closed) return
        val json = JSONObject().put("cols", cols).put("rows", rows).toString()
        sendInner(TunnelCrypto.INNER_RESIZE, streamId, json.toByteArray(Charsets.UTF_8))
    }

    internal fun closeStream(streamId: Int) {
        val removed = synchronized(streamLock) { streams.remove(streamId) }
        removed?.markRemoteClosed()
        runCatching { if (!closed) sendInner(TunnelCrypto.INNER_CLOSE, streamId, ByteArray(0)) }
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val (innerType, streamId, body) = receiveInner() ?: break
                when (innerType) {
                    TunnelCrypto.INNER_PING -> sendInner(TunnelCrypto.INNER_PONG, 0, ByteArray(0))
                    TunnelCrypto.INNER_PONG -> Unit
                    TunnelCrypto.INNER_DATA -> {
                        val target = synchronized(streamLock) { streams[streamId] }
                        target?.deliver(body)
                    }
                    TunnelCrypto.INNER_CLOSE -> {
                        val target = synchronized(streamLock) { streams.remove(streamId) }
                        target?.markRemoteClosed()
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            close()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val active = synchronized(streamLock) {
            streams.values.toList().also { streams.clear() }
        }
        active.forEach { it.markRemoteClosed() }
        runCatching { pipe.close() }
        sendEnc.fill(0); sendMac.fill(0); recvEnc.fill(0); recvMac.fill(0)
    }
}

internal class AndroidTunnelStream(
    private val owner: AndroidTunnelSession,
    val streamId: Int
) : Closeable {
    private val eofMarker = ByteArray(0)
    private val incoming = LinkedBlockingQueue<ByteArray>()
    @Volatile private var remoteClosed = false
    @Volatile private var localClosed = false
    val isOpen: Boolean get() = !remoteClosed && !localClosed && owner.connected

    internal fun deliver(chunk: ByteArray) {
        if (chunk.isEmpty() || remoteClosed || localClosed) return
        incoming.put(chunk)
    }

    internal fun markRemoteClosed() {
        if (!remoteClosed) {
            remoteClosed = true
            incoming.offer(eofMarker)
        }
    }

    val inputStream: InputStream = object : InputStream() {
        private var current: ByteArray? = null
        private var pos = 0

        override fun read(): Int {
            val b = ByteArray(1)
            val n = read(b, 0, 1)
            return if (n <= 0) -1 else (b[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (current == null || pos >= current!!.size) {
                val next = try { incoming.take() } catch (_: InterruptedException) { return -1 }
                if (next === eofMarker) {
                    incoming.offer(eofMarker)
                    return -1
                }
                current = next
                pos = 0
            }
            val buf = current!!
            val take = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, take)
            pos += take
            return take
        }
    }

    val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (localClosed) throw IOException("Stream closed")
            var p = off
            var left = len
            while (left > 0) {
                val chunk = minOf(left, 32768)
                owner.sendInner(TunnelCrypto.INNER_DATA, streamId, b, p, chunk)
                p += chunk
                left -= chunk
            }
        }
    }

    override fun close() {
        if (!localClosed) {
            localClosed = true
            markRemoteClosed()
            owner.closeStream(streamId)
        }
    }
}
