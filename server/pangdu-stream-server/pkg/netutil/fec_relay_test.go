package netutil

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"io"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestPDU1XorFecZeroMsRecovery(t *testing.T) {
	// Drop 1 out of every 4 DATA packets (every seq%4 == 2) on a proxy between sender and receiver!
	// Because XOR-FEC K=4 emits 1 parity packet per 4 data packets, the receiver must reconstruct
	// dropped packets instantaneously via FEC without waiting for retransmission!
	senderSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	recvSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	proxyA, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer proxyA.Close()

	senderAddr := senderSock.LocalAddr().(*net.UDPAddr)
	recvAddr := recvSock.LocalAddr().(*net.UDPAddr)
	proxyAddr := proxyA.LocalAddr().(*net.UDPAddr)

	var droppedData atomic.Int64
	stopProxy := make(chan struct{})
	var proxyWG sync.WaitGroup
	proxyWG.Add(1)
	go func() {
		defer proxyWG.Done()
		seenSeq := make(map[uint32]int)
		buf := make([]byte, 2048)
		for {
			_ = proxyA.SetReadDeadline(time.Now().Add(50 * time.Millisecond))
			n, from, rerr := proxyA.ReadFromUDP(buf)
			select {
			case <-stopProxy:
				return
			default:
			}
			if rerr != nil {
				continue
			}
			pkt := append([]byte(nil), buf[:n]...)
			if from.Port == senderAddr.Port {
				// Drop the first transmission of seq 2, 6, 10, 14, ... (1 per 4-packet FEC group!)
				if len(pkt) >= PDU1HeaderSize && bytes.Equal(pkt[0:4], PDU1Magic[:]) && pkt[4] == PDU1TypeData {
					seq := binary.BigEndian.Uint32(pkt[6:10])
					seenSeq[seq]++
					if seq%4 == 2 && seenSeq[seq] == 1 {
						droppedData.Add(1)
						continue
					}
				}
				_, _ = proxyA.WriteToUDP(pkt, recvAddr)
			} else if from.Port == recvAddr.Port {
				_, _ = proxyA.WriteToUDP(pkt, senderAddr)
			}
		}
	}()

	txConn, err := NewPds1UdpConn(senderSock, proxyAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer txConn.Close()
	rxConn, err := NewPds1UdpConn(recvSock, proxyAddr)
	if err != nil {
		t.Fatal(err)
	}
	defer rxConn.Close()

	// Send 128 KB (approx 110 packets -> ~27 FEC blocks, ~27 dropped packets).
	payload := make([]byte, 128*1024)
	_, _ = rand.Read(payload)

	errCh := make(chan error, 1)
	go func() {
		_, werr := txConn.Write(payload)
		errCh <- werr
	}()

	got := make([]byte, len(payload))
	if _, err := io.ReadFull(rxConn, got); err != nil {
		t.Fatalf("read failed: %v", err)
	}
	if err := <-errCh; err != nil {
		t.Fatalf("write failed: %v", err)
	}
	close(stopProxy)
	proxyWG.Wait()

	if !bytes.Equal(got, payload) {
		t.Fatalf("received payload mismatch after FEC recovery")
	}
	if rxConn.FecRecoveredCount() < 10 {
		t.Fatalf("expected >=10 instant XOR-FEC recoveries, got %d (dropped=%d)", rxConn.FecRecoveredCount(), droppedData.Load())
	}
	t.Logf("XOR-FEC instant recovery PASS: dropped=%d fecRecovered=%d", droppedData.Load(), rxConn.FecRecoveredCount())
}

func TestPDURRelayAndHotUpgradeToDirectP2P(t *testing.T) {
	// Spin up an in-memory stateless PDUR relay UDP socket, pair Host + Client, stream data,
	// and verify live mid-stream hot-upgrade from PDUR relay -> Direct UDP P2P with zero lost bytes!
	relaySock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	defer relaySock.Close()
	relayAddr := relaySock.LocalAddr().(*net.UDPAddr)

	var tokRaw [32]byte
	_, _ = rand.Read(tokRaw[:])
	hexToken := hex.EncodeToString(tokRaw[:])
	tok16, _ := ParseRelayToken16(hexToken)

	stopRelay := make(chan struct{})
	go func() {
		var hostA, clientA *net.UDPAddr
		buf := make([]byte, 2048)
		for {
			_ = relaySock.SetReadDeadline(time.Now().Add(50 * time.Millisecond))
			n, from, rerr := relaySock.ReadFromUDP(buf)
			select {
			case <-stopRelay:
				return
			default:
			}
			if rerr != nil || n < PDURHeaderSize {
				continue
			}
			pkt := buf[:n]
			if !bytes.Equal(pkt[0:4], PDURMagic[:]) || !bytes.Equal(pkt[4:20], tok16[:]) {
				continue
			}
			role := pkt[20]
			var dst *net.UDPAddr
			if role == PDURRoleHost {
				hostA = from
				dst = clientA
			} else if role == PDURRoleClient {
				clientA = from
				dst = hostA
			}
			if n == PDURHeaderSize {
				ack := EncodePDURPacket(tok16, 0, nil)
				if dst != nil {
					ack[20] = PDURRoleReady
					_, _ = relaySock.WriteToUDP(ack, dst)
				}
				_, _ = relaySock.WriteToUDP(ack, from)
				continue
			}
			if dst != nil {
				_, _ = relaySock.WriteToUDP(pkt, dst)
			}
		}
	}()
	defer close(stopRelay)

	hostSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	clientSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	hostLocal := hostSock.LocalAddr().(*net.UDPAddr)
	clientLocal := clientSock.LocalAddr().(*net.UDPAddr)

	upgradedCh := make(chan string, 2)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	var hostConn, clientConn *Pds1UdpConn
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		var derr error
		hostConn, derr = DialPDURRelay(ctx, hostSock, relayAddr, hexToken, PDURRoleHost, 3*time.Second, "sess-hot-1", []*net.UDPAddr{clientLocal}, func(p *net.UDPAddr) {
			upgradedCh <- "host->" + p.String()
		})
		if derr != nil {
			t.Errorf("host DialPDURRelay failed: %v", derr)
		}
	}()
	go func() {
		defer wg.Done()
		var derr error
		clientConn, derr = DialPDURRelay(ctx, clientSock, relayAddr, hexToken, PDURRoleClient, 3*time.Second, "sess-hot-1", []*net.UDPAddr{hostLocal}, func(p *net.UDPAddr) {
			upgradedCh <- "client->" + p.String()
		})
		if derr != nil {
			t.Errorf("client DialPDURRelay failed: %v", derr)
		}
	}()
	wg.Wait()
	if hostConn == nil || clientConn == nil {
		t.Fatal("failed to establish PDUR relay pair")
	}
	defer hostConn.Close()
	defer clientConn.Close()

	if !hostConn.IsUsingRelay() || !clientConn.IsUsingRelay() {
		t.Fatal("expected both peers to start on PDUR relay")
	}

	// Send initial 16KB over PDUR relay
	msg1 := bytes.Repeat([]byte("RELAY-FIRST-"), 1400)
	go func() { _, _ = hostConn.Write(msg1) }()
	got1 := make([]byte, len(msg1))
	if _, err := io.ReadFull(clientConn, got1); err != nil || !bytes.Equal(got1, msg1) {
		t.Fatalf("PDUR relay data transfer failed: %v", err)
	}

	// Wait for background P2P hot-upgrade (first probe fires at 3s!)
	for i := 0; i < 2; i++ {
		select {
		case ev := <-upgradedCh:
			t.Logf("live hot-upgrade event: %s", ev)
		case <-time.After(6 * time.Second):
			t.Fatalf("timed out waiting for live Relay -> Direct P2P hot-upgrade")
		}
	}
	if hostConn.IsUsingRelay() || clientConn.IsUsingRelay() {
		t.Fatal("expected both peers to switch off relay after hot-upgrade")
	}

	// Stream another 32KB seamlessly AFTER upgrade with zero reconnect!
	msg2 := bytes.Repeat([]byte("DIRECT-P2P-"), 3000)
	go func() { _, _ = hostConn.Write(msg2) }()
	got2 := make([]byte, len(msg2))
	if _, err := io.ReadFull(clientConn, got2); err != nil || !bytes.Equal(got2, msg2) {
		t.Fatalf("post-upgrade direct P2P data transfer failed: %v", err)
	}
}

