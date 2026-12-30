// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Single-binary self-hosted Pangdu (GPL-3.0 + Commercial) signaling, STUN, and blind E2EE stream relay server:
//   - TCP :21126 JSON-line signaling (register_host, dial_peer, punch_info, ping)
//   - UDP :21126 (+ optional :3478) RFC 5389 STUN Binding responder + UDP punch reflector
//   - TCP :21127 Blind zero-knowledge E2EE stream relay (pairs by 32-byte random hex token)

package main

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/signal"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"pangdu.local/stream/pkg/netutil"
	"pangdu.local/stream/pkg/pds1"
)

// ServerConfig configures pangdu-stream-server listeners, auth, and anti-abuse limits.
type ServerConfig struct {
	SignalAddr       string
	STUNAddr         string
	STUNAltAddr      string
	RelayAddr        string
	RelayPublicHost  string
	RelayIdleTimeout time.Duration
	RelayPairTimeout time.Duration
	AuthSecret       string
	RequireAuth      bool
	MaxConnsPerIP    int
	MaxSignalPerMin  int
	MaxHostsPerUser  int
	MaxRelaysPerUser int
	MaxPendingRelays int
	Logger           *log.Logger
}

type signalPeer struct {
	conn    net.Conn
	writeMu sync.Mutex
}

func (p *signalPeer) send(msg pds1.SignalMessage) error {
	b, err := json.Marshal(msg)
	if err != nil {
		return err
	}
	b = append(b, '\n')
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	_ = p.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	_, err = p.conn.Write(b)
	return err
}

type registeredHost struct {
	deviceCode  string
	ownerUID    string
	hostName    string
	lanIPs      []string
	lanIPv6s    []string
	meshIP      string
	listenPort  int
	pubUDPAddr  string
	pubUDPAddrs []string
	observedIP  string
	peer        *signalPeer
	updatedAt   time.Time
}

type punchSession struct {
	sessionID  string
	deviceCode string
	hostPeer   *signalPeer
	clientPeer *signalPeer
	createdAt  time.Time
}

type pendingRelaySlot struct {
	token     string
	ownerUID  string
	createdAt time.Time
	first     net.Conn
	paired    bool
	ready     chan struct{}
}

type udpRelaySlot struct {
	token16    [16]byte
	ownerUID   string
	createdAt  time.Time
	lastActive time.Time
	hostAddr   *net.UDPAddr
	clientAddr *net.UDPAddr
}

// Server hosts TCP signaling, UDP STUN/punch reflector, stateless UDP blind relay (PDUR),
// and TCP blind E2EE relay in one process.
type Server struct {
	cfg    ServerConfig
	logger *log.Logger

	signalLn   net.Listener
	relayLn    net.Listener
	stunSrv    *netutil.STUNServer
	stunAltSrv *netutil.STUNServer

	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup

	mu            sync.Mutex
	hosts         map[string]*registeredHost
	sessions      map[string]*punchSession
	pendingRelays map[string]*pendingRelaySlot
	udpRelays     map[[16]byte]*udpRelaySlot
	ipConns       map[string]int
	ipSignalHits  map[string][]time.Time

	activeRelays atomic.Int64
	totalRelays  atomic.Int64
	relayedBytes atomic.Int64
}

// NewServer creates a Server with normalized defaults.
func NewServer(cfg ServerConfig) *Server {
	if cfg.SignalAddr == "" {
		cfg.SignalAddr = ":21126"
	}
	if cfg.STUNAddr == "" {
		cfg.STUNAddr = ":21126"
	}
	if cfg.RelayAddr == "" {
		cfg.RelayAddr = ":21127"
	}
	if cfg.RelayIdleTimeout <= 0 {
		cfg.RelayIdleTimeout = 120 * time.Second
	}
	if cfg.RelayPairTimeout <= 0 {
		cfg.RelayPairTimeout = 30 * time.Second
	}
	if cfg.MaxConnsPerIP <= 0 {
		cfg.MaxConnsPerIP = 32
	}
	if cfg.MaxSignalPerMin <= 0 {
		cfg.MaxSignalPerMin = 120
	}
	if cfg.MaxHostsPerUser <= 0 {
		cfg.MaxHostsPerUser = 12
	}
	if cfg.MaxRelaysPerUser <= 0 {
		cfg.MaxRelaysPerUser = 8
	}
	if cfg.MaxPendingRelays <= 0 {
		cfg.MaxPendingRelays = 2048
	}
	logger := cfg.Logger
	if logger == nil {
		logger = log.New(os.Stderr, "[server] ", log.LstdFlags)
	}
	return &Server{
		cfg:           cfg,
		logger:        logger,
		hosts:         make(map[string]*registeredHost),
		sessions:      make(map[string]*punchSession),
		pendingRelays: make(map[string]*pendingRelaySlot),
		udpRelays:     make(map[[16]byte]*udpRelaySlot),
		ipConns:       make(map[string]int),
		ipSignalHits:  make(map[string][]time.Time),
	}
}

