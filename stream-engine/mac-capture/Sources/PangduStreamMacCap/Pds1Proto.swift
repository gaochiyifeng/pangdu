// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Frozen PDS1 binary frame I/O, quality presets, and 48kHz stereo IMA-ADPCM encoder (with DTX silence suppression).

import Foundation

enum Pds1FrameType: UInt8 {
    case hello        = 0x01
    case auth         = 0x02
    case encrypted    = 0x03
    case videoH264    = 0x10
    case audioAdpcm   = 0x11
    case inputEvent   = 0x20
    case controlCmd   = 0x21
    case controlEvent = 0x22
    case ping         = 0x30
    case pong         = 0x31
}

struct Pds1QualityPreset {
    let id: String
    let label: String
    let bitrateBps: Int
    let fps: Int
    let maxLongEdge: Int

    static let presets: [String: Pds1QualityPreset] = [
        "ultra_smooth": Pds1QualityPreset(id: "ultra_smooth", label: "极速抗卡", bitrateBps: 620_000, fps: 20, maxLongEdge: 1280),
        "eco":          Pds1QualityPreset(id: "eco",          label: "省流30F", bitrateBps: 1_500_000, fps: 30, maxLongEdge: 1600),
        "balanced":     Pds1QualityPreset(id: "balanced",     label: "均衡60F", bitrateBps: 4_000_000, fps: 60, maxLongEdge: 1920),
        "original":     Pds1QualityPreset(id: "original",     label: "原画60F", bitrateBps: 10_000_000, fps: 60, maxLongEdge: 0)
    ]

    static func lookup(_ id: String) -> Pds1QualityPreset {
        presets[id.lowercased()] ?? presets["balanced"]!
    }
}

struct Pds1Frame {
    let type: UInt8
    let flags: UInt8
    let reserved: UInt16
    let timestampUs: UInt64
    let payload: Data
}

enum Pds1Clock {
    private static let startNs = DispatchTime.now().uptimeNanoseconds
    static func nowUs() -> UInt64 {
        let cur = DispatchTime.now().uptimeNanoseconds
        return cur >= startNs ? (cur - startNs) / 1_000 : 0
    }
}

final class Pds1PipeWriter {
    private let lock = NSLock()
    private let fd: Int32

    init(fd: Int32 = STDOUT_FILENO) {
        self.fd = fd
    }

    @discardableResult
    func writeFrame(type: Pds1FrameType, flags: UInt8 = 0, tsUs: UInt64 = Pds1Clock.nowUs(), payload: Data) -> Bool {
        guard payload.count <= 8 * 1024 * 1024 else { return false }
        var packet = Data(capacity: 20 + payload.count)
        packet.append(contentsOf: [0x50, 0x44, 0x53, 0x31]) // "PDS1"
        packet.append(type.rawValue)
        packet.append(flags)
        packet.append(contentsOf: [0x00, 0x00])
        var lenBE = UInt32(payload.count).bigEndian
        withUnsafeBytes(of: &lenBE) { packet.append(contentsOf: $0) }
        var tsBE = tsUs.bigEndian
        withUnsafeBytes(of: &tsBE) { packet.append(contentsOf: $0) }
        packet.append(payload)

        lock.lock()
        defer { lock.unlock() }
        return packet.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress else { return false }
            var remaining = rawBuf.count
            var offset = 0
            while remaining > 0 {
                let n = Darwin.write(fd, base.advanced(by: offset), remaining)
                if n <= 0 {
                    if errno == EINTR { continue }
                    return false
                }
                offset += n
                remaining -= n
            }
            return true
        }
    }

    @discardableResult
    func writeJSON(type: Pds1FrameType, object: [String: Any]) -> Bool {
        guard let data = try? JSONSerialization.data(withJSONObject: object, options: []) else {
            return false
        }
        return writeFrame(type: type, flags: 0, tsUs: Pds1Clock.nowUs(), payload: data)
    }
}

final class Pds1PipeReader {
    private let fd: Int32

    init(fd: Int32 = STDIN_FILENO) {
        self.fd = fd
    }

    private func readExact(_ count: Int) -> Data? {
        if count == 0 { return Data() }
        var data = Data(count: count)
        let ok = data.withUnsafeMutableBytes { rawBuf -> Bool in
            guard let base = rawBuf.baseAddress else { return false }
            var offset = 0
            while offset < count {
                let n = Darwin.read(fd, base.advanced(by: offset), count - offset)
                if n == 0 { return false }
                if n < 0 {
                    if errno == EINTR { continue }
                    return false
                }
                offset += n
            }
            return true
        }
        return ok ? data : nil
    }

    func readFrame() -> Pds1Frame? {
        guard let hdr = readExact(20) else { return nil }
        guard hdr[0] == 0x50, hdr[1] == 0x44, hdr[2] == 0x53, hdr[3] == 0x31 else { return nil }
        let ftype = hdr[4]
        let flags = hdr[5]
        let reserved = (UInt16(hdr[6]) << 8) | UInt16(hdr[7])
        let length = (UInt32(hdr[8]) << 24) | (UInt32(hdr[9]) << 16) | (UInt32(hdr[10]) << 8) | UInt32(hdr[11])
        guard length <= 8 * 1024 * 1024 else { return nil }
        var ts: UInt64 = 0
        for i in 12..<20 { ts = (ts << 8) | UInt64(hdr[i]) }
        guard let payload = readExact(Int(length)) else { return nil }
        return Pds1Frame(type: ftype, flags: flags, reserved: reserved, timestampUs: ts, payload: payload)
    }
}

