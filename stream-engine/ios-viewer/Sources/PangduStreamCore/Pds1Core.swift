// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// 100% Native CryptoKit + Foundation implementation of frozen PangduStream v1 (`PDS1`) wire protocol,
// X25519 + SHA-256 salt + HKDF-SHA256 + AES-256-GCM E2EE, HMAC-SHA256 AUTH, IMA-ADPCM decoder,
// RFC 5389 STUN codec, PDU1 reliable UDP framing, and 0-pixel-drift viewport coordinate math.

import CryptoKit
import Foundation

public enum Pds1Constants {
    public static let protocolVersion: Int = 1
    public static let defaultStreamPort: UInt16 = 21128
    public static let defaultSignalPort: UInt16 = 21126
    public static let defaultRelayPort: UInt16 = 21127
    public static let headerSize: Int = 20
    public static let maxPayloadBytes: Int = 8 * 1024 * 1024
    public static let magic: [UInt8] = [0x50, 0x44, 0x53, 0x31] // "PDS1"

    public static let frameHello: UInt8        = 0x01
    public static let frameAuth: UInt8         = 0x02
    public static let frameEncrypted: UInt8    = 0x03
    public static let frameVideoH264: UInt8    = 0x10
    public static let frameAudioAdpcm: UInt8   = 0x11
    public static let frameInputEvent: UInt8   = 0x20
    public static let frameControlCmd: UInt8   = 0x21
    public static let frameControlEvent: UInt8 = 0x22
    public static let framePing: UInt8         = 0x30
    public static let framePong: UInt8         = 0x31

    public static let flagVideoKeyframe: UInt8 = 0x01
}

public enum Pds1QualityPreset: String, CaseIterable, Identifiable {
    case ultraSmooth = "ultra_smooth"
    case eco         = "eco"
    case balanced    = "balanced"
    case original    = "original"

    public var id: String { rawValue }
    public var label: String {
        switch self {
        case .ultraSmooth: return "极速抗卡"
        case .eco:         return "省流30F"
        case .balanced:    return "均衡60F"
        case .original:    return "原画60F"
        }
    }
}

public enum Pds1Route: String {
    case lan    = "lan"
    case mesh   = "mesh"
    case p2pUdp = "p2p_udp"
    case relay  = "relay"

    public var displayLabel: String {
        switch self {
        case .lan:    return "局域网直连"
        case .mesh:   return "Mesh直连"
        case .p2pUdp: return "UDP P2P直连"
        case .relay:  return "加密中继"
        }
    }

    public var isDirect: Bool { self != .relay }

    public var defaultInitialPreset: Pds1QualityPreset {
        switch self {
        case .lan, .mesh: return .balanced
        case .p2pUdp:     return .eco
        case .relay:      return .ultraSmooth
        }
    }
}

public struct Pds1Frame: Equatable {
    public let type: UInt8
    public let flags: UInt8
    public let reserved: UInt16
    public let timestampUs: UInt64
    public let payload: Data

    public init(type: UInt8, flags: UInt8 = 0, reserved: UInt16 = 0, timestampUs: UInt64 = 0, payload: Data = Data()) {
        self.type = type
        self.flags = flags
        self.reserved = reserved
        self.timestampUs = timestampUs
        self.payload = payload
    }

    public var isKeyframe: Bool {
        type == Pds1Constants.frameVideoH264 && (flags & Pds1Constants.flagVideoKeyframe) != 0
    }

    public func encodeHeader() -> Data {
        var hdr = Data(capacity: Pds1Constants.headerSize)
        hdr.append(contentsOf: Pds1Constants.magic)
        hdr.append(type)
        hdr.append(flags)
        var resBE = reserved.bigEndian
        withUnsafeBytes(of: &resBE) { hdr.append(contentsOf: $0) }
        var lenBE = UInt32(payload.count).bigEndian
        withUnsafeBytes(of: &lenBE) { hdr.append(contentsOf: $0) }
        var tsBE = timestampUs.bigEndian
        withUnsafeBytes(of: &tsBE) { hdr.append(contentsOf: $0) }
        return hdr
    }

