package cn.pocket.assistant.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin Annex-B H.264 NAL unit splitter & SPS resolution parser (ITU-T H.264 §7.3.2.1.1).
 * Zero Android framework dependencies so it can be thoroughly verified in JVM unit tests.
 */
object AnnexBParser {
    const val NAL_NON_IDR: Int = 1
    const val NAL_IDR: Int = 5
    const val NAL_SEI: Int = 6
    const val NAL_SPS: Int = 7
    const val NAL_PPS: Int = 8
    const val NAL_AUD: Int = 9

    data class NalUnit(
        val type: Int,
        val offset: Int,
        val startCodeLength: Int,
        val dataOffset: Int,
        val length: Int
    ) {
        fun copyPayload(src: ByteArray): ByteArray =
            src.copyOfRange(dataOffset, dataOffset + length)

        fun copyWith4ByteStartCode(src: ByteArray): ByteArray {
            val out = ByteArray(4 + length)
            out[0] = 0x00
            out[1] = 0x00
            out[2] = 0x00
            out[3] = 0x01
            System.arraycopy(src, dataOffset, out, 4, length)
            return out
        }
    }

    data class VideoDimensions(val width: Int, val height: Int)

    data class H264Config(
        val spsWithStartCode: ByteArray,
        val ppsWithStartCode: ByteArray,
        val width: Int,
        val height: Int
    ) {
        fun sameCodecConfigAs(other: H264Config?): Boolean {
            if (other == null) return false
            return spsWithStartCode.contentEquals(other.spsWithStartCode) &&
                ppsWithStartCode.contentEquals(other.ppsWithStartCode)
        }
    }

    /**
     * Splits an Annex-B byte stream containing 3-byte (`00 00 01`) and/or 4-byte (`00 00 00 01`) start codes.
     */
    fun splitNalUnits(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<NalUnit> {
        val end = (offset + length).coerceAtMost(data.size)
        if (offset < 0 || end - offset < 4) return emptyList()

        val starts = ArrayList<Pair<Int, Int>>(6)
        var i = offset
        while (i <= end - 3) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i to 3)
                    i += 3
                    continue
                } else if (i <= end - 4 && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i to 4)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()