/// 48kHz Stereo IMA-ADPCM Encoder matching `PROTOCOL.md` FrameType `0x11` (with DTX silence suppression).
final class ImaAdpcmStereoEncoder {
    static let sampleRate: UInt16 = 48_000
    static let blockSamples = 256

    private static let indexTable: [Int] = [
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    ]
    private static let stepTable: [Int] = [
            7,     8,     9,    10,    11,    12,    13,    14,    16,    17,
           19,    21,    23,    25,    28,    31,    34,    37,    41,    45,
           50,    55,    60,    66,    73,    80,    88,    97,   107,   118,
          130,   143,   157,   173,   190,   209,   230,   253,   279,   307,
          337,   371,   408,   449,   494,   544,   598,   658,   724,   796,
          876,   963,  1060,  1166,  1282,  1411,  1552,  1707,  1878,  2066,
         2272,  2499,  2749,  3024,  3327,  3660,  4026,  4428,  4871,  5358,
         5894,  6484,  7132,  7845,  8630,  9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    ]

    private var predL = 0
    private var idxL = 0
    private var predR = 0
    private var idxR = 0
    private var initialized = false
    private var silentBlocks = 0
    private var inDtxSilence = false
    private var pcmAccum: [Int16] = []

    func reset() {
        predL = 0; idxL = 0; predR = 0; idxR = 0
        initialized = false
        silentBlocks = 0
        inDtxSilence = false
        pcmAccum.removeAll(keepingCapacity: true)
    }

    private func encodeNibble(_ sample: Int16, pred: inout Int, idx: inout Int) -> UInt8 {
        var step = Self.stepTable[idx]
        var diff = Int(sample) - pred
        var code: UInt8 = 0
        if diff < 0 { code = 8; diff = -diff }
        var vpdiff = step >> 3
        if diff >= step { code |= 4; diff -= step; vpdiff += step }
        step >>= 1
        if diff >= step { code |= 2; diff -= step; vpdiff += step }
        step >>= 1
        if diff >= step { code |= 1; vpdiff += step }
        pred = (code & 8) != 0 ? (pred - vpdiff) : (pred + vpdiff)
        pred = max(-32768, min(32767, pred))
        idx = max(0, min(88, idx + Self.indexTable[Int(code)]))
        return code
    }

    /// Consumes interleaved 48kHz stereo Int16 PCM and emits 268-byte `AUDIO_ADPCM` frames.
    func pushStereoPcm48k(_ interleaved: [Int16], emit: (Data) -> Void) {
        pcmAccum.append(contentsOf: interleaved)
        let blockShorts = Self.blockSamples * 2
        var offset = 0
        while offset + blockShorts <= pcmAccum.count {
            var peak = 0
            for i in 0..<blockShorts {
                let v = abs(Int(pcmAccum[offset + i]))
                if v > peak { peak = v }
            }
            if peak < 16 {
                silentBlocks += 1
                if silentBlocks > 24 {
                    inDtxSilence = true
                    offset += blockShorts
                    continue
                }
            } else {
                if inDtxSilence {
                    initialized = false
                    inDtxSilence = false
                }
                silentBlocks = 0
            }

            if !initialized {
                predL = Int(pcmAccum[offset])
                idxL = 0
                predR = Int(pcmAccum[offset + 1])
                idxR = 0
                initialized = true
            }

            var out = Data(count: 4 + 8 + Self.blockSamples)
            out[0] = UInt8((Self.sampleRate >> 8) & 0xFF)
            out[1] = UInt8(Self.sampleRate & 0xFF)
            out[2] = 2 // stereo
            out[3] = 0 // IMA-ADPCM

            let pL = Int16(clamping: predL)
            let pR = Int16(clamping: predR)
            out[4] = UInt8(truncatingIfNeeded: pL)
            out[5] = UInt8(truncatingIfNeeded: pL >> 8)
            out[6] = UInt8(idxL)
            out[7] = 0
            out[8] = UInt8(truncatingIfNeeded: pR)
            out[9] = UInt8(truncatingIfNeeded: pR >> 8)
            out[10] = UInt8(idxR)
            out[11] = 0

            for i in 0..<Self.blockSamples {
                let nL = encodeNibble(pcmAccum[offset + i * 2], pred: &predL, idx: &idxL)
                let nR = encodeNibble(pcmAccum[offset + i * 2 + 1], pred: &predR, idx: &idxR)
                out[12 + i] = (nL & 0x0F) | ((nR & 0x0F) << 4)
            }
            emit(out)
            offset += blockShorts
        }
        if offset > 0 {
            pcmAccum.removeFirst(offset)
        }
    }
}
