// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// PDU1 v2 reliable, low-latency UDP stream transport implementing net.Conn:
//   - 14-byte big-endian PDU1 framing (DATA, ACK+32b SACK, PING, PONG, CLOSE, XOR-FEC)
//   - High-BDP 256-packet sliding window with fast-retransmit on SACK gap
//   - Inline Block XOR-FEC (K=4, pktType=6) for 0ms single-packet-loss recovery on WAN/5G
//   - Optional 21-byte PDUR stateless UDP blind relay framing (zero TCP head-of-line blocking)
//   - Optional seamless mid-stream Relay -> Direct UDP P2P hot-upgrade (zero disconnect)

package netutil

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	mrand "math/rand/v2"
	"net"
	"os"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// PDU1HeaderSize is the frozen 14-byte big-endian PDU1 packet header size.
	PDU1HeaderSize = 14

	// PDU1MaxPayload is the maximum DATA/FEC payload size per UDP datagram (MTU-safe even with 21B PDUR header).
	PDU1MaxPayload = 1180

	// PDU1MaxInFlight is the high-BDP sliding send window size in packets (~300 KB).
	PDU1MaxInFlight = 256

	// PDU1FecGroupSize is the default XOR-FEC block size (1 parity packet per 4 data packets).
	PDU1FecGroupSize = 4

	// PDU1 packet types.
	PDU1TypeData  uint8 = 1
	PDU1TypeAck   uint8 = 2
	PDU1TypePing  uint8 = 3
	PDU1TypePong  uint8 = 4
	PDU1TypeClose uint8 = 5
	PDU1TypeFec   uint8 = 6

	// PDUR stateless UDP blind relay outer header (4B "PDUR" + 16B token16 + 1B role).
	PDURHeaderSize = 21
	PDURRoleHost   = uint8(1)
	PDURRoleClient = uint8(2)
	PDURRoleReady  = uint8(3)

	pdu1TickInterval        = 10 * time.Millisecond
	pdu1DelayedAckThreshold = 10 * time.Millisecond
	pdu1FecFlushThreshold   = 12 * time.Millisecond
	pdu1MinRTO              = 40 * time.Millisecond
	pdu1MaxRTO              = 320 * time.Millisecond
	pdu1InitialSRTT         = 60 * time.Millisecond
	pdu1KeepaliveInterval   = 3 * time.Second
	pdu1IdleTimeout         = 15 * time.Second
	pdu1MaxReorderAhead     = 1024
	pdu1FecHistoryWindow    = 192
	pdu1MaxFecGroups        = 48
)

// PDU1Magic is the 4-byte ASCII magic prefix for all PDU1 packets.
var PDU1Magic = [4]byte{'P', 'D', 'U', '1'}

// PDURMagic is the 4-byte ASCII magic prefix for stateless UDP blind relay envelopes.
var PDURMagic = [4]byte{'P', 'D', 'U', 'R'}

var (
	punchProbeBytes = []byte(PunchProbePrefix)
	punchAckBytes   = []byte(PunchAckPrefix)
)

// ParseRelayToken16 decodes the first 32 hex chars of a relay token into a 16-byte PDUR binary token.
func ParseRelayToken16(hexToken string) ([16]byte, error) {
	var out [16]byte
	s := strings.TrimSpace(hexToken)
	if len(s) < 32 {
		return out, errors.New("netutil: relay token shorter than 32 hex chars")
	}
	raw, err := hex.DecodeString(s[:32])
	if err != nil || len(raw) != 16 {
		return out, errors.New("netutil: invalid hex relay token")
	}
	copy(out[:], raw)
	return out, nil
}

// EncodePDURPacket wraps a raw PDU1 payload (or empty keepalive) in a 21-byte PDUR envelope.
func EncodePDURPacket(token16 [16]byte, role uint8, inner []byte) []byte {
	out := make([]byte, PDURHeaderSize+len(inner))
	copy(out[0:4], PDURMagic[:])
	copy(out[4:20], token16[:])
	out[20] = role
	if len(inner) > 0 {
		copy(out[PDURHeaderSize:], inner)
	}
	return out
}

type pdu1TimeoutError struct{}

func (pdu1TimeoutError) Error() string   { return "pdu1: i/o timeout" }
func (pdu1TimeoutError) Timeout() bool   { return true }
func (pdu1TimeoutError) Temporary() bool { return true }
func (pdu1TimeoutError) Unwrap() error   { return os.ErrDeadlineExceeded }

var errPDU1Timeout net.Error = pdu1TimeoutError{}

type pdu1SentPacket struct {
	seq         uint32
	wire        []byte
	firstSent   time.Time
	lastSent    time.Time
	retransmits int
	sacked      bool
}

type pdu1FecGroup struct {
	baseSeq    uint32
	groupSize  uint8
	xorLen     uint32
	xorPayload []byte
	receivedAt time.Time
}

// Pds1UdpOptions configures optional PDUR relay wrapping, FEC, and background P2P hot-upgrade.
type Pds1UdpOptions struct {
	DirectPeer       *net.UDPAddr        // Direct peer address (used when RelayAddr is nil)
	RelayAddr        *net.UDPAddr        // Optional stateless PDUR UDP blind relay address
	RelayToken16     [16]byte            // 16-byte binary relay token (required if RelayAddr != nil)
	RelayRole        uint8               // PDURRoleHost (1) or PDURRoleClient (2)
	DisableFEC       bool                // Disable inline XOR-FEC parity emission (still decodes inbound FEC)
	UpgradeSessionID string              // Optional session ID for seamless Relay -> Direct UDP P2P hot-upgrade
	UpgradePeers     []*net.UDPAddr      // Optional peer public UDP candidates for background P2P probing
	OnRouteUpgraded  func(*net.UDPAddr)  // Optional callback fired once when live session upgrades to direct P2P
	PrefetchedPkts   [][]byte            // Optional already-read raw PDU1 packets to replay on startup
}

