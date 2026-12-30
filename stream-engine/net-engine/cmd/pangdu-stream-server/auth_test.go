// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Tests mandatory HMAC pdt1 relay auth, deviceCode hijack protection, and anti-abuse caps.

package main

import (
	"bufio"
	"context"
	"encoding/json"
	"net"
	"testing"
	"time"

	"pangdu.local/stream/pkg/pds1"
)

func sendAndReadSignal(t *testing.T, conn net.Conn, br *bufio.Reader, msg pds1.SignalMessage) pds1.SignalMessage {
	t.Helper()
	b, err := json.Marshal(msg)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	b = append(b, '\n')
	if _, err := conn.Write(b); err != nil {
		t.Fatalf("write: %v", err)
	}
	_ = conn.SetReadDeadline(time.Now().Add(3 * time.Second))
	line, err := br.ReadBytes('\n')
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	var resp pds1.SignalMessage
	if err := json.Unmarshal(line, &resp); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	return resp
}

func TestStreamServerMandatoryAuthAndAntiHijack(t *testing.T) {
	secret := "test-shared-secret-at-least-32-bytes-long!"
	srv := NewServer(ServerConfig{
		SignalAddr:      "127.0.0.1:0",
		STUNAddr:        "127.0.0.1:0",
		RelayAddr:       "127.0.0.1:0",
		AuthSecret:      secret,
		RequireAuth:     true,
		MaxConnsPerIP:   16,
		MaxSignalPerMin: 100,
		MaxHostsPerUser: 2,
	})
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	if err := srv.Start(ctx); err != nil {
		t.Fatalf("start: %v", err)
	}
	defer srv.Close()

	dial := func() (net.Conn, *bufio.Reader) {
		c, err := net.DialTimeout("tcp", srv.SignalAddr(), 3*time.Second)
		if err != nil {
			t.Fatalf("dial: %v", err)
		}
		return c, bufio.NewReader(c)
	}

	// 1. Anonymous register_host rejected with auth_required
	cAnon, brAnon := dial()
	defer cAnon.Close()
	r1 := sendAndReadSignal(t, cAnon, brAnon, pds1.SignalMessage{Type: "register_host", DeviceCode: "111222333"})
	if r1.OK || r1.Code != "auth_required" {
		t.Fatalf("expected auth_required for anonymous register, got %+v", r1)
	}

	// 2. Expired ticket rejected
	now := time.Now().Unix()
	expiredTok, _ := pds1.SignRelayTicket(secret, pds1.RelayTicketClaims{
		Version: 1, UID: "usr_alice", Tier: "official", IAT: now - 3600, EXP: now - 600, JTI: "exp1",
	})
	rExp := sendAndReadSignal(t, cAnon, brAnon, pds1.SignalMessage{Type: "register_host", AuthToken: expiredTok, DeviceCode: "111222333"})
	if rExp.OK || rExp.Code != "auth_required" {
		t.Fatalf("expected auth_required for expired ticket, got %+v", rExp)
	}

	// 3. Valid ticket for Alice registers 111222333 successfully
	aliceTok, err := pds1.SignRelayTicket(secret, pds1.RelayTicketClaims{
		Version: 1, UID: "usr_alice", Tier: "official", IAT: now, EXP: now + 900, JTI: "a1",
	})
	if err != nil {
		t.Fatalf("sign alice: %v", err)
	}
	cAlice, brAlice := dial()
	defer cAlice.Close()
	rAlice := sendAndReadSignal(t, cAlice, brAlice, pds1.SignalMessage{
		Type: "register_host", AuthToken: aliceTok, DeviceCode: "111222333", HostName: "ALICE-PC",
	})
	if !rAlice.OK || rAlice.DeviceCode != "111222333" {
		t.Fatalf("expected alice register ok, got %+v", rAlice)
	}

	// 4. Bob tries to hijack Alice's online deviceCode -> BLOCKED with device_code_in_use
	bobTok, _ := pds1.SignRelayTicket(secret, pds1.RelayTicketClaims{
		Version: 1, UID: "usr_bob", Tier: "official", IAT: now, EXP: now + 900, JTI: "b1",
	})
	cBob, brBob := dial()
	defer cBob.Close()
	rHijack := sendAndReadSignal(t, cBob, brBob, pds1.SignalMessage{
		Type: "register_host", AuthToken: bobTok, DeviceCode: "111222333", HostName: "EVIL-PC",
	})
	if rHijack.OK || rHijack.Code != "device_code_in_use" {
		t.Fatalf("expected device_code_in_use on hijack, got %+v", rHijack)
	}

	// 5. Anonymous dial_peer rejected; authenticated dial_peer succeeds
	rDialAnon := sendAndReadSignal(t, cAnon, brAnon, pds1.SignalMessage{Type: "dial_peer", DeviceCode: "111222333"})
	if rDialAnon.OK || rDialAnon.Code != "auth_required" {
		t.Fatalf("expected auth_required for anonymous dial_peer, got %+v", rDialAnon)
	}
	rDialOk := sendAndReadSignal(t, cBob, brBob, pds1.SignalMessage{
		Type: "dial_peer", AuthToken: bobTok, DeviceCode: "111222333", ClientName: "PHONE",
	})
	if !rDialOk.OK || rDialOk.RelayToken == "" {
		t.Fatalf("expected authenticated dial_peer ok, got %+v", rDialOk)
	}
}