        val units = ArrayList<NalUnit>(starts.size)
        for (idx in starts.indices) {
            val (scPos, scLen) = starts[idx]
            val nalStart = scPos + scLen
            val nextStart = if (idx + 1 < starts.size) starts[idx + 1].first else end
            // Trim trailing zero padding bytes before next start code if any
            var nalEnd = nextStart
            while (nalEnd > nalStart && data[nalEnd - 1] == 0.toByte() && idx + 1 < starts.size) {
                nalEnd--
            }
            if (nalEnd > nalStart) {
                val nalType = data[nalStart].toInt() and 0x1F
                units.add(
                    NalUnit(
                        type = nalType,
                        offset = scPos,
                        startCodeLength = scLen,
                        dataOffset = nalStart,
                        length = nalEnd - nalStart
                    )
                )
            }
        }
        return units
    }

    fun containsIdr(data: ByteArray): Boolean =
        splitNalUnits(data).any { it.type == NAL_IDR }

    fun extractConfig(data: ByteArray): H264Config? {
        val units = splitNalUnits(data)
        val sps = units.firstOrNull { it.type == NAL_SPS } ?: return null
        val pps = units.firstOrNull { it.type == NAL_PPS } ?: return null
        val spsRaw = sps.copyPayload(data)
        val dims = parseSpsDimensions(spsRaw) ?: VideoDimensions(1920, 1080)
        return H264Config(
            spsWithStartCode = sps.copyWith4ByteStartCode(data),
            ppsWithStartCode = pps.copyWith4ByteStartCode(data),
            width = dims.width,
            height = dims.height
        )
    }

    /**
     * Parses coded width/height (including frame cropping) from a raw H.264 SPS NAL unit (starting at `0x67`, no start code).
     */
    fun parseSpsDimensions(spsNal: ByteArray): VideoDimensions? {
        if (spsNal.size < 4) return null
        val nalType = spsNal[0].toInt() and 0x1F
        if (nalType != NAL_SPS) return null
        val rbsp = removeEmulationPreventionBytes(spsNal, 1, spsNal.size - 1)
        val br = ExpGolombReader(rbsp)
        return try {
            val profileIdc = br.readBits(8)
            br.skipBits(8) // constraint_set_flags + reserved_zero_2bits
            br.skipBits(8) // level_idc
            br.readUE() // seq_parameter_set_id

            var chromaFormatIdc = 1
            var separateColourPlaneFlag = 0
            if (profileIdc in HIGH_PROFILES) {
                chromaFormatIdc = br.readUE()
                if (chromaFormatIdc == 3) {
                    separateColourPlaneFlag = br.readBit()
                }
                br.readUE() // bit_depth_luma_minus8
                br.readUE() // bit_depth_chroma_minus8
                br.skipBits(1) // qpprime_y_zero_transform_bypass_flag
                val seqScalingMatrixPresent = br.readBit()
                if (seqScalingMatrixPresent == 1) {
                    val count = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until count) {
                        val present = br.readBit()
                        if (present == 1) {
                            skipScalingList(br, if (i < 6) 16 else 64)
                        }
                    }
                }
            }

            br.readUE() // log2_max_frame_num_minus4
            val picOrderCntType = br.readUE()
            if (picOrderCntType == 0) {
                br.readUE() // log2_max_pic_order_cnt_lsb_minus4
            } else if (picOrderCntType == 1) {
                br.skipBits(1) // delta_pic_order_always_zero_flag
                br.readSE() // offset_for_non_ref_pic
                br.readSE() // offset_for_top_to_bottom_field
                val numRefFramesInPocCycle = br.readUE()
                repeat(numRefFramesInPocCycle.coerceIn(0, 256)) { br.readSE() }
            }

            br.readUE() // max_num_ref_frames
            br.skipBits(1) // gaps_in_frame_num_value_allowed_flag

            val picWidthInMbsMinus1 = br.readUE()
            val picHeightInMapUnitsMinus1 = br.readUE()
            val frameMbsOnlyFlag = br.readBit()
            if (frameMbsOnlyFlag == 0) {
                br.skipBits(1) // mb_adaptive_frame_field_flag
            }
            br.skipBits(1) // direct_8x8_inference_flag

            val frameCroppingFlag = br.readBit()
            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (frameCroppingFlag == 1) {
                cropLeft = br.readUE()
                cropRight = br.readUE()
                cropTop = br.readUE()
                cropBottom = br.readUE()
            }

            val chromaArrayType = if (separateColourPlaneFlag == 0) chromaFormatIdc else 0
            val cropUnitX: Int
            val cropUnitY: Int
            if (chromaArrayType == 0) {
                cropUnitX = 1
                cropUnitY = 2 - frameMbsOnlyFlag
            } else {
                val subWidthC = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
                val subHeightC = if (chromaFormatIdc == 1) 2 else 1
                cropUnitX = subWidthC
                cropUnitY = subHeightC * (2 - frameMbsOnlyFlag)
            }

            val rawWidth = (picWidthInMbsMinus1 + 1) * 16
            val rawHeight = (2 - frameMbsOnlyFlag) * (picHeightInMapUnitsMinus1 + 1) * 16
            val width = rawWidth - (cropLeft + cropRight) * cropUnitX
            val height = rawHeight - (cropTop + cropBottom) * cropUnitY
            if (width in 16..8192 && height in 16..8192) VideoDimensions(width, height) else null
        } catch (_: Exception) {
            null
        }
    }

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

    private fun removeEmulationPreventionBytes(src: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteArrayOutputStream(length)
        var zeros = 0
        for (i in offset until offset + length) {
            val b = src[i].toInt() and 0xFF
            if (zeros == 2 && b == 0x03) {
                zeros = 0
                continue
            }
            out.write(b)
            zeros = if (b == 0) (zeros + 1).coerceAtMost(2) else 0
        }
        return out.toByteArray()
    }

    private fun skipScalingList(br: ExpGolombReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val deltaScale = br.readSE()
                nextScale = (lastScale + deltaScale + 256) % 256
            }
            if (nextScale != 0) lastScale = nextScale
        }
    }

    private class ExpGolombReader(private val data: ByteArray) {
        private var bitPos = 0
        private val totalBits = data.size * 8

        fun readBit(): Int {
            if (bitPos >= totalBits) throw IndexOutOfBoundsException("EOF in SPS bitstream")
            val byteIdx = bitPos ushr 3
            val bitOffset = 7 - (bitPos and 7)
            bitPos++
            return (data[byteIdx].toInt() ushr bitOffset) and 1
        }

        fun readBits(count: Int): Int {
            var value = 0
            for (i in 0 until count) {
                value = (value shl 1) or readBit()
            }
            return value
        }

        fun skipBits(count: Int) {
            bitPos += count
            if (bitPos > totalBits) throw IndexOutOfBoundsException("EOF skipping SPS bits")
        }

        fun readUE(): Int {
            var leadingZeros = 0
            while (readBit() == 0) {
                leadingZeros++
                if (leadingZeros > 31) throw IllegalArgumentException("Invalid Exp-Golomb code")
            }
            if (leadingZeros == 0) return 0
            val suffix = readBits(leadingZeros)
            return ((1 shl leadingZeros) - 1) + suffix
        }

        fun readSE(): Int {
            val ue = readUE()
            return if ((ue and 1) == 1) (ue + 1) ushr 1 else -(ue ushr 1)
        }
    }
}

