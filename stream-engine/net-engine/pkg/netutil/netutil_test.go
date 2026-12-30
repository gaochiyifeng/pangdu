// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the Apache License, Version 2.0.

package netutil

import (
	"bytes"
	"context"
	"encoding/binary"
	"net"
	"sync"
	"testing"
	"time"
)

func TestClashTUNFilterAndPhysicalNICPriority(t *testing.T) {
	candidates := []InterfaceIP{
		{Name: "Clash", Flags: net.FlagUp, IP: net.ParseIP("198.18.0.1")},
		{Name: "Mihomo-TUN", Flags: net.FlagUp, IP: net.ParseIP("198.19.22.1")},
		{Name: "Wintun Userspace Tunnel", Flags: net.FlagUp, IP: net.ParseIP("198.18.0.2")},
		{Name: "Meta", Flags: net.FlagUp, IP: net.ParseIP("10.0.0.2")},
		{Name: "vEthernet (WSL)", Flags: net.FlagUp, IP: net.ParseIP("172.24.16.1")},
		{Name: "Loopback Pseudo-Interface 1", Flags: net.FlagUp | net.FlagLoopback, IP: net.ParseIP("127.0.0.1")},
		{Name: "Tailscale", Flags: net.FlagUp, IP: net.ParseIP("100.100.12.34")},
		{Name: "Ethernet 2", Flags: 0, IP: net.ParseIP("192.168.1.99")}, // down
		{Name: "Wi-Fi", Flags: net.FlagUp, IP: net.ParseIP("192.168.1.50")},
		{Name: "Ethernet", Flags: net.FlagUp, IP: net.ParseIP("192.168.1.20")},
		{Name: "LinkLocal", Flags: net.FlagUp, IP: net.ParseIP("169.254.10.20")},
	}

	phys := FilterPhysicalIPv4(candidates)
	if len(phys) != 2 {
		t.Fatalf("expected exactly 2 physical NICs (Ethernet, Wi-Fi), got %d: %+v", len(phys), phys)
	}
	if phys[0].Name != "Ethernet" || !phys[0].IP.Equal(net.ParseIP("192.168.1.20")) {
		t.Fatalf("expected Ethernet first, got %+v", phys[0])
	}
	if phys[1].Name != "Wi-Fi" || !phys[1].IP.Equal(net.ParseIP("192.168.1.50")) {
		t.Fatalf("expected Wi-Fi second, got %+v", phys[1])
	}

	// Verify IsClashFakeIP boundaries (198.18.0.0/15).
	if !IsClashFakeIP(net.ParseIP("198.18.0.1")) || !IsClashFakeIP(net.ParseIP("198.19.255.254")) {
		t.Fatalf("IsClashFakeIP failed to detect 198.18.0.0/15")
	}
	if IsClashFakeIP(net.ParseIP("198.17.255.255")) || IsClashFakeIP(net.ParseIP("198.20.0.1")) {
		t.Fatalf("IsClashFakeIP false positive outside 198.18.0.0/15")
	}
}

func TestDetectMeshIPv4RFC6598(t *testing.T) {
	// Boundary checks for 100.64.0.0/10.
	if IsMeshIPv4(net.ParseIP("100.63.255.255")) {
		t.Fatalf("100.63.255.255 is outside 100.64.0.0/10")
	}
	if !IsMeshIPv4(net.ParseIP("100.64.0.1")) || !IsMeshIPv4(net.ParseIP("100.100.88.99")) || !IsMeshIPv4(net.ParseIP("100.127.255.254")) {
		t.Fatalf("failed to recognize valid RFC 6598 100.64.0.0/10 addresses")
	}
	if IsMeshIPv4(net.ParseIP("100.128.0.1")) || IsMeshIPv4(net.ParseIP("198.18.0.1")) {
		t.Fatalf("false positive on non-mesh IP")
	}

	candidates := []InterfaceIP{
		{Name: "Clash", Flags: net.FlagUp, IP: net.ParseIP("198.18.0.1")},
		{Name: "Wi-Fi", Flags: net.FlagUp, IP: net.ParseIP("192.168.1.50")},
		{Name: "Tailscale", Flags: net.FlagUp, IP: net.ParseIP("100.101.42.7")},
	}
	meshIP, ifaceName := DetectMeshFromList(candidates)
	if meshIP == nil || !meshIP.Equal(net.ParseIP("100.101.42.7")) || ifaceName != "Tailscale" {
		t.Fatalf("unexpected mesh detection: ip=%v iface=%q", meshIP, ifaceName)
	}
	if got := ClassifyRoute(&net.TCPAddr{IP: meshIP, Port: 21128}); got != "mesh" {
		t.Fatalf("expected ClassifyRoute=mesh, got %q", got)
	}
	if got := ClassifyRoute(&net.TCPAddr{IP: net.ParseIP("192.168.1.50"), Port: 21128}); got != "lan" {
		t.Fatalf("expected ClassifyRoute=lan, got %q", got)
	}
	if got := ClassifyRoute(&net.TCPAddr{IP: net.ParseIP("203.0.113.9"), Port: 21128}); got != "p2p" {
		t.Fatalf("expected ClassifyRoute=p2p, got %q", got)
	}
}