func (s *Server) acquireIPConn(ip string) bool {
	if ip == "" {
		ip = "unknown"
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.ipConns[ip] >= s.cfg.MaxConnsPerIP {
		return false
	}
	s.ipConns[ip]++
	return true
}

func (s *Server) releaseIPConn(ip string) {
	if ip == "" {
		ip = "unknown"
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if cur := s.ipConns[ip]; cur <= 1 {
		delete(s.ipConns, ip)
	} else {
		s.ipConns[ip] = cur - 1
	}
}

func (s *Server) allowIPSignal(ip string) bool {
	if ip == "" {
		ip = "unknown"
	}
	now := time.Now()
	cutoff := now.Add(-time.Minute)
	s.mu.Lock()
	defer s.mu.Unlock()
	prev := s.ipSignalHits[ip]
	kept := prev[:0]
	for _, ts := range prev {
		if ts.After(cutoff) {
			kept = append(kept, ts)
		}
	}
	if len(kept) >= s.cfg.MaxSignalPerMin {
		s.ipSignalHits[ip] = kept
		return false
	}
	kept = append(kept, now)
	s.ipSignalHits[ip] = kept
	if len(s.ipSignalHits) > 10000 {
		for k, v := range s.ipSignalHits {
			if len(v) == 0 || !v[len(v)-1].After(cutoff) {
				delete(s.ipSignalHits, k)
			}
		}
	}
	return true
}

func (s *Server) verifySignalAuth(token string) (*pds1.RelayTicketClaims, bool) {
	if !s.cfg.RequireAuth && strings.TrimSpace(s.cfg.AuthSecret) == "" {
		return &pds1.RelayTicketClaims{Version: 1, UID: "", Tier: "open"}, true
	}
	claims, err := pds1.VerifyRelayTicket(s.cfg.AuthSecret, token, time.Now().Unix())
	if err != nil {
		return nil, false
	}
	return claims, true
}

// Start binds all TCP/UDP listeners and launches worker loops.
func (s *Server) Start(parentCtx context.Context) error {
	sigLn, err := net.Listen("tcp", s.cfg.SignalAddr)
	if err != nil {
		return fmt.Errorf("signal listen %s: %w", s.cfg.SignalAddr, err)
	}
	relayLn, err := net.Listen("tcp", s.cfg.RelayAddr)
	if err != nil {
		_ = sigLn.Close()
		return fmt.Errorf("relay listen %s: %w", s.cfg.RelayAddr, err)
	}

	stunUDPAddr, err := net.ResolveUDPAddr("udp", s.cfg.STUNAddr)
	if err != nil {
		_ = sigLn.Close()
		_ = relayLn.Close()
		return fmt.Errorf("resolve stun addr %s: %w", s.cfg.STUNAddr, err)
	}
	stunConn, err := net.ListenUDP("udp", stunUDPAddr)
	if err != nil {
		_ = sigLn.Close()
		_ = relayLn.Close()
		return fmt.Errorf("stun listen %s: %w", s.cfg.STUNAddr, err)
	}

	var stunAltConn *net.UDPConn
	if strings.TrimSpace(s.cfg.STUNAltAddr) != "" {
		altAddr, err := net.ResolveUDPAddr("udp", s.cfg.STUNAltAddr)
		if err != nil {
			_ = sigLn.Close()
			_ = relayLn.Close()
			_ = stunConn.Close()
			return fmt.Errorf("resolve stun-alt addr %s: %w", s.cfg.STUNAltAddr, err)
		}
		stunAltConn, err = net.ListenUDP("udp", altAddr)
		if err != nil {
			_ = sigLn.Close()
			_ = relayLn.Close()
			_ = stunConn.Close()
			return fmt.Errorf("stun-alt listen %s: %w", s.cfg.STUNAltAddr, err)
		}
	}

	s.ctx, s.cancel = context.WithCancel(parentCtx)
	s.signalLn = sigLn
	s.relayLn = relayLn
	s.stunSrv = netutil.NewSTUNServer(stunConn, s.onPunchProbe)
	s.stunSrv.SetRawHandler(s.handleUDPRelayPacket)
	if stunAltConn != nil {
		s.stunAltSrv = netutil.NewSTUNServer(stunAltConn, s.onPunchProbe)
		s.stunAltSrv.SetRawHandler(s.handleUDPRelayPacket)
	}

	s.wg.Add(4)
	go s.signalAcceptLoop()
	go s.relayAcceptLoop()
	go func() {
		defer s.wg.Done()
		_ = s.stunSrv.Serve()
	}()
	go s.reaperLoop()

	if s.stunAltSrv != nil {
		s.wg.Add(1)
		go func() {
			defer s.wg.Done()
			_ = s.stunAltSrv.Serve()
		}()
	}

	return nil
}

// SignalAddr returns the bound signaling TCP address.
func (s *Server) SignalAddr() string {
	if s.signalLn == nil {
		return ""
	}
	return s.signalLn.Addr().String()
}

// STUNAddr returns the bound primary STUN UDP address.
func (s *Server) STUNAddr() string {
	if s.stunSrv == nil {
		return ""
	}
	return s.stunSrv.Addr().String()
}

// RelayAddr returns the bound blind E2EE relay TCP address.
func (s *Server) RelayAddr() string {
	if s.relayLn == nil {
		return ""
	}
	return s.relayLn.Addr().String()
}

// RelayPort returns the numeric bound port of the relay listener.
func (s *Server) RelayPort() int {
	if s.relayLn == nil {
		return 21127
	}
	if ta, ok := s.relayLn.Addr().(*net.TCPAddr); ok {
		return ta.Port
	}
	return pds1.ResolveDefaultPort(s.relayLn.Addr().String(), 21127)
}

// UdpRelayPort returns the numeric bound UDP port serving stateless PDUR blind relay.
func (s *Server) UdpRelayPort() int {
	if s.stunAltSrv != nil {
		if ua, ok := s.stunAltSrv.Addr().(*net.UDPAddr); ok && ua.Port > 0 {
			return ua.Port
		}
	}
	if s.stunSrv != nil {
		if ua, ok := s.stunSrv.Addr().(*net.UDPAddr); ok && ua.Port > 0 {
			return ua.Port
		}
	}
	return 21126
}

func (s *Server) advertisedRelayAddr() string {
	port := s.RelayPort()
	if host := strings.TrimSpace(s.cfg.RelayPublicHost); host != "" {
		return net.JoinHostPort(host, fmt.Sprintf("%d", port))
	}
	return ""
}

// Close shuts down all listeners and waits for workers to exit.
func (s *Server) Close() error {
	if s.cancel != nil {
		s.cancel()
	}
	if s.signalLn != nil {
		_ = s.signalLn.Close()
	}
	if s.relayLn != nil {
		_ = s.relayLn.Close()
	}
	if s.stunSrv != nil {
		_ = s.stunSrv.Close()
	}
	if s.stunAltSrv != nil {
		_ = s.stunAltSrv.Close()
	}

	// Close any pending waiting relay sockets and registered hosts.
	s.mu.Lock()
	for tok, slot := range s.pendingRelays {
		if slot.first != nil && !slot.paired {
			_ = slot.first.Close()
		}
		delete(s.pendingRelays, tok)
	}
	for code, h := range s.hosts {
		if h.peer != nil {
			_ = h.peer.conn.Close()
		}
		delete(s.hosts, code)
	}
	s.mu.Unlock()

	s.wg.Wait()
	return nil
}

func (s *Server) onPunchProbe(token string, remote *net.UDPAddr) {
	s.logger.Printf("udp punch probe token=%s observed=%s", token, remote.String())
}

// handleUDPRelayPacket processes stateless 21-byte PDUR blind E2EE UDP relay frames:
//   [0..3]  = "PDUR"
//   [4..19] = 16-byte binary relay token (first 32 hex chars of dial_peer RelayToken)
//   [20]    = role (1=Host, 2=Client)
//   [21..]  = raw PDU1 datagram (empty => registration/keepalive ping)
func (s *Server) handleUDPRelayPacket(conn *net.UDPConn, remote *net.UDPAddr, pkt []byte) bool {
	if len(pkt) < netutil.PDURHeaderSize ||
		pkt[0] != netutil.PDURMagic[0] || pkt[1] != netutil.PDURMagic[1] ||
		pkt[2] != netutil.PDURMagic[2] || pkt[3] != netutil.PDURMagic[3] {
		return false
	}
	var tok16 [16]byte
	copy(tok16[:], pkt[4:20])
	role := pkt[20]
	if role != netutil.PDURRoleHost && role != netutil.PDURRoleClient {
		return true
	}

	var peerAddr *net.UDPAddr
	var notifyPeerReady *net.UDPAddr
	nowTs := time.Now()

	s.mu.Lock()
	slot, ok := s.udpRelays[tok16]
	if !ok || slot == nil {
		s.mu.Unlock()
		return true
	}
	slot.lastActive = nowTs
	remoteCopy := &net.UDPAddr{
		IP:   append(net.IP(nil), remote.IP...),
		Port: remote.Port,
		Zone: remote.Zone,
	}
	wasPaired := slot.hostAddr != nil && slot.clientAddr != nil
	if role == netutil.PDURRoleHost {
		slot.hostAddr = remoteCopy
		peerAddr = slot.clientAddr
	} else {
		slot.clientAddr = remoteCopy
		peerAddr = slot.hostAddr
	}
	nowPaired := slot.hostAddr != nil && slot.clientAddr != nil
	if !wasPaired && nowPaired {
		s.totalRelays.Add(1)
		notifyPeerReady = peerAddr
	}
	s.mu.Unlock()

	if len(pkt) == netutil.PDURHeaderSize {
		// Registration / keepalive ping: reply with PDUR ready status byte (3=paired, 0=waiting).
		var ack [netutil.PDURHeaderSize]byte
		copy(ack[0:4], netutil.PDURMagic[:])
		copy(ack[4:20], tok16[:])
		if peerAddr != nil {
			ack[20] = netutil.PDURRoleReady
		} else {
			ack[20] = 0
		}
		_, _ = conn.WriteToUDP(ack[:], remote)
		if notifyPeerReady != nil {
			ack[20] = netutil.PDURRoleReady
			_, _ = conn.WriteToUDP(ack[:], notifyPeerReady)
		}
		return true
	}

	if peerAddr != nil {
		_, _ = conn.WriteToUDP(pkt, peerAddr)
		s.relayedBytes.Add(int64(len(pkt) - netutil.PDURHeaderSize))
	}
	return true
}

func (s *Server) reaperLoop() {
	defer s.wg.Done()
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-s.ctx.Done():
			return
		case now := <-ticker.C:
			s.mu.Lock()
			for tok, slot := range s.pendingRelays {
				if now.Sub(slot.createdAt) > s.cfg.RelayPairTimeout*2 {
					if slot.first != nil && !slot.paired {
						_ = slot.first.Close()
					}
					delete(s.pendingRelays, tok)
				}
			}
			for sid, sess := range s.sessions {
				if now.Sub(sess.createdAt) > 2*time.Minute {
					delete(s.sessions, sid)
				}
			}
			for tok16, uslot := range s.udpRelays {
				unpaired := uslot.hostAddr == nil || uslot.clientAddr == nil
				if (unpaired && now.Sub(uslot.createdAt) > s.cfg.RelayPairTimeout*2) ||
					(!unpaired && now.Sub(uslot.lastActive) > s.cfg.RelayIdleTimeout) {
					delete(s.udpRelays, tok16)
				}
			}
			s.mu.Unlock()
		}
	}
}