    public func marshal() -> Data {
        var out = encodeHeader()
        out.append(payload)
        return out
    }

    public static func decodeHeader(_ data: Data) -> (type: UInt8, flags: UInt8, reserved: UInt16, length: Int, tsUs: UInt64)? {
        guard data.count == Pds1Constants.headerSize else { return nil }
        let b = [UInt8](data)
        guard b[0] == 0x50, b[1] == 0x44, b[2] == 0x53, b[3] == 0x31 else { return nil }
        let res = (UInt16(b[6]) << 8) | UInt16(b[7])
        let len = Int((UInt32(b[8]) << 24) | (UInt32(b[9]) << 16) | (UInt32(b[10]) << 8) | UInt32(b[11]))
        guard len <= Pds1Constants.maxPayloadBytes else { return nil }
        var ts: UInt64 = 0
        for i in 12..<20 { ts = (ts << 8) | UInt64(b[i]) }
        return (b[4], b[5], res, len, ts)
    }

    public static func unmarshal(_ data: Data) -> Pds1Frame? {
        guard data.count >= Pds1Constants.headerSize,
              let h = decodeHeader(data.prefix(Pds1Constants.headerSize)),
              data.count == Pds1Constants.headerSize + h.length else { return nil }
        return Pds1Frame(
            type: h.type,
            flags: h.flags,
            reserved: h.reserved,
            timestampUs: h.tsUs,
            payload: data.dropFirst(Pds1Constants.headerSize)
        )
    }
}

public enum Pds1CryptoError: Error {
    case invalidPeerKey
    case invalidCiphertext
    case replayDetected
    case decryptFailed
}

/// Bit-exact `PROTOCOL.md` Section 2 CryptoKit X25519 + HKDF-SHA256 + AES-256-GCM Session.
public final class Pds1CryptoSession {
    public enum Role { case client, host }

    public let role: Role
    public let c2hKey: SymmetricKey
    public let h2cKey: SymmetricKey

    private let lock = NSLock()
    private var sendSeq: UInt64 = 0
    private var expectedRecvSeq: UInt64 = 0

    public init(role: Role, c2hKey: SymmetricKey, h2cKey: SymmetricKey) {
        self.role = role
        self.c2hKey = c2hKey
        self.h2cKey = h2cKey
    }

    public static func deriveSession(
        role: Role,
        myPrivateKey: Curve25519.KeyAgreement.PrivateKey,
        peerPublicKeyRaw: Data,
        clientPubRaw: Data,
        hostPubRaw: Data,
        challenge: String
    ) throws -> Pds1CryptoSession {
        guard peerPublicKeyRaw.count == 32 else { throw Pds1CryptoError.invalidPeerKey }
        let peerPub = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: peerPublicKeyRaw)
        let shared = try myPrivateKey.sharedSecretFromKeyAgreement(with: peerPub)

        var saltInput = Data("PDS1-KEY-V1|".utf8)
        saltInput.append(clientPubRaw)
        saltInput.append(hostPubRaw)
        saltInput.append(Data(challenge.utf8))
        let salt = Data(SHA256.hash(data: saltInput))

