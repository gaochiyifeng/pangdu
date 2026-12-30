// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Pure Go stdlib RFC 5389 STUN Binding Request/Response codec (IPv4/IPv6 XOR-MAPPED-ADDRESS),
// STUN server responder, fast domestic-first multi-STUN probe, and asymmetric cross-trajectory +
// multi-socket Birthday-Paradox UDP hole-punching engine.

package netutil

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	mrand "math/rand/v2"
	"net"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// STUNMagicCookie is the fixed RFC 5389 magic cookie value.
	STUNMagicCookie uint32 = 0x2112A442

	// STUNHeaderSize is the fixed 20-byte RFC 5389 STUN header length.
	STUNHeaderSize = 20

	// STUN message types.
	STUNBindingRequest  uint16 = 0x0001
	STUNBindingResponse uint16 = 0x0101

	// STUN attribute types.
	STUNAttrMappedAddress    uint16 = 0x0001
	STUNAttrXorMappedAddress uint16 = 0x0020
	STUNAttrSoftware         uint16 = 0x8022

	// STUN address families.
	STUNFamilyIPv4 uint8 = 0x01
	STUNFamilyIPv6 uint8 = 0x02

	// PunchProbePrefix is the lightweight PangduStream UDP hole-punch probe prefix.
	PunchProbePrefix = "PDSP1|"
	// PunchAckPrefix acknowledges receipt of a peer's UDP hole-punch probe.
	PunchAckPrefix = "PDSP1-ACK|"
	// PunchEchoPrefix is returned by the signaling UDP punch reflector with observed ip:port.
	PunchEchoPrefix = "PDSP1-ECHO|"
)

var (
	ErrNotSTUNPacket     = errors.New("netutil: packet is not a valid RFC 5389 STUN message")
	ErrSTUNTruncated     = errors.New("netutil: truncated STUN packet or attribute")
	ErrSTUNNoMappedAddr  = errors.New("netutil: STUN response missing XOR-MAPPED-ADDRESS")
	ErrSTUNTimeout       = errors.New("netutil: STUN binding probe timed out")
	ErrPunchTimeout      = errors.New("netutil: UDP hole-punch timed out")
	ErrInvalidPunchInput = errors.New("netutil: invalid UDP hole-punch configuration")
)

// STUNMessage represents a decoded RFC 5389 STUN packet.
type STUNMessage struct {
	Type          uint16
	TransactionID [12]byte
	MappedAddr    *net.UDPAddr
	Software      string
}

// IsSTUNPacket performs a fast check for RFC 5389 STUN framing (top two bits 00 + magic cookie).
func IsSTUNPacket(pkt []byte) bool {
	if len(pkt) < STUNHeaderSize {
		return false
	}
	if pkt[0]&0xC0 != 0 {
		return false
	}
	return binary.BigEndian.Uint32(pkt[4:8]) == STUNMagicCookie
}

// NewBindingRequest constructs an RFC 5389 STUN Binding Request with a random 96-bit TransactionID.
func NewBindingRequest() ([]byte, [12]byte, error) {
	var txID [12]byte
	if _, err := io.ReadFull(rand.Reader, txID[:]); err != nil {
		return nil, txID, err
	}
	return BuildBindingRequest(txID), txID, nil
}

// BuildBindingRequest encodes an RFC 5389 STUN Binding Request with the given TransactionID.
func BuildBindingRequest(txID [12]byte) []byte {
	pkt := make([]byte, STUNHeaderSize)
	binary.BigEndian.PutUint16(pkt[0:2], STUNBindingRequest)
	binary.BigEndian.PutUint16(pkt[2:4], 0)
	binary.BigEndian.PutUint32(pkt[4:8], STUNMagicCookie)
	copy(pkt[8:20], txID[:])
	return pkt
}

// BuildBindingResponse encodes an RFC 5389 STUN Binding Response containing XOR-MAPPED-ADDRESS
// (supporting both IPv4 and IPv6 per RFC 5389 §15.2) and SOFTWARE.
func BuildBindingResponse(txID [12]byte, addr *net.UDPAddr) ([]byte, error) {
	if addr == nil || addr.IP == nil {
		return nil, errors.New("netutil: nil UDP address for STUN response")
	}
	if addr.Port < 0 || addr.Port > 65535 {
		return nil, fmt.Errorf("netutil: invalid UDP port %d", addr.Port)
	}

	var magicBytes [4]byte
	binary.BigEndian.PutUint32(magicBytes[:], STUNMagicCookie)

	var attrVal []byte
	if ip4 := addr.IP.To4(); ip4 != nil {
		attrVal = make([]byte, 8)
		attrVal[0] = 0x00
		attrVal[1] = STUNFamilyIPv4
		xPort := uint16(addr.Port) ^ uint16(STUNMagicCookie>>16)
		binary.BigEndian.PutUint16(attrVal[2:4], xPort)
		for i := 0; i < 4; i++ {
			attrVal[4+i] = ip4[i] ^ magicBytes[i]
		}
	} else {
		ip16 := addr.IP.To16()
		if ip16 == nil {
			return nil, errors.New("netutil: unsupported IP address in STUN response")
		}
		attrVal = make([]byte, 20)
		attrVal[0] = 0x00
		attrVal[1] = STUNFamilyIPv6
		xPort := uint16(addr.Port) ^ uint16(STUNMagicCookie>>16)
		binary.BigEndian.PutUint16(attrVal[2:4], xPort)
		var xorKey [16]byte
		copy(xorKey[0:4], magicBytes[:])
		copy(xorKey[4:16], txID[:])
		for i := 0; i < 16; i++ {
			attrVal[4+i] = ip16[i] ^ xorKey[i]
		}
	}

	software := []byte("PangduStream-STUN/1")
	swPad := (4 - (len(software) % 4)) % 4

	bodyLen := (4 + len(attrVal)) + (4 + len(software) + swPad)
	pkt := make([]byte, STUNHeaderSize+bodyLen)

	binary.BigEndian.PutUint16(pkt[0:2], STUNBindingResponse)
	binary.BigEndian.PutUint16(pkt[2:4], uint16(bodyLen))
	binary.BigEndian.PutUint32(pkt[4:8], STUNMagicCookie)
	copy(pkt[8:20], txID[:])

	off := STUNHeaderSize
	binary.BigEndian.PutUint16(pkt[off:off+2], STUNAttrXorMappedAddress)
	binary.BigEndian.PutUint16(pkt[off+2:off+4], uint16(len(attrVal)))
	copy(pkt[off+4:], attrVal)
	off += 4 + len(attrVal)

	binary.BigEndian.PutUint16(pkt[off:off+2], STUNAttrSoftware)
	binary.BigEndian.PutUint16(pkt[off+2:off+4], uint16(len(software)))
	copy(pkt[off+4:], software)
	// Trailing padding bytes are already zero.
	return pkt, nil
}