// Pds1UdpConn wraps an existing *net.UDPConn as a reliable, low-latency, XOR-FEC-protected net.Conn
// supporting both direct UDP P2P and PDUR stateless UDP blind relay with seamless mid-stream P2P upgrade.
type Pds1UdpConn struct {
	udp *net.UDPConn

	// Route destination state (protected by routeMu; supports atomic Relay -> Direct P2P swap).
	routeMu       sync.RWMutex
	directPeer    *net.UDPAddr
	relayAddr     *net.UDPAddr
	relayToken16  [16]byte
	relayRole     uint8
	usingRelay    bool
	upgradedAt    time.Time
	upgradeSessID string
	upgradePeers  []*net.UDPAddr
	onUpgraded    func(*net.UDPAddr)

	closedCh  chan struct{}
	closeOnce sync.Once
	closed    atomic.Bool

	// Send side state (protected by sendMu).
	sendMu        sync.Mutex
	nextSeq       uint32
	inFlight      map[uint32]*pdu1SentPacket
	srtt          time.Duration
	hasSRTT       bool
	writeDeadline time.Time
	sendWake      chan struct{}
	remoteClosedW bool
	fecEnabled    bool
	fecBaseSeq    uint32
	fecCount      uint8
	fecXorLen     uint32
	fecXorBuf     []byte
	fecStartedAt  time.Time

	// Receive side state (protected by recvMu).
	recvMu          sync.Mutex
	recvContig      uint32
	reorder         map[uint32][]byte
	fecHistory      map[uint32][]byte
	fecGroups       map[uint32]*pdu1FecGroup
	recvBuf         [][]byte
	unackedContig   int
	ackPending      bool
	ackPendingSince time.Time
	readDeadline    time.Time
	recvWake        chan struct{}
	remoteClosedR   bool

	// Telemetry & keepalive state.
	lastRecvUnixNano atomic.Int64
	pingSeq          atomic.Uint32
	lastPingAt       time.Time
	fecRecovered     atomic.Uint64

	wg sync.WaitGroup
}

// NewPds1UdpConn creates a reliable PDU1+FEC stream over an already-punched UDPConn and verified peer address.
func NewPds1UdpConn(udp *net.UDPConn, peer *net.UDPAddr) (*Pds1UdpConn, error) {
	return NewPds1UdpConnWithOptions(udp, Pds1UdpOptions{DirectPeer: peer})
}

// NewPds1UdpConnWithOptions creates a PDU1+FEC stream in either Direct P2P or PDUR UDP Blind Relay mode.
func NewPds1UdpConnWithOptions(udp *net.UDPConn, opts Pds1UdpOptions) (*Pds1UdpConn, error) {
	if udp == nil {
		return nil, errors.New("netutil: nil UDPConn for Pds1UdpConn")
	}
	useRelay := opts.RelayAddr != nil && opts.RelayAddr.IP != nil && opts.RelayAddr.Port > 0
	if !useRelay && (opts.DirectPeer == nil || opts.DirectPeer.IP == nil || opts.DirectPeer.Port <= 0) {
		return nil, errors.New("netutil: either DirectPeer or RelayAddr must be configured for Pds1UdpConn")
	}
	if useRelay && opts.RelayRole != PDURRoleHost && opts.RelayRole != PDURRoleClient {
		return nil, errors.New("netutil: invalid PDUR relay role")
	}

	_ = udp.SetDeadline(time.Time{})
	_ = udp.SetReadBuffer(1024 * 1024)
	_ = udp.SetWriteBuffer(512 * 1024)

	copyAddr := func(a *net.UDPAddr) *net.UDPAddr {
		if a == nil {
			return nil
		}
		return &net.UDPAddr{IP: append(net.IP(nil), a.IP...), Port: a.Port, Zone: a.Zone}
	}

	now := time.Now()
	c := &Pds1UdpConn{
		udp:           udp,
		directPeer:    copyAddr(opts.DirectPeer),
		relayAddr:     copyAddr(opts.RelayAddr),
		relayToken16:  opts.RelayToken16,
		relayRole:     opts.RelayRole,
		usingRelay:    useRelay,
		upgradeSessID: strings.TrimSpace(opts.UpgradeSessionID),
		onUpgraded:    opts.OnRouteUpgraded,
		closedCh:      make(chan struct{}),
		nextSeq:       1,
		inFlight:      make(map[uint32]*pdu1SentPacket, PDU1MaxInFlight),
		srtt:          pdu1InitialSRTT,
		sendWake:      make(chan struct{}),
		fecEnabled:    !opts.DisableFEC,
		reorder:       make(map[uint32][]byte, 128),
		fecHistory:    make(map[uint32][]byte, pdu1FecHistoryWindow),
		fecGroups:     make(map[uint32]*pdu1FecGroup, pdu1MaxFecGroups),
		recvWake:      make(chan struct{}),
		lastPingAt:    now,
	}
	for _, p := range opts.UpgradePeers {
		if p != nil && p.IP != nil && p.Port > 0 {
			c.upgradePeers = append(c.upgradePeers, copyAddr(p))
		}
	}
	c.lastRecvUnixNano.Store(now.UnixNano())

	// Replay any prefetched PDU1 packets received during PDUR readiness handshake.
	for _, raw := range opts.PrefetchedPkts {
		c.processPDU1Packet(raw, now)
	}

	c.wg.Add(2)
	go c.readLoop()
	go c.timerLoop()

	if useRelay && c.upgradeSessID != "" && len(c.upgradePeers) > 0 {
		c.wg.Add(1)
		go c.p2pUpgradeLoop()
	}

	return c, nil
}

// FecRecoveredCount returns the cumulative number of lost DATA packets recovered instantaneously via XOR-FEC.
func (c *Pds1UdpConn) FecRecoveredCount() uint64 {
	return c.fecRecovered.Load()
}

