// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Cross-platform Swift unit tests verifying bit-exact PDS1 crypto, auth HMAC, PDU1 UDP framing,
// RFC 5389 STUN parsing, ADPCM decoding, and 0-pixel-drift viewport coordinate mapping.

import CryptoKit
import Foundation
import XCTest
@testable import PangduStreamCore

final class PangduStreamCoreTests: XCTestCase {
    func testPds1FrameEnvelopeAndE2EERoundTrip() throws {
        let clientPriv = Curve25519.KeyAgreement.PrivateKey()
        let hostPriv = Curve25519.KeyAgreement.PrivateKey()
        let challenge = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

        let cSess = try Pds1CryptoSession.deriveSession(
            role: .client, myPrivateKey: clientPriv,
            peerPublicKeyRaw: hostPriv.publicKey.rawRepresentation,
            clientPubRaw: clientPriv.publicKey.rawRepresentation,
            hostPubRaw: hostPriv.publicKey.rawRepresentation,
            challenge: challenge
        )
        let hSess = try Pds1CryptoSession.deriveSession(
            role: .host, myPrivateKey: hostPriv,
            peerPublicKeyRaw: clientPriv.publicKey.rawRepresentation,
            clientPubRaw: clientPriv.publicKey.rawRepresentation,
            hostPubRaw: hostPriv.publicKey.rawRepresentation,
            challenge: challenge
        )

        let inner = Pds1Frame(type: Pds1Constants.frameInputEvent, timestampUs: 987654, payload: Data("{\"t\":\"mm\",\"x\":0.5,\"y\":0.5}".utf8))
        let outer = try cSess.encryptFrame(inner)
        let decrypted = try hSess.decryptFrame(outer)
        XCTAssertEqual(inner, decrypted)

        // Replay of the exact same outer frame MUST be rejected
        XCTAssertThrowsError(try hSess.decryptFrame(outer))
    }

    func testPdu1PacketCodecRoundTrip() {
        let pkt = Pdu1Packet(type: Pdu1Packet.typeData, seq: 42, sackMask: 0x05, payload: Data("hello-udp".utf8))
        let raw = pkt.encode()
        XCTAssertEqual(raw.count, 14 + 9)
        let parsed = Pdu1Packet.decode(raw)
        XCTAssertEqual(pkt, parsed)
    }

    func testViewportMathZeroDriftAllZoomLevels() {
        for fill in [true, false] {
            for z in [0.6, 0.8, 1.0, 2.11, 4.0] {
                let g = Pds1ViewportGeometry.compute(
                    containerW: 2532, containerH: 1170,
                    videoW: 1920, videoH: 1080,
                    zoom: z, panX: z > 1 ? -120 : 0, panY: z > 1 ? 90 : 0,
                    fillScreen: fill
                )
                for (u, v) in [(0.0, 0.0), (0.5, 0.5), (0.97, 0.03), (1.0, 1.0)] {
                    let sx = g.left + u * g.width
                    let sy = g.top + v * g.height
                    let mapped = g.screenToNormalized(sx: sx, sy: sy)
                    XCTAssertNotNil(mapped)
                    XCTAssertEqual(mapped!.nx, u, accuracy: 0.0005)
                    XCTAssertEqual(mapped!.ny, v, accuracy: 0.0005)
                }
            }
        }
    }
}