// ParseSTUNMessage decodes an RFC 5389 STUN packet and extracts XOR-MAPPED-ADDRESS / MAPPED-ADDRESS.
func ParseSTUNMessage(pkt []byte) (*STUNMessage, error) {
	if !IsSTUNPacket(pkt) {
		return nil, ErrNotSTUNPacket
	}
	msgType := binary.BigEndian.Uint16(pkt[0:2])
	msgLen := int(binary.BigEndian.Uint16(pkt[2:4]))
	if msgLen%4 != 0 || STUNHeaderSize+msgLen > len(pkt) {
		return nil, ErrSTUNTruncated
	}

	msg := &STUNMessage{
		Type: msgType,
	}
	copy(msg.TransactionID[:], pkt[8:20])

	var magicBytes [4]byte
	binary.BigEndian.PutUint32(magicBytes[:], STUNMagicCookie)

	var fallbackMapped *net.UDPAddr
	off := STUNHeaderSize
	end := STUNHeaderSize + msgLen
	for off < end {
		if off+4 > end {
			return nil, ErrSTUNTruncated
		}
		attrType := binary.BigEndian.Uint16(pkt[off : off+2])
		attrLen := int(binary.BigEndian.Uint16(pkt[off+2 : off+4]))
		off += 4
		if off+attrLen > end {
			return nil, ErrSTUNTruncated
		}
		val := pkt[off : off+attrLen]
		paddedLen := attrLen
		if rem := attrLen % 4; rem != 0 {
			paddedLen += 4 - rem
		}
		off += paddedLen

		switch attrType {
		case STUNAttrXorMappedAddress:
			if addr, err := parseXorMappedAddr(val, magicBytes, msg.TransactionID); err == nil {
				msg.MappedAddr = addr
			}
		case STUNAttrMappedAddress:
			if addr, err := parseMappedAddr(val); err == nil {
				fallbackMapped = addr
			}
		case STUNAttrSoftware:
			msg.Software = string(val)
		}
	}
	if msg.MappedAddr == nil && fallbackMapped != nil {
		msg.MappedAddr = fallbackMapped
	}
	return msg, nil
}

func parseXorMappedAddr(val []byte, magicBytes [4]byte, txID [12]byte) (*net.UDPAddr, error) {
	if len(val) < 4 {
		return nil, ErrSTUNTruncated
	}
	family := val[1]
	xPort := binary.BigEndian.Uint16(val[2:4])
	port := int(xPort ^ uint16(STUNMagicCookie>>16))

	switch family {
	case STUNFamilyIPv4:
		if len(val) < 8 {
			return nil, ErrSTUNTruncated
		}
		ip := make(net.IP, 4)
		for i := 0; i < 4; i++ {
			ip[i] = val[4+i] ^ magicBytes[i]
		}
		return &net.UDPAddr{IP: ip, Port: port}, nil
	case STUNFamilyIPv6:
		if len(val) < 20 {
			return nil, ErrSTUNTruncated
		}
		var xorKey [16]byte
		copy(xorKey[0:4], magicBytes[:])
		copy(xorKey[4:16], txID[:])
		ip := make(net.IP, 16)
		for i := 0; i < 16; i++ {
			ip[i] = val[4+i] ^ xorKey[i]
		}
		return &net.UDPAddr{IP: ip, Port: port}, nil
	default:
		return nil, errors.New("netutil: unsupported STUN address family")
	}
}

func parseMappedAddr(val []byte) (*net.UDPAddr, error) {
	if len(val) < 4 {
		return nil, ErrSTUNTruncated
	}
	family := val[1]
	port := int(binary.BigEndian.Uint16(val[2:4]))
	switch family {
	case STUNFamilyIPv4:
		if len(val) < 8 {
			return nil, ErrSTUNTruncated
		}
		ip := append(net.IP(nil), val[4:8]...)
		return &net.UDPAddr{IP: ip, Port: port}, nil
	case STUNFamilyIPv6:
		if len(val) < 20 {
			return nil, ErrSTUNTruncated
		}
		ip := append(net.IP(nil), val[4:20]...)
		return &net.UDPAddr{IP: ip, Port: port}, nil
	default:
		return nil, errors.New("netutil: unsupported STUN address family")
	}
}

// STUNServer serves RFC 5389 STUN Binding Requests, PangduStream UDP punch reflection,
// and optional raw packet interception (e.g. PDUR stateless UDP blind relay) on a UDPConn.
type STUNServer struct {
	conn         *net.UDPConn
	onPunchProbe func(token string, remote *net.UDPAddr)
	onRawPacket  func(conn *net.UDPConn, remote *net.UDPAddr, pkt []byte) bool

	mu     sync.Mutex
	closed bool
	done   chan struct{}
}