// IsUsingRelay reports whether the stream is currently routed via PDUR UDP Blind Relay.
func (c *Pds1UdpConn) IsUsingRelay() bool {
	c.routeMu.RLock()
	defer c.routeMu.RUnlock()
	return c.usingRelay
}

// DialPDURRelay registers on a stateless PDUR UDP blind relay and waits for the peer to become ready
// (or for the peer's first wrapped PDU1 packet), then returns an active Pds1UdpConn.
func DialPDURRelay(
	ctx context.Context,
	udp *net.UDPConn,
	relayAddr *net.UDPAddr,
	hexToken string,
	role uint8,
	waitTimeout time.Duration,
	upgradeSessID string,
	upgradePeers []*net.UDPAddr,
	onUpgraded func(*net.UDPAddr),
) (*Pds1UdpConn, error) {
	if udp == nil || relayAddr == nil || relayAddr.IP == nil || relayAddr.Port <= 0 {
		return nil, errors.New("netutil: invalid PDUR relay parameters")
	}
	tok16, err := ParseRelayToken16(hexToken)
	if err != nil {
		return nil, err
	}
	if waitTimeout <= 0 {
		waitTimeout = 3500 * time.Millisecond
	}

	regPkt := EncodePDURPacket(tok16, role, nil)
	deadline := time.Now().Add(waitTimeout)
	nextPing := time.Time{}
	buf := make([]byte, 2048)
	var prefetched [][]byte

	for {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		now := time.Now()
		if !now.Before(deadline) {
			return nil, errors.New("netutil: PDUR UDP relay pair timeout")
		}
		if !now.Before(nextPing) {
			_, _ = udp.WriteToUDP(regPkt, relayAddr)
			nextPing = now.Add(60 * time.Millisecond)
		}

		waitUntil := nextPing
		if waitUntil.After(deadline) {
			waitUntil = deadline
		}
		_ = udp.SetReadDeadline(waitUntil)
		n, remote, rerr := udp.ReadFromUDP(buf)
		if rerr != nil {
			if ne, ok := rerr.(net.Error); ok && ne.Timeout() {
				continue
			}
			return nil, rerr
		}
		if remote == nil || remote.Port != relayAddr.Port || !remote.IP.Equal(relayAddr.IP) {
			continue
		}
		pkt := buf[:n]
		if len(pkt) < PDURHeaderSize ||
			pkt[0] != PDURMagic[0] || pkt[1] != PDURMagic[1] ||
			pkt[2] != PDURMagic[2] || pkt[3] != PDURMagic[3] {
			continue
		}
		if !bytes.Equal(pkt[4:20], tok16[:]) {
			continue
		}
		if len(pkt) == PDURHeaderSize {
			if pkt[20] == PDURRoleReady {
				break
			}
			continue
		}
		// Peer already started sending wrapped PDU1 packets! Preserve it and activate immediately.
		inner := make([]byte, len(pkt)-PDURHeaderSize)
		copy(inner, pkt[PDURHeaderSize:])
		prefetched = append(prefetched, inner)
		break
	}

	_ = udp.SetReadDeadline(time.Time{})
	return NewPds1UdpConnWithOptions(udp, Pds1UdpOptions{
		RelayAddr:        relayAddr,
		RelayToken16:     tok16,
		RelayRole:        role,
		UpgradeSessionID: upgradeSessID,
		UpgradePeers:     upgradePeers,
		OnRouteUpgraded:  onUpgraded,
		PrefetchedPkts:   prefetched,
	})
}

func encodePDU1Packet(pktType, flags uint8, seq, sackMask uint32, payload []byte) []byte {
	buf := make([]byte, PDU1HeaderSize+len(payload))
	copy(buf[0:4], PDU1Magic[:])
	buf[4] = pktType
	buf[5] = flags
	binary.BigEndian.PutUint32(buf[6:10], seq)
	binary.BigEndian.PutUint32(buf[10:14], sackMask)
	if len(payload) > 0 {
		copy(buf[PDU1HeaderSize:], payload)
	}
	return buf
}

func (c *Pds1UdpConn) sendPDU1(pduWire []byte) error {
	c.routeMu.RLock()
	useRelay := c.usingRelay
	var dst *net.UDPAddr
	var out []byte
	if useRelay {
		dst = c.relayAddr
		out = EncodePDURPacket(c.relayToken16, c.relayRole, pduWire)
	} else {
		dst = c.directPeer
		out = pduWire
	}
	c.routeMu.RUnlock()

	if dst == nil {
		return net.ErrClosed
	}
	_, err := c.udp.WriteToUDP(out, dst)
	return err
}

func (c *Pds1UdpConn) upgradeToDirect(peer *net.UDPAddr) bool {
	if peer == nil || peer.IP == nil || peer.Port <= 0 {
		return false
	}
	peerCopy := &net.UDPAddr{IP: append(net.IP(nil), peer.IP...), Port: peer.Port, Zone: peer.Zone}

	c.routeMu.Lock()
	if !c.usingRelay {
		c.routeMu.Unlock()
		return false
	}
	c.directPeer = peerCopy
	c.usingRelay = false
	c.upgradedAt = time.Now()
	cb := c.onUpgraded
	c.routeMu.Unlock()

	if cb != nil {
		go cb(peerCopy)
	}
	return true
}

