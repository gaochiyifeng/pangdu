// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Full end-to-end integration tests for pangdu-stream-server + synthetic host + E2EE client
// over BOTH direct loopback AND blind zero-knowledge E2EE relay!

package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"io"
	"log"
	"net"
	"strings"
	"testing"
	"time"

	"pangdu.local/stream/pkg/netutil"
	"pangdu.local/stream/pkg/pds1"
	"pangdu.local/stream/pkg/stream"
)

func quietLogger() *log.Logger {
	return log.New(io.Discard, "", 0)
}

func startTestServer(t *testing.T) *Server {
	t.Helper()
	srv := NewServer(ServerConfig{
		SignalAddr:       "127.0.0.1:0",
		STUNAddr:         "127.0.0.1:0",
		RelayAddr:        "127.0.0.1:0",
		RelayIdleTimeout: 15 * time.Second,
		RelayPairTimeout: 5 * time.Second,
		Logger:           quietLogger(),
	})
	if err := srv.Start(context.Background()); err != nil {
		t.Fatalf("server Start failed: %v", err)
	}
	t.Cleanup(func() {
		_ = srv.Close()
	})
	return srv
}

func TestServerSignalingSTUNAndPunchInfoForwarding(t *testing.T) {
	srv := startTestServer(t)

	// 1. Verify UDP RFC 5389 STUN works on server's STUN port.
	udpConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen udp: %v", err)
	}
	defer udpConn.Close()
	mapped, err := netutil.ProbeSTUN(udpConn, srv.STUNAddr(), 2*time.Second)
	if err != nil {
		t.Fatalf("ProbeSTUN server failed: %v", err)
	}
	if mapped.Port != udpConn.LocalAddr().(*net.UDPAddr).Port {
		t.Fatalf("STUN mapped port mismatch: got %v want %v", mapped, udpConn.LocalAddr())
	}

	// 2. Host registers over signaling TCP, pings, and exchanges punch_info with a client.
	hostSig, err := net.DialTimeout("tcp", srv.SignalAddr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial signal (host): %v", err)
	}
	defer hostSig.Close()
	hostReader := bufio.NewReader(hostSig)

	writeSig := func(c net.Conn, m pds1.SignalMessage) {
		t.Helper()
		b, _ := json.Marshal(m)
		if _, err := c.Write(append(b, '\n')); err != nil {
			t.Fatalf("write signal: %v", err)
		}
	}
	readSig := func(r *bufio.Reader) pds1.SignalMessage {
		t.Helper()
		line, err := r.ReadString('\n')
		if err != nil {
			t.Fatalf("read signal: %v", err)
		}
		var m pds1.SignalMessage
		if err := json.Unmarshal([]byte(strings.TrimSpace(line)), &m); err != nil {
			t.Fatalf("unmarshal signal: %v", err)
		}
		return m
	}

	writeSig(hostSig, pds1.SignalMessage{
		Type:       "register_host",
		DeviceCode: "000000000",
		HostName:   "TEST-WIN",
		LanIPs:     []string{"192.168.1.10"},
		MeshIP:     "100.100.1.5",
		ListenPort: 21128,
		PubUDPAddr: mapped.String(),
	})
	regResp := readSig(hostReader)
	if regResp.Type != "registered" || !regResp.OK {
		t.Fatalf("unexpected register response: %+v", regResp)
	}

	writeSig(hostSig, pds1.SignalMessage{Type: "ping", TS: 424242})
	pongResp := readSig(hostReader)
	if pongResp.Type != "pong" || pongResp.TS != 424242 {
		t.Fatalf("unexpected signaling pong: %+v", pongResp)
	}

	// Client dials peer.
	clientSig, err := net.DialTimeout("tcp", srv.SignalAddr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial signal (client): %v", err)
	}
	defer clientSig.Close()
	clientReader := bufio.NewReader(clientSig)

	writeSig(clientSig, pds1.SignalMessage{
		Type:             "dial_peer",
		DeviceCode:       "000000000",
		ClientName:       "Test-Android",
		ClientPubUDPAddr: "127.0.0.1:44444",
	})
	dialResp := readSig(clientReader)
	if dialResp.Type != "dial_resp" || !dialResp.OK || len(dialResp.RelayToken) != 64 {
		t.Fatalf("unexpected dial_resp: %+v", dialResp)
	}
	if dialResp.MeshIP != "100.100.1.5" || dialResp.HostPubUDPAddr != mapped.String() {
		t.Fatalf("dial_resp missing endpoints: %+v", dialResp)
	}

	incoming := readSig(hostReader)
	if incoming.Type != "incoming_session" || incoming.RelayToken != dialResp.RelayToken || incoming.SessionID != dialResp.SessionID {
		t.Fatalf("host incoming_session mismatch: %+v", incoming)
	}

	// Client sends punch_info -> host should receive forwarded punch_info!
	writeSig(clientSig, pds1.SignalMessage{
		Type:       "punch_info",
		SessionID:  dialResp.SessionID,
		Role:       "client",
		PubUDPAddr: "127.0.0.1:44445",
	})
	ack := readSig(clientReader)
	if ack.Type != "punch_ack" || !ack.OK {
		t.Fatalf("expected punch_ack, got %+v", ack)
	}
	fwd := readSig(hostReader)
	if fwd.Type != "punch_info" || fwd.PubUDPAddr != "127.0.0.1:44445" {
		t.Fatalf("expected forwarded punch_info on host, got %+v", fwd)
	}

	// Reject unknown relay token immediately.
	badRelay, err := net.DialTimeout("tcp", srv.RelayAddr(), 2*time.Second)
	if err != nil {
		t.Fatalf("dial relay: %v", err)
	}
	defer badRelay.Close()
	_, _ = badRelay.Write(pds1.FormatRelayHelloLine(strings.Repeat("ab", 32)))
	_ = badRelay.SetReadDeadline(time.Now().Add(1 * time.Second))
	buf := make([]byte, 16)
	if n, err := badRelay.Read(buf); err == nil && n > 0 {
		t.Fatalf("expected relay to close connection for unknown token, read %d bytes", n)
	}
}

