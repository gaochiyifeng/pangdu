// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).

package pds1

import (
	"bytes"
	"crypto/hkdf"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"math"
	"testing"
)

func TestFrameWireFormatExact20ByteBigEndian(t *testing.T) {
	payload := []byte{0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0, 0x1F}
	ts := uint64(0x0102030405060708)
	in := Frame{
		Type:        FrameVideoH264,
		Flags:       FlagVideoKeyframe,
		Reserved:    0x0000,
		TimestampUs: ts,
		Payload:     payload,
	}

	raw, err := MarshalFrame(in)
	if err != nil {
		t.Fatalf("MarshalFrame failed: %v", err)
	}
	if len(raw) != HeaderSize+len(payload) {
		t.Fatalf("expected length %d, got %d", HeaderSize+len(payload), len(raw))
	}

	// Verify exact byte positions per PROTOCOL.md Section 1.
	if string(raw[0:4]) != "PDS1" {
		t.Fatalf("bad magic: %q", raw[0:4])
	}
	if raw[4] != FrameVideoH264 {
		t.Fatalf("bad frame type: 0x%02x", raw[4])
	}
	if raw[5] != FlagVideoKeyframe {
		t.Fatalf("bad flags: 0x%02x", raw[5])
	}
	if binary.BigEndian.Uint16(raw[6:8]) != 0 {
		t.Fatalf("expected reserved=0")
	}
	if binary.BigEndian.Uint32(raw[8:12]) != uint32(len(payload)) {
		t.Fatalf("bad payload length: %d", binary.BigEndian.Uint32(raw[8:12]))
	}
	if binary.BigEndian.Uint64(raw[12:20]) != ts {
		t.Fatalf("bad timestamp: 0x%x", binary.BigEndian.Uint64(raw[12:20]))
	}
	if !bytes.Equal(raw[20:], payload) {
		t.Fatalf("payload mismatch")
	}

	// Roundtrip via ReadFrame / WriteFrame across all defined frame types.
	var buf bytes.Buffer
	types := []uint8{
		FrameHello, FrameAuth, FrameEncrypted,
		FrameVideoH264, FrameAudioADPCM,
		FrameInputEvent, FrameControlCmd, FrameControlEvent,
		FramePing, FramePong,
	}
	for i, ft := range types {
		f := Frame{
			Type:        ft,
			Flags:       uint8(i % 2),
			TimestampUs: uint64(1000 + i),
			Payload:     []byte{byte(i), byte(ft)},
		}
		if err := WriteFrame(&buf, f); err != nil {
			t.Fatalf("WriteFrame(%s) failed: %v", FrameTypeName(ft), err)
		}
	}
	for i, ft := range types {
		got, err := ReadFrame(&buf)
		if err != nil {
			t.Fatalf("ReadFrame(%s) failed: %v", FrameTypeName(ft), err)
		}
		if got.Type != ft || got.Flags != uint8(i%2) || got.TimestampUs != uint64(1000+i) {
			t.Fatalf("frame %d mismatch: %+v", i, got)
		}
		if !bytes.Equal(got.Payload, []byte{byte(i), byte(ft)}) {
			t.Fatalf("frame %d payload mismatch: %x", i, got.Payload)
		}
	}
}

func TestFrameRejectsBadMagicAndOversizedPayload(t *testing.T) {
	badMagic := make([]byte, HeaderSize)
	copy(badMagic[0:4], "BAD!")
	if _, err := ReadFrame(bytes.NewReader(badMagic)); !errors.Is(err, ErrInvalidMagic) {
		t.Fatalf("expected ErrInvalidMagic, got %v", err)
	}

	oversized := make([]byte, HeaderSize)
	copy(oversized[0:4], "PDS1")
	oversized[4] = FrameVideoH264
	binary.BigEndian.PutUint32(oversized[8:12], MaxPayloadLength+1)
	if _, err := ReadFrame(bytes.NewReader(oversized)); !errors.Is(err, ErrPayloadTooLarge) {
		t.Fatalf("expected ErrPayloadTooLarge, got %v", err)
	}

	if _, err := EncodeHeaderWithLength(FrameVideoH264, 0, 0, MaxPayloadLength+1, 1); !errors.Is(err, ErrPayloadTooLarge) {
		t.Fatalf("expected EncodeHeaderWithLength ErrPayloadTooLarge, got %v", err)
	}
}

func TestPingPongPayloadCodec(t *testing.T) {
	ping := EncodePingPayload(9876543210)
	gotTs, err := DecodePingPayload(ping)
	if err != nil || gotTs != 9876543210 {
		t.Fatalf("DecodePingPayload got (%d, %v)", gotTs, err)
	}

	pong := EncodePongPayload(9876543210, 598, 4200)
	ts, fpsX10, kbps, err := DecodePongPayload(pong)
	if err != nil || ts != 9876543210 || fpsX10 != 598 || kbps != 4200 {
		t.Fatalf("DecodePongPayload got (%d, %d, %d, %v)", ts, fpsX10, kbps, err)
	}
}

