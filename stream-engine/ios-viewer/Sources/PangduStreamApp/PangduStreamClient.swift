// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Native iOS / iPadOS PangduStream v1 Transport (LAN IPv4 :21128 -> Tailscale Mesh -> Signaling/Blind E2EE Relay :21127)
// + Zero-Copy AVSampleBufferDisplayLayer H.264 60FPS Renderer + AVAudioEngine Audio Player.

#if canImport(UIKit)
import AVFoundation
import CoreMedia
import CryptoKit
import Foundation
import Network
import UIKit

public struct StreamConnectParams {
    public var deviceCode: String
    public var password: String
    public var lanIp: String
    public var meshIp: String
    public var streamPort: UInt16 = Pds1Constants.defaultStreamPort
    public var signalServer: String
    public var relayServer: String
    public var forceRelay: Bool = false

    public init(deviceCode: String, password: String, lanIp: String, meshIp: String, signalServer: String, relayServer: String, forceRelay: Bool = false) {
        self.deviceCode = deviceCode; self.password = password; self.lanIp = lanIp; self.meshIp = meshIp
        self.signalServer = signalServer; self.relayServer = relayServer; self.forceRelay = forceRelay
    }
}

/// Hardware zero-copy Annex-B H.264 -> AVSampleBufferDisplayLayer renderer (iOS VideoToolbox backed).
public final class AppleH264DisplayView: UIView {
    public override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }
    public var displayLayer: AVSampleBufferDisplayLayer { layer as! AVSampleBufferDisplayLayer }

    private var formatDesc: CMVideoFormatDescription?
    private var lastSps: Data?
    private var lastPps: Data?
    public var onVideoSizeChanged: ((Int, Int) -> Void)?

    public override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .clear
        displayLayer.videoGravity = .resize
    }
    required init?(coder: NSCoder) { fatalError() }

    public func flush() {
        displayLayer.flush()
    }

    public func submitAnnexB(_ annexB: Data) {
        let nalus = Self.splitAnnexB(annexB)
        var sps: Data?
        var pps: Data?
        var slices: [Data] = []
        for n in nalus where !n.isEmpty {
            let ntype = n[0] & 0x1F
            if ntype == 7 { sps = n }
            else if ntype == 8 { pps = n }
            else if ntype == 5 || ntype == 1 { slices.append(n) }
        }
        if let s = sps, let p = pps, (s != lastSps || p != lastPps || formatDesc == nil) {
            if let fd = Self.makeFormatDesc(sps: s, pps: p) {
                formatDesc = fd
                lastSps = s; lastPps = p
                let dims = CMVideoFormatDescriptionGetDimensions(fd)
                DispatchQueue.main.async { [weak self] in
                    self?.onVideoSizeChanged?(Int(dims.width), Int(dims.height))
                }
            }
        }
        guard let fd = formatDesc, !slices.isEmpty else { return }

        // Pack AVCC 4-byte length-prefixed slices into CMSampleBuffer
        var avcc = Data()
        for sl in slices {
            var lenBE = UInt32(sl.count).bigEndian
            withUnsafeBytes(of: &lenBE) { avcc.append(contentsOf: $0) }
            avcc.append(sl)
        }
        var blockBuf: CMBlockBuffer?
        let status = avcc.withUnsafeBytes { raw -> OSStatus in
            guard let base = raw.baseAddress else { return -1 }
            var bb: CMBlockBuffer?
            let st1 = CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: avcc.count, blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0, dataLength: avcc.count, flags: 0, blockBufferOut: &bb)
            guard st1 == kCMBlockBufferNoErr, let b = bb else { return st1 }
            let st2 = CMBlockBufferReplaceDataBytes(with: base, blockBuffer: b, offsetIntoDestination: 0, dataLength: avcc.count)
            blockBuf = b
            return st2
        }
        guard status == kCMBlockBufferNoErr, let bb = blockBuf else { return }

        var sampleBuf: CMSampleBuffer?
        var sizeArray = [avcc.count]
        guard CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: bb, formatDescription: fd, sampleCount: 1, sampleTimingEntryCount: 0, sampleTimingArray: nil, sampleSizeEntryCount: 1, sampleSizeArray: &sizeArray, sampleBufferOut: &sampleBuf) == noErr,
              let sb = sampleBuf else { return }

        if let arr = CMSampleBufferGetSampleAttachmentsArray(sb, createIfNecessary: true) {
            let dict = unsafeBitCast(CFArrayGetValueAtIndex(arr, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(dict, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(), Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        if displayLayer.status == .failed { displayLayer.flush() }
        displayLayer.enqueue(sb)
    }

    private static func splitAnnexB(_ data: Data) -> [Data] {
        let bytes = [UInt8](data)
        var starts: [(Int, Int)] = []
        var i = 0
        while i + 3 <= bytes.count {
            if bytes[i] == 0 && bytes[i + 1] == 0 {
                if bytes[i + 2] == 1 { starts.append((i, 3)); i += 3; continue }
                if i + 4 <= bytes.count && bytes[i + 2] == 0 && bytes[i + 3] == 1 { starts.append((i, 4)); i += 4; continue }
            }
            i += 1
        }
        var out: [Data] = []
        for idx in 0..<starts.count {
            let start = starts[idx].0 + starts[idx].1
            let end = (idx + 1 < starts.count) ? starts[idx + 1].0 : bytes.count
            if end > start { out.append(Data(bytes[start..<end])) }
        }
        return out
    }

    private static func makeFormatDesc(sps: Data, pps: Data) -> CMVideoFormatDescription? {
        var fd: CMVideoFormatDescription?
        let st = sps.withUnsafeBytes { sBuf in
            pps.withUnsafeBytes { pBuf -> OSStatus in
                guard let sPtr = sBuf.bindMemory(to: UInt8.self).baseAddress,
                      let pPtr = pBuf.bindMemory(to: UInt8.self).baseAddress else { return -1 }
                let ptrs: [UnsafePointer<UInt8>] = [sPtr, pPtr]
                let sizes: [Int] = [sps.count, pps.count]
                return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                    allocator: kCFAllocatorDefault,
                    parameterSetCount: 2,
                    parameterSetPointers: ptrs,
                    parameterSetSizes: sizes,
                    nalUnitHeaderLength: 4,
                    formatDescriptionOut: &fd
                )
            }
        }
        return st == noErr ? fd : nil
    }
}

/// Real-time 48kHz stereo AVAudioEngine player for `AUDIO_ADPCM` frames.
public final class AppleAdpcmAudioPlayer {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let format = AVAudioFormat(standardFormatWithSampleRate: 48_000, channels: 2)!
    public var muted = false

    public init() {
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .default, options: [.mixWithOthers])
        try? AVAudioSession.sharedInstance().setActive(true)
        try? engine.start()
        player.play()
    }

    public func submit(_ payload: Data) {
        guard !muted, let decoded = Pds1AdpcmDecoder.decode(payload), decoded.channels == 2 else { return }
        let frames = decoded.pcm.count / 2
        guard frames > 0, let buf = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(frames)) else { return }
        buf.frameLength = AVAudioFrameCount(frames)
        if let chL = buf.floatChannelData?[0], let chR = buf.floatChannelData?[1] {
            for i in 0..<frames {
                chL[i] = Float(decoded.pcm[i * 2]) / 32768.0
                chR[i] = Float(decoded.pcm[i * 2 + 1]) / 32768.0
            }
            player.scheduleBuffer(buf, completionHandler: nil)
        }
    }

    public func stop() {
        player.stop()
        engine.stop()
    }
}