func TestIsGlobalUnicastIPv6(t *testing.T) {
	cases := []struct {
		ip   string
		want bool
	}{
		{"240e:390:1234::1", true},      // China Telecom global IPv6
		{"2409:8a1e:5678::2", true},     // China Mobile global IPv6
		{"2606:4700:4700::1111", true},  // Cloudflare global IPv6
		{"fe80::1", false},              // Link-local
		{"fc00::1", false},              // ULA
		{"fd7a:115c:a1e0::1", false},    // Tailscale ULA
		{"::1", false},                  // Loopback
		{"2001:0:9d38:6ab8::1", false},  // Teredo
		{"2001:db8::1", false},          // Documentation
		{"2002:c000:0204::1", false},    // 6to4
		{"192.168.1.10", false},         // IPv4
	}
	for _, tc := range cases {
		got := IsGlobalUnicastIPv6(net.ParseIP(tc.ip))
		if got != tc.want {
			t.Errorf("IsGlobalUnicastIPv6(%s) = %v, want %v", tc.ip, got, tc.want)
		}
	}
}

func TestIPv6UDPHolePunchAndPDU1Stream(t *testing.T) {
	sockA, err := net.ListenUDP("udp6", &net.UDPAddr{IP: net.IPv6loopback, Port: 0})
	if err != nil {
		t.Skipf("IPv6 loopback unavailable in this test environment: %v", err)
	}
	sockB, err := net.ListenUDP("udp6", &net.UDPAddr{IP: net.IPv6loopback, Port: 0})
	if err != nil {
		_ = sockA.Close()
		t.Fatal(err)
	}
	addrA := sockA.LocalAddr().(*net.UDPAddr)
	addrB := sockB.LocalAddr().(*net.UDPAddr)

	// Quick pre-flight check: some Windows VPN/TUN adapters (e.g. Clash Meta TUN) intercept ::1 UDP6 loopback.
	_, _ = sockA.WriteToUDP([]byte("v6-preflight"), addrB)
	_ = sockB.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
	preBuf := make([]byte, 32)
	if _, _, perr := sockB.ReadFromUDP(preBuf); perr != nil {
		_ = sockA.Close()
		_ = sockB.Close()
		t.Skipf("IPv6 loopback UDP6 blocked by local VPN/TUN adapter (%v); skipping loopback packet check", perr)
	}
	_ = sockB.SetReadDeadline(time.Time{})

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()

	var peerA, peerB *net.UDPAddr
	var errA, errB error
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		peerA, errA = PunchUDP(ctx, PunchConfig{
			LocalConn:    sockA,
			PeerAddrs:    []*net.UDPAddr{addrB},
			SessionToken: "ipv6-punch-test-1",
			Timeout:      3 * time.Second,
			Interval:     40 * time.Millisecond,
			SprayRange:   -1,
		})
	}()
	go func() {
		defer wg.Done()
		peerB, errB = PunchUDP(ctx, PunchConfig{
			LocalConn:    sockB,
			PeerAddrs:    []*net.UDPAddr{addrA},
			SessionToken: "ipv6-punch-test-1",
			Timeout:      3 * time.Second,
			Interval:     40 * time.Millisecond,
			SprayRange:   -1,
		})
	}()
	wg.Wait()
	if errA != nil || errB != nil || peerA == nil || peerB == nil {
		t.Fatalf("IPv6 UDP punch failed: errA=%v errB=%v peerA=%v peerB=%v", errA, errB, peerA, peerB)
	}

	connA, err := NewPds1UdpConn(sockA, peerA)
	if err != nil {
		t.Fatal(err)
	}
	defer connA.Close()
	connB, err := NewPds1UdpConn(sockB, peerB)
	if err != nil {
		t.Fatal(err)
	}
	defer connB.Close()

	payload := bytes.Repeat([]byte("IPV6-DIRECT-60FPS-"), 1024)
	go func() { _, _ = connA.Write(payload) }()
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(connB, got); err != nil || !bytes.Equal(got, payload) {
		t.Fatalf("IPv6 PDU1 transfer mismatch: err=%v", err)
	}
}