func (c *Pds1UdpConn) p2pUpgradeLoop() {
	defer c.wg.Done()
	probe := []byte(PunchProbePrefix + c.upgradeSessID)

	// Build progressive DISCO probe sets:
	//   - coreTargets: exact peer addresses + ±8 ports (instant Cone / UPnP / low-drift hit)
	//   - wideTargets: +9..+48 linear symmetric drift ports
	coreTargets := make([]*net.UDPAddr, 0, len(c.upgradePeers)*17)
	wideTargets := make([]*net.UDPAddr, 0, len(c.upgradePeers)*40)
	baseIPs := make([]net.IP, 0, len(c.upgradePeers))
	seen := make(map[string]struct{})
	seenIP := make(map[string]struct{})
	addTarget := func(dst *[]*net.UDPAddr, ip net.IP, port int) {
		if port < 1 || port > 65535 {
			return
		}
		a := &net.UDPAddr{IP: append(net.IP(nil), ip...), Port: port}
		k := a.String()
		if _, dup := seen[k]; !dup {
			seen[k] = struct{}{}
			*dst = append(*dst, a)
		}
	}
	for _, p := range c.upgradePeers {
		if ip4 := p.IP.To4(); ip4 != nil {
			if _, ok := seenIP[ip4.String()]; !ok {
				seenIP[ip4.String()] = struct{}{}
				baseIPs = append(baseIPs, append(net.IP(nil), ip4...))
			}
		}
		addTarget(&coreTargets, p.IP, p.Port)
		for d := 1; d <= 8; d++ {
			addTarget(&coreTargets, p.IP, p.Port+d)
			addTarget(&coreTargets, p.IP, p.Port-d)
		}
		for d := 9; d <= 48; d++ {
			addTarget(&wideTargets, p.IP, p.Port+d)
		}
	}
	if len(coreTargets) == 0 {
		return
	}

	// Tailscale-style continuous periodic DISCO hot-upgrade:
	// Fast initial cadence (2s, 6s, 12s, 20s), then every 25s for the entire lifetime of the session
	// while still on relay (negligible <50 B/s overhead, 0ms black screen on upgrade).
	initialDelays := []time.Duration{2 * time.Second, 6 * time.Second, 12 * time.Second, 20 * time.Second}
	cycle := 0
	for {
		wait := 25 * time.Second
		if cycle < len(initialDelays) {
			wait = initialDelays[cycle]
		}
		timer := time.NewTimer(wait)
		select {
		case <-c.closedCh:
			timer.Stop()
			return
		case <-timer.C:
		}
		if !c.IsUsingRelay() || c.closed.Load() {
			return
		}
		for burst := 0; burst < 2; burst++ {
			if !c.IsUsingRelay() || c.closed.Load() {
				return
			}
			for _, dst := range coreTargets {
				_, _ = c.udp.WriteToUDP(probe, dst)
			}
			if cycle >= 1 {
				for _, dst := range wideTargets {
					_, _ = c.udp.WriteToUDP(probe, dst)
				}
				for _, ip := range baseIPs {
					for r := 0; r < 24; r++ {
						p := 10000 + mrand.IntN(55000)
						_, _ = c.udp.WriteToUDP(probe, &net.UDPAddr{IP: ip, Port: p})
					}
				}
			}
			select {
			case <-c.closedCh:
				return
			case <-time.After(65 * time.Millisecond):
			}
		}
		cycle++
	}
}

func (c *Pds1UdpConn) signalSendWakeLocked() {
	close(c.sendWake)
	c.sendWake = make(chan struct{})
}

func (c *Pds1UdpConn) signalRecvWakeLocked() {
	close(c.recvWake)
	c.recvWake = make(chan struct{})
}

func (c *Pds1UdpConn) currentRTOLocked() time.Duration {
	rto := time.Duration(float64(c.srtt) * 1.5)
	if rto < pdu1MinRTO {
		return pdu1MinRTO
	}
	if rto > pdu1MaxRTO {
		return pdu1MaxRTO
	}
	return rto
}

func (c *Pds1UdpConn) updateSRTTLocked(sample time.Duration) {
	if sample <= 0 {
		sample = time.Millisecond
	}
	if !c.hasSRTT {
		c.srtt = sample
		c.hasSRTT = true
		return
	}
	// Fast-down convergence so a single initial 5G/cross-carrier jitter spike never locks RTO at 320ms!
	if sample < c.srtt {
		c.srtt = (c.srtt + sample) / 2
	} else {
		c.srtt = (c.srtt*7 + sample) / 8
	}
}

func addrEqual(a, b *net.UDPAddr) bool {
	if a == nil || b == nil {
		return false
	}
	return a.Port == b.Port && a.IP.Equal(b.IP)
}

func (c *Pds1UdpConn) readLoop() {
	defer c.wg.Done()
	buf := make([]byte, 2048)

	for {
		n, remote, err := c.udp.ReadFromUDP(buf)
		if err != nil {
			if c.closed.Load() || errors.Is(err, net.ErrClosed) {
				return
			}
			// Ignore transient UDP socket errors (e.g. Windows WSAECONNRESET from ICMP port unreachable).
			continue
		}
		if remote == nil || n == 0 {
			continue
		}
		pkt := buf[:n]

		c.routeMu.RLock()
		useRelay := c.usingRelay
		relayAddr := c.relayAddr
		directPeer := c.directPeer
		tok16 := c.relayToken16
		upgradeSessID := c.upgradeSessID
		upgradedAt := c.upgradedAt
		c.routeMu.RUnlock()

		// 1. Check for PDUR-wrapped relay packets from our configured relay server.
		if relayAddr != nil && addrEqual(remote, relayAddr) &&
			len(pkt) >= PDURHeaderSize &&
			pkt[0] == PDURMagic[0] && pkt[1] == PDURMagic[1] &&
			pkt[2] == PDURMagic[2] && pkt[3] == PDURMagic[3] {
			if !bytes.Equal(pkt[4:20], tok16[:]) {
				continue
			}
			// Accept relay packets while using relay OR during 2s drain window right after hot-upgrade.
			if !useRelay && time.Since(upgradedAt) > 2*time.Second {
				continue
			}
			if len(pkt) == PDURHeaderSize {
				c.lastRecvUnixNano.Store(time.Now().UnixNano())
				continue
			}
			c.processPDU1Packet(pkt[PDURHeaderSize:], time.Now())
			continue
		}

		// 2. Check for live background P2P upgrade probe/ACK while running on PDUR relay.
		if upgradeSessID != "" && (bytes.HasPrefix(pkt, punchProbeBytes) || bytes.HasPrefix(pkt, punchAckBytes)) {
			expectedProbe := PunchProbePrefix + upgradeSessID
			expectedAck := PunchAckPrefix + upgradeSessID
			s := string(pkt)
			if s == expectedProbe || s == expectedAck {
				ackBytes := []byte(expectedAck)
				for i := 0; i < 4; i++ {
					_, _ = c.udp.WriteToUDP(ackBytes, remote)
				}
				if useRelay {
					c.upgradeToDirect(remote)
				}
			}
			continue
		}

		// 3. Direct P2P packet from verified peer.
		if directPeer == nil || !addrEqual(remote, directPeer) {
			continue
		}
		if bytes.HasPrefix(pkt, punchProbeBytes) || bytes.HasPrefix(pkt, punchAckBytes) {
			continue
		}
		c.processPDU1Packet(pkt, time.Now())
	}
}

