// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Native macOS 60FPS ScreenCaptureKit + VideoToolbox + Audio + CGEvent --pipe Capture Engine.
// Wire-identical to Windows `pangdu-stream-cap.exe`; spawned directly by `pangdu-stream-host`.

import AVFoundation
import CoreMedia
import CoreVideo
import Foundation
import ScreenCaptureKit

@available(macOS 13.0, *)
final class MacScreenStreamController: NSObject, SCStreamOutput, SCStreamDelegate {
    private let writer: Pds1PipeWriter
    private let input = MacInputInjector()
    private let adpcm = ImaAdpcmStereoEncoder()
    private let videoQueue = DispatchQueue(label: "pangdu.mac.video", qos: .userInteractive)
    private let audioQueue = DispatchQueue(label: "pangdu.mac.audio", qos: .userInitiated)

    private var encoder: VideoToolboxH264Encoder!
    private var stream: SCStream?
    private var monitors: [MacMonitorInfo] = []
    private var activeMonitorIndex = 0
    private var activePreset: Pds1QualityPreset
    private var audioMuted: Bool
    private var encodedWidth = 1920
    private var encodedHeight = 1080

    init(writer: Pds1PipeWriter, initialMonitor: Int, initialPreset: String, disableAudio: Bool) {
        self.writer = writer
        self.activeMonitorIndex = max(0, initialMonitor)
        self.activePreset = Pds1QualityPreset.lookup(initialPreset)
        self.audioMuted = disableAudio
        super.init()
        self.encoder = VideoToolboxH264Encoder { [weak self] annexB, isKey, tsUs in
            guard let self = self else { return }
            let flags: UInt8 = isKey ? 0x01 : 0x00
            if !self.writer.writeFrame(type: .videoH264, flags: flags, tsUs: tsUs, payload: annexB) {
                Darwin.exit(0)
            }
        }
    }

    private static func computeScaledSize(srcW: Int, srcH: Int, maxLongEdge: Int) -> (Int, Int) {
        let w = max(64, srcW)
        let h = max(64, srcH)
        let longEdge = max(w, h)
        if maxLongEdge > 0 && longEdge > maxLongEdge {
            let scale = Double(maxLongEdge) / Double(longEdge)
            return (max(64, Int(Double(w) * scale) & ~1), max(64, Int(Double(h) * scale) & ~1))
        }
        return (w & ~1, h & ~1)
    }

    func start() async throws {
        monitors = MacInputInjector.listMonitors()
        activeMonitorIndex = min(activeMonitorIndex, max(0, monitors.count - 1))
        let mon = monitors[activeMonitorIndex]
        input.setActiveMonitor(mon)

        writer.writeJSON(type: .controlEvent, object: [
            "ev": "monitors",
            "list": monitors.map { $0.toDict() }
        ])

        try await restartCapture()
    }

    private func restartCapture() async throws {
        if let old = stream {
            try? await old.stopCapture()
            stream = nil
        }

        let content = try await SCShareableContent.excludingDesktopWindows(false, onScreenWindowsOnly: true)
        monitors = MacInputInjector.listMonitors()
        activeMonitorIndex = min(activeMonitorIndex, max(0, monitors.count - 1))
        let mon = monitors[activeMonitorIndex]
        input.setActiveMonitor(mon)

        guard let scDisplay = content.displays.first(where: { $0.displayID == mon.displayID }) ?? content.displays.first else {
            throw NSError(domain: "PangduStreamMacCap", code: 1, userInfo: [NSLocalizedDescriptionKey: "No active macOS display available (grant Screen Recording permission)"])
        }

        let (tw, th) = Self.computeScaledSize(srcW: Int(scDisplay.width), srcH: Int(scDisplay.height), maxLongEdge: activePreset.maxLongEdge)
        encodedWidth = tw
        encodedHeight = th

        guard encoder.configure(width: tw, height: th, fps: activePreset.fps, bitrateBps: activePreset.bitrateBps) else {
            throw NSError(domain: "PangduStreamMacCap", code: 2, userInfo: [NSLocalizedDescriptionKey: "VideoToolbox H.264 encoder init failed"])
        }

        let filter = SCContentFilter(display: scDisplay, excludingWindows: [])
        let cfg = SCStreamConfiguration()
        cfg.width = tw
        cfg.height = th
        cfg.pixelFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
        cfg.minimumFrameInterval = CMTime(value: 1, timescale: CMTimeScale(max(1, activePreset.fps)))
        cfg.queueDepth = 3
        cfg.showsCursor = true
        cfg.capturesAudio = !audioMuted
        cfg.sampleRate = 48_000
        cfg.channelCount = 2

        let newStream = SCStream(filter: filter, configuration: cfg, delegate: self)
        try newStream.addStreamOutput(self, type: .screen, sampleHandlerQueue: videoQueue)
        if !audioMuted {
            try? newStream.addStreamOutput(self, type: .audio, sampleHandlerQueue: audioQueue)
        }
        try await newStream.startCapture()
        self.stream = newStream

        writer.writeJSON(type: .controlEvent, object: [
            "ev": "video_meta",
            "w": tw,
            "h": th,
            "monitor": activeMonitorIndex,
            "encoder": "hw-h264",
            "preset": activePreset.id
        ])
    }