/**
 * Pure Android `MediaCodec` (`video/avc`) low-latency 60FPS hardware decoder rendering directly onto a [Surface].
 *
 * Key optimizations:
 * - Enables Android 11+ `MediaFormat.KEY_LOW_LATENCY = 1` + realtime priority `KEY_PRIORITY = 0`.
 * - Automatically extracts SPS/PPS from Annex-B keyframes (`0x67`/`0x68`) and reconfigures on resolution change.
 * - Drops stale queue backlog cleanly on IDR arrival or congestion, automatically requesting a fresh IDR keyframe.
 */
class H264HardwareDecoder(
    private val onVideoSizeChanged: (width: Int, height: Int) -> Unit = { _, _ -> },
    private val onFrameRendered: (renderedFps: Int) -> Unit = {},
    private val onRequestIdr: () -> Unit = {},
    private val onDecoderError: (String) -> Unit = {}
) {
    private data class EncodedFrame(
        val annexB: ByteArray,
        val timestampUs: Long,
        val isKeyframe: Boolean,
        val extractedConfig: AnnexBParser.H264Config?
    )

    private val queue = LinkedBlockingDeque<EncodedFrame>(MAX_QUEUE_CAPACITY)
    private val surfaceLock = Any()
    private val running = AtomicBoolean(true)
    private val lastIdrRequestMs = AtomicLong(0L)

    @Volatile
    private var activeSurface: Surface? = null
    @Volatile
    private var pendingSurfaceChanged: Boolean = false
    @Volatile
    private var waitingForKeyframe: Boolean = true
    @Volatile
    private var latestConfig: AnnexBParser.H264Config? = null
    @Volatile
    private var configuredConfig: AnnexBParser.H264Config? = null
    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    var videoWidth: Int = 0
        private set
    @Volatile
    var videoHeight: Int = 0
        private set

    private var renderedFrameCount = 0
    private var fpsWindowStartMs = 0L

    private val workerThread = Thread(::decodeLoop, "PangduH264Decoder").apply {
        isDaemon = true
        start()
    }

    fun attachSurface(surface: Surface) {
        if (!running.get() || !surface.isValid) return
        synchronized(surfaceLock) {
            activeSurface = surface
            pendingSurfaceChanged = true
            waitingForKeyframe = true
            queue.clear()
        }
        requestIdrThrottled(minIntervalMs = 250L)
    }

    fun detachSurface() {
        synchronized(surfaceLock) {
            activeSurface = null
            pendingSurfaceChanged = true
            waitingForKeyframe = true
            queue.clear()
            releaseCodecLocked()
        }
    }

    /**
     * Resets decode state cleanly (e.g., on monitor switch or stream reconnect) and requests an IDR keyframe.
     */
    fun reset() {
        synchronized(surfaceLock) {
            waitingForKeyframe = true
            queue.clear()
            configuredConfig = null
            latestConfig = null
            releaseCodecLocked()
        }
        requestIdrThrottled(minIntervalMs = 200L)
    }

    /**
     * Enqueues an Annex-B H.264 access unit from the network reader thread without blocking.
     */
    fun submitFrame(annexB: ByteArray, timestampUs: Long, isKeyframeHint: Boolean) {
        if (!running.get() || annexB.isEmpty()) return

        val extractedConfig = AnnexBParser.extractConfig(annexB)
        if (extractedConfig != null) {
            latestConfig = extractedConfig
        }
        val isKeyframe = isKeyframeHint || extractedConfig != null || AnnexBParser.containsIdr(annexB)

        if (activeSurface == null) {
            // Surface not ready yet — keep SPS/PPS cached and wait until surface attaches.
            return
        }

        if (isKeyframe) {
            // Drop any stale queued frames immediately so latency snaps back to 0 frames!
            queue.clear()
            waitingForKeyframe = false
            queue.offerLast(EncodedFrame(annexB, timestampUs, true, extractedConfig))
            return
        }

        if (waitingForKeyframe) {
            requestIdrThrottled(minIntervalMs = 650L)
            return
        }

        // If decoder fell behind (backlog >= 4 frames), drop stale delta frames and request a fresh IDR.
        if (queue.size >= MAX_NON_KEYFRAME_BACKLOG) {
            queue.clear()
            waitingForKeyframe = true
            requestIdrThrottled(minIntervalMs = 1_200L)
            return
        }

        queue.offerLast(EncodedFrame(annexB, timestampUs, false, null))
    }

    fun release() {
        if (!running.compareAndSet(true, false)) return
        workerThread.interrupt()
        synchronized(surfaceLock) {
            activeSurface = null
            queue.clear()
            releaseCodecLocked()
        }
        runCatching { workerThread.join(1_500L) }
    }

    private fun requestIdrThrottled(minIntervalMs: Long) {
        val now = SystemClock.uptimeMillis()
        val prev = lastIdrRequestMs.get()
        if (now - prev >= minIntervalMs && lastIdrRequestMs.compareAndSet(prev, now)) {
            runCatching { onRequestIdr() }
        }
    }

    private fun decodeLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        val bufferInfo = MediaCodec.BufferInfo()

        while (running.get()) {
            try {
                val frame = queue.pollFirst(25L, TimeUnit.MILLISECONDS)
                if (frame == null) {
                    drainOutputBuffers(bufferInfo, timeoutUs = 0L)
                    continue
                }

                synchronized(surfaceLock) {
                    val surface = activeSurface
                    if (surface == null || !surface.isValid) {
                        releaseCodecLocked()
                        return@synchronized
                    }

                    val desiredConfig = frame.extractedConfig ?: latestConfig
                    val needsReconfigure = pendingSurfaceChanged ||
                        codec == null ||
                        (desiredConfig != null && !desiredConfig.sameCodecConfigAs(configuredConfig))

                    if (needsReconfigure) {
                        val cfg = desiredConfig
                        if (cfg == null) {
                            waitingForKeyframe = true
                            requestIdrThrottled(minIntervalMs = 600L)
                            return@synchronized
                        }
                        if (!configureCodecLocked(surface, cfg)) {
                            waitingForKeyframe = true
                            requestIdrThrottled(minIntervalMs = 1_000L)
                            return@synchronized
                        }
                        pendingSurfaceChanged = false
                        // After reconfigure we must start feeding from a keyframe.
                        if (!frame.isKeyframe) {
                            waitingForKeyframe = true
                            requestIdrThrottled(minIntervalMs = 500L)
                            return@synchronized
                        }
                    }

                    val activeCodec = codec ?: return@synchronized
                    val inIndex = activeCodec.dequeueInputBuffer(12_000L)
                    if (inIndex >= 0) {
                        val inputBuf = activeCodec.getInputBuffer(inIndex)
                        if (inputBuf != null) {
                            inputBuf.clear()
                            if (inputBuf.capacity() >= frame.annexB.size) {
                                inputBuf.put(frame.annexB)
                                val flags = if (frame.isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                activeCodec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    frame.annexB.size,
                                    frame.timestampUs.coerceAtLeast(0L),
                                    flags
                                )
                            } else {
                                activeCodec.queueInputBuffer(inIndex, 0, 0, 0L, 0)
                                waitingForKeyframe = true
                                requestIdrThrottled(minIntervalMs = 1_000L)
                            }
                        }
                    } else if (frame.isKeyframe) {
                        // Input buffers saturated; flush and retry on next keyframe to stay low-latency.
                        runCatching { activeCodec.flush() }
                        waitingForKeyframe = true
                        requestIdrThrottled(minIntervalMs = 800L)
                    }
                    drainOutputBuffersLocked(activeCodec, bufferInfo, timeoutUs = 2_000L)
                }
            } catch (_: InterruptedException) {
                if (!running.get()) break
            } catch (e: Exception) {
                synchronized(surfaceLock) {
                    releaseCodecLocked()
                    waitingForKeyframe = true
                    queue.clear()
                }
                onDecoderError(e.message ?: "H.264 hardware decoder reset")
                requestIdrThrottled(minIntervalMs = 800L)
            }
        }

        synchronized(surfaceLock) {
            releaseCodecLocked()
        }
    }

    private fun configureCodecLocked(surface: Surface, cfg: AnnexBParser.H264Config): Boolean {
        releaseCodecLocked()
        val width = cfg.width.coerceIn(64, 4096)
        val height = cfg.height.coerceIn(64, 4096)

        val attemptLowLatency = createAndStartCodec(surface, cfg, width, height, enableLowLatency = true)
        val started = attemptLowLatency ?: createAndStartCodec(surface, cfg, width, height, enableLowLatency = false)
        if (started == null) {
            onDecoderError("Unable to configure video/avc MediaCodec (${width}x${height})")
            return false
        }
        codec = started
        configuredConfig = cfg
        notifyVideoSize(width, height)
        return true
    }

    private fun createAndStartCodec(
        surface: Surface,
        cfg: AnnexBParser.H264Config,
        width: Int,
        height: Int,
        enableLowLatency: Boolean
    ): MediaCodec? {
        var mc: MediaCodec? = null
        return try {
            mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(cfg.spsWithStartCode))
                setByteBuffer("csd-1", ByteBuffer.wrap(cfg.ppsWithStartCode))
                if (enableLowLatency) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
            }
            mc.configure(format, surface, null, 0)
            mc.start()
            mc
        } catch (_: Exception) {
            runCatching { mc?.release() }
            null
        }
    }

    private fun drainOutputBuffers(bufferInfo: MediaCodec.BufferInfo, timeoutUs: Long) {
        synchronized(surfaceLock) {
            val activeCodec = codec ?: return
            drainOutputBuffersLocked(activeCodec, bufferInfo, timeoutUs)
        }
    }

    private fun drainOutputBuffersLocked(
        activeCodec: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        timeoutUs: Long
    ) {
        var currentTimeout = timeoutUs
        while (true) {
            val outIndex = activeCodec.dequeueOutputBuffer(bufferInfo, currentTimeout)
            currentTimeout = 0L
            when {
                outIndex >= 0 -> {
                    val render = bufferInfo.size > 0
                    activeCodec.releaseOutputBuffer(outIndex, render)
                    if (render) {
                        recordRenderedFrame()
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = activeCodec.outputFormat
                    val w = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                        fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                    } else {
                        fmt.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    val h = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                        fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                    } else {
                        fmt.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    notifyVideoSize(w, h)
                }
                else -> break
            }
        }
    }

    private fun notifyVideoSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (w != videoWidth || h != videoHeight) {
            videoWidth = w
            videoHeight = h
            runCatching { onVideoSizeChanged(w, h) }
        }
    }

    private fun recordRenderedFrame() {
        val now = SystemClock.uptimeMillis()
        if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
        renderedFrameCount++
        val elapsed = now - fpsWindowStartMs
        if (elapsed >= 1_000L) {
            val fps = ((renderedFrameCount * 1_000L) / elapsed).toInt().coerceIn(0, 120)
            renderedFrameCount = 0
            fpsWindowStartMs = now
            runCatching { onFrameRendered(fps) }
        }
    }

    private fun releaseCodecLocked() {
        val current = codec
        codec = null
        configuredConfig = null
        if (current != null) {
            runCatching { current.stop() }
            runCatching { current.release() }
        }
    }

    companion object {
        private const val MAX_QUEUE_CAPACITY = 8
        private const val MAX_NON_KEYFRAME_BACKLOG = 4
    }
}

