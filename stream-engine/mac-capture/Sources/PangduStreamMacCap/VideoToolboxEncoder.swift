// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// VideoToolbox Hardware H.264 Annex-B Low-Latency Encoder for macOS (Apple Silicon & Intel).

import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

final class VideoToolboxH264Encoder {
    private var session: VTCompressionSession?
    private let onPacket: (Data, Bool, UInt64) -> Void
    private var width: Int32 = 1920
    private var height: Int32 = 1080
    private var fps: Int = 60
    private var bitrateBps: Int = 4_000_000
    private var forceNextKeyframe = true
    private var frameIndex: Int64 = 0
    private let lock = NSLock()

    init(onPacket: @escaping (Data, Bool, UInt64) -> Void) {
        self.onPacket = onPacket
    }

    deinit {
        shutdown()
    }

    func configure(width: Int, height: Int, fps: Int, bitrateBps: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let w = Int32(max(64, width & ~1))
        let h = Int32(max(64, height & ~1))
        let f = max(1, fps)
        let br = max(150_000, bitrateBps)

        if let s = session, w == self.width, h == self.height, f == self.fps {
            self.bitrateBps = br
            VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: br))
            let limitBytesPerSec = max(br / 8 * 3 / 2, 40_000)
            VTSessionSetProperty(s, key: kVTCompressionPropertyKey_DataRateLimits, value: [limitBytesPerSec, 1] as CFArray)
            forceNextKeyframe = true
            return true
        }

        shutdownLocked()
        self.width = w
        self.height = h
        self.fps = f
        self.bitrateBps = br
        self.forceNextKeyframe = true
        self.frameIndex = 0

        let encoderSpec: [CFString: Any] = [
            kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder: true
        ]
        var outSession: VTCompressionSession?
        let refcon = Unmanaged.passUnretained(self).toOpaque()
        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: w,
            height: h,
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: encoderSpec as CFDictionary,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: Self.outputCallback,
            refcon: refcon,
            compressionSessionOut: &outSession
        )
        guard status == noErr, let s = outSession else { return false }

        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_H264_High_AutoLevel)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: NSNumber(value: f))
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: NSNumber(value: max(30, f * 2)))
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: br))
        let limitBytesPerSec = max(br / 8 * 3 / 2, 40_000)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_DataRateLimits, value: [limitBytesPerSec, 1] as CFArray)
        VTCompressionSessionPrepareToEncodeFrames(s)
        self.session = s
        return true
    }

    func setLiveBitrate(_ bitrateBps: Int) {
        lock.lock()
        defer { lock.unlock() }
        guard let s = session else { return }
        let br = max(150_000, bitrateBps)
        self.bitrateBps = br
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_AverageBitRate, value: NSNumber(value: br))
        let limitBytesPerSec = max(br / 8 * 3 / 2, 40_000)
        VTSessionSetProperty(s, key: kVTCompressionPropertyKey_DataRateLimits, value: [limitBytesPerSec, 1] as CFArray)
    }

    func requestIdr() {
        lock.lock()
        forceNextKeyframe = true
        lock.unlock()
    }

    func encode(pixelBuffer: CVPixelBuffer) {
        lock.lock()
        guard let s = session else {
            lock.unlock()
            return
        }
        let forceKey = forceNextKeyframe
        forceNextKeyframe = false
        let pts = CMTime(value: frameIndex, timescale: CMTimeScale(max(1, fps)))
        frameIndex += 1
        lock.unlock()

        var props: CFDictionary?
        if forceKey {
            props = [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary
        }
        VTCompressionSessionEncodeFrame(
            s,
            imageBuffer: pixelBuffer,
            presentationTimeStamp: pts,
            duration: .invalid,
            frameProperties: props,
            sourceFrameRefcon: nil,
            infoFlagsOut: nil
        )
    }

    func shutdown() {
        lock.lock()
        shutdownLocked()
        lock.unlock()
    }

    private func shutdownLocked() {
        if let s = session {
            VTCompressionSessionCompleteFrames(s, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(s)
            session = nil
        }
    }

    private static let outputCallback: VTCompressionOutputCallback = { refcon, _, status, _, sampleBuffer in
        guard status == noErr, let refcon = refcon, let sb = sampleBuffer else { return }
        let enc = Unmanaged<VideoToolboxH264Encoder>.fromOpaque(refcon).takeUnretainedValue()
        enc.handleEncodedSample(sb)
    }

    private func handleEncodedSample(_ sampleBuffer: CMSampleBuffer) {
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]]
        let isKeyframe = !((attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool) ?? false)

        var annexB = Data()
        let startCode: [UInt8] = [0x00, 0x00, 0x00, 0x01]

        // Prepend SPS + PPS on every IDR keyframe so clients can mid-join / recover instantaneously.
        if isKeyframe, let fmt = CMSampleBufferGetFormatDescription(sampleBuffer) {
            var paramCount = 0
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil, parameterSetCountOut: &paramCount, nalUnitHeaderLengthOut: nil)
            for idx in 0..<paramCount {
                var ptr: UnsafePointer<UInt8>?
                var size = 0
                if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(fmt, parameterSetIndex: idx, parameterSetPointerOut: &ptr, parameterSetSizeOut: &size, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr,
                   let p = ptr, size > 0 {
                    annexB.append(contentsOf: startCode)
                    annexB.append(p, count: size)
                }
            }
        }

        guard let block = CMSampleBufferGetDataBuffer(sampleBuffer) else { return }
        var totalLen = 0
        var dataPtr: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(block, atOffset: 0, lengthAtOffsetOut: nil, totalLengthOut: &totalLen, dataPointerOut: &dataPtr) == kCMBlockBufferNoErr,
              let raw = dataPtr else { return }

        // Convert AVCC length-prefixed NALUs into strict 4-byte Annex-B start codes.
        var offset = 0
        while offset + 4 <= totalLen {
            var naluLenBE: UInt32 = 0
            memcpy(&naluLenBE, raw.advanced(by: offset), 4)
            let naluLen = Int(UInt32(bigEndian: naluLenBE))
            offset += 4
            guard naluLen > 0, offset + naluLen <= totalLen else { break }
            annexB.append(contentsOf: startCode)
            raw.advanced(by: offset).withMemoryRebound(to: UInt8.self, capacity: naluLen) { u8Ptr in
                annexB.append(u8Ptr, count: naluLen)
            }
            offset += naluLen
        }

        if !annexB.isEmpty {
            onPacket(annexB, isKeyframe, Pds1Clock.nowUs())
        }
    }
}