func (s *Server) signalAcceptLoop() {
	defer s.wg.Done()
	for {
		conn, err := s.signalLn.Accept()
		if err != nil {
			if s.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			s.logger.Printf("signal accept error: %v", err)
			continue
		}
		remoteIP := extractRemoteIP(conn.RemoteAddr())
		if !s.acquireIPConn(remoteIP) {
			_ = conn.Close()
			continue
		}
		s.wg.Add(1)
		go func(c net.Conn, ip string) {
			defer s.wg.Done()
			defer s.releaseIPConn(ip)
			s.handleSignalConn(c)
		}(conn, remoteIP)
	}
}

func randomHex(nBytes int) (string, error) {
	b := make([]byte, nBytes)
	if _, err := io.ReadFull(rand.Reader, b); err != nil {
		return "", err
	}
	return hex.EncodeToString(b), nil
}

func extractRemoteIP(addr net.Addr) string {
	if addr == nil {
		return ""
	}
	host, _, err := net.SplitHostPort(addr.String())
	if err != nil {
		return addr.String()
	}
	return host
}

func (s *Server) handleSignalConn(conn net.Conn) {
	defer conn.Close()
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}

	peer := &signalPeer{conn: conn}
	var ownedDeviceCode string

	stopWatch := make(chan struct{})
	defer close(stopWatch)
	go func() {
		select {
		case <-s.ctx.Done():
			_ = conn.Close()
		case <-stopWatch:
		}
	}()

	defer func() {
		if ownedDeviceCode != "" {
			s.mu.Lock()
			if cur, ok := s.hosts[ownedDeviceCode]; ok && cur.peer == peer {
				delete(s.hosts, ownedDeviceCode)
				s.logger.Printf("host unregistered: code=%s", ownedDeviceCode)
			}
			s.mu.Unlock()
		}
	}()

	scanner := bufio.NewScanner(conn)
	scanner.Buffer(make([]byte, 0, 16*1024), 64*1024)

	for {
		_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))
		if !scanner.Scan() {
			return
		}
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		obsIP := extractRemoteIP(conn.RemoteAddr())
		if !s.allowIPSignal(obsIP) {
			_ = peer.send(pds1.SignalMessage{
				Type:    "error",
				OK:      false,
				Code:    "rate_limited",
				Message: "请求过于频繁，请稍后再试",
			})
			continue
		}
		var msg pds1.SignalMessage
		if err := json.Unmarshal([]byte(line), &msg); err != nil {
			_ = peer.send(pds1.SignalMessage{
				Type:    "error",
				OK:      false,
				Code:    "invalid_json",
				Message: "malformed signaling json",
			})
			continue
		}

		switch msg.Type {
		case "ping":
			_ = peer.send(pds1.SignalMessage{
				Type: "pong",
				TS:   msg.TS,
				OK:   true,
			})

		case "register_host":
			claims, authed := s.verifySignalAuth(msg.AuthToken)
			if !authed {
				_ = peer.send(pds1.SignalMessage{
					Type:    "registered",
					OK:      false,
					Code:    "auth_required",
					Message: "请先登录胖嘟邮箱账号后再启用官方中转",
				})
				continue
			}
			code := strings.TrimSpace(msg.DeviceCode)
			if code == "" {
				_ = peer.send(pds1.SignalMessage{
					Type:    "registered",
					OK:      false,
					Code:    "missing_device_code",
					Message: "deviceCode is required",
				})
				continue
			}
			listenPort := msg.ListenPort
			if listenPort <= 0 {
				listenPort = 21128
			}
			pubAddrs := pds1.MergeUniqueAddrs(msg.PubUDPAddr, msg.PubUDPAddrs)
			primaryPub := ""
			if len(pubAddrs) > 0 {
				primaryPub = pubAddrs[0]
			}
			rec := &registeredHost{
				deviceCode:  code,
				ownerUID:    claims.UID,
				hostName:    msg.HostName,
				lanIPs:      append([]string(nil), msg.LanIPs...),
				lanIPv6s:    append([]string(nil), msg.LanIPv6s...),
				meshIP:      strings.TrimSpace(msg.MeshIP),
				listenPort:  listenPort,
				pubUDPAddr:  primaryPub,
				pubUDPAddrs: pubAddrs,
				observedIP:  obsIP,
				peer:        peer,
				updatedAt:   time.Now(),
			}
			s.mu.Lock()
			if existing, exists := s.hosts[code]; exists && existing != nil && existing.peer != peer {
				if existing.ownerUID != "" && claims.UID != existing.ownerUID {
					s.mu.Unlock()
					_ = peer.send(pds1.SignalMessage{
						Type:    "registered",
						OK:      false,
						Code:    "device_code_in_use",
						Message: "该设备码已被其他账号在线占用",
					})
					continue
				}
			}
			if claims.UID != "" {
				userHosts := 0
				for k, h := range s.hosts {
					if k != code && h != nil && h.ownerUID == claims.UID {
						userHosts++
					}
				}
				if userHosts >= s.cfg.MaxHostsPerUser {
					s.mu.Unlock()
					_ = peer.send(pds1.SignalMessage{
						Type:    "registered",
						OK:      false,
						Code:    "host_limit_exceeded",
						Message: "当前账号同时在线主机数已达上限",
					})
					continue
				}
			}
			s.hosts[code] = rec
			s.mu.Unlock()
			ownedDeviceCode = code

			s.logger.Printf("host registered: code=%s uid=%s name=%q lan=%v mesh=%s pubUdps=%v observed=%s",
				code, claims.UID, rec.hostName, rec.lanIPs, rec.meshIP, rec.pubUDPAddrs, obsIP)
			_ = peer.send(pds1.SignalMessage{
				Type:       "registered",
				OK:         true,
				DeviceCode: code,
				ObservedIP: obsIP,
			})

		case "dial_peer":
			claims, authed := s.verifySignalAuth(msg.AuthToken)
			if !authed {
				_ = peer.send(pds1.SignalMessage{
					Type:    "dial_resp",
					OK:      false,
					Code:    "auth_required",
					Message: "使用官方中转需先登录胖嘟邮箱账号",
				})
				continue
			}
			code := strings.TrimSpace(msg.DeviceCode)
			s.mu.Lock()
			hostRec, ok := s.hosts[code]
			pendingTotal := len(s.pendingRelays)
			userRelays := 0
			if claims.UID != "" {
				for _, u := range s.udpRelays {
					if u != nil && u.ownerUID == claims.UID {
						userRelays++
					}
				}
			}
			s.mu.Unlock()
			if !ok || hostRec == nil {
				_ = peer.send(pds1.SignalMessage{
					Type:    "dial_resp",
					OK:      false,
					Code:    "host_offline",
					Message: "目标主机未在线",
				})
				continue
			}
			if pendingTotal >= s.cfg.MaxPendingRelays || (claims.UID != "" && userRelays >= s.cfg.MaxRelaysPerUser) {
				_ = peer.send(pds1.SignalMessage{
					Type:    "dial_resp",
					OK:      false,
					Code:    "relay_limit_exceeded",
					Message: "当前中继会话数已达上限，请稍后再试",
				})
				continue
			}

			relayToken, err := randomHex(32)
			if err != nil {
				_ = peer.send(pds1.SignalMessage{
					Type:    "dial_resp",
					OK:      false,
					Code:    "internal_error",
					Message: "failed to allocate relay token",
				})
				continue
			}
			sessionID, err := randomHex(16)
			if err != nil {
				continue
			}

			slot := &pendingRelaySlot{
				token:     relayToken,
				ownerUID:  claims.UID,
				createdAt: time.Now(),
				ready:     make(chan struct{}),
			}
			var token16 [16]byte
			if rawTok, decErr := hex.DecodeString(relayToken[:32]); decErr == nil && len(rawTok) == 16 {
				copy(token16[:], rawTok)
			}
			nowTs := time.Now()
			s.mu.Lock()
			s.pendingRelays[relayToken] = slot
			s.udpRelays[token16] = &udpRelaySlot{
				token16:    token16,
				ownerUID:   claims.UID,
				createdAt:  nowTs,
				lastActive: nowTs,
			}
			s.sessions[sessionID] = &punchSession{
				sessionID:  sessionID,
				deviceCode: code,
				hostPeer:   hostRec.peer,
				clientPeer: peer,
				createdAt:  nowTs,
			}
			s.mu.Unlock()

			advRelayAddr := s.advertisedRelayAddr()
			relayPort := s.RelayPort()
			udpRelayPort := s.UdpRelayPort()

			clientPubAddrs := pds1.MergeUniqueAddrs(msg.ClientPubUDPAddr, msg.ClientPubUDPAddrs)
			clientPrimaryPub := ""
			if len(clientPubAddrs) > 0 {
				clientPrimaryPub = clientPubAddrs[0]
			}

			// Notify registered Host so it can join blind relay (UDP + TCP) and/or initiate P2P punch.
			notify := pds1.SignalMessage{
				Type:              "incoming_session",
				SessionID:         sessionID,
				DeviceCode:        code,
				ClientName:        msg.ClientName,
				ClientPubUDPAddr:  clientPrimaryPub,
				ClientPubUDPAddrs: clientPubAddrs,
				PreferRelay:       msg.PreferRelay,
				RelayToken:        relayToken,
				RelayAddr:         advRelayAddr,
				RelayPort:         relayPort,
				UdpRelayPort:      udpRelayPort,
			}
			if err := hostRec.peer.send(notify); err != nil {
				s.mu.Lock()
				delete(s.pendingRelays, relayToken)
				delete(s.udpRelays, token16)
				delete(s.sessions, sessionID)
				if cur, exists := s.hosts[code]; exists && cur == hostRec {
					delete(s.hosts, code)
				}
				s.mu.Unlock()
				_ = peer.send(pds1.SignalMessage{
					Type:    "dial_resp",
					OK:      false,
					Code:    "host_unreachable",
					Message: "目标主机信令通道已断开",
				})
				continue
			}

			_ = peer.send(pds1.SignalMessage{
				Type:            "dial_resp",
				OK:              true,
				SessionID:       sessionID,
				DeviceCode:      code,
				HostName:        hostRec.hostName,
				LanIPs:          hostRec.lanIPs,
				LanIPv6s:        hostRec.lanIPv6s,
				MeshIP:          hostRec.meshIP,
				ListenPort:      hostRec.listenPort,
				HostPubUDPAddr:  hostRec.pubUDPAddr,
				HostPubUDPAddrs: hostRec.pubUDPAddrs,
				RelayToken:      relayToken,
				RelayAddr:       advRelayAddr,
				RelayPort:       relayPort,
				UdpRelayPort:    udpRelayPort,
			})

		case "punch_info":
			s.handlePunchInfo(peer, msg)
		}
	}
}