        let c2h = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: salt,
            sharedInfo: Data("pds1-c2h-aes256gcm".utf8),
            outputByteCount: 32
        )
        let h2c = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self,
            salt: salt,
            sharedInfo: Data("pds1-h2c-aes256gcm".utf8),
            outputByteCount: 32
        )
        return Pds1CryptoSession(role: role, c2hKey: c2h, h2cKey: h2c)
    }

    public static func computeAuthProof(password: String, challenge: String, deviceCode: String) -> String {
        let key = SymmetricKey(data: Data(password.utf8))
        let msg = Data("pds1-auth-v1|\(challenge)|\(deviceCode)".utf8)
        let mac = HMAC<SHA256>.authenticationCode(for: msg, using: key)
        return mac.map { String(format: "%02x", $0) }.joined()
    }

    private func makeNonce(prefix: [UInt8], seq: UInt64) -> Data {
        var out = Data(capacity: 12)
        out.append(contentsOf: prefix)
        var seqBE = seq.bigEndian
        withUnsafeBytes(of: &seqBE) { out.append(contentsOf: $0) }
        return out
    }

    public func encryptFrame(_ inner: Pds1Frame) throws -> Pds1Frame {
        lock.lock()
        let seq = sendSeq
        sendSeq &+= 1
        lock.unlock()

        let prefix: [UInt8] = role == .client ? [0x43, 0x32, 0x48, 0x00] : [0x48, 0x32, 0x43, 0x00]
        let key = role == .client ? c2hKey : h2cKey
        let nonceData = makeNonce(prefix: prefix, seq: seq)
        let nonce = try AES.GCM.Nonce(data: nonceData)

        let plaintext = inner.marshal()
        let payloadLen = 12 + plaintext.count + 16
        let outerSkeleton = Pds1Frame(
            type: Pds1Constants.frameEncrypted,
            flags: 0,
            reserved: 0,
            timestampUs: inner.timestampUs,
            payload: Data(count: payloadLen)
        )
        let aad = outerSkeleton.encodeHeader()
        let sealed = try AES.GCM.seal(plaintext, using: key, nonce: nonce, authenticating: aad)

        var wirePayload = Data(capacity: payloadLen)
        wirePayload.append(nonceData)
        wirePayload.append(sealed.ciphertext)
        wirePayload.append(sealed.tag)
        return Pds1Frame(type: Pds1Constants.frameEncrypted, flags: 0, reserved: 0, timestampUs: inner.timestampUs, payload: wirePayload)
    }

    public func decryptFrame(_ outer: Pds1Frame) throws -> Pds1Frame {
        guard outer.type == Pds1Constants.frameEncrypted, outer.payload.count >= 12 + 20 + 16 else {
            throw Pds1CryptoError.invalidCiphertext
        }
        let nonceData = outer.payload.prefix(12)
        let expectedPrefix: [UInt8] = role == .client ? [0x48, 0x32, 0x43, 0x00] : [0x43, 0x32, 0x48, 0x00]
        guard Array(nonceData.prefix(4)) == expectedPrefix else {
            throw Pds1CryptoError.invalidCiphertext
        }
        var seq: UInt64 = 0
        for b in nonceData.dropFirst(4) { seq = (seq << 8) | UInt64(b) }

        lock.lock()
        let wantSeq = expectedRecvSeq
        if seq != wantSeq {
            lock.unlock()
            throw Pds1CryptoError.replayDetected
        }
        expectedRecvSeq &+= 1
        lock.unlock()

        let key = role == .client ? h2cKey : c2hKey
        let aad = outer.encodeHeader()
        let ctAndTag = outer.payload.dropFirst(12)
        let ct = ctAndTag.dropLast(16)
        let tag = ctAndTag.suffix(16)
        let box = try AES.GCM.SealedBox(nonce: try AES.GCM.Nonce(data: nonceData), ciphertext: ct, tag: tag)
        let plaintext = try AES.GCM.open(box, using: key, authenticating: aad)
        guard let inner = Pds1Frame.unmarshal(plaintext) else {
            throw Pds1CryptoError.decryptFailed
        }
        return inner
    }
}

/// Pure-Swift RFC 5389 STUN Binding codec matching `pkg/netutil/stun.go` and Android `StunClient`.
public enum Pds1StunCodec {
    public static let magicCookie: UInt32 = 0x2112A442

    public static func buildBindingRequest(txId: Data) -> Data {
        var out = Data(capacity: 20)
        out.append(contentsOf: [0x00, 0x01, 0x00, 0x00])
        var cookieBE = magicCookie.bigEndian
        withUnsafeBytes(of: &cookieBE) { out.append(contentsOf: $0) }
        out.append(txId.prefix(12))
        return out
    }