func verifyActiveE2EESession(t *testing.T, sess *stream.ClientSession, expectedRoute, expectedPreset string) {
	t.Helper()
	if sess.Route != expectedRoute {
		t.Fatalf("route mismatch: got %q want %q", sess.Route, expectedRoute)
	}

	// Send encrypted PING + CONTROL_CMD (list_monitors, clipboard_set/get, request_idr) + INPUT_EVENT.
	sentPingTs, err := sess.SendPing()
	if err != nil {
		t.Fatalf("SendPing: %v", err)
	}
	if err := sess.SendControlCmd(pds1.ControlCmd{Cmd: "list_monitors"}); err != nil {
		t.Fatalf("SendControlCmd list_monitors: %v", err)
	}
	if err := sess.SendControlCmd(pds1.ControlCmd{Cmd: "clipboard_set", Text: "你好PangduStream"}); err != nil {
		t.Fatalf("SendControlCmd clipboard_set: %v", err)
	}
	if err := sess.SendControlCmd(pds1.ControlCmd{Cmd: "clipboard_get"}); err != nil {
		t.Fatalf("SendControlCmd clipboard_get: %v", err)
	}
	if err := sess.SendControlCmd(pds1.ControlCmd{Cmd: "request_idr"}); err != nil {
		t.Fatalf("SendControlCmd request_idr: %v", err)
	}
	x, y := 0.5, 0.5
	if err := sess.SendInputEvent(pds1.InputEvent{T: "mm", X: &x, Y: &y}); err != nil {
		t.Fatalf("SendInputEvent: %v", err)
	}

	var (
		videoFrames    int
		keyframes      int
		audioFrames    int
		gotPong        bool
		gotMonitors    bool
		gotClipboard   bool
		gotVideoMeta   bool
		metaPreset     string
		sawAnnexBSPS   bool
		sawAnnexBPPS   bool
		sawAnnexBIDR   bool
	)

	deadline := time.Now().Add(4 * time.Second)
	_ = sess.RawConn.SetReadDeadline(deadline)

	for time.Now().Before(deadline) {
		if videoFrames >= 10 && keyframes >= 2 && audioFrames >= 3 && gotPong && gotMonitors && gotClipboard && gotVideoMeta {
			break
		}
		f, err := sess.Conn.ReadEncrypted()
		if err != nil {
			t.Fatalf("ReadEncrypted failed before collecting required frames (video=%d key=%d audio=%d pong=%v mon=%v clip=%v meta=%v): %v",
				videoFrames, keyframes, audioFrames, gotPong, gotMonitors, gotClipboard, gotVideoMeta, err)
		}
		switch f.Type {
		case pds1.FrameVideoH264:
			videoFrames++
			if !bytes.HasPrefix(f.Payload, []byte{0x00, 0x00, 0x00, 0x01}) {
				t.Fatalf("VIDEO_H264 frame missing Annex-B start code")
			}
			if f.Flags&pds1.FlagVideoKeyframe != 0 {
				keyframes++
				if bytes.Contains(f.Payload, []byte{0x00, 0x00, 0x00, 0x01, 0x67}) {
					sawAnnexBSPS = true
				}
				if bytes.Contains(f.Payload, []byte{0x00, 0x00, 0x00, 0x01, 0x68}) {
					sawAnnexBPPS = true
				}
				if bytes.Contains(f.Payload, []byte{0x00, 0x00, 0x00, 0x01, 0x65}) {
					sawAnnexBIDR = true
				}
			}
		case pds1.FrameAudioADPCM:
			pkt, err := pds1.DecodeAudioPayload(f.Payload)
			if err != nil {
				t.Fatalf("DecodeAudioPayload failed: %v", err)
			}
			if pkt.SampleRate != 48000 || pkt.Channels != 2 || len(pkt.PCM) != 512 {
				t.Fatalf("unexpected decoded ADPCM packet: sr=%d ch=%d len=%d", pkt.SampleRate, pkt.Channels, len(pkt.PCM))
			}
			audioFrames++
		case pds1.FramePong:
			echoTs, fpsX10, kbps, err := pds1.DecodePongPayload(f.Payload)
			if err != nil {
				t.Fatalf("DecodePongPayload: %v", err)
			}
			if echoTs != sentPingTs {
				t.Fatalf("PONG timestamp mismatch: got %d want %d", echoTs, sentPingTs)
			}
			if fpsX10 == 0 || kbps == 0 {
				t.Fatalf("expected non-zero host stats in PONG, got fpsX10=%d kbps=%d", fpsX10, kbps)
			}
			gotPong = true
		case pds1.FrameControlEvent:
			var ev pds1.ControlEvent
			if err := pds1.DecodeJSONPayload(f, &ev); err != nil {
				t.Fatalf("decode CONTROL_EVENT: %v", err)
			}
			switch ev.Ev {
			case "monitors":
				if len(ev.List) >= 1 {
					gotMonitors = true
				}
			case "clipboard_data":
				if ev.Text == "你好PangduStream" {
					gotClipboard = true
				}
			case "video_meta":
				gotVideoMeta = true
				metaPreset = ev.Preset
			}
		}
	}

	if videoFrames < 10 || keyframes < 2 || audioFrames < 3 || !gotPong || !gotMonitors || !gotClipboard || !gotVideoMeta {
		t.Fatalf("incomplete verification: video=%d key=%d audio=%d pong=%v mon=%v clip=%v meta=%v",
			videoFrames, keyframes, audioFrames, gotPong, gotMonitors, gotClipboard, gotVideoMeta)
	}
	if !sawAnnexBSPS || !sawAnnexBPPS || !sawAnnexBIDR {
		t.Fatalf("keyframe missing Annex-B SPS/PPS/IDR: sps=%v pps=%v idr=%v", sawAnnexBSPS, sawAnnexBPPS, sawAnnexBIDR)
	}
	if expectedPreset != "" && metaPreset != expectedPreset {
		t.Fatalf("expected initial video_meta preset %q, got %q", expectedPreset, metaPreset)
	}
}