func (c *Pds1UdpConn) processPDU1Packet(pkt []byte, now time.Time) {
	if len(pkt) < PDU1HeaderSize {
		return
	}
	if pkt[0] != PDU1Magic[0] || pkt[1] != PDU1Magic[1] || pkt[2] != PDU1Magic[2] || pkt[3] != PDU1Magic[3] {
		return
	}

	c.lastRecvUnixNano.Store(now.UnixNano())

	pktType := pkt[4]
	flags := pkt[5]
	seq := binary.BigEndian.Uint32(pkt[6:10])
	sackMask := binary.BigEndian.Uint32(pkt[10:14])
	payload := pkt[PDU1HeaderSize:]

	switch pktType {
	case PDU1TypeData:
		c.handleData(seq, payload, now)
	case PDU1TypeFec:
		c.handleFec(flags, seq, sackMask, payload, now)
	case PDU1TypeAck:
		c.handleAck(seq, sackMask, now)
	case PDU1TypePing:
		pong := encodePDU1Packet(PDU1TypePong, 0, seq, 0, nil)
		_ = c.sendPDU1(pong)
	case PDU1TypePong:
		// Keepalive liveness timestamp already refreshed above.
	case PDU1TypeClose:
		c.handleRemoteClose()
	}
}

func (c *Pds1UdpConn) recordFecHistoryLocked(seq uint32, cp []byte) {
	c.fecHistory[seq] = cp
	if len(c.fecHistory) > pdu1FecHistoryWindow+32 && c.recvContig > pdu1FecHistoryWindow {
		cutoff := c.recvContig - pdu1FecHistoryWindow
		for k := range c.fecHistory {
			if k < cutoff {
				delete(c.fecHistory, k)
			}
		}
	}
}

func (c *Pds1UdpConn) deliverDataLocked(seq uint32, cp []byte, now time.Time) (sendAckNow bool) {
	if c.remoteClosedR {
		return false
	}
	c.recordFecHistoryLocked(seq, cp)

	switch {
	case seq <= c.recvContig:
		c.unackedContig = 0
		c.ackPending = false
		return true

	case seq == c.recvContig+1:
		c.recvBuf = append(c.recvBuf, cp)
		c.recvContig++
		for {
			next, ok := c.reorder[c.recvContig+1]
			if !ok {
				break
			}
			delete(c.reorder, c.recvContig+1)
			c.recvBuf = append(c.recvBuf, next)
			c.recvContig++
		}
		c.signalRecvWakeLocked()

		c.unackedContig++
		if c.unackedContig >= 2 || len(c.reorder) > 0 {
			c.unackedContig = 0
			c.ackPending = false
			return true
		}
		c.ackPending = true
		c.ackPendingSince = now
		return false

	default:
		if seq-c.recvContig <= pdu1MaxReorderAhead {
			if _, exists := c.reorder[seq]; !exists {
				c.reorder[seq] = cp
			}
		}
		c.unackedContig = 0
		c.ackPending = false
		return true
	}
}

// tryFecRecoverLocked scans active XOR-FEC groups and instantaneously reconstructs any single missing DATA packet.
func (c *Pds1UdpConn) tryFecRecoverLocked(now time.Time) bool {
	if len(c.fecGroups) == 0 {
		return false
	}
	sendAck := false
	for {
		recoveredAny := false
		for base, g := range c.fecGroups {
			lastInGroup := base + uint32(g.groupSize) - 1
			if lastInGroup <= c.recvContig {
				delete(c.fecGroups, base)
				continue
			}

			missingCount := 0
			var missingSeq uint32
			for i := uint32(0); i < uint32(g.groupSize); i++ {
				s := base + i
				if _, ok := c.fecHistory[s]; !ok {
					missingCount++
					missingSeq = s
					if missingCount > 1 {
						break
					}
				}
			}

			if missingCount == 0 {
				delete(c.fecGroups, base)
				continue
			}
			if missingCount != 1 {
				continue
			}

			// Exactly 1 packet missing in this FEC block -> instant 0ms XOR recovery!
			recLen := g.xorLen
			recBuf := make([]byte, len(g.xorPayload))
			copy(recBuf, g.xorPayload)
			for i := uint32(0); i < uint32(g.groupSize); i++ {
				s := base + i
				if s == missingSeq {
					continue
				}
				known := c.fecHistory[s]
				recLen ^= uint32(len(known))
				for j := 0; j < len(known) && j < len(recBuf); j++ {
					recBuf[j] ^= known[j]
				}
			}
			delete(c.fecGroups, base)

			if recLen == 0 || int(recLen) > len(recBuf) || int(recLen) > PDU1MaxPayload {
				continue
			}
			recovered := make([]byte, int(recLen))
			copy(recovered, recBuf[:recLen])
			c.fecRecovered.Add(1)
			if c.deliverDataLocked(missingSeq, recovered, now) {
				sendAck = true
			}
			recoveredAny = true
		}
		if !recoveredAny {
			break
		}
	}
	return sendAck
}