    public static func parseXorMappedIPv4(_ data: Data, expectedTxId: Data) -> (ip: String, port: UInt16)? {
        guard data.count >= 20 else { return nil }
        let b = [UInt8](data)
        guard b[0] == 0x01, b[1] == 0x01 else { return nil }
        let cookie = (UInt32(b[4]) << 24) | (UInt32(b[5]) << 16) | (UInt32(b[6]) << 8) | UInt32(b[7])
        guard cookie == magicCookie, Data(b[8..<20]) == expectedTxId else { return nil }
        var i = 20
        while i + 4 <= b.count {
            let attrType = (UInt16(b[i]) << 8) | UInt16(b[i + 1])
            let attrLen = Int((UInt16(b[i + 2]) << 8) | UInt16(b[i + 3]))
            let valStart = i + 4
            guard valStart + attrLen <= b.count else { break }
            if attrType == 0x0020, attrLen >= 8, b[valStart + 1] == 0x01 {
                let xPort = (UInt16(b[valStart + 2]) << 8) | UInt16(b[valStart + 3])
                let port = xPort ^ UInt16(magicCookie >> 16)
                let ip0 = b[valStart + 4] ^ UInt8((magicCookie >> 24) & 0xFF)
                let ip1 = b[valStart + 5] ^ UInt8((magicCookie >> 16) & 0xFF)
                let ip2 = b[valStart + 6] ^ UInt8((magicCookie >> 8) & 0xFF)
                let ip3 = b[valStart + 7] ^ UInt8(magicCookie & 0xFF)
                return ("\(ip0).\(ip1).\(ip2).\(ip3)", port)
            }
            i = valStart + ((attrLen + 3) & ~3)
        }
        return nil
    }
}

/// Frozen `PDU1` 14-byte Reliable UDP Packet Codec matching Go `pkg/netutil/udpconn.go` & Android `Pdu1Packet`.
public struct Pdu1Packet: Equatable {
    public static let headerSize = 14
    public static let maxDataPayload = 1180
    public static let typeData: UInt8  = 1
    public static let typeAck: UInt8   = 2
    public static let typePing: UInt8  = 3
    public static let typePong: UInt8  = 4
    public static let typeClose: UInt8 = 5

    public let type: UInt8
    public let flags: UInt8
    public let seq: UInt32
    public let sackMask: UInt32
    public let payload: Data

    public init(type: UInt8, flags: UInt8 = 0, seq: UInt32, sackMask: UInt32 = 0, payload: Data = Data()) {
        self.type = type; self.flags = flags; self.seq = seq; self.sackMask = sackMask; self.payload = payload
    }

    public func encode() -> Data {
        var out = Data(capacity: Self.headerSize + payload.count)
        out.append(contentsOf: [0x50, 0x44, 0x55, 0x31]) // "PDU1"
        out.append(type)
        out.append(flags)
        var seqBE = seq.bigEndian
        withUnsafeBytes(of: &seqBE) { out.append(contentsOf: $0) }
        var sackBE = sackMask.bigEndian
        withUnsafeBytes(of: &sackBE) { out.append(contentsOf: $0) }
        out.append(payload)
        return out
    }

    public static func decode(_ data: Data) -> Pdu1Packet? {
        guard data.count >= headerSize else { return nil }
        let b = [UInt8](data)
        guard b[0] == 0x50, b[1] == 0x44, b[2] == 0x55, b[3] == 0x31 else { return nil }
        let seq = (UInt32(b[6]) << 24) | (UInt32(b[7]) << 16) | (UInt32(b[8]) << 8) | UInt32(b[9])
        let sack = (UInt32(b[10]) << 24) | (UInt32(b[11]) << 16) | (UInt32(b[12]) << 8) | UInt32(b[13])
        return Pdu1Packet(type: b[4], flags: b[5], seq: seq, sackMask: sack, payload: data.dropFirst(headerSize))
    }
}

/// 48kHz Stereo/Mono IMA-ADPCM Decoder matching `PROTOCOL.md` FrameType `0x11`.
public enum Pds1AdpcmDecoder {
    private static let indexTable: [Int] = [-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8]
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