    func handleControlCommand(_ obj: [String: Any]) {
        guard let cmd = obj["cmd"] as? String else { return }
        switch cmd {
        case "set_quality":
            let presetId = (obj["preset"] as? String) ?? "balanced"
            activePreset = Pds1QualityPreset.lookup(presetId)
            Task { try? await self.restartCapture() }
        case "set_bitrate":
            if let kbps = obj["bitrateKbps"] as? Int {
                encoder.setLiveBitrate(kbps * 1000)
            }
        case "request_idr":
            encoder.requestIdr()
        case "list_monitors":
            monitors = MacInputInjector.listMonitors()
            writer.writeJSON(type: .controlEvent, object: [
                "ev": "monitors",
                "list": monitors.map { $0.toDict() }
            ])
        case "select_monitor":
            if let idx = obj["index"] as? Int {
                activeMonitorIndex = max(0, idx)
                Task { try? await self.restartCapture() }
            }
        case "audio_mute":
            if let muted = obj["muted"] as? Bool {
                audioMuted = muted
                if muted { adpcm.reset() }
            }
        case "clipboard_get":
            writer.writeJSON(type: .controlEvent, object: [
                "ev": "clipboard_data",
                "text": MacInputInjector.getClipboard()
            ])
        case "clipboard_set":
            if let text = obj["text"] as? String {
                MacInputInjector.setClipboard(text)
            }
        default:
            break
        }
    }

    func handleInput(_ obj: [String: Any]) {
        input.handleInputEvent(obj)
    }

    func stream(_ stream: SCStream, didOutputSampleBuffer sampleBuffer: CMSampleBuffer, of type: SCStreamOutputType) {
        guard sampleBuffer.isValid else { return }
        if type == .screen {
            guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
            encoder.encode(pixelBuffer: pb)
        } else if type == .audio && !audioMuted {
            handleAudioSampleBuffer(sampleBuffer)
        }
    }