func (c *Pds1UdpConn) handleData(seq uint32, payload []byte, now time.Time) {
	if seq == 0 || len(payload) == 0 || len(payload) > PDU1MaxPayload {
		return
	}

	cp := make([]byte, len(payload))
	copy(cp, payload)

	var sendAckNow bool
	var ackSeq uint32
	var sackMask uint32

	c.recvMu.Lock()
	sendAckNow = c.deliverDataLocked(seq, cp, now)
	if c.tryFecRecoverLocked(now) {
		sendAckNow = true
	}
	if sendAckNow {
		ackSeq, sackMask = c.buildAckLocked()
	}
	c.recvMu.Unlock()

	if sendAckNow {
		ackPkt := encodePDU1Packet(PDU1TypeAck, 0, ackSeq, sackMask, nil)
		_ = c.sendPDU1(ackPkt)
	}
}

func (c *Pds1UdpConn) handleFec(groupSize uint8, baseSeq, xorLen uint32, payload []byte, now time.Time) {
	if groupSize < 2 || groupSize > 8 || baseSeq == 0 || len(payload) == 0 || len(payload) > PDU1MaxPayload {
		return
	}

	cp := make([]byte, len(payload))
	copy(cp, payload)

	var sendAckNow bool
	var ackSeq uint32
	var sackMask uint32

	c.recvMu.Lock()
	if c.remoteClosedR || baseSeq+uint32(groupSize)-1 <= c.recvContig {
		c.recvMu.Unlock()
		return
	}
	c.fecGroups[baseSeq] = &pdu1FecGroup{
		baseSeq:    baseSeq,
		groupSize:  groupSize,
		xorLen:     xorLen,
		xorPayload: cp,
		receivedAt: now,
	}
	if len(c.fecGroups) > pdu1MaxFecGroups {
		var oldestBase uint32
		var oldestAt time.Time
		for b, g := range c.fecGroups {
			if oldestAt.IsZero() || g.receivedAt.Before(oldestAt) {
				oldestAt = g.receivedAt
				oldestBase = b
			}
		}
		if oldestBase != 0 {
			delete(c.fecGroups, oldestBase)
		}
	}
	sendAckNow = c.tryFecRecoverLocked(now)
	if sendAckNow {
		ackSeq, sackMask = c.buildAckLocked()
	}
	c.recvMu.Unlock()

	if sendAckNow {
		ackPkt := encodePDU1Packet(PDU1TypeAck, 0, ackSeq, sackMask, nil)
		_ = c.sendPDU1(ackPkt)
	}
}

func (c *Pds1UdpConn) buildAckLocked() (uint32, uint32) {
	ackSeq := c.recvContig
	var mask uint32
	for i := uint32(0); i < 32; i++ {
		if _, ok := c.reorder[ackSeq+1+i]; ok {
			mask |= 1 << i
		}
	}
	return ackSeq, mask
}

func (c *Pds1UdpConn) handleAck(ackSeq, sackMask uint32, now time.Time) {
	var fastRetx [][]byte

	c.sendMu.Lock()
	if ackSeq >= c.nextSeq {
		c.sendMu.Unlock()
		return
	}

	removedAny := false
	for seq, sp := range c.inFlight {
		if seq <= ackSeq {
			if sp.retransmits == 0 {
				c.updateSRTTLocked(now.Sub(sp.firstSent))
			}
			delete(c.inFlight, seq)
			removedAny = true
		}
	}

	if sackMask != 0 {
		for i := uint32(0); i < 32; i++ {
			if sackMask&(1<<i) == 0 {
				continue
			}
			sackedSeq := ackSeq + 1 + i
			if sp, ok := c.inFlight[sackedSeq]; ok && !sp.sacked {
				sp.sacked = true
				if sp.retransmits == 0 {
					c.updateSRTTLocked(now.Sub(sp.firstSent))
				}
			}
		}

		// Fast-retransmit any unacked, unsacked packet with >= 2 higher-seq packets SACKed ahead of it.
		minFastGap := c.currentRTOLocked() / 2
		if minFastGap < 25*time.Millisecond {
			minFastGap = 25 * time.Millisecond
		}
		var candidates []*pdu1SentPacket
		for _, sp := range c.inFlight {
			if sp.sacked {
				continue
			}
			higherSacked := 0
			for otherSeq, other := range c.inFlight {
				if otherSeq > sp.seq && other.sacked {
					higherSacked++
					if higherSacked >= 2 {
						break
					}
				}
			}
			if higherSacked >= 2 && (sp.retransmits == 0 || now.Sub(sp.lastSent) >= minFastGap) {
				candidates = append(candidates, sp)
			}
		}
		if len(candidates) > 1 {
			sort.Slice(candidates, func(i, j int) bool { return candidates[i].seq < candidates[j].seq })
		}
		for _, sp := range candidates {
			sp.lastSent = now
			sp.retransmits++
			fastRetx = append(fastRetx, sp.wire)
		}
	}

	if removedAny {
		c.signalSendWakeLocked()
	}
	c.sendMu.Unlock()

	for _, pkt := range fastRetx {
		_ = c.sendPDU1(pkt)
	}
}

func (c *Pds1UdpConn) handleRemoteClose() {
	c.recvMu.Lock()
	c.remoteClosedR = true
	c.signalRecvWakeLocked()
	c.recvMu.Unlock()

	c.sendMu.Lock()
	c.remoteClosedW = true
	c.signalSendWakeLocked()
	c.sendMu.Unlock()
}