func (s *Server) handlePunchInfo(sender *signalPeer, msg pds1.SignalMessage) {
	pubAddrs := pds1.MergeUniqueAddrs(msg.PubUDPAddr, msg.PubUDPAddrs)
	primaryPub := ""
	if len(pubAddrs) > 0 {
		primaryPub = pubAddrs[0]
	}
	if msg.SessionID != "" {
		s.mu.Lock()
		sess := s.sessions[msg.SessionID]
		s.mu.Unlock()
		if sess != nil {
			var target *signalPeer
			if sender == sess.clientPeer {
				target = sess.hostPeer
			} else if sender == sess.hostPeer {
				target = sess.clientPeer
			}
			if target != nil {
				_ = target.send(pds1.SignalMessage{
					Type:         "punch_info",
					SessionID:    msg.SessionID,
					Role:         msg.Role,
					PubUDPAddr:   primaryPub,
					PubUDPAddrs:  pubAddrs,
					LocalUDPAddr: msg.LocalUDPAddr,
				})
			}
		}
	} else if msg.DeviceCode != "" && len(pubAddrs) > 0 {
		s.mu.Lock()
		if h, ok := s.hosts[msg.DeviceCode]; ok && h.peer == sender {
			h.pubUDPAddr = primaryPub
			h.pubUDPAddrs = pubAddrs
			h.updatedAt = time.Now()
		}
		s.mu.Unlock()
	}
	_ = sender.send(pds1.SignalMessage{
		Type:      "punch_ack",
		SessionID: msg.SessionID,
		OK:        true,
	})
}

