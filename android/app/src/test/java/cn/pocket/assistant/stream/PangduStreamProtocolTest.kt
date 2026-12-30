package cn.pocket.assistant.stream

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.GeneralSecurityException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class PangduStreamProtocolTest {

    // =========================================================================
    // 1. PDS1 20-Byte Big-Endian Frame Envelope Serialization & Validation
    // =========================================================================

    @Test
    fun frameEnvelope_exact20ByteBigEndianHeaderAndRoundtrip() {
        val payload = "hello-pds1".toByteArray(Charsets.UTF_8)
        val ts = 0x0102030405060708L
        val frame = Pds1Frame(
            type = PangduStreamProtocol.FRAME_VIDEO_H264,
            flags = PangduStreamProtocol.FLAG_VIDEO_KEYFRAME,
            timestampUs = ts,
            payload = payload
        )

        val encoded = Pds1FrameCodec.encode(frame)
        assertEquals(20 + payload.size, encoded.size)
        // Magic 'PDS1'
        assertEquals('P'.code.toByte(), encoded[0])
        assertEquals('D'.code.toByte(), encoded[1])
        assertEquals('S'.code.toByte(), encoded[2])
        assertEquals('1'.code.toByte(), encoded[3])
        // Type & Flags & Reserved
        assertEquals(0x10.toByte(), encoded[4])
        assertEquals(0x01.toByte(), encoded[5])
        assertEquals(0x00.toByte(), encoded[6])
        assertEquals(0x00.toByte(), encoded[7])
        // PayloadLength (4B Big-Endian = 10)
        assertEquals(0x00.toByte(), encoded[8])
        assertEquals(0x00.toByte(), encoded[9])
        assertEquals(0x00.toByte(), encoded[10])
        assertEquals(10.toByte(), encoded[11])
        // TimestampUs (8B Big-Endian)
        for (i in 0 until 8) {
            assertEquals((i + 1).toByte(), encoded[12 + i])
        }

        val decoded = Pds1FrameCodec.decode(encoded)
        assertEquals(frame, decoded)
        assertTrue(decoded.isKeyframe)
    }

    @Test
    fun frameStream_multipleFramesAndCleanEof() {
        val frames = listOf(
            Pds1Frame(PangduStreamProtocol.FRAME_HELLO, 0, 100L, "{\"v\":1}".toByteArray()),
            Pds1Frame(PangduStreamProtocol.FRAME_PING, 0, 200L, ByteArray(8)),
            Pds1Frame(PangduStreamProtocol.FRAME_CONTROL_CMD, 0, 300L, ByteArray(0))
        )
        val out = ByteArrayOutputStream()
        frames.forEach { Pds1FrameCodec.writeFrame(out, it) }

        val input = ByteArrayInputStream(out.toByteArray())
        for (expected in frames) {
            assertEquals(expected, Pds1FrameCodec.readFrame(input))
        }
        // Clean EOF at frame boundary returns null
        assertNull(Pds1FrameCodec.readFrame(input))
    }

    @Test
    fun frameCodec_rejectsBadMagicOversizedAndTruncated() {
        // Bad magic
        val badMagic = ByteArray(20).apply { this[0] = 'X'.code.toByte() }
        assertThrows(IOException::class.java) {
            Pds1FrameCodec.readFrame(ByteArrayInputStream(badMagic))
        }

        // Payload length = 8 MiB + 1 (8,388,609) -> rejected
        val tooLarge = Pds1FrameCodec.buildHeader(PangduStreamProtocol.FRAME_VIDEO_H264, 0, 0, 0L)
        Pds1FrameCodec.writeUInt32BE(tooLarge, 8, PangduStreamProtocol.MAX_PAYLOAD_BYTES + 1)
        assertThrows(IOException::class.java) {
            Pds1FrameCodec.readFrame(ByteArrayInputStream(tooLarge))
        }

        // High-bit uint32 (0x80000000) -> rejected as oversized, not misread as negative
        val highBit = Pds1FrameCodec.buildHeader(PangduStreamProtocol.FRAME_VIDEO_H264, 0, 0, 0L)
        highBit[8] = 0x80.toByte()
        assertThrows(IOException::class.java) {
            Pds1FrameCodec.readFrame(ByteArrayInputStream(highBit))
        }

        // Truncated header mid-frame -> EOFException
        assertThrows(EOFException::class.java) {
            Pds1FrameCodec.readFrame(ByteArrayInputStream(byteArrayOf(0x50, 0x44, 0x53)))
        }

        // Truncated payload -> EOFException
        val hdr10 = Pds1FrameCodec.buildHeader(PangduStreamProtocol.FRAME_AUTH, 0, 10, 0L) + ByteArray(4)
        assertThrows(EOFException::class.java) {
            Pds1FrameCodec.readFrame(ByteArrayInputStream(hdr10))
        }
    }

    // =========================================================================
    // 2. Canonical RFC 7748 + PDS1 Golden Crypto Vector (Cross-Language Parity)
    // =========================================================================

    @Test
    fun cryptoGoldenVector_matchesRfc7748AndProtocolSpecBitForBit() {
        val clientPrivRaw = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val hostPrivRaw = hexToBytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val challenge = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val deviceCode = "508769757"
        val password = "PangduAudit!2026"

        val clientKp = Pds1CryptoSession.keyPairFromPrivateBytes(clientPrivRaw)
        val hostKp = Pds1CryptoSession.keyPairFromPrivateBytes(hostPrivRaw)

        assertEquals(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
            bytesToHex(clientKp.publicKeyRaw)
        )
        assertEquals(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f",
            bytesToHex(hostKp.publicKeyRaw)
        )

        val clientShared = Pds1CryptoSession.computeSharedSecret(clientKp.privateKey, hostKp.publicKeyRaw)
        val hostShared = Pds1CryptoSession.computeSharedSecret(hostKp.privateKey, clientKp.publicKeyRaw)
        assertArrayEquals(clientShared, hostShared)
        assertEquals(
            "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
            bytesToHex(clientShared)
        )

        val derived = Pds1CryptoSession.deriveKeys(clientShared, clientKp.publicKeyRaw, hostKp.publicKeyRaw, challenge)
        assertEquals(
            "e569fdd015a594735c22c30cbb039119b8f1cf6efb5f2868bc4bfb1ef1c88492",
            bytesToHex(derived.salt)
        )
        assertEquals(
            "3f1bb5c8fdd9b206a3bb5e82d419fb8499e9300966e1597d47a8ac5cbb811088",
            bytesToHex(derived.c2hKey)
        )
        assertEquals(
            "d74fc195b03405d56025c6adf6c5a7843f2909fd1c4d6db6004727816e5e0e94",
            bytesToHex(derived.h2cKey)
        )

        val proof = Pds1CryptoSession.computeAuthProof(password, challenge, deviceCode)
        assertEquals(
            "cfa2fbec301df15879af6331c2505730ef5903bbac907292ae741b222f23cac1",
            proof
        )
        assertTrue(Pds1CryptoSession.verifyAuthProof(password, challenge, deviceCode, proof))
        assertFalse(Pds1CryptoSession.verifyAuthProof("WrongPassword", challenge, deviceCode, proof))

        // Encrypt inner PING frame with seq=0, ts=123456789, payload=uint64_be(987654321)
        val pingPayload = ByteArray(8)
        Pds1FrameCodec.writeInt64BE(pingPayload, 0, 987654321L)
        val innerPing = Pds1Frame(
            type = PangduStreamProtocol.FRAME_PING,
            flags = 0,
            timestampUs = 123456789L,
            payload = pingPayload
        )

        Pds1CryptoSession.createClient(clientKp, hostKp.publicKeyRaw, challenge).use { clientSess ->
            Pds1CryptoSession.createHost(hostKp, clientKp.publicKeyRaw, challenge).use { hostSess ->
                val outer = clientSess.encryptFrame(innerPing)
                val outerHeader = Pds1FrameCodec.buildHeader(
                    outer.type, outer.flags, outer.payload.size, outer.timestampUs
                )
                assertEquals("50445331030000000000003800000000075bcd15", bytesToHex(outerHeader))
                assertEquals("433248000000000000000000", bytesToHex(outer.payload.copyOfRange(0, 12)))
                assertEquals(
                    "2cbdb919980512c08940f2ea6924b5d4c8df99e4ceca897a7fe7ef2d28aa8c2584486dcb11ad861277f647eb",
                    bytesToHex(outer.payload.copyOfRange(12, outer.payload.size))
                )

                val decrypted = hostSess.decryptFrame(outer, outerHeader)
                assertEquals(innerPing, decrypted)
            }
        }
    }

    @Test
    fun cryptoSession_bidirectionalRoundtripTamperAndReplayDetection() {
        val clientKp = Pds1CryptoSession.generateKeyPair()
        val hostKp = Pds1CryptoSession.generateKeyPair()
        val challenge = Pds1CryptoSession.randomChallengeHex()

        Pds1CryptoSession.createClient(clientKp, hostKp.publicKeyRaw, challenge).use { client ->
            Pds1CryptoSession.createHost(hostKp, clientKp.publicKeyRaw, challenge).use { host ->
                // Bidirectional sequential exchange
                val c2h0 = Pds1Messages.unicodeText("你好 PangduStream", timestampUs = 1001L)
                val c2h1 = Pds1Messages.setQuality(QualityPreset.ORIGINAL, timestampUs = 2002L)
                val enc0 = client.encryptFrame(c2h0)
                val enc1 = client.encryptFrame(c2h1)

                assertEquals(c2h0, host.decryptFrame(enc0))
                assertEquals(c2h1, host.decryptFrame(enc1))

                val h2c0 = Pds1Frame(
                    PangduStreamProtocol.FRAME_VIDEO_H264,
                    PangduStreamProtocol.FLAG_VIDEO_KEYFRAME,
                    3003L,
                    byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1E)
                )
                val encH0 = host.encryptFrame(h2c0)
                assertEquals(h2c0, client.decryptFrame(encH0))

                // Replay detection (re-delivering enc0 after enc1)
                assertThrows(GeneralSecurityException::class.java) {
                    host.decryptFrame(enc0)
                }

                // Ciphertext tamper detection
                val c2h2 = Pds1Messages.requestIdr(timestampUs = 4004L)
                val enc2 = client.encryptFrame(c2h2)
                val tamperedCipher = enc2.copy(payload = enc2.payload.copyOf().also { it[15] = (it[15].toInt() xor 0x01).toByte() })
                assertThrows(GeneralSecurityException::class.java) {
                    host.decryptFrame(tamperedCipher)
                }

                // Outer header AAD tamper detection (flipping timestamp bit without touching ciphertext)
                val tamperedAad = enc2.copy(timestampUs = enc2.timestampUs + 1L)
                assertThrows(GeneralSecurityException::class.java) {
                    host.decryptFrame(tamperedAad)
                }

                // Original untampered enc2 MUST STILL SUCCEED because failed decrypts do not advance replay watermark!
                assertEquals(c2h2, host.decryptFrame(enc2))

                // Direction prefix spoofing (feeding C2H frame back to client expecting H2C)
                val c2h3 = Pds1Messages.clipboardGet(timestampUs = 5005L)
                val enc3 = client.encryptFrame(c2h3)
                assertThrows(GeneralSecurityException::class.java) {
                    client.decryptFrame(enc3)
                }
            }
        }
    }

    @Test
    fun cryptoSession_rejectsAllZeroLowOrderPublicKeyAndHandlesEmptyPasswordHmac() {
        val kp = Pds1CryptoSession.generateKeyPair()
        assertThrows(GeneralSecurityException::class.java) {
            Pds1CryptoSession.computeSharedSecret(kp.privateKey, ByteArray(32))
        }
        val emptyProof = Pds1CryptoSession.computeAuthProof("", "abc", "508769757")
        assertEquals(64, emptyProof.length)
        assertTrue(Pds1CryptoSession.verifyAuthProof("", "abc", "508769757", emptyProof))
    }

    // =========================================================================
    // 3. IMA-ADPCM Decoder (Mono, Stereo, WAV-Stereo & Raw PCM16LE Fallback)
    // =========================================================================

    @Test
    fun imaAdpcm_mono256SampleBlockRoundtripAndPadFlag() {
        val samples = ShortArray(256) { i ->
            (sin(2.0 * PI * i / 32.0) * 14000.0).roundToInt().toShort()
        }
        val packet = ImaAdpcmDecoder.encodeMonoPacket(48000, samples)
        // 4B audio hdr + 4B mono block hdr + ceil(255/2)=128B nibbles = 136 bytes
        assertEquals(4 + 4 + 128, packet.size)
        // Verify padFlag = 1 in byte 7 for odd remaining count (255)
        assertEquals(1, packet[7].toInt() and 0x01)

        val decoded = ImaAdpcmDecoder.decodePacket(packet)
        assertNotNull(decoded)
        assertEquals(48000, decoded!!.sampleRate)
        assertEquals(1, decoded.channels)
        assertEquals(256, decoded.pcm16.size)
        assertEquals(samples[0], decoded.pcm16[0])

        // After initial cold-start step-size ramp (first ~12 samples from stepIndex=0),
        // steady-state IMA-ADPCM tracking is tight across the rest of the 256-sample block.
        var steadyMaxErr = 0
        var totalSteadyErr = 0L
        for (i in 16 until samples.size) {
            val err = abs(samples[i].toInt() - decoded.pcm16[i].toInt())
            steadyMaxErr = maxOf(steadyMaxErr, err)
            totalSteadyErr += err
        }
        val avgSteadyErr = totalSteadyErr.toDouble() / (samples.size - 16)
        assertTrue("Mono IMA-ADPCM steady-state max error should be < 1500, got $steadyMaxErr", steadyMaxErr < 1500)
        assertTrue("Mono IMA-ADPCM steady-state avg error should be < 450, got $avgSteadyErr", avgSteadyErr < 450.0)
    }

    @Test
    fun imaAdpcm_stereo256FrameBlockRoundtrip() {
        val frames = 256
        val interleaved = ShortArray(frames * 2)
        for (i in 0 until frames) {
            interleaved[i * 2] = (sin(2.0 * PI * i / 24.0) * 12000.0).roundToInt().toShort()
            interleaved[i * 2 + 1] = (sin(2.0 * PI * i / 48.0) * 16000.0).roundToInt().toShort()
        }
        val packet = ImaAdpcmDecoder.encodeStereoPacket(48000, interleaved)
        // 4B audio hdr + 8B stereo hdr + 255B interleaved nibbles = 267 bytes
        assertEquals(4 + 8 + 255, packet.size)

        val decoded = ImaAdpcmDecoder.decodePacket(packet)
        assertNotNull(decoded)
        assertEquals(48000, decoded!!.sampleRate)
        assertEquals(2, decoded.channels)
        assertEquals(frames * 2, decoded.pcm16.size)
        assertEquals(interleaved[0], decoded.pcm16[0])
        assertEquals(interleaved[1], decoded.pcm16[1])

        var totalAbsErr = 0L
        for (i in interleaved.indices) {
            totalAbsErr += abs(interleaved[i].toInt() - decoded.pcm16[i].toInt())
        }
        val avgErr = totalAbsErr.toDouble() / interleaved.size
        assertTrue("Stereo IMA-ADPCM avg error should be low, got $avgErr", avgErr < 500.0)
    }

    @Test
    fun imaAdpcm_rawPcm16LeFallbackExactAndMalformedSafe() {
        val pcm = shortArrayOf(0, 1234, -5678, 32767, -32768, 42)
        val packet = ImaAdpcmDecoder.encodeRawPcm16Packet(44100, 2, pcm)
        val decoded = ImaAdpcmDecoder.decodePacket(packet)
        assertNotNull(decoded)
        assertEquals(44100, decoded!!.sampleRate)
        assertEquals(2, decoded.channels)
        assertArrayEquals(pcm, decoded.pcm16)

        // Malformed / too short packets return null cleanly
        assertNull(ImaAdpcmDecoder.decodePacket(ByteArray(2)))
        assertNull(ImaAdpcmDecoder.decodePacket(byteArrayOf(0xBB.toByte(), 0x80.toByte(), 0x05, 0x00)))
    }

    // =========================================================================
    // 4. Input, Control, Handshake & Ping/Pong Schemas (PROTOCOL.md Verbatim)
    // =========================================================================

    @Test
    fun inputAndControlBuilders_matchProtocolMdSchemasVerbatim() {
        val mm = JSONObject(String(Pds1Messages.mouseMoveAbs(0.5234, 0.4120).payload, Charsets.UTF_8))
        assertEquals("mm", mm.getString("t"))
        assertEquals(0.5234, mm.getDouble("x"), 1e-6)
        assertEquals(0.4120, mm.getDouble("y"), 1e-6)

        val mr = JSONObject(String(Pds1Messages.mouseMoveRel(12, -8).payload, Charsets.UTF_8))
        assertEquals("mr", mr.getString("t"))
        assertEquals(12, mr.getInt("dx"))
        assertEquals(-8, mr.getInt("dy"))

        val mb = JSONObject(String(Pds1Messages.mouseButton("right", true, 0.52, 0.41).payload, Charsets.UTF_8))
        assertEquals("mb", mb.getString("t"))
        assertEquals("right", mb.getString("b"))
        assertTrue(mb.getBoolean("d"))
        assertEquals(0.52, mb.getDouble("x"), 1e-6)
        assertEquals(0.41, mb.getDouble("y"), 1e-6)

        val mw = JSONObject(String(Pds1Messages.mouseWheel(0, -120).payload, Charsets.UTF_8))
        assertEquals("mw", mw.getString("t"))
        assertEquals(0, mw.getInt("dx"))
        assertEquals(-120, mw.getInt("dy"))

        val vk = JSONObject(String(Pds1Messages.virtualKey("VK_RETURN", true, ctrl = true, shift = true).payload, Charsets.UTF_8))
        assertEquals("vk", vk.getString("t"))
        assertEquals("VK_RETURN", vk.getString("code"))
        assertTrue(vk.getBoolean("d"))
        assertTrue(vk.getBoolean("ctrl"))
        assertFalse(vk.getBoolean("alt"))
        assertTrue(vk.getBoolean("shift"))
        assertFalse(vk.getBoolean("win"))

        val txt = JSONObject(String(Pds1Messages.unicodeText("你好世界").payload, Charsets.UTF_8))
        assertEquals("txt", txt.getString("t"))
        assertEquals("你好世界", txt.getString("s"))

        val q = JSONObject(String(Pds1Messages.setQuality(QualityPreset.ULTRA_SMOOTH).payload, Charsets.UTF_8))
        assertEquals("set_quality", q.getString("cmd"))
        assertEquals("ultra_smooth", q.getString("preset"))

        assertEquals("request_idr", JSONObject(String(Pds1Messages.requestIdr().payload)).getString("cmd"))
        assertEquals("list_monitors", JSONObject(String(Pds1Messages.listMonitors().payload)).getString("cmd"))

        val selMon = JSONObject(String(Pds1Messages.selectMonitor(1).payload))
        assertEquals("select_monitor", selMon.getString("cmd"))
        assertEquals(1, selMon.getInt("index"))

        val mute = JSONObject(String(Pds1Messages.audioMute(true).payload))
        assertEquals("audio_mute", mute.getString("cmd"))
        assertTrue(mute.getBoolean("muted"))

        assertEquals("clipboard_get", JSONObject(String(Pds1Messages.clipboardGet().payload)).getString("cmd"))
        val clipSet = JSONObject(String(Pds1Messages.clipboardSet("复制到电脑").payload, Charsets.UTF_8))
        assertEquals("clipboard_set", clipSet.getString("cmd"))
        assertEquals("复制到电脑", clipSet.getString("text"))

        // CONTROL_EVENT parsing
        val evMeta = StreamControlEvent.parse(
            """{"ev":"video_meta","w":1920,"h":1080,"monitor":0,"encoder":"hw-h264","preset":"balanced"}""".toByteArray()
        ) as StreamControlEvent.VideoMeta
        assertEquals(1920, evMeta.width)
        assertEquals(1080, evMeta.height)
        assertEquals("hw-h264", evMeta.encoder)

        val evClip = StreamControlEvent.parse(
            """{"ev":"clipboard_data","text":"剪贴板测试"}""".toByteArray(Charsets.UTF_8)
        ) as StreamControlEvent.ClipboardData
        assertEquals("剪贴板测试", evClip.text)

        // PING / PONG binary roundtrip
        val pingFrame = PongPayload.encodePing(1234567890L)
        assertEquals(1234567890L, PongPayload.decodePing(pingFrame.payload))
        val pongFrame = PongPayload.encodePong(1234567890L, 598, 4120)
        val pong = PongPayload.decodePong(pongFrame.payload)
        assertEquals(1234567890L, pong.sendTimeUs)
        assertEquals(59.8, pong.hostFps, 1e-6)
        assertEquals(4120, pong.hostBitrateKbps)
    }

    // =========================================================================
    // 5. Annex-B H.264 NAL Splitter & SPS Dimension Parser
    // =========================================================================

    @Test
    fun annexBParser_splitsNalsAndParses1080pSpsDimensions() {
        // Real H.264 Baseline Profile 1920x1080 SPS (120x68 MBs with frame_crop_bottom_offset=4 -> 1080)
        val sps1080p = hexToBytes("6742c028d900780227e5c044000003000400000300f03c60c658")
        val pps = hexToBytes("68ce3880")
        val idr = hexToBytes("6588840011223344")

        val annexB = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 1)); write(sps1080p)
            write(byteArrayOf(0, 0, 1)); write(pps)
            write(byteArrayOf(0, 0, 0, 1)); write(idr)
        }.toByteArray()

        val nals = AnnexBParser.splitNalUnits(annexB)
        assertEquals(3, nals.size)
        assertEquals(AnnexBParser.NAL_SPS, nals[0].type)
        assertEquals(AnnexBParser.NAL_PPS, nals[1].type)
        assertEquals(AnnexBParser.NAL_IDR, nals[2].type)
        assertTrue(AnnexBParser.containsIdr(annexB))

        val cfg = AnnexBParser.extractConfig(annexB)
        assertNotNull(cfg)
        assertEquals(1920, cfg!!.width)
        assertEquals(1080, cfg.height)
        assertEquals(4 + sps1080p.size, cfg.spsWithStartCode.size)
        assertEquals(4 + pps.size, cfg.ppsWithStartCode.size)
    }

    // =========================================================================
    // 6. Network Route Classification & End-to-End Loopback Transport Tests
    // =========================================================================

    @Test
    fun networkUtils_classifiesLanMeshProxyFakeAndInitialPresets() {
        assertTrue(StreamNetworkUtils.isDirectLanIpv4("192.168.1.50"))
        assertTrue(StreamNetworkUtils.isDirectLanIpv4("10.0.0.8"))
        assertFalse(StreamNetworkUtils.isDirectLanIpv4("127.0.0.1", allowLoopback = false))
        assertTrue(StreamNetworkUtils.isDirectLanIpv4("127.0.0.1", allowLoopback = true))
        assertFalse(StreamNetworkUtils.isDirectLanIpv4("198.18.0.12"))
        assertTrue(StreamNetworkUtils.isProxyFakeIpv4("198.18.0.12"))
        assertTrue(StreamNetworkUtils.isCgnatMeshIpv4("100.64.12.34"))
        assertTrue(StreamNetworkUtils.isCgnatMeshIpv4("100.127.255.1"))
        assertFalse(StreamNetworkUtils.isCgnatMeshIpv4("100.128.0.1"))

        assertEquals(QualityPreset.BALANCED, StreamNetworkUtils.initialPresetForRoute(StreamRoute.LAN))
        assertEquals(QualityPreset.BALANCED, StreamNetworkUtils.initialPresetForRoute(StreamRoute.MESH))
        assertEquals(QualityPreset.ULTRA_SMOOTH, StreamNetworkUtils.initialPresetForRoute(StreamRoute.RELAY))
    }

    @Test
    fun transport_directLoopbackHandshakeEncryptedMediaAndInputEndToEnd() {
        val password = "UnitTestPassword#2026"
        val deviceCode = "508769757"
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val receivedInputOnHost = AtomicReference<String?>(null)
        val hostGotInputLatch = CountDownLatch(1)

        val hostThread = Thread {
            server.use { ss ->
                ss.accept().use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    val clientHelloFrame = Pds1FrameCodec.readFrame(input)!!
                    val clientHelloJson = JSONObject(String(clientHelloFrame.payload, Charsets.UTF_8))
                    assertEquals("balanced", clientHelloJson.getString("initialPreset"))
                    val clientPubRaw = Base64.getDecoder().decode(clientHelloJson.getString("clientPub"))

                    val hostKp = Pds1CryptoSession.generateKeyPair()
                    val challenge = Pds1CryptoSession.randomChallengeHex()
                    val hostHelloJson = JSONObject()
                        .put("v", 1)
                        .put("hostPub", hostKp.publicKeyBase64)
                        .put("hostName", "WIN-TEST-PC")
                        .put("deviceCode", deviceCode)
                        .put("challenge", challenge)
                        .put("monitors", JSONArray().put(StreamMonitorInfo(0, "DISPLAY1", 0, 0, 1920, 1080, true).toJson()))
                    Pds1FrameCodec.writeFrame(
                        output,
                        Pds1Frame(PangduStreamProtocol.FRAME_HELLO, 0, 1L, hostHelloJson.toString().toByteArray())
                    )

                    Pds1CryptoSession.createHost(hostKp, clientPubRaw, challenge).use { hostCrypto ->
                        val authRaw = Pds1FrameCodec.readRawFrame(input)!!
                        val authInner = hostCrypto.decryptRawFrame(authRaw)
                        val authJson = JSONObject(String(authInner.payload, Charsets.UTF_8))
                        val ok = Pds1CryptoSession.verifyAuthProof(password, challenge, deviceCode, authJson.getString("proof"))
                        val authRespJson = JSONObject()
                            .put("ok", ok)
                            .put("route", "lan")
                            .put("width", 1920)
                            .put("height", 1080)
                            .put("fps", 60)
                        Pds1FrameCodec.writeFrame(
                            output,
                            hostCrypto.encryptFrame(Pds1Frame(PangduStreamProtocol.FRAME_AUTH, 0, 2L, authRespJson.toString().toByteArray()))
                        )
                        if (!ok) return@use

                        // Push one H.264 keyframe + one audio packet + one clipboard_data event
                        val sampleVideo = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33)
                        Pds1FrameCodec.writeFrame(
                            output,
                            hostCrypto.encryptFrame(
                                Pds1Frame(PangduStreamProtocol.FRAME_VIDEO_H264, PangduStreamProtocol.FLAG_VIDEO_KEYFRAME, 100L, sampleVideo)
                            )
                        )
                        val sampleAudio = ImaAdpcmDecoder.encodeRawPcm16Packet(48000, 2, shortArrayOf(100, -100, 200, -200))
                        Pds1FrameCodec.writeFrame(
                            output,
                            hostCrypto.encryptFrame(Pds1Frame(PangduStreamProtocol.FRAME_AUDIO_ADPCM, 0, 101L, sampleAudio))
                        )
                        val clipEv = """{"ev":"clipboard_data","text":"PC端文本"}""".toByteArray(Charsets.UTF_8)
                        Pds1FrameCodec.writeFrame(
                            output,
                            hostCrypto.encryptFrame(Pds1Frame(PangduStreamProtocol.FRAME_CONTROL_EVENT, 0, 102L, clipEv))
                        )

                        // Wait for client PING and Unicode input event
                        while (true) {
                            val nextRaw = Pds1FrameCodec.readRawFrame(input) ?: break
                            val inner = hostCrypto.decryptRawFrame(nextRaw)
                            when (inner.type) {
                                PangduStreamProtocol.FRAME_PING -> {
                                    val ts = PongPayload.decodePing(inner.payload)
                                    Pds1FrameCodec.writeFrame(output, hostCrypto.encryptFrame(PongPayload.encodePong(ts, 600, 4000)))
                                }
                                PangduStreamProtocol.FRAME_INPUT_EVENT -> {
                                    receivedInputOnHost.set(String(inner.payload, Charsets.UTF_8))
                                    hostGotInputLatch.countDown()
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val connectedLatch = CountDownLatch(1)
        val videoLatch = CountDownLatch(1)
        val audioLatch = CountDownLatch(1)
        val clipRef = AtomicReference<String?>(null)
        val clipLatch = CountDownLatch(1)

        val transport = PangduStreamTransport(object : PangduStreamListener {
            override fun onVideoFrame(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
                if (isKeyframe && annexB.size == 8) videoLatch.countDown()
            }

            override fun onAudioPacket(payload: ByteArray, timestampUs: Long) {
                val decoded = ImaAdpcmDecoder.decodePacket(payload)
                if (decoded != null && decoded.pcm16.size == 4) audioLatch.countDown()
            }

            override fun onControlEvent(event: StreamControlEvent) {
                if (event is StreamControlEvent.ClipboardData) {
                    clipRef.set(event.text)
                    clipLatch.countDown()
                }
            }

            override fun onStateChanged(state: StreamConnectionState) {
                if (state is StreamConnectionState.Connected) connectedLatch.countDown()
            }
        })

        try {
            transport.connect(
                StreamConnectConfig(
                    deviceCode = deviceCode,
                    password = password,
                    targetLanIp = "127.0.0.1",
                    streamPort = server.localPort,
                    allowLoopback = true,
                    pingIntervalMs = 400L
                )
            )
            assertTrue("Client should connect within 5s", connectedLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Client should receive encrypted H.264 keyframe", videoLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Client should receive encrypted AUDIO_ADPCM", audioLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Client should receive clipboard_data", clipLatch.await(5, TimeUnit.SECONDS))
            assertEquals("PC端文本", clipRef.get())

            transport.sendUnicodeText("你好主机")
            assertTrue("Host should receive decrypted Unicode input", hostGotInputLatch.await(5, TimeUnit.SECONDS))
            val inputJson = JSONObject(receivedInputOnHost.get()!!)
            assertEquals("txt", inputJson.getString("t"))
            assertEquals("你好主机", inputJson.getString("s"))
        } finally {
            transport.close()
            hostThread.join(2_000L)
        }
    }

    @Test
    fun transport_signalingAndBlindRelaySelectsUltraSmoothPresetAndRejectsWrongPassword() {
        val signalServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val relayServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val expectedToken = "relay-token-abcdef0123456789"
        val observedPreset = AtomicReference<String?>(null)

        val signalThread = Thread {
            signalServer.use { ss ->
                ss.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    val req = JSONObject(reader.readLine())
                    assertEquals("dial_peer", req.getString("type"))
                    assertEquals("508769757", req.getString("deviceCode"))
                    val resp = JSONObject()
                        .put("type", "dial_resp")
                        .put("ok", true)
                        .put("relayToken", expectedToken)
                        .put("relayAddr", "127.0.0.1:${relayServer.localPort}")
                        .put("relayPort", relayServer.localPort)
                    sock.getOutputStream().write((resp.toString() + "\n").toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        val relayHostThread = Thread {
            relayServer.use { rs ->
                rs.accept().use { sock ->
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    // Read relay JSON hello line first (byte-by-byte until '\n' so buffered PDS1 frames aren't consumed)
                    val lineBuf = ByteArrayOutputStream()
                    while (true) {
                        val b = input.read()
                        if (b < 0 || b == '\n'.code) break
                        lineBuf.write(b)
                    }
                    val relayHello = JSONObject(lineBuf.toString("UTF-8"))
                    assertEquals(expectedToken, relayHello.getString("token"))

                    val clientHelloFrame = Pds1FrameCodec.readFrame(input)!!
                    val clientHello = JSONObject(String(clientHelloFrame.payload, Charsets.UTF_8))
                    observedPreset.set(clientHello.getString("initialPreset"))
                    val clientPubRaw = Base64.getDecoder().decode(clientHello.getString("clientPub"))

                    val hostKp = Pds1CryptoSession.generateKeyPair()
                    val challenge = Pds1CryptoSession.randomChallengeHex()
                    val hostHello = JSONObject()
                        .put("v", 1)
                        .put("hostPub", hostKp.publicKeyBase64)
                        .put("hostName", "RELAY-PC")
                        .put("deviceCode", "508769757")
                        .put("challenge", challenge)
                    Pds1FrameCodec.writeFrame(
                        output,
                        Pds1Frame(PangduStreamProtocol.FRAME_HELLO, 0, 1L, hostHello.toString().toByteArray())
                    )

                    Pds1CryptoSession.createHost(hostKp, clientPubRaw, challenge).use { hostCrypto ->
                        val authRaw = Pds1FrameCodec.readRawFrame(input)!!
                        hostCrypto.decryptRawFrame(authRaw)
                        val reject = JSONObject()
                            .put("ok", false)
                            .put("code", "wrong_password")
                            .put("message", "连接密码不正确")
                        Pds1FrameCodec.writeFrame(
                            output,
                            hostCrypto.encryptFrame(Pds1Frame(PangduStreamProtocol.FRAME_AUTH, 0, 2L, reject.toString().toByteArray()))
                        )
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val authFailLatch = CountDownLatch(1)
        val failCode = AtomicReference<String?>(null)
        val transport = PangduStreamTransport(object : PangduStreamListener {
            override fun onVideoFrame(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) = Unit
            override fun onAudioPacket(payload: ByteArray, timestampUs: Long) = Unit
            override fun onControlEvent(event: StreamControlEvent) = Unit
            override fun onStateChanged(state: StreamConnectionState) {
                if (state is StreamConnectionState.AuthFailed) {
                    failCode.set(state.code)
                    authFailLatch.countDown()
                }
            }
        })

        try {
            transport.connect(
                StreamConnectConfig(
                    deviceCode = "508769757",
                    password = "WrongPassword",
                    signalServer = "127.0.0.1:${signalServer.localPort}",
                    forceRelay = true
                )
            )
            assertTrue("Should receive AuthFailed over relay", authFailLatch.await(5, TimeUnit.SECONDS))
            assertEquals("wrong_password", failCode.get())
            assertEquals("ultra_smooth", observedPreset.get())
        } finally {
            transport.close()
            signalThread.join(2_000L)
            relayHostThread.join(2_000L)
        }
    }

    @Test
    fun streamViewportMathZeroPixelDriftAcrossZoomLevels() {
        val zooms = listOf(0.60f, 0.80f, 1.0f, 2.11f, 4.0f)
        for (fill in listOf(true, false)) {
            for (z in zooms) {
                val cw = 2400
                val ch = 1080
                val geom = StreamViewportMath.computeGeometry(
                    containerW = cw,
                    containerH = ch,
                    videoW = 1920,
                    videoH = 1080,
                    zoomFactor = z,
                    panX = if (z > 1f) -180f else 0f,
                    panY = if (z > 1f) 140f else 0f,
                    fillScreen = fill
                )
                val expectedBaseW = if (fill) 2400 else 1920
                assertEquals(expectedBaseW, geom.baseWidth)
                assertEquals(1080, geom.baseHeight)
                assertEquals(expectedBaseW * z, geom.width, 0.5f)
                assertEquals(1080f * z, geom.height, 0.5f)

                // Verify GPU TextureView Matrix forward-transform == exact inverse of screenToNormalized!
                val m = StreamViewportMath.computeTextureTransformParams(cw, ch, geom)
                val targets = listOf(0.0 to 0.0, 0.5 to 0.5, 0.97 to 0.03, 0.05 to 0.95, 1.0 to 1.0)
                for ((u, v) in targets) {
                    // Forward GPU TextureView vertex mapping: (u*cw, v*ch) -> (m[0]*u*cw + m[2], m[1]*v*ch + m[3])
                    val renderedSx = m[0] * (u * cw).toFloat() + m[2]
                    val renderedSy = m[1] * (v * ch).toFloat() + m[3]
                    val mapped = StreamViewportMath.screenToNormalized(geom, renderedSx, renderedSy)
                    assertNotNull("fill=$fill zoom=$z point=($u,$v) must map cleanly", mapped)
                    assertEquals(u, mapped!!.first, 0.0005)
                    assertEquals(v, mapped.second, 0.0005)
                }
            }
        }
    }

    @Test
    fun stunClientRfc5389XorMappedRoundTrip() {
        val (req, txId) = StunClient.newBindingRequest()
        assertEquals(20, req.size)
        val ip = java.net.InetAddress.getByName("198.51.100.171")
        val resp = StunClient.buildBindingResponse(txId, ip, 40565)
        val parsed = StunClient.parseBindingResponse(resp, resp.size)
        assertNotNull("STUN response must parse", parsed)
        assertArrayEquals(txId, parsed!!.txId)
        assertEquals("198.51.100.171", parsed.host)
        assertEquals(40565, parsed.port)
        assertEquals("198.51.100.171:40565", parsed.addressString)
    }

    @Test
    fun pdu1UdpTunnelLoopbackStreamAndStrayPunchImmunity() {
        val s1 = java.net.DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1"))
        val s2 = java.net.DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1"))
        val a1 = java.net.InetSocketAddress("127.0.0.1", s1.localPort)
        val a2 = java.net.InetSocketAddress("127.0.0.1", s2.localPort)
        val t1 = Pds1UdpTunnel(s1, a2)
        val t2 = Pds1UdpTunnel(s2, a1)
        try {
            // Inject stray trailing PDSP1 punch packets — must be silently ignored by PDU1 receiver.
            val stray = "PDSP1|deadbeef".toByteArray(Charsets.UTF_8)
            s1.send(java.net.DatagramPacket(stray, stray.size, a2))

            val payload = ByteArray(256 * 1024 + 321) { i -> ((i * 73 + 19) and 0xFF).toByte() }
            val writerErr = AtomicReference<Throwable?>(null)
            val writer = Thread {
                try {
                    t1.outputStream.write(payload)
                    t1.outputStream.flush()
                } catch (e: Throwable) {
                    writerErr.set(e)
                }
            }.apply { start() }

            t2.setSoTimeout(8_000)
            val got = ByteArray(payload.size)
            var off = 0
            while (off < got.size) {
                val n = t2.inputStream.read(got, off, got.size - off)
                assertTrue("Unexpected EOF at $off", n > 0)
                off += n
            }
            writer.join(5_000L)
            assertNull("Writer should succeed: ${writerErr.get()}", writerErr.get())
            assertArrayEquals(payload, got)
        } finally {
            t1.close()
            t2.close()
        }
    }

    @Test
    fun transport_fallsThroughToFallbackSignalingServerOnHostOffline() {
        val hitPrimary = java.util.concurrent.atomic.AtomicBoolean(false)
        val hitFallback = java.util.concurrent.atomic.AtomicBoolean(false)
        val errLatch = CountDownLatch(1)
        val errRef = AtomicReference<String>("")

        val sig1 = ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val sig2 = ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val t1 = Thread {
            runCatching {
                sig1.accept().use { s ->
                    val r = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    r.readLine()
                    hitPrimary.set(true)
                    s.getOutputStream().write("{\"type\":\"dial_resp\",\"ok\":false,\"code\":\"host_offline\",\"message\":\"目标主机未在线\"}\n".toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }
        val t2 = Thread {
            runCatching {
                sig2.accept().use { s ->
                    val r = java.io.BufferedReader(java.io.InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                    r.readLine()
                    hitFallback.set(true)
                    s.getOutputStream().write("{\"type\":\"dial_resp\",\"ok\":false,\"code\":\"signal_error\",\"message\":\"fallback_reached\"}\n".toByteArray(Charsets.UTF_8))
                    s.getOutputStream().flush()
                }
            }
        }.apply { isDaemon = true; start() }

        val transport = PangduStreamTransport(object : PangduStreamListener {
            override fun onVideoFrame(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) = Unit
            override fun onAudioPacket(payload: ByteArray, timestampUs: Long) = Unit
            override fun onControlEvent(event: StreamControlEvent) = Unit
            override fun onStateChanged(state: StreamConnectionState) {
                if (state is StreamConnectionState.Disconnected) {
                    errRef.set(state.reason)
                    errLatch.countDown()
                }
            }
        })
        try {
            transport.connect(
                StreamConnectConfig(
                    deviceCode = "508769757",
                    password = "pw",
                    signalServer = "127.0.0.1:${sig1.localPort}",
                    fallbackSignalServers = listOf("127.0.0.1:${sig2.localPort}"),
                    forceRelay = true,
                    skipLanProbe = true,
                    allowLoopback = true,
                    connectTimeoutMs = 3_000
                )
            )
            assertTrue("Should complete multi-node fallback within 5s", errLatch.await(5, TimeUnit.SECONDS))
            assertTrue("Primary signaling server must be queried first", hitPrimary.get())
            assertTrue("Fallback signaling server must be queried after host_offline", hitFallback.get())
            assertTrue("Should surface fallback response, got: ${errRef.get()}", errRef.get().contains("fallback_reached"))
        } finally {
            transport.close()
            runCatching { sig1.close() }
            runCatching { sig2.close() }
            t1.join(1000L)
            t2.join(1000L)
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        return ByteArray(len) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