func TestX25519HKDFKeyDerivationVerbatim(t *testing.T) {
	clientPriv, err := GenerateX25519Key()
	if err != nil {
		t.Fatalf("GenerateX25519Key client: %v", err)
	}
	hostPriv, err := GenerateX25519Key()
	if err != nil {
		t.Fatalf("GenerateX25519Key host: %v", err)
	}
	challenge, err := GenerateChallengeHex()
	if err != nil {
		t.Fatalf("GenerateChallengeHex: %v", err)
	}
	if len(challenge) != 64 {
		t.Fatalf("expected 64-char hex challenge, got %d", len(challenge))
	}

	clientPubB64 := EncodePublicKeyBase64(clientPriv.PublicKey())
	hostPubB64 := EncodePublicKeyBase64(hostPriv.PublicKey())

	clientPubParsed, clientPubRaw, err := DecodePublicKeyBase64(clientPubB64)
	if err != nil {
		t.Fatalf("DecodePublicKeyBase64 client: %v", err)
	}
	hostPubParsed, hostPubRaw, err := DecodePublicKeyBase64(hostPubB64)
	if err != nil {
		t.Fatalf("DecodePublicKeyBase64 host: %v", err)
	}

	clientKeys, err := DeriveSessionKeys(clientPriv, hostPubParsed, clientPubRaw, hostPubRaw, challenge)
	if err != nil {
		t.Fatalf("client DeriveSessionKeys: %v", err)
	}
	hostKeys, err := DeriveSessionKeys(hostPriv, clientPubParsed, clientPubRaw, hostPubRaw, challenge)
	if err != nil {
		t.Fatalf("host DeriveSessionKeys: %v", err)
	}

	if !bytes.Equal(clientKeys.Salt, hostKeys.Salt) {
		t.Fatalf("salt mismatch")
	}
	if !bytes.Equal(clientKeys.C2HKey, hostKeys.C2HKey) {
		t.Fatalf("c2hKey mismatch between client and host")
	}
	if !bytes.Equal(clientKeys.H2CKey, hostKeys.H2CKey) {
		t.Fatalf("h2cKey mismatch between client and host")
	}
	if bytes.Equal(clientKeys.C2HKey, clientKeys.H2CKey) {
		t.Fatalf("c2hKey and h2cKey must be distinct")
	}

	// Cross-verify verbatim against PROTOCOL.md Section 2.3 specification independently.
	shared, _ := clientPriv.ECDH(hostPubParsed)
	h := sha256.New()
	h.Write([]byte("PDS1-KEY-V1|"))
	h.Write(clientPubRaw)
	h.Write(hostPubRaw)
	h.Write([]byte(challenge))
	expectedSalt := h.Sum(nil)
	expectedC2H, _ := hkdf.Key(sha256.New, shared, expectedSalt, "pds1-c2h-aes256gcm", 32)
	expectedH2C, _ := hkdf.Key(sha256.New, shared, expectedSalt, "pds1-h2c-aes256gcm", 32)

	if !bytes.Equal(clientKeys.C2HKey, expectedC2H) {
		t.Fatalf("c2hKey does not match PROTOCOL.md formula")
	}
	if !bytes.Equal(clientKeys.H2CKey, expectedH2C) {
		t.Fatalf("h2cKey does not match PROTOCOL.md formula")
	}
}