func TestSTUNRFC5389CodecIPv4AndIPv6(t *testing.T) {
	req, txID, err := NewBindingRequest()
	if err != nil {
		t.Fatalf("NewBindingRequest: %v", err)
	}
	if len(req) != STUNHeaderSize {
		t.Fatalf("expected 20-byte request, got %d", len(req))
	}
	if binary.BigEndian.Uint32(req[4:8]) != STUNMagicCookie {
		t.Fatalf("wrong STUN magic cookie")
	}
	parsedReq, err := ParseSTUNMessage(req)
	if err != nil || parsedReq.Type != STUNBindingRequest || parsedReq.TransactionID != txID {
		t.Fatalf("ParseSTUNMessage request mismatch: %+v err=%v", parsedReq, err)
	}

	// IPv4 XOR-MAPPED-ADDRESS roundtrip.
	addr4 := &net.UDPAddr{IP: net.ParseIP("203.0.113.42"), Port: 54321}
	resp4, err := BuildBindingResponse(txID, addr4)
	if err != nil {
		t.Fatalf("BuildBindingResponse IPv4: %v", err)
	}
	// Ensure raw IPv4 bytes are NOT stored un-XORed inside the packet.
	if bytes.Contains(resp4[STUNHeaderSize:], addr4.IP.To4()) {
		t.Fatalf("IPv4 address was not XOR-encoded in XOR-MAPPED-ADDRESS")
	}
	msg4, err := ParseSTUNMessage(resp4)
	if err != nil {
		t.Fatalf("ParseSTUNMessage IPv4: %v", err)
	}
	if msg4.Type != STUNBindingResponse || msg4.TransactionID != txID {
		t.Fatalf("STUN IPv4 header mismatch")
	}
	if msg4.MappedAddr == nil || !msg4.MappedAddr.IP.Equal(addr4.IP) || msg4.MappedAddr.Port != addr4.Port {
		t.Fatalf("STUN IPv4 mapped addr mismatch: got %v want %v", msg4.MappedAddr, addr4)
	}
	if msg4.Software != "PangduStream-STUN/1" {
		t.Fatalf("unexpected STUN software: %q", msg4.Software)
	}

	// IPv6 XOR-MAPPED-ADDRESS roundtrip.
	addr6 := &net.UDPAddr{IP: net.ParseIP("2001:db8:85a3::8a2e:370:7334"), Port: 45678}
	resp6, err := BuildBindingResponse(txID, addr6)
	if err != nil {
		t.Fatalf("BuildBindingResponse IPv6: %v", err)
	}
	msg6, err := ParseSTUNMessage(resp6)
	if err != nil {
		t.Fatalf("ParseSTUNMessage IPv6: %v", err)
	}
	if msg6.MappedAddr == nil || !msg6.MappedAddr.IP.Equal(addr6.IP) || msg6.MappedAddr.Port != addr6.Port {
		t.Fatalf("STUN IPv6 mapped addr mismatch: got %v want %v", msg6.MappedAddr, addr6)
	}
}