func (s *Server) relayAcceptLoop() {
	defer s.wg.Done()
	for {
		conn, err := s.relayLn.Accept()
		if err != nil {
			if s.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			s.logger.Printf("relay accept error: %v", err)
			continue
		}
		remoteIP := extractRemoteIP(conn.RemoteAddr())
		if !s.acquireIPConn(remoteIP) {
			_ = conn.Close()
			continue
		}
		s.wg.Add(1)
		go func(c net.Conn, ip string) {
			defer s.wg.Done()
			defer s.releaseIPConn(ip)
			s.handleRelayConn(c)
		}(conn, remoteIP)
	}
}

// bufferedConn preserves any bytes already read into bufio.Reader after the relay token JSON line,
// ensuring zero lost bytes even if a peer pipelines PDS1 HELLO immediately after {"token":"..."}\n.
type bufferedConn struct {
	net.Conn
	r *bufio.Reader
}

func (b *bufferedConn) Read(p []byte) (int, error) {
	return b.r.Read(p)
}

// idleDeadlineConn refreshes a rolling idle deadline on every read/write so idle relays clean up cleanly.
type idleDeadlineConn struct {
	net.Conn
	idleTimeout time.Duration
}

func (c *idleDeadlineConn) Read(p []byte) (int, error) {
	if c.idleTimeout > 0 {
		_ = c.Conn.SetReadDeadline(time.Now().Add(c.idleTimeout))
	}
	return c.Conn.Read(p)
}