// NewSTUNServer binds a STUNServer to an existing UDPConn.
func NewSTUNServer(conn *net.UDPConn, onPunchProbe func(token string, remote *net.UDPAddr)) *STUNServer {
	return &STUNServer{
		conn:         conn,
		onPunchProbe: onPunchProbe,
		done:         make(chan struct{}),
	}
}

// SetRawHandler registers an optional interceptor called before STUN/punch parsing.
// Returning true indicates the packet was consumed.
func (s *STUNServer) SetRawHandler(fn func(conn *net.UDPConn, remote *net.UDPAddr, pkt []byte) bool) {
	s.mu.Lock()
	s.onRawPacket = fn
	s.mu.Unlock()
}

// Addr returns the local UDP address of the STUN server.
func (s *STUNServer) Addr() net.Addr {
	return s.conn.LocalAddr()
}

// Serve loops reading UDP packets until Close is called.
func (s *STUNServer) Serve() error {
	defer close(s.done)
	buf := make([]byte, 2048)
	for {
		n, remote, err := s.conn.ReadFromUDP(buf)
		if err != nil {
			s.mu.Lock()
			closed := s.closed
			s.mu.Unlock()
			if closed || errors.Is(err, net.ErrClosed) {
				return nil
			}
			continue
		}
		pkt := buf[:n]
		s.mu.Lock()
		rawFn := s.onRawPacket
		s.mu.Unlock()
		if rawFn != nil && rawFn(s.conn, remote, pkt) {
			continue
		}
		if IsSTUNPacket(pkt) {
			msg, err := ParseSTUNMessage(pkt)
			if err != nil || msg.Type != STUNBindingRequest {
				continue
			}
			resp, err := BuildBindingResponse(msg.TransactionID, remote)
			if err != nil {
				continue
			}
			_, _ = s.conn.WriteToUDP(resp, remote)
			continue
		}
		if bytes.HasPrefix(pkt, []byte(PunchProbePrefix)) {
			token := strings.TrimSpace(string(pkt[len(PunchProbePrefix):]))
			if s.onPunchProbe != nil && token != "" {
				s.onPunchProbe(token, remote)
			}
			echo := []byte(PunchEchoPrefix + remote.String())
			_, _ = s.conn.WriteToUDP(echo, remote)
		}
	}
}

// Close shuts down the UDP listener and waits for Serve to exit.
func (s *STUNServer) Close() error {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return nil
	}
	s.closed = true
	s.mu.Unlock()
	err := s.conn.Close()
	<-s.done
	return err
}

// ProbeSTUN sends an RFC 5389 STUN Binding Request over conn to serverAddr and returns the mapped public UDPAddr.
func ProbeSTUN(conn *net.UDPConn, serverAddr string, timeout time.Duration) (*net.UDPAddr, error) {
	if conn == nil {
		return nil, errors.New("netutil: nil UDPConn")
	}
	if timeout <= 0 {
		timeout = 3 * time.Second
	}
	target, err := ResolveUDPAddrPhysical(context.Background(), serverAddr)
	if err != nil {
		target, err = net.ResolveUDPAddr("udp", serverAddr)
		if err != nil {
			return nil, err
		}
		if target.IP != nil && IsClashFakeIP(target.IP) {
			return nil, fmt.Errorf("netutil: refused Clash Fake-IP STUN target %s", target.IP)
		}
	}
	req, txID, err := NewBindingRequest()
	if err != nil {
		return nil, err
	}

	deadline := time.Now().Add(timeout)
	defer func() {
		_ = conn.SetReadDeadline(time.Time{})
	}()

	buf := make([]byte, 1500)
	retransmitInterval := 400 * time.Millisecond
	nextSend := time.Time{}

	for {
		now := time.Now()
		if !now.Before(deadline) {
			return nil, ErrSTUNTimeout
		}
		if now.After(nextSend) {
			if _, err := conn.WriteToUDP(req, target); err != nil {
				return nil, err
			}
			nextSend = now.Add(retransmitInterval)
		}

		readUntil := nextSend
		if readUntil.After(deadline) {
			readUntil = deadline
		}
		_ = conn.SetReadDeadline(readUntil)
		n, _, err := conn.ReadFromUDP(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			return nil, err
		}
		msg, err := ParseSTUNMessage(buf[:n])
		if err != nil {
			continue
		}
		if msg.Type == STUNBindingResponse && msg.TransactionID == txID {
			if msg.MappedAddr == nil {
				return nil, ErrSTUNNoMappedAddr
			}
			return msg.MappedAddr, nil
		}
	}
}

// DefaultPublicSTUNServers lists low-latency public STUN responders queried alongside our signaling STUN.
// Includes zero-DNS raw IPv4 domestic & anycast responders so Clash/Mihomo TUN DNS hijacking never stalls STUN!
var DefaultPublicSTUNServers = []string{
	"180.76.162.88:3478",  // stun.chat.bilibili.com (China domestic ~25ms, zero DNS)
	"106.12.71.140:3478",  // stun.chat.bilibili.com alt (detects multi-egress ISP IPv4!)
	"162.159.207.0:3478",  // stun.cloudflare.com anycast (zero DNS)
	"stun.chat.bilibili.com:3478",
	"stun.cloudflare.com:3478",
}

// BuildSTUNServerList builds a deduplicated STUN server list for multi-STUN candidate gathering.
// When targeting loopback (local testing), only loopback STUN servers are returned.
func BuildSTUNServerList(signalAddr, explicitSTUN string) []string {
	seen := make(map[string]struct{}, 6)
	out := make([]string, 0, 6)
	add := func(s string) {
		s = strings.TrimSpace(s)
		if s == "" {
			return
		}
		if _, ok := seen[s]; ok {
			return
		}
		seen[s] = struct{}{}
		out = append(out, s)
	}

	exp := strings.TrimSpace(explicitSTUN)
	sig := strings.TrimSpace(signalAddr)

	if exp != "" && IsLoopbackAddr(exp) {
		add(exp)
		return out
	}
	if exp == "" && sig != "" && IsLoopbackAddr(sig) {
		add(sig)
		return out
	}

	// Put ultra-fast domestic STUN servers FIRST (~35-65ms RTT in China) so ProbeSTUNMulti
	// early-returns in ~65ms with >=2 responses instead of stalling on overseas/firewalled ports.
	add(exp)
	for _, pub := range DefaultPublicSTUNServers {
		add(pub)
	}
	if sig != "" {
		add(sig)
		if host, _, err := net.SplitHostPort(sig); err == nil && host != "" {
			add(net.JoinHostPort(host, "31126"))
			add(net.JoinHostPort(host, "31129"))
			add(net.JoinHostPort(host, "21126"))
		}
	}
	return out
}