/**
 * Pure Android `AudioTrack` low-latency PCM16 audio player for `AUDIO_ADPCM (0x11)` packets.
 *
 * Defaults to 48 kHz stereo PCM16 with `PERFORMANCE_MODE_LOW_LATENCY` and dynamically adapts
 * if the host streams a different sample rate or mono audio. Supports instant zero-lag mute toggle.
 */
class LowLatencyAudioPlayer(
    initialMuted: Boolean = false
) {
    private val queue = LinkedBlockingDeque<ByteArray>(MAX_AUDIO_QUEUE)
    private val running = AtomicBoolean(true)
    private val trackLock = Any()

    @Volatile
    private var mutedFlag: Boolean = initialMuted
    @Volatile
    private var track: AudioTrack? = null
    @Volatile
    private var currentSampleRate: Int = 0
    @Volatile
    private var currentChannels: Int = 0

    val isMuted: Boolean get() = mutedFlag

    private val audioThread = Thread(::playLoop, "PangduLowLatencyAudio").apply {
        isDaemon = true
        start()
    }

    fun setMuted(muted: Boolean) {
        if (mutedFlag == muted) return
        mutedFlag = muted
        if (muted) {
            queue.clear()
            synchronized(trackLock) {
                track?.let { t ->
                    runCatching {
                        if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            t.pause()
                            t.flush()
                        }
                    }
                }
            }
        } else {
            synchronized(trackLock) {
                track?.let { t ->
                    runCatching {
                        if (t.state == AudioTrack.STATE_INITIALIZED && t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            t.play()
                        }
                    }
                }
            }
        }
    }

    fun submitPacket(payload: ByteArray) {
        if (!running.get() || mutedFlag || payload.size < 4) return
        // Keep latency minimal: if audio backlog grows, discard oldest packet.
        while (queue.size >= MAX_AUDIO_QUEUE) {
            queue.pollFirst()
        }
        queue.offerLast(payload)
    }

    fun release() {
        if (!running.compareAndSet(true, false)) return
        audioThread.interrupt()
        queue.clear()
        synchronized(trackLock) {
            releaseTrackLocked()
        }
        runCatching { audioThread.join(1_000L) }
    }

    private fun playLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        while (running.get()) {
            try {
                val packet = queue.pollFirst(50L, TimeUnit.MILLISECONDS) ?: continue
                if (mutedFlag) continue
                val decoded = ImaAdpcmDecoder.decodePacket(packet) ?: continue
                if (decoded.pcm16.isEmpty()) continue

                val activeTrack = ensureTrack(decoded.sampleRate, decoded.channels) ?: continue
                if (!mutedFlag) {
                    activeTrack.write(decoded.pcm16, 0, decoded.pcm16.size, AudioTrack.WRITE_BLOCKING)
                }
            } catch (_: InterruptedException) {
                if (!running.get()) break
            } catch (_: Exception) {
                synchronized(trackLock) { releaseTrackLocked() }
            }
        }
        synchronized(trackLock) { releaseTrackLocked() }
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack? {
        synchronized(trackLock) {
            val existing = track
            if (existing != null &&
                existing.state == AudioTrack.STATE_INITIALIZED &&
                currentSampleRate == sampleRate &&
                currentChannels == channels
            ) {
                if (!mutedFlag && existing.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { existing.play() }
                }
                return existing
            }
            releaseTrackLocked()
            val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return null
            val targetBuf = maxOf(minBuf, channels * 2 * 512)
            val created = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(targetBuf)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
            }.getOrNull() ?: return null

            if (created.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { created.release() }
                return null
            }
            track = created
            currentSampleRate = sampleRate
            currentChannels = channels
            if (!mutedFlag) {
                runCatching { created.play() }
            }
            return created
        }
    }

    private fun releaseTrackLocked() {
        val t = track
        track = null
        currentSampleRate = 0
        currentChannels = 0
        if (t != null) {
            runCatching { t.pause() }
            runCatching { t.flush() }
            runCatching { t.release() }
        }
    }

    companion object {
        private const val MAX_AUDIO_QUEUE = 8
    }
}