func (c *idleDeadlineConn) Write(p []byte) (int, error) {
	if c.idleTimeout > 0 {
		_ = c.Conn.SetWriteDeadline(time.Now().Add(c.idleTimeout))
	}
	return c.Conn.Write(p)
}

func closeWriteConn(c net.Conn) {
	type halfCloser interface {
		CloseWrite() error
	}
	switch v := c.(type) {
	case *idleDeadlineConn:
		closeWriteConn(v.Conn)
	case *bufferedConn:
		closeWriteConn(v.Conn)
	case halfCloser:
		_ = v.CloseWrite()
	}
}

func (s *Server) handleRelayConn(rawConn net.Conn) {
	if tc, ok := rawConn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	_ = rawConn.SetReadDeadline(time.Now().Add(10 * time.Second))

	br := bufio.NewReaderSize(rawConn, 2048)
	line, err := br.ReadSlice('\n')
	if err != nil || len(line) > 1024 {
		_ = rawConn.Close()
		return
	}
	_ = rawConn.SetReadDeadline(time.Time{})

	var hello pds1.RelayHello
	if err := json.Unmarshal(line, &hello); err != nil {
		_ = rawConn.Close()
		return
	}
	token := strings.TrimSpace(hello.Token)
	if len(token) < 32 {
		_ = rawConn.Close()
		return
	}

	wrapped := &bufferedConn{Conn: rawConn, r: br}

	s.mu.Lock()
	slot, exists := s.pendingRelays[token]
	if !exists || slot == nil {
		s.mu.Unlock()
		_ = rawConn.Close()
		return
	}

	if slot.first == nil {
		// First peer arrived: park until second peer matches or timeout expires.
		slot.first = wrapped
		s.mu.Unlock()

		timer := time.NewTimer(s.cfg.RelayPairTimeout)
		defer timer.Stop()
		select {
		case <-slot.ready:
			// Ownership transferred to the second peer's goroutine which bridges both sockets.
			return
		case <-s.ctx.Done():
			s.mu.Lock()
			if !slot.paired {
				delete(s.pendingRelays, token)
				_ = wrapped.Close()
			}
			s.mu.Unlock()
			return
		case <-timer.C:
			s.mu.Lock()
			if !slot.paired {
				delete(s.pendingRelays, token)
				_ = wrapped.Close()
			}
			s.mu.Unlock()
			return
		}
	}

	// Second peer arrived: consume single-use slot and pair blindly!
	if slot.paired {
		s.mu.Unlock()
		_ = rawConn.Close()
		return
	}
	peerA := slot.first
	slot.paired = true
	delete(s.pendingRelays, token)
	close(slot.ready)
	s.mu.Unlock()

	s.bridgeBlindRelay(peerA, wrapped)
}

