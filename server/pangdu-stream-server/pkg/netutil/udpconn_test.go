// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Tests for PDU1 reliable UDP stream (2 MB+ transfer, 5% packet loss + reordering,
// stray PDSP1 punch packet tolerance, deadlines/teardown) and multi-STUN + dynamic PunchUDP.

package netutil

import (
	"bytes"
	"context"
	crand "crypto/rand"
	"io"
	mrand "math/rand/v2"
	"net"
	"sync"
	"testing"
	"time"
)

func TestPds1UdpConnLargeStreamAndStrayPunchPackets(t *testing.T) {
	u1, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("listen u1: %v", err)
	}
	u2, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		u1.Close()
		t.Fatalf("listen u2: %v", err)
	}

	c1, err := NewPds1UdpConn(u1, u2.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatalf("NewPds1UdpConn c1: %v", err)
	}
	defer c1.Close()

	c2, err := NewPds1UdpConn(u2, u1.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatalf("NewPds1UdpConn c2: %v", err)
	}
	defer c2.Close()

	// Inject stray trailing PDSP1 punch packets from peer addresses — must be silently ignored.
	_, _ = u1.WriteToUDP([]byte("PDSP1|deadbeef"), u2.LocalAddr().(*net.UDPAddr))
	_, _ = u2.WriteToUDP([]byte("PDSP1-ACK|deadbeef"), u1.LocalAddr().(*net.UDPAddr))

	payload := make([]byte, 2*1024*1024+12345) // > 2 MiB
	if _, err := io.ReadFull(crand.Reader, payload); err != nil {
		t.Fatalf("rand fill: %v", err)
	}

	var wg sync.WaitGroup
	wg.Add(1)
	var writeErr error
	go func() {
		defer wg.Done()
		_, writeErr = c1.Write(payload)
	}()

	got := make([]byte, len(payload))
	_ = c2.SetReadDeadline(time.Now().Add(10 * time.Second))
	if _, err := io.ReadFull(c2, got); err != nil {
		t.Fatalf("read 2MB stream: %v", err)
	}
	wg.Wait()
	if writeErr != nil {
		t.Fatalf("write 2MB stream: %v", writeErr)
	}
	if !bytes.Equal(payload, got) {
		t.Fatalf("payload mismatch across PDU1 2MB loopback transfer")
	}
}

func TestPds1UdpConnSimulatedLossAndReordering(t *testing.T) {
	// Set up a lossy/reordering UDP relay proxy between endpoint A and endpoint B.
	uA, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("uA: %v", err)
	}
	uB, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("uB: %v", err)
	}
	proxyA, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("proxyA: %v", err)
	}
	defer proxyA.Close()
	proxyB, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("proxyB: %v", err)
	}
	defer proxyB.Close()

	stopProxy := make(chan struct{})
	defer close(stopProxy)

	forwardLossy := func(in, out *net.UDPConn, dst *net.UDPAddr, seed uint64) {
		rng := mrand.New(mrand.NewPCG(seed, seed^0x9e3779b9))
		buf := make([]byte, 2048)
		var held []byte
		for {
			n, _, err := in.ReadFromUDP(buf)
			if err != nil {
				return
			}
			pkt := append([]byte(nil), buf[:n]...)
			// Drop 6% of packets
			if rng.IntN(100) < 6 {
				continue
			}
			// Reorder 12% of packets by holding one and swapping with next
			if held != nil {
				_, _ = out.WriteToUDP(pkt, dst)
				_, _ = out.WriteToUDP(held, dst)
				held = nil
				continue
			}
			if rng.IntN(100) < 12 {
				held = pkt
				continue
			}
			_, _ = out.WriteToUDP(pkt, dst)
		}
	}
	go forwardLossy(proxyA, proxyB, uB.LocalAddr().(*net.UDPAddr), 101)
	go forwardLossy(proxyB, proxyA, uA.LocalAddr().(*net.UDPAddr), 202)

	cA, err := NewPds1UdpConn(uA, proxyA.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatalf("cA: %v", err)
	}
	defer cA.Close()
	cB, err := NewPds1UdpConn(uB, proxyB.LocalAddr().(*net.UDPAddr))
	if err != nil {
		t.Fatalf("cB: %v", err)
	}
	defer cB.Close()

	msg := make([]byte, 384*1024+777)
	_, _ = io.ReadFull(crand.Reader, msg)

	var wg sync.WaitGroup
	wg.Add(1)
	var wErr error
	go func() {
		defer wg.Done()
		_, wErr = cA.Write(msg)
	}()

	got := make([]byte, len(msg))
	_ = cB.SetReadDeadline(time.Now().Add(15 * time.Second))
	if _, err := io.ReadFull(cB, got); err != nil {
		t.Fatalf("read under 6%% loss + 12%% reorder failed: %v", err)
	}
	wg.Wait()
	if wErr != nil {
		t.Fatalf("write under loss failed: %v", wErr)
	}
	if !bytes.Equal(msg, got) {
		t.Fatalf("data corruption under lossy/reordered UDP")
	}
}

func TestProbeSTUNMultiAndDynamicPunch(t *testing.T) {
	s1Conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("s1: %v", err)
	}
	s2Conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("s2: %v", err)
	}
	srv1 := NewSTUNServer(s1Conn, nil)
	srv2 := NewSTUNServer(s2Conn, nil)
	go srv1.Serve()
	go srv2.Serve()
	defer srv1.Close()
	defer srv2.Close()

	clientUDP, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatalf("clientUDP: %v", err)
	}
	defer clientUDP.Close()

	got := ProbeSTUNMulti(clientUDP, []string{srv1.Addr().String(), srv2.Addr().String()}, 1500*time.Millisecond)
	if len(got) == 0 || got[0] != clientUDP.LocalAddr().String() {
		t.Fatalf("ProbeSTUNMulti got %v, want [%s]", got, clientUDP.LocalAddr().String())
	}

	// Test dynamic ExtraPeers delivery in PunchUDP
	p1, _ := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	p2, _ := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	defer p1.Close()
	defer p2.Close()

	extraCh := make(chan []*net.UDPAddr, 1)
	go func() {
		time.Sleep(120 * time.Millisecond)
		extraCh <- []*net.UDPAddr{p2.LocalAddr().(*net.UDPAddr)}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()

	var peer1, peer2 *net.UDPAddr
	var e1, e2 error
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		peer1, e1 = PunchUDP(ctx, PunchConfig{
			LocalConn:    p1,
			ExtraPeers:   extraCh,
			SessionToken: "test-session-dyn-1",
			Timeout:      2 * time.Second,
			Interval:     50 * time.Millisecond,
			SprayRange:   -1,
		})
	}()
	go func() {
		defer wg.Done()
		peer2, e2 = PunchUDP(ctx, PunchConfig{
			LocalConn:    p2,
			PeerAddrs:    []*net.UDPAddr{p1.LocalAddr().(*net.UDPAddr)},
			SessionToken: "test-session-dyn-1",
			Timeout:      2 * time.Second,
			Interval:     50 * time.Millisecond,
			SprayRange:   -1,
		})
	}()
	wg.Wait()
	if e1 != nil || e2 != nil || peer1 == nil || peer2 == nil {
		t.Fatalf("dynamic PunchUDP failed: e1=%v e2=%v peer1=%v peer2=%v", e1, e2, peer1, peer2)
	}
}