func TestSTUNServerProbeAndPunchReflectorLoopback(t *testing.T) {
	srvConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen stun udp: %v", err)
	}

	var gotToken string
	var tokenMu sync.Mutex
	srv := NewSTUNServer(srvConn, func(token string, remote *net.UDPAddr) {
		tokenMu.Lock()
		gotToken = token
		tokenMu.Unlock()
	})
	go func() {
		_ = srv.Serve()
	}()
	defer srv.Close()

	cliConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen client udp: %v", err)
	}
	defer cliConn.Close()

	mapped, err := ProbeSTUN(cliConn, srv.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatalf("ProbeSTUN failed: %v", err)
	}
	local := cliConn.LocalAddr().(*net.UDPAddr)
	if !mapped.IP.Equal(local.IP) || mapped.Port != local.Port {
		t.Fatalf("STUN mapped addr mismatch: got %v want %v", mapped, local)
	}

	// Verify UDP punch echo reflector on the same STUN socket.
	srvAddr := srv.Addr().(*net.UDPAddr)
	if _, err := cliConn.WriteToUDP([]byte(PunchProbePrefix+"tok-abc123"), srvAddr); err != nil {
		t.Fatalf("write punch probe: %v", err)
	}
	_ = cliConn.SetReadDeadline(time.Now().Add(2 * time.Second))
	buf := make([]byte, 256)
	n, _, err := cliConn.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("read punch echo: %v", err)
	}
	wantEcho := PunchEchoPrefix + local.String()
	if string(buf[:n]) != wantEcho {
		t.Fatalf("punch echo mismatch: got %q want %q", string(buf[:n]), wantEcho)
	}
	tokenMu.Lock()
	tok := gotToken
	tokenMu.Unlock()
	if tok != "tok-abc123" {
		t.Fatalf("onPunchProbe callback got %q, want tok-abc123", tok)
	}
}

func TestPunchUDPBidirectional(t *testing.T) {
	connA, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen A: %v", err)
	}
	defer connA.Close()

	connB, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen B: %v", err)
	}
	defer connB.Close()

	addrA := connA.LocalAddr().(*net.UDPAddr)
	addrB := connB.LocalAddr().(*net.UDPAddr)

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()

	var (
		resA, resB *net.UDPAddr
		errA, errB error
		wg         sync.WaitGroup
	)
	wg.Add(2)
	go func() {
		defer wg.Done()
		resA, errA = PunchUDP(ctx, PunchConfig{
			LocalConn:    connA,
			PeerAddrs:    []*net.UDPAddr{addrB},
			SessionToken: "punch-session-42",
			Timeout:      2 * time.Second,
			Interval:     50 * time.Millisecond,
			SprayRange:   1,
		})
	}()
	go func() {
		defer wg.Done()
		resB, errB = PunchUDP(ctx, PunchConfig{
			LocalConn:    connB,
			PeerAddrs:    []*net.UDPAddr{addrA},
			SessionToken: "punch-session-42",
			Timeout:      2 * time.Second,
			Interval:     50 * time.Millisecond,
			SprayRange:   1,
		})
	}()
	wg.Wait()

	if errA != nil || errB != nil {
		t.Fatalf("PunchUDP failed: errA=%v errB=%v", errA, errB)
	}
	if resA.Port != addrB.Port || resB.Port != addrA.Port {
		t.Fatalf("PunchUDP endpoints mismatch: A saw %v (want %v), B saw %v (want %v)", resA, addrB, resB, addrA)
	}
}

func TestNewPhysicalUDPBatchOpenerFast(t *testing.T) {
	t0 := time.Now()
	opener, err := NewPhysicalUDPBatchOpener("203.0.113.10:21126")
	if err != nil {
		t.Skipf("no physical NIC available: %v", err)
	}
	conns := make([]*net.UDPConn, 0, 127)
	defer func() {
		for _, c := range conns {
			_ = c.Close()
		}
	}()
	for i := 0; i < 127; i++ {
		c, cerr := opener()
		if cerr != nil {
			t.Fatalf("socket %d failed: %v", i, cerr)
		}
		conns = append(conns, c)
	}
	elapsed := time.Since(t0)
	t.Logf("Opened 127 physical-NIC UDP4 sockets in %v", elapsed)
	if elapsed > 2*time.Second {
		t.Fatalf("127-socket batch bind regressed: took %v (want <2s)", elapsed)
	}
}