func (c *Pds1UdpConn) flushPendingFecLocked() []byte {
	if !c.fecEnabled || c.fecCount < 2 || len(c.fecXorBuf) == 0 {
		c.fecCount = 0
		c.fecBaseSeq = 0
		c.fecXorLen = 0
		c.fecXorBuf = nil
		return nil
	}
	wire := encodePDU1Packet(PDU1TypeFec, c.fecCount, c.fecBaseSeq, c.fecXorLen, c.fecXorBuf)
	c.fecCount = 0
	c.fecBaseSeq = 0
	c.fecXorLen = 0
	c.fecXorBuf = nil
	return wire
}

func (c *Pds1UdpConn) feedFecLocked(seq uint32, chunk []byte, now time.Time) []byte {
	if !c.fecEnabled {
		return nil
	}
	if c.fecCount == 0 {
		c.fecBaseSeq = seq
		c.fecStartedAt = now
		c.fecXorLen = uint32(len(chunk))
		c.fecXorBuf = make([]byte, len(chunk))
		copy(c.fecXorBuf, chunk)
		c.fecCount = 1
		return nil
	}
	if seq != c.fecBaseSeq+uint32(c.fecCount) {
		// Non-contiguous safety reset.
		c.fecCount = 0
		c.fecXorBuf = nil
		return c.feedFecLocked(seq, chunk, now)
	}
	if len(chunk) > len(c.fecXorBuf) {
		grown := make([]byte, len(chunk))
		copy(grown, c.fecXorBuf)
		c.fecXorBuf = grown
	}
	c.fecXorLen ^= uint32(len(chunk))
	for i := 0; i < len(chunk); i++ {
		c.fecXorBuf[i] ^= chunk[i]
	}
	c.fecCount++
	if c.fecCount >= PDU1FecGroupSize {
		return c.flushPendingFecLocked()
	}
	return nil
}

func (c *Pds1UdpConn) timerLoop() {
	defer c.wg.Done()
	ticker := time.NewTicker(pdu1TickInterval)
	defer ticker.Stop()

	tickCount := 0
	for {
		select {
		case <-c.closedCh:
			return
		case now := <-ticker.C:
			tickCount++

			// 1. Delayed-ACK flush (10ms threshold for single contiguous packets).
			var flushAck bool
			var ackSeq, sackMask uint32
			c.recvMu.Lock()
			if c.ackPending && now.Sub(c.ackPendingSince) >= pdu1DelayedAckThreshold {
				flushAck = true
				c.ackPending = false
				c.unackedContig = 0
				ackSeq, sackMask = c.buildAckLocked()
			}
			c.recvMu.Unlock()
			if flushAck {
				ackPkt := encodePDU1Packet(PDU1TypeAck, 0, ackSeq, sackMask, nil)
				_ = c.sendPDU1(ackPkt)
			}

			// 1.5. Flush partial XOR-FEC block after 12ms so small interactive frames also get 0ms FEC protection!
			var fecWire []byte
			c.sendMu.Lock()
			if c.fecEnabled && c.fecCount >= 2 && now.Sub(c.fecStartedAt) >= pdu1FecFlushThreshold {
				fecWire = c.flushPendingFecLocked()
			}
			c.sendMu.Unlock()
			if fecWire != nil {
				_ = c.sendPDU1(fecWire)
			}

			// 2. Every 20ms: retransmit timed-out unacked packets + check keepalive & idle timeout.
			if tickCount%2 != 0 {
				continue
			}

			lastRecv := time.Unix(0, c.lastRecvUnixNano.Load())
			if now.Sub(lastRecv) >= pdu1IdleTimeout {
				c.closeInternal(false)
				return
			}

			if now.Sub(c.lastPingAt) >= pdu1KeepaliveInterval {
				c.lastPingAt = now
				pid := c.pingSeq.Add(1)
				pingPkt := encodePDU1Packet(PDU1TypePing, 0, pid, 0, nil)
				_ = c.sendPDU1(pingPkt)
			}

			var retx []*pdu1SentPacket
			c.sendMu.Lock()
			rto := c.currentRTOLocked()
			for _, sp := range c.inFlight {
				if !sp.sacked && now.Sub(sp.lastSent) >= rto {
					retx = append(retx, sp)
				}
			}
			if len(retx) > 1 {
				sort.Slice(retx, func(i, j int) bool { return retx[i].seq < retx[j].seq })
			}
			wires := make([][]byte, 0, len(retx))
			for _, sp := range retx {
				sp.lastSent = now
				sp.retransmits++
				wires = append(wires, sp.wire)
			}
			c.sendMu.Unlock()

			for _, pkt := range wires {
				_ = c.sendPDU1(pkt)
			}
		}
	}
}

// Read reads contiguous ordered bytes from the PDU1 stream.
func (c *Pds1UdpConn) Read(p []byte) (int, error) {
	if len(p) == 0 {
		if c.closed.Load() {
			return 0, net.ErrClosed
		}
		return 0, nil
	}

	for {
		c.recvMu.Lock()
		if !c.readDeadline.IsZero() && !time.Now().Before(c.readDeadline) {
			c.recvMu.Unlock()
			return 0, errPDU1Timeout
		}

		if len(c.recvBuf) > 0 {
			copied := 0
			for len(c.recvBuf) > 0 && copied < len(p) {
				head := c.recvBuf[0]
				n := copy(p[copied:], head)
				copied += n
				if n == len(head) {
					c.recvBuf[0] = nil
					c.recvBuf = c.recvBuf[1:]
				} else {
					c.recvBuf[0] = head[n:]
				}
			}
			if len(c.recvBuf) == 0 {
				c.recvBuf = nil
			}
			c.recvMu.Unlock()
			return copied, nil
		}

		if c.remoteClosedR {
			c.recvMu.Unlock()
			return 0, io.EOF
		}
		if c.closed.Load() {
			c.recvMu.Unlock()
			return 0, net.ErrClosed
		}

		wakeCh := c.recvWake
		dl := c.readDeadline
		c.recvMu.Unlock()

		if dl.IsZero() {
			select {
			case <-wakeCh:
			case <-c.closedCh:
				return 0, net.ErrClosed
			}
		} else {
			waitDur := time.Until(dl)
			if waitDur <= 0 {
				return 0, errPDU1Timeout
			}
			timer := time.NewTimer(waitDur)
			select {
			case <-wakeCh:
				timer.Stop()
			case <-c.closedCh:
				timer.Stop()
				return 0, net.ErrClosed
			case <-timer.C:
				return 0, errPDU1Timeout
			}
		}
	}
}

