// Copyright (c) 2026 Pangdu (胖嘟).
// Licensed under the GNU General Public License v3.0 (GPL-3.0) or a Pangdu Commercial License.

package stream_test

import (
	"context"
	"encoding/json"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"pangdu.local/stream/pkg/pds1"
	"pangdu.local/stream/pkg/stream"
)

// TestDialClientAuthTokenAndDirectFallback verifies:
//  1. ClientConfig.AuthTokenFile is sent as authToken on dial_peer
//  2. Unauthenticated dial_peer is rejected when signaling server enforces pdt1 tickets
//  3. Multi-server failover (ExtraServerAddrs) works when primary ServerAddr is offline
//  4. Unreachable DirectAddr transparently falls back to ServerAddr signaling
func TestDialClientAuthTokenAndDirectFallback(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	// Start a real synthetic host listening on loopback
	host := stream.NewHost(stream.HostConfig{
		ListenAddr:     "127.0.0.1:0",
		DeviceCode:     "889900112",
		Password:       "TestViewPass#99",
		HostName:       "UNIT-VIEW-HOST",
		Synthetic:      true,
		SyntheticFPS:   30,
		SyntheticAudio: true,
		Logger:         log.New(io.Discard, "", 0),
	})
	if err := host.Start(ctx); err != nil {
		t.Fatalf("host start: %v", err)
	}
	defer host.Close()

	_, portStr, err := net.SplitHostPort(host.ListenAddr())
	if err != nil {
		t.Fatalf("split host addr: %v", err)
	}
	var hostPort int
	if err := json.Unmarshal([]byte(portStr), &hostPort); err != nil {
		t.Fatalf("parse port: %v", err)
	}

	// Start a minimal mock signaling server enforcing a required pdt1 ticket
	const expectedToken = "pdt1.test-payload.test-sig"
	sigLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("sig listen: %v", err)
	}
	defer sigLn.Close()

	go func() {
		for {
			c, aerr := sigLn.Accept()
			if aerr != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				dec := json.NewDecoder(conn)
				var req pds1.SignalMessage
				if derr := dec.Decode(&req); derr != nil {
					return
				}
				if req.Type != "dial_peer" {
					return
				}
				var resp pds1.SignalMessage
				if req.AuthToken != expectedToken {
					resp = pds1.SignalMessage{
						Type:    "dial_resp",
						OK:      false,
						Code:    "auth_required",
						Message: "valid relay ticket required",
					}
				} else {
					resp = pds1.SignalMessage{
						Type:       "dial_resp",
						OK:         true,
						LanIPs:     []string{"127.0.0.1"},
						ListenPort: hostPort,
					}
				}
				b, _ := json.Marshal(resp)
				_, _ = conn.Write(append(b, '\n'))
			}(c)
		}
	}()

	// 1. Without auth token -> rejected with auth_required
	_, err = stream.DialClient(ctx, stream.ClientConfig{
		ServerAddr: sigLn.Addr().String(),
		DeviceCode: "889900112",
		Password:   "TestViewPass#99",
		Timeout:    3 * time.Second,
	})
	if err == nil || !strings.Contains(err.Error(), "auth_required") {
		t.Fatalf("expected auth_required without ticket, got %v", err)
	}

	// Write ticket to temp file
	ticketPath := filepath.Join(t.TempDir(), "relay.ticket")
	if err := os.WriteFile(ticketPath, []byte(expectedToken+"\n"), 0o600); err != nil {
		t.Fatalf("write ticket: %v", err)
	}

	// Find a closed port for primary server & unreachable direct hint
	deadLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("dead listen: %v", err)
	}
	deadAddr := deadLn.Addr().String()
	_ = deadLn.Close()

	// 2. Dead DirectAddr + dead primary ServerAddr + live ExtraServerAddrs + AuthTokenFile -> succeeds!
	sess, err := stream.DialClient(ctx, stream.ClientConfig{
		DirectAddr:       deadAddr,
		ServerAddr:       deadAddr,
		ExtraServerAddrs: []string{sigLn.Addr().String()},
		AuthTokenFile:    ticketPath,
		DeviceCode:       "889900112",
		Password:         "TestViewPass#99",
		WantAudio:        true,
		Timeout:          5 * time.Second,
	})
	if err != nil {
		t.Fatalf("expected failover DialClient to succeed, got: %v", err)
	}
	defer sess.Close()

	if sess.HostHello.HostName != "UNIT-VIEW-HOST" {
		t.Fatalf("unexpected HostName: %q", sess.HostHello.HostName)
	}

	// Verify we receive encrypted VIDEO_H264 and can send INPUT_EVENT + PING/PONG cleanly
	if _, err := sess.SendPing(); err != nil {
		t.Fatalf("SendPing failed: %v", err)
	}
	down := true
	if err := sess.SendInputEvent(pds1.InputEvent{T: "vk", Code: "VK_RETURN", D: &down}); err != nil {
		t.Fatalf("SendInputEvent failed: %v", err)
	}

	gotVideo := false
	gotPong := false
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && (!gotVideo || !gotPong) {
		f, rerr := sess.Conn.ReadEncrypted()
		if rerr != nil {
			t.Fatalf("ReadEncrypted failed: %v", rerr)
		}
		if f.Type == pds1.FrameVideoH264 && len(f.Payload) > 8 {
			gotVideo = true
		}
		if f.Type == pds1.FramePong {
			gotPong = true
		}
	}
	if !gotVideo || !gotPong {
		t.Fatalf("expected both VIDEO_H264 (%v) and PONG (%v)", gotVideo, gotPong)
	}
}