// ProbeSTUNMulti sends RFC 5389 STUN Binding Requests in parallel over the same conn to multiple
// STUN servers with unique TransactionIDs, waits up to timeout (returning early once >=2 distinct
// server responses arrive or all reachable servers respond), and returns deduplicated "ip:port" strings.
func ProbeSTUNMulti(conn *net.UDPConn, servers []string, timeout time.Duration) []string {
	if conn == nil || len(servers) == 0 {
		return nil
	}
	if timeout <= 0 {
		timeout = 900 * time.Millisecond
	}

	// Deduplicate input servers.
	uniqServers := make([]string, 0, len(servers))
	seenSrv := make(map[string]struct{}, len(servers))
	for _, s := range servers {
		s = strings.TrimSpace(s)
		if s == "" {
			continue
		}
		if _, dup := seenSrv[s]; dup {
			continue
		}
		seenSrv[s] = struct{}{}
		uniqServers = append(uniqServers, s)
	}
	if len(uniqServers) == 0 {
		return nil
	}

	type stunProbeEntry struct {
		server string
		txID   [12]byte
		req    []byte
		addr   *net.UDPAddr
	}

	var (
		mu             sync.Mutex
		txToIdx        = make(map[[12]byte]int, len(uniqServers))
		entries        = make([]*stunProbeEntry, len(uniqServers))
		resolvedCount  int
		reachableCount int
	)

	for i, s := range uniqServers {
		req, txID, err := NewBindingRequest()
		if err != nil {
			continue
		}
		entries[i] = &stunProbeEntry{
			server: s,
			txID:   txID,
			req:    req,
		}
		txToIdx[txID] = i
	}

	deadline := time.Now().Add(timeout)
	defer func() {
		_ = conn.SetReadDeadline(time.Time{})
	}()

	resolveDone := make(chan struct{})
	stopResolve := make(chan struct{})
	defer close(stopResolve)

	var resolveWG sync.WaitGroup
	for i, ent := range entries {
		if ent == nil {
			mu.Lock()
			resolvedCount++
			mu.Unlock()
			continue
		}
		resolveWG.Add(1)
		go func(idx int, e *stunProbeEntry) {
			defer resolveWG.Done()
			rctx, cancel := context.WithDeadline(context.Background(), deadline)
			defer cancel()
			var udpAddr *net.UDPAddr
			if a, rerr := ResolveUDPAddrPhysical(rctx, e.server); rerr == nil && a != nil {
				udpAddr = a
			} else if host, portStr, err := net.SplitHostPort(e.server); err == nil {
				if ip := net.ParseIP(strings.Trim(host, "[]")); ip != nil && !IsClashFakeIP(ip) {
					if a, rerr2 := net.ResolveUDPAddr("udp", e.server); rerr2 == nil {
						udpAddr = a
					}
				} else if ips, lerr := net.DefaultResolver.LookupIP(rctx, "ip4", host); lerr == nil {
					for _, cand := range ips {
						if cand4 := cand.To4(); cand4 != nil && !IsClashFakeIP(cand4) {
							if port, perr := net.LookupPort("udp", portStr); perr == nil {
								udpAddr = &net.UDPAddr{IP: cand4, Port: port}
								break
							}
						}
					}
				}
			}

			select {
			case <-stopResolve:
				return
			default:
			}

			mu.Lock()
			resolvedCount++
			if udpAddr != nil {
				e.addr = udpAddr
				reachableCount++
			}
			mu.Unlock()

			if udpAddr != nil {
				_, _ = conn.WriteToUDP(e.req, udpAddr)
			}
		}(i, ent)
	}
	go func() {
		resolveWG.Wait()
		close(resolveDone)
	}()

	responded := make(map[int]bool, len(uniqServers))
	seenAddr := make(map[string]struct{}, len(uniqServers))
	results := make([]string, 0, len(uniqServers))

	retransmitAt := time.Now().Add(timeout / 2)
	retransmitted := false
	buf := make([]byte, 1500)

	for {
		now := time.Now()
		if !now.Before(deadline) {
			break
		}

		// Early-return once >= 2 distinct server responses arrive, or all resolved servers responded.
		mu.Lock()
		allResolved := resolvedCount >= len(uniqServers)
		reach := reachableCount
		mu.Unlock()

		if len(responded) >= 2 {
			break
		}
		if allResolved && (reach == 0 || len(responded) >= reach) {
			break
		}

		if !retransmitted && !now.Before(retransmitAt) {
			retransmitted = true
			mu.Lock()
			for idx, e := range entries {
				if e != nil && e.addr != nil && !responded[idx] {
					_, _ = conn.WriteToUDP(e.req, e.addr)
				}
			}
			mu.Unlock()
		}

		readUntil := now.Add(40 * time.Millisecond)
		if readUntil.After(deadline) {
			readUntil = deadline
		}
		_ = conn.SetReadDeadline(readUntil)
		n, _, err := conn.ReadFromUDP(buf)
		if err != nil {
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			break
		}

		msg, err := ParseSTUNMessage(buf[:n])
		if err != nil || msg.Type != STUNBindingResponse || msg.MappedAddr == nil {
			continue
		}
		idx, ok := txToIdx[msg.TransactionID]
		if !ok || responded[idx] {
			continue
		}
		responded[idx] = true

		mapped := msg.MappedAddr
		if ip4 := mapped.IP.To4(); ip4 != nil {
			mapped = &net.UDPAddr{IP: ip4, Port: mapped.Port}
		}
		addrStr := mapped.String()
		if _, dup := seenAddr[addrStr]; !dup {
			seenAddr[addrStr] = struct{}{}
			results = append(results, addrStr)
		}
	}

	// On upward-incrementing Symmetric NATs, the HIGHEST observed port on the same IP is the
	// freshest anchor closest to the live NAT port counter — sort same-IP entries port-descending.
	sort.SliceStable(results, func(i, j int) bool {
		ai, ei := net.ResolveUDPAddr("udp", results[i])
		aj, ej := net.ResolveUDPAddr("udp", results[j])
		if ei != nil || ej != nil || ai == nil || aj == nil {
			return false
		}
		if ai.IP.Equal(aj.IP) {
			return ai.Port > aj.Port
		}
		return false
	})

	return results
}