func (s *Server) bridgeBlindRelay(rawA, rawB net.Conn) {
	s.activeRelays.Add(1)
	s.totalRelays.Add(1)
	defer s.activeRelays.Add(-1)

	a := &idleDeadlineConn{Conn: rawA, idleTimeout: s.cfg.RelayIdleTimeout}
	b := &idleDeadlineConn{Conn: rawB, idleTimeout: s.cfg.RelayIdleTimeout}

	stopWatch := make(chan struct{})
	defer close(stopWatch)
	go func() {
		select {
		case <-s.ctx.Done():
			_ = a.Close()
			_ = b.Close()
		case <-stopWatch:
		}
	}()

	done := make(chan struct{}, 2)
	copyDir := func(dst, src net.Conn) {
		n, _ := io.Copy(dst, src)
		s.relayedBytes.Add(n)
		closeWriteConn(dst)
		done <- struct{}{}
	}
	go copyDir(b, a)
	go copyDir(a, b)

	<-done
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		_ = a.Close()
		_ = b.Close()
		<-done
	}
	_ = a.Close()
	_ = b.Close()
}

func main() {
	var (
		signalAddr       = flag.String("signal-addr", ":21126", "TCP JSON-line signaling listen address")
		stunAddr         = flag.String("stun-addr", ":21126", "UDP RFC 5389 STUN + punch reflector listen address")
		stunAltAddr      = flag.String("stun-alt-addr", "", "Optional secondary UDP STUN listen address (e.g. :3478)")
		relayAddr        = flag.String("relay-addr", ":21127", "TCP blind zero-knowledge E2EE stream relay listen address")
		relayHost        = flag.String("relay-public-host", "", "Optional public host/IP advertised for blind relay")
		idleTimeout      = flag.Duration("relay-idle-timeout", 120*time.Second, "Blind relay idle timeout")
		pairTimeout      = flag.Duration("relay-pair-timeout", 30*time.Second, "Blind relay token pairing timeout")
		requireAuth      = flag.Bool("require-auth", strings.EqualFold(strings.TrimSpace(os.Getenv("PANGDU_RELAY_REQUIRE_AUTH")), "1") || strings.EqualFold(strings.TrimSpace(os.Getenv("PANGDU_RELAY_REQUIRE_AUTH")), "true"), "Require valid HMAC-SHA256 pdt1 ticket for signaling & relay")
		authSecretFile   = flag.String("auth-secret-file", os.Getenv("PANGDU_RELAY_TICKET_SECRET_FILE"), "Optional file containing shared PANGDU_RELAY_TICKET_SECRET")
		maxConnsPerIP    = flag.Int("max-conns-per-ip", 32, "Max concurrent TCP connections per IP")
		maxSignalPerMin  = flag.Int("max-signal-per-min", 120, "Max signaling messages per minute per IP")
		maxHostsPerUser  = flag.Int("max-hosts-per-user", 12, "Max simultaneous registered hosts per user account")
		maxRelaysPerUser = flag.Int("max-relays-per-user", 8, "Max concurrent relay slots per user account")
	)
	flag.Parse()

	authSecret := strings.TrimSpace(os.Getenv("PANGDU_RELAY_TICKET_SECRET"))
	if authSecret == "" && strings.TrimSpace(*authSecretFile) != "" {
		raw, err := os.ReadFile(strings.TrimSpace(*authSecretFile))
		if err != nil {
			log.Fatalf("failed to read -auth-secret-file: %v", err)
		}
		authSecret = strings.TrimSpace(string(raw))
	}
	if *requireAuth && len(authSecret) < 16 {
		log.Fatalf("PANGDU_RELAY_TICKET_SECRET (or -auth-secret-file) with >=16 chars is required when -require-auth is enabled")
	}

	srv := NewServer(ServerConfig{
		SignalAddr:       *signalAddr,
		STUNAddr:         *stunAddr,
		STUNAltAddr:      *stunAltAddr,
		RelayAddr:        *relayAddr,
		RelayPublicHost:  *relayHost,
		RelayIdleTimeout: *idleTimeout,
		RelayPairTimeout: *pairTimeout,
		AuthSecret:       authSecret,
		RequireAuth:      *requireAuth,
		MaxConnsPerIP:    *maxConnsPerIP,
		MaxSignalPerMin:  *maxSignalPerMin,
		MaxHostsPerUser:  *maxHostsPerUser,
		MaxRelaysPerUser: *maxRelaysPerUser,
	})

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if err := srv.Start(ctx); err != nil {
		log.Fatalf("pangdu-stream-server failed to start: %v", err)
	}
	log.Printf("pangdu-stream-server ready (Pangdu GPL-3.0): signal=%s stun=%s relay=%s requireAuth=%v",
		srv.SignalAddr(), srv.STUNAddr(), srv.RelayAddr(), *requireAuth)

	<-ctx.Done()
	log.Printf("shutting down pangdu-stream-server...")
	_ = srv.Close()
}