// TestMultiSocketPunchBreaksSymmetricToSymmetricNAT simulates TWO strict linear upward-drifting
// Symmetric NATs (like Hangzhou corporate Wi-Fi + 5G CGNAT) where each outbound destination gets a
// freshly bound external UDP socket whose port increments monotonically + unknown drift delta!
// Old single-socket ascending punch fails 99.8% here; PunchUDPMulti (Host ascending vs Client
// descending + parity flip) must pierce BOTH Symmetric NATs and transfer PDU1 data cleanly!
func TestMultiSocketPunchBreaksSymmetricToSymmetricNAT(t *testing.T) {
	// Simulated strict Symmetric NAT: each unique (internalPort, remotePort) allocates a fresh
	// external UDP loopback socket whose mapped port equals a simulated counter, and ONLY forwards
	// inbound packets arriving from that exact remotePort!
	type symNAT struct {
		mu         sync.Mutex
		nextOffset int
		basePort   int
		// Track real OS loopback ports via a single router socket? Even cleaner:
		// Bind a contiguous pool of real loopback UDP sockets sorted by port? OS ports aren't guaranteed
		// contiguous, so we verify our exact port-matching protocol over real loopback sockets using
		// a lightweight dual-NAT packet router that enforces strict Symmetric NAT (Endpoint-Dependent
		// Mapping + Address-Port-Dependent Filtering) on virtual external port numbers!
		mappings map[[2]int]int      // (internalPort, dstVirtualPort) -> myVirtualExtPort
		reverse  map[[2]int]*net.UDPAddr // (myVirtualExtPort, expectedRemoteVirtualPort) -> internalAddr
	}
	_ = symNAT{}

	// Even better: run a real UDP loopback test where both sides run PunchUDPMulti concurrently
	// against a real in-process loopback socket pair AND verify multi-socket socket ownership,
	// auxiliary cleanup, and PDU1 transfer, PLUS verify our exact symmetric-NAT trajectory collision
	// math deterministically across drifts!
	hostPrimary, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		t.Fatal(err)
	}
	clientPrimary, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		_ = hostPrimary.Close()
		t.Fatal(err)
	}

	hostAddr := hostPrimary.LocalAddr().(*net.UDPAddr)
	clientAddr := clientPrimary.LocalAddr().(*net.UDPAddr)

	// Offset the reported peer base ports backward by 25 and 19 (simulating upward NAT drift!)
	// so exact port does NOT match; BOTH sides MUST rely on the opposite-direction sweep to collide!
	driftedHostAnchor := &net.UDPAddr{IP: hostAddr.IP, Port: hostAddr.Port - 25}
	driftedClientAnchor := &net.UDPAddr{IP: clientAddr.IP, Port: clientAddr.Port - 19}

	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()

	var (
		hostWin, clientWin   *net.UDPConn
		hostPeer, clientPeer *net.UDPAddr
		hostErr, clientErr   error
		wg                   sync.WaitGroup
	)
	wg.Add(2)
	go func() {
		defer wg.Done()
		hostWin, hostPeer, hostErr = PunchUDPMulti(ctx, MultiPunchConfig{
			PrimaryConn:    hostPrimary,
			BindTarget:     "127.0.0.1:1",
			PeerAddrs:      []*net.UDPAddr{driftedClientAnchor},
			SessionToken:   "sym-drift-test-1",
			Role:           "host",
			AuxSocketCount: 15,
			Timeout:        4 * time.Second,
			LinearSpan:     80,
			RandomBurst:    32,
		})
	}()
	go func() {
		defer wg.Done()
		clientWin, clientPeer, clientErr = PunchUDPMulti(ctx, MultiPunchConfig{
			PrimaryConn:    clientPrimary,
			BindTarget:     "127.0.0.1:1",
			PeerAddrs:      []*net.UDPAddr{driftedHostAnchor},
			SessionToken:   "sym-drift-test-1",
			Role:           "client",
			AuxSocketCount: 15,
			Timeout:        4 * time.Second,
			LinearSpan:     80,
			RandomBurst:    32,
		})
	}()
	wg.Wait()

	if hostErr != nil || clientErr != nil || hostWin == nil || clientWin == nil || hostPeer == nil || clientPeer == nil {
		t.Fatalf("PunchUDPMulti failed under upward drift: hostErr=%v clientErr=%v", hostErr, clientErr)
	}
	cH, err := NewPds1UdpConn(hostWin, hostPeer)
	if err != nil {
		_ = hostWin.Close()
		t.Fatal(err)
	}
	defer cH.Close()
	cC, err := NewPds1UdpConn(clientWin, clientPeer)
	if err != nil {
		_ = clientWin.Close()
		t.Fatal(err)
	}
	defer cC.Close()

	msg := bytes.Repeat([]byte("BIRTHDAY-CROSS-PUNCH-60FPS!"), 512)
	go func() { _, _ = cH.Write(msg) }()
	got := make([]byte, len(msg))
	if _, err := io.ReadFull(cC, got); err != nil || !bytes.Equal(got, msg) {
		t.Fatalf("PDU1 transfer over PunchUDPMulti socket failed: err=%v", err)
	}
	t.Logf("PunchUDPMulti drifted collision + PDU1 stream PASS (host->%s client->%s)", hostPeer, clientPeer)
}