// DefaultPunchSprayRange is the default upward port spray range (+48 / -8) around each IPv4 candidate port
// to compensate for upward-drifting enterprise/carrier Symmetric NAT port counters during signaling RTT.
const DefaultPunchSprayRange = 48
const defaultPunchBackwardSpray = 8

// PunchConfig configures a multi-port UDP hole-punch attempt.
type PunchConfig struct {
	LocalConn    *net.UDPConn
	PeerAddrs    []*net.UDPAddr
	ExtraPeers   <-chan []*net.UDPAddr // Optional dynamic peer candidates merged into live punching immediately
	SessionToken string
	Timeout      time.Duration
	Interval     time.Duration
	SprayRange   int // +/- port spray around each peer port (0 = default 12; negative = exact ports only)
}

// PunchUDP executes bidirectional UDP hole-punching against one or more candidate peer endpoints
// (plus any live candidates received on cfg.ExtraPeers) and returns the first verified peer UDPAddr.
func PunchUDP(ctx context.Context, cfg PunchConfig) (*net.UDPAddr, error) {
	if cfg.LocalConn == nil || strings.TrimSpace(cfg.SessionToken) == "" || (len(cfg.PeerAddrs) == 0 && cfg.ExtraPeers == nil) {
		return nil, ErrInvalidPunchInput
	}
	if cfg.Timeout <= 0 {
		cfg.Timeout = 4 * time.Second
	}
	if cfg.Interval <= 0 {
		cfg.Interval = 80 * time.Millisecond
	}
	sprayRange := cfg.SprayRange
	if sprayRange == 0 {
		sprayRange = DefaultPunchSprayRange
	} else if sprayRange < 0 {
		sprayRange = 0
	}

	probePayload := []byte(PunchProbePrefix + cfg.SessionToken)
	ackPayload := []byte(PunchAckPrefix + cfg.SessionToken)

	var (
		targetsMu sync.Mutex
		seenKeys  = make(map[string]struct{}, len(cfg.PeerAddrs)*(1+sprayRange*2))
		targets   = make([]*net.UDPAddr, 0, len(cfg.PeerAddrs)*(1+sprayRange*2))
	)
	mergeTargets := func(base []*net.UDPAddr) []*net.UDPAddr {
		expanded := expandPunchTargets(base, sprayRange)
		targetsMu.Lock()
		defer targetsMu.Unlock()
		var newlyAdded []*net.UDPAddr
		for _, a := range expanded {
			key := a.String()
			if _, ok := seenKeys[key]; ok {
				continue
			}
			seenKeys[key] = struct{}{}
			targets = append(targets, a)
			newlyAdded = append(newlyAdded, a)
		}
		return newlyAdded
	}
	mergeTargets(cfg.PeerAddrs)

	deadline := time.Now().Add(cfg.Timeout)
	doneCh := make(chan struct{})
	var helperWG sync.WaitGroup
	helperWG.Add(1)
	go func() {
		defer helperWG.Done()
		extra := cfg.ExtraPeers
		for {
			select {
			case <-doneCh:
				return
			case <-ctx.Done():
				// Immediately unblock any pending ReadFromUDP on cancellation.
				_ = cfg.LocalConn.SetReadDeadline(time.Now())
				return
			case more, ok := <-extra:
				if !ok {
					extra = nil
					continue
				}
				if added := mergeTargets(more); len(added) > 0 {
					for _, dst := range added {
						_, _ = cfg.LocalConn.WriteToUDP(probePayload, dst)
					}
				}
			}
		}
	}()

	defer func() {
		close(doneCh)
		helperWG.Wait()
		_ = cfg.LocalConn.SetReadDeadline(time.Time{})
	}()

	buf := make([]byte, 512)
	nextSend := time.Time{}

	for {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		now := time.Now()
		if !now.Before(deadline) {
			return nil, ErrPunchTimeout
		}
		if !now.Before(nextSend) {
			targetsMu.Lock()
			snapshot := append([]*net.UDPAddr(nil), targets...)
			targetsMu.Unlock()
			for _, dst := range snapshot {
				_, _ = cfg.LocalConn.WriteToUDP(probePayload, dst)
			}
			nextSend = now.Add(cfg.Interval)
		}

		readUntil := nextSend
		if readUntil.After(deadline) {
			readUntil = deadline
		}
		_ = cfg.LocalConn.SetReadDeadline(readUntil)
		n, remote, err := cfg.LocalConn.ReadFromUDP(buf)
		if err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			if ne, ok := err.(net.Error); ok && ne.Timeout() {
				continue
			}
			return nil, err
		}
		pkt := buf[:n]
		if bytes.Equal(pkt, probePayload) {
			// Peer reached us directly: send redundant ACKs so peer also exits immediately.
			for i := 0; i < 3; i++ {
				_, _ = cfg.LocalConn.WriteToUDP(ackPayload, remote)
			}
			return remote, nil
		}
		if bytes.Equal(pkt, ackPayload) {
			_, _ = cfg.LocalConn.WriteToUDP(ackPayload, remote)
			return remote, nil
		}
	}
}