    private func handleAudioSampleBuffer(_ sampleBuffer: CMSampleBuffer) {
        guard let fmt = CMSampleBufferGetFormatDescription(sampleBuffer),
              let asbdPtr = CMAudioFormatDescriptionGetStreamBasicDescription(fmt) else { return }
        let asbd = asbdPtr.pointee
        let numFrames = CMSampleBufferGetNumSamples(sampleBuffer)
        guard numFrames > 0 else { return }

        var blockBuffer: CMBlockBuffer?
        var audioBufferList = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(mNumberChannels: 0, mDataByteSize: 0, mData: nil))
        let status = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer,
            bufferListSizeNeededOut: nil,
            bufferListOut: &audioBufferList,
            bufferListSize: MemoryLayout<AudioBufferList>.size,
            blockBufferAllocator: nil,
            blockBufferMemoryAllocator: nil,
            flags: 0,
            blockBufferOut: &blockBuffer
        )
        guard status == noErr else { return }
        let isFloat = (asbd.mFormatFlags & kAudioFormatFlagIsFloat) != 0
        guard isFloat, let raw = audioBufferList.mBuffers.mData else { return }

        let ch = max(1, Int(asbd.mChannelsPerFrame))
        let floatCount = Int(audioBufferList.mBuffers.mDataByteSize) / MemoryLayout<Float>.size
        let floats = raw.bindMemory(to: Float.self, capacity: floatCount)
        var stereo = [Int16](repeating: 0, count: numFrames * 2)

        if (asbd.mFormatFlags & kAudioFormatFlagIsNonInterleaved) != 0 || ch == 1 {
            let count = min(numFrames, floatCount)
            for i in 0..<count {
                let s = Int16(clamping: Int(max(-1.0, min(1.0, floats[i])) * 32767.0))
                stereo[i * 2] = s
                stereo[i * 2 + 1] = s
            }
        } else {
            let count = min(numFrames, floatCount / ch)
            for i in 0..<count {
                let l = Int16(clamping: Int(max(-1.0, min(1.0, floats[i * ch])) * 32767.0))
                let r = Int16(clamping: Int(max(-1.0, min(1.0, floats[i * ch + 1])) * 32767.0))
                stereo[i * 2] = l
                stereo[i * 2 + 1] = r
            }
        }

        adpcm.pushStereoPcm48k(stereo) { [weak self] payload in
            self?.writer.writeFrame(type: .audioAdpcm, flags: 0, tsUs: Pds1Clock.nowUs(), payload: payload)
        }
    }
}

@main
struct PangduStreamMacCapMain {
    static func main() {
        let args = CommandLine.arguments
        if args.contains("--list-monitors") {
            let list = MacInputInjector.listMonitors().map { $0.toDict() }
            if let d = try? JSONSerialization.data(withJSONObject: list), let s = String(data: d, encoding: .utf8) {
                print(s)
            }
            return
        }

        guard args.contains("--pipe") else {
            fputs("PangduStream v1 Native macOS Capture Engine (ScreenCaptureKit + VideoToolbox)\n", stderr)
            fputs("Usage:\n  pangdu-stream-cap --list-monitors\n  pangdu-stream-cap --pipe [--monitor N] [--preset ultra_smooth|eco|balanced|original] [--no-audio]\n", stderr)
            return
        }

        var initialMon = 0
        var initialPreset = "balanced"
        let noAudio = args.contains("--no-audio")
        for i in 1..<args.count {
            if args[i] == "--monitor", i + 1 < args.count { initialMon = Int(args[i + 1]) ?? 0 }
            if args[i] == "--preset", i + 1 < args.count { initialPreset = args[i + 1] }
        }

        let writer = Pds1PipeWriter()
        let reader = Pds1PipeReader()
        let controller = MacScreenStreamController(writer: writer, initialMonitor: initialMon, initialPreset: initialPreset, disableAudio: noAudio)

        Task {
            do {
                try await controller.start()
            } catch {
                writer.writeJSON(type: .controlEvent, object: [
                    "ev": "error",
                    "code": "mac_capture_failed",
                    "message": error.localizedDescription
                ])
                Darwin.exit(1)
            }
        }

        // Blocking stdin reader loop for INPUT_EVENT (0x20), CONTROL_CMD (0x21), PING (0x30)
        while let frame = reader.readFrame() {
            if frame.type == Pds1FrameType.inputEvent.rawValue {
                if let obj = try? JSONSerialization.jsonObject(with: frame.payload) as? [String: Any] {
                    controller.handleInput(obj)
                }
            } else if frame.type == Pds1FrameType.controlCmd.rawValue {
                if let obj = try? JSONSerialization.jsonObject(with: frame.payload) as? [String: Any] {
                    controller.handleControlCommand(obj)
                }
            } else if frame.type == Pds1FrameType.ping.rawValue, frame.payload.count >= 8 {
                var pong = Data(count: 16)
                pong.replaceSubrange(0..<8, with: frame.payload.prefix(8))
                writer.writeFrame(type: .pong, flags: 0, tsUs: Pds1Clock.nowUs(), payload: pong)
            }
        }
        Darwin.exit(0)
    }
}