/// Thread-safe synchronous BSD TCP socket wrapper for clean, low-latency PDS1 framing on iOS.
final class PosixTcpClient {
    private var fd: Int32 = -1
    private let writeLock = NSLock()

    func connect(host: String, port: UInt16, timeoutSec: Int = 5) -> Bool {
        var hints = addrinfo(ai_flags: 0, ai_family: AF_UNSPEC, ai_socktype: SOCK_STREAM, ai_protocol: IPPROTO_TCP, ai_addrlen: 0, ai_canonname: nil, ai_addr: nil, ai_next: nil)
        var res: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, "\(port)", &hints, &res) == 0, let first = res else { return false }
        defer { freeaddrinfo(res) }

        var cur: UnsafeMutablePointer<addrinfo>? = first
        while let info = cur {
            let s = socket(info.pointee.ai_family, info.pointee.ai_socktype, info.pointee.ai_protocol)
            if s >= 0 {
                var one: Int32 = 1
                setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
                var tv = timeval(tv_sec: timeoutSec, tv_usec: 0)
                setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
                if Darwin.connect(s, info.pointee.ai_addr, info.pointee.ai_addrlen) == 0 {
                    // Clear read timeout for streaming after connect
                    var zero = timeval(tv_sec: 0, tv_usec: 0)
                    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &zero, socklen_t(MemoryLayout<timeval>.size))
                    fd = s
                    return true
                }
                Darwin.close(s)
            }
            cur = info.pointee.ai_next
        }
        return false
    }

    func sendAll(_ data: Data) -> Bool {
        writeLock.lock()
        defer { writeLock.unlock() }
        guard fd >= 0 else { return false }
        return data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return false }
            var off = 0
            while off < raw.count {
                let n = Darwin.send(fd, base.advanced(by: off), raw.count - off, 0)
                if n <= 0 { return false }
                off += n
            }
            return true
        }
    }

    func readExact(_ count: Int) -> Data? {
        guard fd >= 0 else { return nil }
        var data = Data(count: count)
        let ok = data.withUnsafeMutableBytes { raw -> Bool in
            guard let base = raw.baseAddress else { return false }
            var off = 0
            while off < count {
                let n = Darwin.recv(fd, base.advanced(by: off), count - off, 0)
                if n <= 0 { return false }
                off += n
            }
            return true
        }
        return ok ? data : nil
    }

    func readLine() -> String? {
        var bytes: [UInt8] = []
        while bytes.count < 16_384 {
            guard let one = readExact(1) else { return nil }
            let ch = one[0]
            if ch == 0x0A { break }
            if ch != 0x0D { bytes.append(ch) }
        }
        return String(bytes: bytes, encoding: .utf8)
    }

    func readFrame() -> Pds1Frame? {
        guard let hdr = readExact(Pds1Constants.headerSize),
              let parsed = Pds1Frame.decodeHeader(hdr),
              let body = readExact(parsed.length) else { return nil }
        return Pds1Frame(type: parsed.type, flags: parsed.flags, reserved: parsed.reserved, timestampUs: parsed.tsUs, payload: body)
    }

    func close() {
        if fd >= 0 {
            Darwin.shutdown(fd, SHUT_RDWR)
            Darwin.close(fd)
            fd = -1
        }
    }
}