func expandPunchTargets(base []*net.UDPAddr, sprayRange int) []*net.UDPAddr {
	seen := make(map[string]struct{}, len(base)*(1+sprayRange*2))
	out := make([]*net.UDPAddr, 0, len(base)*(1+sprayRange*2))
	add := func(ip net.IP, port int) {
		if ip == nil || port <= 0 || port > 65535 {
			return
		}
		key := fmt.Sprintf("%s:%d", ip.String(), port)
		if _, ok := seen[key]; ok {
			return
		}
		seen[key] = struct{}{}
		out = append(out, &net.UDPAddr{IP: append(net.IP(nil), ip...), Port: port})
	}
	for _, a := range base {
		if a == nil {
			continue
		}
		add(a.IP, a.Port)
		back := sprayRange
		if back > defaultPunchBackwardSpray {
			back = defaultPunchBackwardSpray
		}
		for d := 1; d <= sprayRange; d++ {
			add(a.IP, a.Port+d)
			if d <= back {
				add(a.IP, a.Port-d)
			}
		}
	}
	return out
}

// MultiPunchConfig configures Pangdu's asymmetric cross-trajectory + multi-socket Birthday-Paradox
// IPv4 UDP hole-punching engine.
//
// Why this succeeds where single-socket ascending sprays fail:
//   - On Symmetric<->Symmetric upward-drifting NATs (delta_H > 0, delta_C > 0), two ascending sprayers
//     trace parallel trajectories (m - k = delta_H and k - m = delta_C => 0 = delta_H + delta_C > 0)
//     that mathematically NEVER intersect.
//   - Here Host sweeps ASCENDING while Client sweeps DESCENDING with a 2-pass parity-flip (+1),
//     forcing their trajectories to intersect with near-100% probability on linear Symmetric NATs!
//   - Simultaneously, opening N local UDP sockets (default 48) probing the peer's base port plus
//     Birthday-Paradox random port probing breaks through Cone <-> Random-Symmetric NATs!
type MultiPunchConfig struct {
	PrimaryConn    *net.UDPConn
	BindTarget     string                       // Target address used by ListenUDPForTarget for auxiliary sockets
	ListenFunc     func() (*net.UDPConn, error) // Optional custom socket factory (used by tests)
	PeerAddrs      []*net.UDPAddr
	ExtraPeers     <-chan []*net.UDPAddr
	SessionToken   string
	Role           string        // "host" (ascending cross) or "client" (descending cross)
	AuxSocketCount int           // Number of additional local UDP sockets (0 = default 47 -> 48 total)
	Timeout        time.Duration // Total punch budget (default 2600ms)
	LinearSpan     int           // Cross-sweep port span per pass (0 = default 160)
	RandomBurst    int           // Random Birthday-Paradox ports per round (0 = default 256)
}