func TestEndToEndDirectLoopback(t *testing.T) {
	host := stream.NewHost(stream.HostConfig{
		ListenAddr:     "127.0.0.1:0",
		DeviceCode:     "000000000",
		Password:       "SecretPass#2026",
		HostName:       "DIRECT-WIN",
		Synthetic:      true,
		SyntheticFPS:   40,
		SyntheticAudio: true,
		Logger:         quietLogger(),
	})
	if err := host.Start(context.Background()); err != nil {
		t.Fatalf("host Start failed: %v", err)
	}
	defer host.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()

	// 1. Wrong password MUST be rejected cleanly!
	if _, err := stream.DialClient(ctx, stream.ClientConfig{
		DirectAddr: host.ListenAddr(),
		Password:   "WrongPassword!",
		WantAudio:  true,
		Timeout:    3 * time.Second,
	}); err == nil || !strings.Contains(err.Error(), "wrong_password") {
		t.Fatalf("expected wrong_password rejection, got: %v", err)
	}

	// 2. Correct password -> full E2EE stream over direct loopback ("lan" route + auto "balanced" preset).
	sess, err := stream.DialClient(ctx, stream.ClientConfig{
		DirectAddr: host.ListenAddr(),
		Password:   "SecretPass#2026",
		WantAudio:  true,
		Timeout:    3 * time.Second,
	})
	if err != nil {
		t.Fatalf("direct DialClient failed: %v", err)
	}
	defer sess.Close()

	verifyActiveE2EESession(t, sess, "lan", "balanced")
}