/// Observable PangduStream Client Session powering SwiftUI iOS / iPadOS Viewer.
public final class PangduStreamSessionModel: ObservableObject {
    @Published public var isConnected = false
    @Published public var statusText = "待连接"
    @Published public var route: Pds1Route = .lan
    @Published public var rttMs: Int = -1
    @Published public var fps: Int = 0
    @Published public var mbps: Double = 0.0
    @Published public var preset: Pds1QualityPreset = .balanced
    @Published public var hostName: String = ""
    @Published public var videoWidth: Int = 1920
    @Published public var videoHeight: Int = 1080
    @Published public var audioMuted = false

    private var tcp: PosixTcpClient?
    private var crypto: Pds1CryptoSession?
    private let audio = AppleAdpcmAudioPlayer()
    public weak var displayView: AppleH264DisplayView?
    private var running = false
    private var rxFrames = 0
    private var rxBytes = 0

    public init() {}

    public func connect(_ params: StreamConnectParams) {
        disconnect()
        running = true
        statusText = "正在探测最佳传输链路…"
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.runLoop(params)
        }
    }

    public func disconnect() {
        running = false
        tcp?.close()
        tcp = nil
        crypto = nil
        DispatchQueue.main.async {
            self.isConnected = false
            self.statusText = "已断开"
        }
    }

    private func runLoop(_ params: StreamConnectParams) {
        let client = PosixTcpClient()
        var chosenRoute: Pds1Route = .lan
        var connected = false

        if !params.forceRelay && !params.lanIp.isEmpty {
            DispatchQueue.main.async { self.statusText = "正在尝试局域网直连 \(params.lanIp)…" }
            if client.connect(host: params.lanIp, port: params.streamPort, timeoutSec: 2) {
                chosenRoute = .lan; connected = true
            }
        }
        if !connected && !params.forceRelay && !params.meshIp.isEmpty {
            DispatchQueue.main.async { self.statusText = "正在尝试 Mesh 直连 \(params.meshIp)…" }
            if client.connect(host: params.meshIp, port: params.streamPort, timeoutSec: 2) {
                chosenRoute = .mesh; connected = true
            }
        }
        if !connected && !params.signalServer.isEmpty && !params.deviceCode.isEmpty {
            let parts = params.signalServer.split(separator: ":")
            let sigHost = String(parts.first ?? "")
            let sigPort = UInt16(parts.count > 1 ? String(parts[1]) : "") ?? Pds1Constants.defaultSignalPort
            DispatchQueue.main.async { self.statusText = "正在通过信令 \(sigHost):\(sigPort) 建连…" }
            let sig = PosixTcpClient()
            if sig.connect(host: sigHost, port: sigPort, timeoutSec: 6) {
                defer { sig.close() }
                let req: [String: Any] = [
                    "type": "dial_peer",
                    "deviceCode": params.deviceCode,
                    "clientName": UIDevice.current.name,
                    "preferRelay": params.forceRelay
                ]
                if let reqData = try? JSONSerialization.data(withJSONObject: req),
                   sig.sendAll(reqData + Data([0x0A])),
                   let respLine = sig.readLine(),
                   let respData = respLine.data(using: .utf8),
                   let resp = try? JSONSerialization.jsonObject(with: respData) as? [String: Any],
                   (resp["ok"] as? Bool) == true,
                   let token = resp["relayToken"] as? String {
                    let relStr = !params.relayServer.isEmpty ? params.relayServer : ((resp["relayAddr"] as? String) ?? "\(sigHost):\(Pds1Constants.defaultRelayPort)")
                    let rParts = relStr.split(separator: ":")
                    let rHost = String(rParts.first ?? Substring(sigHost))
                    let rPort = UInt16(rParts.count > 1 ? String(rParts[1]) : "") ?? Pds1Constants.defaultRelayPort
                    if client.connect(host: rHost, port: rPort, timeoutSec: 8),
                       let helloLine = "{\"token\":\"\(token)\"}\n".data(using: .utf8),
                       client.sendAll(helloLine) {
                        chosenRoute = .relay
                        connected = true
                    }
                }
            }
        }

        guard connected else {
            DispatchQueue.main.async { self.statusText = "连接失败：请确认电脑端已开启或检查地址" }
            return
        }
        self.tcp = client

        // X25519 + HKDF-SHA256 + AES-256-GCM Handshake (exact PROTOCOL.md v1)
        let priv = Curve25519.KeyAgreement.PrivateKey()
        let pubRaw = priv.publicKey.rawRepresentation
        let initPreset = chosenRoute.defaultInitialPreset
        let helloObj: [String: Any] = [
            "v": 1,
            "clientPub": pubRaw.base64EncodedString(),
            "clientName": UIDevice.current.name,
            "wantAudio": true,
            "initialPreset": initPreset.rawValue
        ]
        guard let helloPayload = try? JSONSerialization.data(withJSONObject: helloObj),
              client.sendAll(Pds1Frame(type: Pds1Constants.frameHello, payload: helloPayload).marshal()),
              let hostHelloFrame = client.readFrame(),
              hostHelloFrame.type == Pds1Constants.frameHello,
              let hostHello = try? JSONSerialization.jsonObject(with: hostHelloFrame.payload) as? [String: Any],
              let hostPubB64 = hostHello["hostPub"] as? String,
              let hostPubRaw = Data(base64Encoded: hostPubB64),
              let challenge = hostHello["challenge"] as? String,
              let sessCrypto = try? Pds1CryptoSession.deriveSession(
                role: .client, myPrivateKey: priv, peerPublicKeyRaw: hostPubRaw,
                clientPubRaw: pubRaw, hostPubRaw: hostPubRaw, challenge: challenge
              ) else {
            client.close()
            DispatchQueue.main.async { self.statusText = "E2EE 密钥协商失败" }
            return
        }
        self.crypto = sessCrypto

        let effCode = (hostHello["deviceCode"] as? String) ?? params.deviceCode
        let proof = Pds1CryptoSession.computeAuthProof(password: params.password, challenge: challenge, deviceCode: effCode)
        let authReq: [String: Any] = ["mode": "password", "proof": proof]
        guard let authBytes = try? JSONSerialization.data(withJSONObject: authReq),
              let encAuth = try? sessCrypto.encryptFrame(Pds1Frame(type: Pds1Constants.frameAuth, payload: authBytes)),
              client.sendAll(encAuth.marshal()),
              let encResp = client.readFrame(),
              let respInner = try? sessCrypto.decryptFrame(encResp),
              respInner.type == Pds1Constants.frameAuth,
              let authResp = try? JSONSerialization.jsonObject(with: respInner.payload) as? [String: Any],
              (authResp["ok"] as? Bool) == true else {
            client.close()
            DispatchQueue.main.async { self.statusText = "连接密码不正确或认证被拒" }
            return
        }

        let hName = (hostHello["hostName"] as? String) ?? "Remote PC"
        let w = (authResp["width"] as? Int) ?? 1920
        let h = (authResp["height"] as? Int) ?? 1080
        DispatchQueue.main.async {
            self.route = chosenRoute
            self.preset = initPreset
            self.hostName = hName
            self.videoWidth = w
            self.videoHeight = h
            self.isConnected = true
            self.statusText = "已连接"
        }

        // Periodic 1.5s PING & stats timer
        let timer = DispatchSource.makeTimerSource(queue: .global(qos: .utility))
        timer.schedule(deadline: .now() + 0.3, repeating: 1.5)
        timer.setEventHandler { [weak self] in
            guard let self = self, self.running else { return }
            let nowUs = DispatchTime.now().uptimeNanoseconds / 1_000
            var p = Data(capacity: 8)
            var tsBE = nowUs.bigEndian
            withUnsafeBytes(of: &tsBE) { p.append(contentsOf: $0) }
            self.sendEncrypted(Pds1Frame(type: Pds1Constants.framePing, timestampUs: nowUs, payload: p))
            let f = self.rxFrames; self.rxFrames = 0
            let b = self.rxBytes; self.rxBytes = 0
            DispatchQueue.main.async {
                self.fps = Int(Double(f) / 1.5)
                self.mbps = (Double(b) * 8.0) / (1.5 * 1_000_000.0)
            }
        }
        timer.resume()
        defer { timer.cancel() }

        while running, let rawOuter = client.readFrame() {
            rxBytes += Pds1Constants.headerSize + rawOuter.payload.count
            guard let inner = try? sessCrypto.decryptFrame(rawOuter) else { break }
            switch inner.type {
            case Pds1Constants.frameVideoH264:
                rxFrames += 1
                displayView?.submitAnnexB(inner.payload)
            case Pds1Constants.frameAudioAdpcm:
                audio.submit(inner.payload)
            case Pds1Constants.framePong:
                if inner.payload.count >= 8 {
                    let b = [UInt8](inner.payload)
                    var sentUs: UInt64 = 0
                    for i in 0..<8 { sentUs = (sentUs << 8) | UInt64(b[i]) }
                    let nowUs = DispatchTime.now().uptimeNanoseconds / 1_000
                    let ms = nowUs >= sentUs ? Int((nowUs - sentUs) / 1_000) : 0
                    DispatchQueue.main.async { self.rttMs = min(ms, 60_000) }
                }
            case Pds1Constants.frameControlEvent:
                if let obj = try? JSONSerialization.jsonObject(with: inner.payload) as? [String: Any],
                   (obj["ev"] as? String) == "clipboard_data",
                   let text = obj["text"] as? String {
                    DispatchQueue.main.async { UIPasteboard.general.string = text }
                }
            default:
                break
            }
        }
        disconnect()
    }

    public func sendEncrypted(_ inner: Pds1Frame) {
        guard let c = crypto, let t = tcp, let outer = try? c.encryptFrame(inner) else { return }
        _ = t.sendAll(outer.marshal())
    }

    public func sendInput(_ dict: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: dict) else { return }
        sendEncrypted(Pds1Frame(type: Pds1Constants.frameInputEvent, payload: data))
    }

    public func sendControl(_ dict: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: dict) else { return }
        sendEncrypted(Pds1Frame(type: Pds1Constants.frameControlCmd, payload: data))
    }

    public func setQuality(_ q: Pds1QualityPreset) {
        preset = q
        sendControl(["cmd": "set_quality", "preset": q.rawValue])
    }

    public func toggleMute() {
        audioMuted.toggle()
        audio.muted = audioMuted
        sendControl(["cmd": "audio_mute", "muted": audioMuted])
    }
}
#endif