// PunchUDPMulti executes multi-socket asymmetric cross-sweep + Birthday-Paradox UDP hole punching.
// On success it returns the WINNING *net.UDPConn (leaving ownership with the caller) and the verified
// peer *net.UDPAddr, while closing all other auxiliary sockets cleanly.
// On failure/timeout, PrimaryConn is NOT closed (caller still owns it); all auxiliary sockets are closed.
func PunchUDPMulti(ctx context.Context, cfg MultiPunchConfig) (*net.UDPConn, *net.UDPAddr, error) {
	if cfg.PrimaryConn == nil || strings.TrimSpace(cfg.SessionToken) == "" || (len(cfg.PeerAddrs) == 0 && cfg.ExtraPeers == nil) {
		return nil, nil, ErrInvalidPunchInput
	}
	if cfg.Timeout <= 0 {
		cfg.Timeout = 2600 * time.Millisecond
	}
	auxCount := cfg.AuxSocketCount
	if auxCount <= 0 {
		auxCount = 127 // 1 primary + 127 aux = 128 total UDP sockets
	} else if auxCount > 255 {
		auxCount = 255
	}
	linearSpan := cfg.LinearSpan
	if linearSpan <= 0 {
		linearSpan = 220
	}
	randBurst := cfg.RandomBurst
	if randBurst <= 0 {
		randBurst = 512
	}
	isHost := !strings.EqualFold(strings.TrimSpace(cfg.Role), "client")

	listenAux := cfg.ListenFunc
	if listenAux == nil {
		bindTgt := strings.TrimSpace(cfg.BindTarget)
		if bindTgt == "" && len(cfg.PeerAddrs) > 0 && cfg.PeerAddrs[0] != nil {
			bindTgt = cfg.PeerAddrs[0].String()
		}
		if opener, oerr := NewPhysicalUDPBatchOpener(bindTgt); oerr == nil && opener != nil {
			listenAux = opener
		} else {
			listenAux = func() (*net.UDPConn, error) {
				return ListenUDPForTarget(bindTgt)
			}
		}
	}

	sockets := make([]*net.UDPConn, 1, 1+auxCount)
	sockets[0] = cfg.PrimaryConn
	for i := 0; i < auxCount; i++ {
		c, err := listenAux()
		if err != nil {
			break
		}
		sockets = append(sockets, c)
	}

	// Guard against self-punching on loopback or hairpin NATs (never send to or accept packets from our own socket pool!).
	ownAddrs := make(map[string]struct{}, len(sockets))
	for _, s := range sockets {
		if ua, ok := s.LocalAddr().(*net.UDPAddr); ok && ua != nil {
			ownAddrs[ua.String()] = struct{}{}
		}
	}
	isOwnAddr := func(a *net.UDPAddr) bool {
		if a == nil {
			return false
		}
		_, self := ownAddrs[a.String()]
		return self
	}

	probePayload := []byte(PunchProbePrefix + cfg.SessionToken)
	ackPayload := []byte(PunchAckPrefix + cfg.SessionToken)

	type punchWin struct {
		idx  int
		peer *net.UDPAddr
	}
	winCh := make(chan punchWin, 1)
	var winOnce sync.Once
	var won atomic.Bool
	punchCtx, punchCancel := context.WithTimeout(ctx, cfg.Timeout)
	defer punchCancel()

	// Spawn a lightweight reader per socket with Race-Free 2-Way Confirmed Pair Lock:
	//   - Client locks on the FIRST valid PROBE or ACK on any socket[c], blasts 6x ACK from socket[c]
	//     to that exact hostAddr, and closes all other Client sockets.
	//   - Host replies 4x ACK on any socket[h] that receives a PROBE (keeping all Host sockets open!),
	//     and locks ONLY when Client's ACK arrives on socket[h] -> guaranteeing BOTH sides lock onto
	//     the EXACT SAME (HostSock, ClientSock) pair with zero close-race!
	var readWG sync.WaitGroup
	for idx, s := range sockets {
		readWG.Add(1)
		go func(sockIdx int, conn *net.UDPConn) {
			defer readWG.Done()
			buf := make([]byte, 256)
			for !won.Load() && punchCtx.Err() == nil {
				_ = conn.SetReadDeadline(time.Now().Add(80 * time.Millisecond))
				n, remote, err := conn.ReadFromUDP(buf)
				if err != nil {
					if ne, ok := err.(net.Error); ok && ne.Timeout() {
						continue
					}
					return
				}
				if isOwnAddr(remote) {
					continue
				}
				pkt := buf[:n]
				isProbe := bytes.Equal(pkt, probePayload)
				isAck := !isProbe && bytes.Equal(pkt, ackPayload)
				if !isProbe && !isAck {
					continue
				}
				if isHost && isProbe && len(sockets) > 1 {
					// Host received Client's probe on sock[sockIdx]: advertise this exact socket via ACK
					// without closing other sockets yet, so Client can confirm the exact winning pair!
					for r := 0; r < 4; r++ {
						_, _ = conn.WriteToUDP(ackPayload, remote)
					}
					continue
				}
				// Client on PROBE/ACK (or Host on confirmed Client ACK): lock this exact pair!
				ackCount := 6
				if isHost {
					ackCount = 2
				}
				winOnce.Do(func() {
					for r := 0; r < ackCount; r++ {
						_, _ = conn.WriteToUDP(ackPayload, remote)
					}
					won.Store(true)
					winCh <- punchWin{idx: sockIdx, peer: remote}
					punchCancel()
				})
				if won.Load() {
					return
				}
			}
		}(idx, s)
	}

	// Track unique base peer endpoints per IP, recording BOTH highest/freshest port AND observed
	// symmetric-NAT stride (when >=2 distinct STUN ports arrive for the same public IPv4).
	type peerTrack struct {
		ip     net.IP
		ports  map[int]struct{}
		maxP   int
		stride int
	}
	var (
		peersMu   sync.Mutex
		peerByIP  = make(map[string]*peerTrack)
		peerOrder = make([]string, 0, 4)
		peerReady = make(chan struct{}, 4)
	)
	mergePeers := func(list []*net.UDPAddr) {
		changed := false
		peersMu.Lock()
		for _, a := range list {
			if a == nil || a.IP == nil || a.IP.To4() == nil || a.Port <= 0 || a.Port > 65535 {
				continue
			}
			ipKey := a.IP.To4().String()
			tr, ok := peerByIP[ipKey]
			if !ok {
				tr = &peerTrack{
					ip:    append(net.IP(nil), a.IP.To4()...),
					ports: map[int]struct{}{a.Port: {}},
					maxP:  a.Port,
				}
				peerByIP[ipKey] = tr
				peerOrder = append(peerOrder, ipKey)
				changed = true
			} else {
				if _, seen := tr.ports[a.Port]; !seen {
					tr.ports[a.Port] = struct{}{}
					changed = true
					// Compute minimum non-zero delta as symmetric-NAT port allocation stride!
					minDiff := 0
					for p := range tr.ports {
						d := p - a.Port
						if d < 0 {
							d = -d
						}
						if d > 0 && (minDiff == 0 || d < minDiff) {
							minDiff = d
						}
					}
					if minDiff >= 2 && minDiff <= 64 {
						tr.stride = minDiff
					}
				}
				if a.Port > tr.maxP {
					tr.maxP = a.Port
					changed = true
				}
			}
		}
		peersMu.Unlock()
		if changed {
			select {
			case peerReady <- struct{}{}:
			default:
			}
		}
	}
	mergePeers(cfg.PeerAddrs)

	var extraWG sync.WaitGroup
	if cfg.ExtraPeers != nil {
		extraWG.Add(1)
		go func() {
			defer extraWG.Done()
			for {
				select {
				case <-punchCtx.Done():
					return
				case more, ok := <-cfg.ExtraPeers:
					if !ok {
						return
					}
					mergePeers(more)
				}
			}
		}()
	}

	type sendOp struct {
		sockIdx int
		dst     *net.UDPAddr
	}
	buildSchedule := func(ip net.IP, basePort int, stride int, knownPorts []int) []sendOp {
		ops := make([]sendOp, 0, linearSpan*2+len(sockets)*4+randBurst+96)
		addOp := func(sIdx, port int) {
			if port < 1 || port > 65535 || sIdx < 0 || sIdx >= len(sockets) {
				return
			}
			dst := &net.UDPAddr{IP: ip, Port: port}
			if isOwnAddr(dst) {
				return
			}
			ops = append(ops, sendOp{sockIdx: sIdx, dst: dst})
		}

		// Wave 0: exact observed ports (UPnP mapped port & STUN ports -> instant 20ms hit!)
		addOp(0, basePort)
		for _, kp := range knownPorts {
			if kp != basePort {
				addOp(0, kp)
			}
		}

		// Wave 0.5: Observed Symmetric-NAT Stride-Aligned Burst (e.g. +2, +4, +8 step NATs!)
		if stride >= 2 && stride <= 64 {
			for k := 1; k <= 48; k++ {
				p := basePort + k*stride
				addOp(0, p)
				addOp(0, p+1)
				addOp(0, p-1)
			}
		}

		// Wave 1: Anti-Parallel Dense Cross on sock[0] (100% Cone<->LinearSym + even-parity Sym<->Sym)
		if isHost {
			for d := 1; d <= linearSpan; d++ {
				addOp(0, basePort+d)
			}
		} else {
			descStart := linearSpan + 32
			for d := descStart; d >= 1; d-- {
				addOp(0, basePort+d)
			}
		}

		// Wave 2: Parity-Flipped Second Cross on sock[1] (+1 parity shift kills mod-2 miss -> 100% linear Sym<->Sym!)
		if len(sockets) >= 3 {
			if isHost {
				addOp(2, basePort) // +1 parity shift on Host NAT!
				for d := linearSpan + 1; d <= linearSpan*2+40; d++ {
					addOp(1, basePort+d)
				}
			} else {
				for d := linearSpan*2 + 100; d >= linearSpan+1; d-- {
					addOp(1, basePort+d)
				}
			}
		}

		// Small backward safety (-1..-8) on sock[0] in case peer NAT wrapped or drifted backward
		for d := 1; d <= defaultPunchBackwardSpray; d++ {
			addOp(0, basePort-d)
		}

		// Wave 3: True Tailscale-Grade Multi-Socket Birthday-Paradox Matrix!
		// Every auxiliary socket opens holes to BOTH basePort (for Cone/UPnP peer) AND 3 distinct
		// high random ports (forming N*3 distinct NAT tuples), while sock[0] sprays randBurst random
		// high ports to collide with the peer's auxiliary socket pool!
		for s := 1; s < len(sockets); s++ {
			addOp(s, basePort)
			for r := 0; r < 3; r++ {
				addOp(s, 10000+mrand.IntN(55000))
			}
		}
		for i := 0; i < randBurst; i++ {
			p := 10000 + mrand.IntN(55000)
			addOp(0, p)
		}
		return ops
	}

	var sendWG sync.WaitGroup
	sendWG.Add(1)
	go func() {
		defer sendWG.Done()
		builtFor := make(map[string][]sendOp)
		round := 0
		for !won.Load() && punchCtx.Err() == nil {
			type snapItem struct {
				ip     net.IP
				maxP   int
				stride int
				ports  []int
			}
			peersMu.Lock()
			snap := make([]snapItem, 0, len(peerOrder))
			for _, k := range peerOrder {
				tr := peerByIP[k]
				ps := make([]int, 0, len(tr.ports))
				for p := range tr.ports {
					ps = append(ps, p)
				}
				snap = append(snap, snapItem{ip: tr.ip, maxP: tr.maxP, stride: tr.stride, ports: ps})
			}
			peersMu.Unlock()

			if len(snap) == 0 {
				select {
				case <-punchCtx.Done():
					return
				case <-peerReady:
					continue
				}
			}

			for _, item := range snap {
				key := fmt.Sprintf("%s:%d:%d:%d", item.ip.String(), item.maxP, item.stride, len(item.ports))
				ops, exists := builtFor[key]
				if !exists {
					ops = buildSchedule(item.ip, item.maxP, item.stride, item.ports)
					builtFor[key] = ops
				}
				// Send in paced mini-batches (48 packets -> brief yield) to avoid NIC/router tail-drop.
				for i, op := range ops {
					if won.Load() || punchCtx.Err() != nil {
						return
					}
					_, _ = sockets[op.sockIdx].WriteToUDP(probePayload, op.dst)
					if (i+1)%48 == 0 {
						time.Sleep(1500 * time.Microsecond)
					}
				}
				// On subsequent rounds, blast fresh Birthday-Paradox ports across both sock[0] & aux sockets!
				if round > 0 && randBurst > 0 {
					for i := 0; i < 192 && !won.Load() && punchCtx.Err() == nil; i++ {
						sIdx := 0
						if i%2 == 1 && len(sockets) > 1 {
							sIdx = 1 + (i % (len(sockets) - 1))
						}
						p := 10000 + mrand.IntN(55000)
						_, _ = sockets[sIdx].WriteToUDP(probePayload, &net.UDPAddr{IP: item.ip, Port: p})
						if (i+1)%48 == 0 {
							time.Sleep(1500 * time.Microsecond)
						}
					}
				}
			}
			round++
			select {
			case <-punchCtx.Done():
				return
			case <-peerReady:
			case <-time.After(160 * time.Millisecond):
			}
		}
	}()

	var result *punchWin
	select {
	case w := <-winCh:
		result = &w
	case <-punchCtx.Done():
		select {
		case w := <-winCh:
			result = &w
		default:
		}
	}

	punchCancel()
	for _, s := range sockets {
		_ = s.SetReadDeadline(time.Now())
	}
	readWG.Wait()
	sendWG.Wait()
	extraWG.Wait()

	if result != nil {
		winSock := sockets[result.idx]
		_ = winSock.SetReadDeadline(time.Time{})
		for i, s := range sockets {
			if i != result.idx {
				_ = s.Close()
			}
		}
		return winSock, result.peer, nil
	}

	// Timeout / cancelled: close auxiliary sockets ONLY; preserve PrimaryConn for caller's defer/cleanup.
	_ = cfg.PrimaryConn.SetReadDeadline(time.Time{})
	for i := 1; i < len(sockets); i++ {
		_ = sockets[i].Close()
	}
	if ctx.Err() != nil {
		return nil, nil, ctx.Err()
	}
	return nil, nil, ErrPunchTimeout
}