// Write chunks p into <= 1180-byte PDU1 DATA packets and transmits them with inline XOR-FEC.
func (c *Pds1UdpConn) Write(p []byte) (int, error) {
	if c.closed.Load() {
		return 0, net.ErrClosed
	}
	if len(p) == 0 {
		c.sendMu.Lock()
		dl := c.writeDeadline
		remoteClosed := c.remoteClosedW
		c.sendMu.Unlock()
		if remoteClosed {
			return 0, io.ErrClosedPipe
		}
		if !dl.IsZero() && !time.Now().Before(dl) {
			return 0, errPDU1Timeout
		}
		return 0, nil
	}

	written := 0
	for written < len(p) {
		end := written + PDU1MaxPayload
		if end > len(p) {
			end = len(p)
		}
		chunk := p[written:end]

		var wire []byte
		var fecWire []byte
		for {
			c.sendMu.Lock()
			if c.closed.Load() {
				c.sendMu.Unlock()
				return written, net.ErrClosed
			}
			if c.remoteClosedW {
				c.sendMu.Unlock()
				return written, io.ErrClosedPipe
			}
			if !c.writeDeadline.IsZero() && !time.Now().Before(c.writeDeadline) {
				c.sendMu.Unlock()
				return written, errPDU1Timeout
			}
			if len(c.inFlight) < PDU1MaxInFlight {
				seq := c.nextSeq
				c.nextSeq++
				now := time.Now()
				wire = encodePDU1Packet(PDU1TypeData, 0, seq, 0, chunk)
				c.inFlight[seq] = &pdu1SentPacket{
					seq:       seq,
					wire:      wire,
					firstSent: now,
					lastSent:  now,
				}
				fecWire = c.feedFecLocked(seq, chunk, now)
				c.sendMu.Unlock()
				break
			}

			wakeCh := c.sendWake
			dl := c.writeDeadline
			c.sendMu.Unlock()

			if dl.IsZero() {
				select {
				case <-wakeCh:
				case <-c.closedCh:
					return written, net.ErrClosed
				}
			} else {
				waitDur := time.Until(dl)
				if waitDur <= 0 {
					return written, errPDU1Timeout
				}
				timer := time.NewTimer(waitDur)
				select {
				case <-wakeCh:
					timer.Stop()
				case <-c.closedCh:
					timer.Stop()
					return written, net.ErrClosed
				case <-timer.C:
					return written, errPDU1Timeout
				}
			}
		}

		if err := c.sendPDU1(wire); err != nil {
			if c.closed.Load() || errors.Is(err, net.ErrClosed) {
				return written, net.ErrClosed
			}
		}
		if fecWire != nil {
			_ = c.sendPDU1(fecWire)
		}
		written += len(chunk)
	}
	return written, nil
}

func (c *Pds1UdpConn) closeInternal(sendClosePkts bool) error {
	var closeErr error
	c.closeOnce.Do(func() {
		c.closed.Store(true)
		if sendClosePkts {
			c.sendMu.Lock()
			lastSeq := uint32(0)
			if c.nextSeq > 1 {
				lastSeq = c.nextSeq - 1
			}
			c.sendMu.Unlock()
			closePkt := encodePDU1Packet(PDU1TypeClose, 0, lastSeq, 0, nil)
			for i := 0; i < 3; i++ {
				_ = c.sendPDU1(closePkt)
			}
		}

		close(c.closedCh)

		c.recvMu.Lock()
		c.signalRecvWakeLocked()
		c.recvMu.Unlock()

		c.sendMu.Lock()
		c.signalSendWakeLocked()
		c.sendMu.Unlock()

		closeErr = c.udp.Close()
	})
	return closeErr
}

// Close sends 3 best-effort CLOSE packets and closes the underlying UDP socket.
func (c *Pds1UdpConn) Close() error {
	err := c.closeInternal(true)
	c.wg.Wait()
	return err
}

// LocalAddr returns the local UDP address.
func (c *Pds1UdpConn) LocalAddr() net.Addr {
	return c.udp.LocalAddr()
}

// RemoteAddr returns the currently active remote UDP address (direct peer or PDUR relay).
func (c *Pds1UdpConn) RemoteAddr() net.Addr {
	c.routeMu.RLock()
	defer c.routeMu.RUnlock()
	src := c.directPeer
	if c.usingRelay || src == nil {
		src = c.relayAddr
	}
	if src == nil {
		return &net.UDPAddr{}
	}
	return &net.UDPAddr{
		IP:   append(net.IP(nil), src.IP...),
		Port: src.Port,
		Zone: src.Zone,
	}
}

// SetDeadline sets both read and write deadlines.
func (c *Pds1UdpConn) SetDeadline(t time.Time) error {
	if err := c.SetReadDeadline(t); err != nil {
		return err
	}
	return c.SetWriteDeadline(t)
}

// SetReadDeadline sets the deadline for future and in-progress Read calls.
func (c *Pds1UdpConn) SetReadDeadline(t time.Time) error {
	c.recvMu.Lock()
	c.readDeadline = t
	c.signalRecvWakeLocked()
	c.recvMu.Unlock()
	return nil
}

// SetWriteDeadline sets the deadline for future and in-progress Write calls.
func (c *Pds1UdpConn) SetWriteDeadline(t time.Time) error {
	c.sendMu.Lock()
	c.writeDeadline = t
	c.signalSendWakeLocked()
	c.sendMu.Unlock()
	return nil
}