func TestAES256GCMRoundtripTamperAndReplayRejection(t *testing.T) {
	clientPriv, _ := GenerateX25519Key()
	hostPriv, _ := GenerateX25519Key()
	challenge, _ := GenerateChallengeHex()

	cPubRaw := clientPriv.PublicKey().Bytes()
	hPubRaw := hostPriv.PublicKey().Bytes()

	cKeys, err := DeriveSessionKeys(clientPriv, hostPriv.PublicKey(), cPubRaw, hPubRaw, challenge)
	if err != nil {
		t.Fatalf("DeriveSessionKeys client: %v", err)
	}
	hKeys, err := DeriveSessionKeys(hostPriv, clientPriv.PublicKey(), cPubRaw, hPubRaw, challenge)
	if err != nil {
		t.Fatalf("DeriveSessionKeys host: %v", err)
	}

	clientCipher, err := NewCipherSession(RoleClient, cKeys)
	if err != nil {
		t.Fatalf("NewCipherSession client: %v", err)
	}
	hostCipher, err := NewCipherSession(RoleHost, hKeys)
	if err != nil {
		t.Fatalf("NewCipherSession host: %v", err)
	}

	// 1. Client -> Host encrypted frame + nonce prefix & monotonic counter verification.
	inner1 := Frame{
		Type:        FrameControlCmd,
		TimestampUs: 123456,
		Payload:     []byte(`{"cmd":"request_idr"}`),
	}
	outer1, hdr1, err := clientCipher.SealFrame(inner1)
	if err != nil {
		t.Fatalf("SealFrame 1: %v", err)
	}
	if outer1.Type != FrameEncrypted {
		t.Fatalf("expected outer type 0x03, got 0x%02x", outer1.Type)
	}
	if !bytes.Equal(outer1.Payload[:4], DirPrefixC2H[:]) {
		t.Fatalf("expected C2H\\0 prefix, got %x", outer1.Payload[:4])
	}
	if seq1 := binary.BigEndian.Uint64(outer1.Payload[4:12]); seq1 != 1 {
		t.Fatalf("expected first seq=1, got %d", seq1)
	}

	// 2. Tamper outer 20B header (AAD) -> MUST FAIL and NOT advance replay counter!
	tamperedHdr := hdr1
	tamperedHdr[19] ^= 0x01
	if _, err := hostCipher.OpenFrame(outer1, tamperedHdr); !errors.Is(err, ErrDecryptFailed) {
		t.Fatalf("expected ErrDecryptFailed on tampered outer header AAD, got %v", err)
	}

	// 3. Tamper ciphertext byte -> MUST FAIL and NOT advance replay counter!
	tamperedOuter := outer1
	tamperedOuter.Payload = append([]byte(nil), outer1.Payload...)
	tamperedOuter.Payload[len(tamperedOuter.Payload)-1] ^= 0x80
	if _, err := hostCipher.OpenFrame(tamperedOuter, hdr1); !errors.Is(err, ErrDecryptFailed) {
		t.Fatalf("expected ErrDecryptFailed on tampered ciphertext, got %v", err)
	}

	// 4. Cross-direction reflection (client opening its own C2H frame) -> MUST FAIL with ErrDirectionMismatch!
	if _, err := clientCipher.OpenFrame(outer1, hdr1); !errors.Is(err, ErrDirectionMismatch) {
		t.Fatalf("expected ErrDirectionMismatch on reflected C2H frame, got %v", err)
	}

	// 5. Genuine frame still decrypts cleanly after rejected tamper attempts!
	opened1, err := hostCipher.OpenFrame(outer1, hdr1)
	if err != nil {
		t.Fatalf("OpenFrame genuine 1 failed: %v", err)
	}
	if opened1.Type != inner1.Type || !bytes.Equal(opened1.Payload, inner1.Payload) {
		t.Fatalf("decrypted inner frame mismatch: %+v", opened1)
	}

	// 6. Replay of exact same outer1 -> MUST FAIL with ErrReplayOrOutOfOrder!
	if _, err := hostCipher.OpenFrame(outer1, hdr1); !errors.Is(err, ErrReplayOrOutOfOrder) {
		t.Fatalf("expected ErrReplayOrOutOfOrder on replay, got %v", err)
	}

	// 7. Host -> Client encrypted video frame with H2C\0 prefix.
	innerH2C := Frame{
		Type:        FrameVideoH264,
		Flags:       FlagVideoKeyframe,
		TimestampUs: 777777,
		Payload:     []byte{0, 0, 0, 1, 0x67, 0x42, 0xC0, 0x1F},
	}
	outerH2C, hdrH2C, err := hostCipher.SealFrame(innerH2C)
	if err != nil {
		t.Fatalf("host SealFrame: %v", err)
	}
	if !bytes.Equal(outerH2C.Payload[:4], DirPrefixH2C[:]) {
		t.Fatalf("expected H2C\\0 prefix, got %x", outerH2C.Payload[:4])
	}
	openedH2C, err := clientCipher.OpenFrame(outerH2C, hdrH2C)
	if err != nil {
		t.Fatalf("client OpenFrame: %v", err)
	}
	if openedH2C.Type != FrameVideoH264 || openedH2C.Flags != FlagVideoKeyframe || !bytes.Equal(openedH2C.Payload, innerH2C.Payload) {
		t.Fatalf("H2C decrypted frame mismatch: %+v", openedH2C)
	}
}