    private static func decodeNibble(_ nibble: UInt8, pred: inout Int, idx: inout Int) -> Int16 {
        let code = Int(nibble & 0x0F)
        let step = stepTable[idx]
        var diff = step >> 3
        if (code & 4) != 0 { diff += step }
        if (code & 2) != 0 { diff += step >> 1 }
        if (code & 1) != 0 { diff += step >> 2 }
        pred = (code & 8) != 0 ? (pred - diff) : (pred + diff)
        pred = max(-32768, min(32767, pred))
        idx = max(0, min(88, idx + indexTable[code]))
        return Int16(pred)
    }

    public static func decode(_ payload: Data) -> (sampleRate: Int, channels: Int, pcm: [Int16])? {
        guard payload.count >= 4 else { return nil }
        let b = [UInt8](payload)
        let sr = Int((UInt16(b[0]) << 8) | UInt16(b[1]))
        let ch = Int(b[2])
        let flags = b[3]
        if flags == 1 {
            let count = (b.count - 4) / 2
            var out = [Int16](repeating: 0, count: count)
            for i in 0..<count {
                let lo = UInt16(b[4 + i * 2])
                let hi = UInt16(b[4 + i * 2 + 1])
                out[i] = Int16(bitPattern: lo | (hi << 8))
            }
            return (sr, ch, out)
        }
        guard ch == 2, b.count >= 4 + 8 + 256 else { return nil }
        var pL = Int(Int16(bitPattern: UInt16(b[4]) | (UInt16(b[5]) << 8)))
        var iL = max(0, min(88, Int(b[6])))
        var pR = Int(Int16(bitPattern: UInt16(b[8]) | (UInt16(b[9]) << 8)))
        var iR = max(0, min(88, Int(b[10])))
        var pcm = [Int16]()
        pcm.reserveCapacity(512)
        for i in 0..<256 {
            let nib = b[12 + i]
            pcm.append(decodeNibble(nib & 0x0F, pred: &pL, idx: &iL))
            pcm.append(decodeNibble((nib >> 4) & 0x0F, pred: &pR, idx: &iR))
        }
        return (sr, ch, pcm)
    }
}

/// Exact algebraic viewport geometry & 0-pixel-drift coordinate mapper (matches Android `StreamViewportMath`).
public struct Pds1ViewportGeometry: Equatable {
    public let baseW: Double
    public let baseH: Double
    public let left: Double
    public let top: Double
    public let width: Double
    public let height: Double
    public let clampedPanX: Double
    public let clampedPanY: Double

    public static func compute(
        containerW: Double,
        containerH: Double,
        videoW: Double,
        videoH: Double,
        zoom: Double,
        panX: Double,
        panY: Double,
        fillScreen: Bool = true
    ) -> Pds1ViewportGeometry {
        let cw = max(1.0, containerW)
        let ch = max(1.0, containerH)
        let vw = max(1.0, videoW)
        let vh = max(1.0, videoH)
        let z = max(0.5, min(4.0, zoom))
        let baseW: Double
        let baseH: Double
        if fillScreen {
            baseW = cw; baseH = ch
        } else {
            let s = min(cw / vw, ch / vh)
            baseW = max(1.0, vw * s)
            baseH = max(1.0, vh * s)
        }
        let w = baseW * z
        let h = baseH * z
        let maxX = max(0.0, (w - cw) * 0.5)
        let maxY = max(0.0, (h - ch) * 0.5)
        let px = max(-maxX, min(maxX, panX))
        let py = max(-maxY, min(maxY, panY))
        return Pds1ViewportGeometry(
            baseW: baseW, baseH: baseH,
            left: (cw - w) * 0.5 + px,
            top: (ch - h) * 0.5 + py,
            width: w, height: h,
            clampedPanX: px, clampedPanY: py
        )
    }

    public func screenToNormalized(sx: Double, sy: Double) -> (nx: Double, ny: Double)? {
        guard width > 0, height > 0, sx >= left, sx <= left + width, sy >= top, sy <= top + height else {
            return nil
        }
        return (
            max(0.0, min(1.0, (sx - left) / width)),
            max(0.0, min(1.0, (sy - top) / height))
        )
    }
}