func TestEndToEndBlindE2EERelay(t *testing.T) {
	srv := startTestServer(t)

	host := stream.NewHost(stream.HostConfig{
		ListenAddr:     "127.0.0.1:0",
		DeviceCode:     "778899001",
		Password:       "RelayPass#2026",
		HostName:       "RELAY-WIN",
		ServerAddr:     srv.SignalAddr(),
		RelayAddr:      srv.RelayAddr(),
		STUNAddr:       srv.STUNAddr(),
		Synthetic:      true,
		SyntheticFPS:   40,
		SyntheticAudio: true,
		Logger:         quietLogger(),
	})
	if err := host.Start(context.Background()); err != nil {
		t.Fatalf("host Start failed: %v", err)
	}
	defer host.Close()

	// Wait for host to finish signaling registration.
	regDeadline := time.Now().Add(3 * time.Second)
	for !host.IsRegistered() && time.Now().Before(regDeadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if !host.IsRegistered() {
		t.Fatalf("host did not register with signaling server in time")
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()

	// Force blind E2EE relay route through pangdu-stream-server (:21126 -> :21127).
	// Automatically selects "ultra_smooth" preset per PROTOCOL.md Section 2.1!
	sess, err := stream.DialClient(ctx, stream.ClientConfig{
		ServerAddr: srv.SignalAddr(),
		RelayAddr:  srv.RelayAddr(),
		DeviceCode: "778899001",
		Password:   "RelayPass#2026",
		WantAudio:  true,
		ForceRelay: true,
		Timeout:    5 * time.Second,
	})
	if err != nil {
		t.Fatalf("relay DialClient failed: %v", err)
	}
	defer sess.Close()

	verifyActiveE2EESession(t, sess, "relay_udp", "ultra_smooth")

	// Close session and verify server relayed encrypted bytes blindly.
	_ = sess.Close()
	time.Sleep(50 * time.Millisecond)
	if srv.totalRelays.Load() < 1 {
		t.Fatalf("expected server totalRelays >= 1, got %d", srv.totalRelays.Load())
	}
	if srv.relayedBytes.Load() == 0 {
		t.Fatalf("expected server relayedBytes > 0")
	}
}