func TestPasswordAuthProofHMAC(t *testing.T) {
	pw := "SuperSecret!密码2026"
	challenge := "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
	code := "000000000"

	proof := ComputeAuthProof(pw, challenge, code)

	// Independent reference calculation per PROTOCOL.md Section 2.4.
	mac := hmac.New(sha256.New, []byte(pw))
	mac.Write([]byte("pds1-auth-v1|" + challenge + "|" + code))
	expected := hex.EncodeToString(mac.Sum(nil))
	if proof != expected {
		t.Fatalf("proof mismatch:\ngot:  %s\nwant: %s", proof, expected)
	}

	if !VerifyAuthProof(pw, challenge, code, proof) {
		t.Fatalf("VerifyAuthProof rejected valid proof")
	}
	if VerifyAuthProof("wrong-password", challenge, code, proof) {
		t.Fatalf("VerifyAuthProof accepted wrong password")
	}
	if VerifyAuthProof(pw, "deadbeef", code, proof) {
		t.Fatalf("VerifyAuthProof accepted wrong challenge")
	}
	if VerifyAuthProof(pw, challenge, "999999999", proof) {
		t.Fatalf("VerifyAuthProof accepted wrong deviceCode")
	}
	if VerifyAuthProof(pw, challenge, code, "not-valid-hex") {
		t.Fatalf("VerifyAuthProof accepted invalid hex")
	}
}

func TestADPCMMonoStereoAndRawPCM16Roundtrip(t *testing.T) {
	// 1. Stereo 48kHz 256-sample block roundtrip with SNR check.
	const samples = 256
	stereoPCM := make([]int16, samples*2)
	for i := 0; i < samples; i++ {
		l := int16(12000 * math.Sin(2*math.Pi*440*float64(i)/48000.0))
		r := int16(10000 * math.Cos(2*math.Pi*880*float64(i)/48000.0))
		stereoPCM[i*2] = l
		stereoPCM[i*2+1] = r
	}

	stereoPayload, err := EncodeADPCM(48000, 2, stereoPCM)
	if err != nil {
		t.Fatalf("EncodeADPCM stereo: %v", err)
	}
	stereoPkt, err := DecodeAudioPayload(stereoPayload)
	if err != nil {
		t.Fatalf("DecodeAudioPayload stereo: %v", err)
	}
	if stereoPkt.SampleRate != 48000 || stereoPkt.Channels != 2 || stereoPkt.Flags != 0 {
		t.Fatalf("unexpected stereo audio header: %+v", stereoPkt)
	}
	if len(stereoPkt.PCM) != len(stereoPCM) {
		t.Fatalf("stereo PCM length mismatch: got %d want %d", len(stereoPkt.PCM), len(stereoPCM))
	}
	snr := computeSNR(stereoPCM, stereoPkt.PCM)
	if snr < 20.0 {
		t.Fatalf("stereo IMA-ADPCM SNR too low: %.2f dB", snr)
	}

	// 2. Mono 48kHz 256-sample block roundtrip (verifies odd remaining nibble padding!).
	monoPCM := make([]int16, samples)
	for i := 0; i < samples; i++ {
		monoPCM[i] = int16(14000 * math.Sin(2*math.Pi*660*float64(i)/48000.0))
	}
	monoPayload, err := EncodeADPCM(48000, 1, monoPCM)
	if err != nil {
		t.Fatalf("EncodeADPCM mono: %v", err)
	}
	monoPkt, err := DecodeAudioPayload(monoPayload)
	if err != nil {
		t.Fatalf("DecodeAudioPayload mono: %v", err)
	}
	if len(monoPkt.PCM) != len(monoPCM) {
		t.Fatalf("mono PCM length mismatch: got %d want %d", len(monoPkt.PCM), len(monoPCM))
	}
	monoSNR := computeSNR(monoPCM, monoPkt.PCM)
	if monoSNR < 20.0 {
		t.Fatalf("mono IMA-ADPCM SNR too low: %.2f dB", monoSNR)
	}

	// 3. Raw PCM16LE fallback (flags=0x01) exact bit-for-bit roundtrip.
	rawPayload, err := EncodeRawPCM16(48000, 2, stereoPCM)
	if err != nil {
		t.Fatalf("EncodeRawPCM16: %v", err)
	}
	rawPkt, err := DecodeAudioPayload(rawPayload)
	if err != nil {
		t.Fatalf("DecodeAudioPayload raw: %v", err)
	}
	if rawPkt.Flags != FlagAudioRawPCM16 || len(rawPkt.PCM) != len(stereoPCM) {
		t.Fatalf("raw PCM header/len mismatch")
	}
	for i := range stereoPCM {
		if rawPkt.PCM[i] != stereoPCM[i] {
			t.Fatalf("raw PCM sample %d mismatch: got %d want %d", i, rawPkt.PCM[i], stereoPCM[i])
		}
	}
}

func computeSNR(orig, decoded []int16) float64 {
	var sigPow, errPow float64
	for i := range orig {
		s := float64(orig[i])
		d := float64(orig[i]) - float64(decoded[i])
		sigPow += s * s
		errPow += d * d
	}
	if errPow == 0 {
		return 100.0
	}
	return 10.0 * math.Log10(sigPow/errPow)
}
