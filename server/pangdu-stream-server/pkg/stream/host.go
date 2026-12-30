// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the Apache License, Version 2.0.
// PangduStream v1 Host Engine: direct LAN/Mesh listener, fast domestic-first multi-STUN +
// asymmetric cross-trajectory & multi-socket Birthday-Paradox UDP P2P hole-punching,
// IPv6 two-way UDP hole-punching, standby blind E2EE relay race, E2EE HELLO/AUTH handshake,
// and native capture subprocess (--pipe) with WAN backpressure priority lanes.

package stream

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"pangdu.local/stream/pkg/netutil"
	"pangdu.local/stream/pkg/pds1"
)

// HostConfig configures a PangduStream Host daemon.
type HostConfig struct {
	ListenAddr     string // Direct TCP listen address (default ":21128")
	DeviceCode     string // 9-digit device code
	Password       string // Access password for HMAC-SHA256 AUTH
	HostName       string // Display name in Host HELLO
	ServerAddr       string   // Optional primary signaling server TCP address (e.g. "203.0.113.10:21126")
	ExtraServerAddrs []string // Optional additional signaling server TCP addresses to register simultaneously
	RelayAddr        string   // Optional explicit blind relay TCP address for primary server
	STUNAddr       string // Optional STUN UDP address (defaults to ServerAddr if empty)
	AuthToken      string // Optional static pdt1 relay ticket
	AuthTokenFile  string // Optional file path hot-reloaded on each register_host
	CapExe         string // Path to pangdu-stream-cap.exe (spawned with --pipe)
	Synthetic      bool   // Use headless synthetic Annex-B H.264 (+ optional ADPCM) stream
	SyntheticFPS   int    // Override synthetic FPS (0 = follow client quality preset)
	SyntheticAudio bool   // Emit synthetic IMA-ADPCM blocks when client sets wantAudio=true
	Monitors       []pds1.MonitorInfo
	Logger         *log.Logger
}

// Host runs the PangduStream Host listener and optional signaling agent.
type Host struct {
	cfg      HostConfig
	logger   *log.Logger
	listener net.Listener

	ctx    context.Context
	cancel context.CancelFunc
	wg     sync.WaitGroup

	mu              sync.RWMutex
	registeredCount atomic.Int32
	clipboardText   string
	punchSubs       map[string][]chan []*net.UDPAddr
	portMapper      *netutil.PortMapper

	activeSessions atomic.Int64
	totalSessions  atomic.Int64
}

// NewHost constructs a Host with normalized defaults.
func NewHost(cfg HostConfig) *Host {
	if cfg.ListenAddr == "" {
		cfg.ListenAddr = ":21128"
	}
	if cfg.DeviceCode == "" {
		cfg.DeviceCode = "000000000"
	}
	if cfg.HostName == "" {
		if hn, err := os.Hostname(); err == nil && hn != "" {
			cfg.HostName = hn
		} else {
			cfg.HostName = "PANGDU-HOST"
		}
	}
	if len(cfg.Monitors) == 0 {
		cfg.Monitors = []pds1.MonitorInfo{
			{Index: 0, Name: "DISPLAY1", X: 0, Y: 0, W: 1920, H: 1080, Primary: true},
		}
	}
	logger := cfg.Logger
	if logger == nil {
		logger = log.New(os.Stderr, "[host] ", log.LstdFlags)
	}
	return &Host{
		cfg:        cfg,
		logger:     logger,
		punchSubs:  make(map[string][]chan []*net.UDPAddr),
		portMapper: netutil.NewPortMapper(),
	}
}

func (h *Host) currentAuthToken() string {
	if path := strings.TrimSpace(h.cfg.AuthTokenFile); path != "" {
		if raw, err := os.ReadFile(path); err == nil {
			if tok := strings.TrimSpace(string(raw)); tok != "" {
				return tok
			}
		}
	}
	if tok := strings.TrimSpace(h.cfg.AuthToken); tok != "" {
		return tok
	}
	return strings.TrimSpace(os.Getenv("PANGDU_RELAY_TICKET"))
}

// Start binds the direct TCP listener and starts optional signaling registration in background goroutines.
func (h *Host) Start(parentCtx context.Context) error {
	ln, err := net.Listen("tcp", h.cfg.ListenAddr)
	if err != nil {
		return fmt.Errorf("host listen %s: %w", h.cfg.ListenAddr, err)
	}
	h.listener = ln
	h.ctx, h.cancel = context.WithCancel(parentCtx)

	h.wg.Add(1)
	go h.acceptLoop()

	if h.portMapper != nil && !netutil.IsLoopbackAddr(h.cfg.ServerAddr) {
		go h.portMapper.Discover(h.ctx)
	}

	for _, srv := range h.signalServers() {
		h.wg.Add(1)
		go h.signalLoop(srv)
	}

	return nil
}

// ListenAddr returns the actual bound TCP address (useful when ListenAddr was ":0").
func (h *Host) ListenAddr() string {
	if h.listener == nil {
		return ""
	}
	return h.listener.Addr().String()
}

// IsRegistered reports whether the host is currently registered with at least one signaling server.
func (h *Host) IsRegistered() bool {
	return h.registeredCount.Load() > 0
}

// ActiveSessions returns the number of currently active authenticated or handshaking sessions.
func (h *Host) ActiveSessions() int64 {
	return h.activeSessions.Load()
}

// TotalSessions returns total handled sessions since Start.
func (h *Host) TotalSessions() int64 {
	return h.totalSessions.Load()
}

// Close shuts down the direct listener, signaling loop, and active sessions cleanly.
func (h *Host) Close() error {
	if h.cancel != nil {
		h.cancel()
	}
	var err error
	if h.listener != nil {
		err = h.listener.Close()
	}
	h.wg.Wait()
	return err
}

func (h *Host) acceptLoop() {
	defer h.wg.Done()
	for {
		conn, err := h.listener.Accept()
		if err != nil {
			if h.ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
				return
			}
			h.logger.Printf("accept error: %v", err)
			continue
		}
		route := netutil.ClassifyRoute(conn.RemoteAddr())
		h.wg.Add(1)
		go func(c net.Conn, r string) {
			defer h.wg.Done()
			h.serveSession(c, r)
		}(conn, route)
	}
}

func (h *Host) signalServers() []string {
	seen := make(map[string]struct{})
	out := make([]string, 0, 1+len(h.cfg.ExtraServerAddrs))
	addRaw := func(raw string) {
		for _, part := range strings.Split(raw, ",") {
			s := strings.TrimSpace(part)
			if s == "" {
				continue
			}
			k := strings.ToLower(s)
			if _, ok := seen[k]; ok {
				continue
			}
			seen[k] = struct{}{}
			out = append(out, s)
		}
	}
	addRaw(h.cfg.ServerAddr)
	for _, ex := range h.cfg.ExtraServerAddrs {
		addRaw(ex)
	}
	return out
}

func (h *Host) registerPunchSub(sessionID string) chan []*net.UDPAddr {
	ch := make(chan []*net.UDPAddr, 8)
	h.mu.Lock()
	h.punchSubs[sessionID] = append(h.punchSubs[sessionID], ch)
	h.mu.Unlock()
	return ch
}

func (h *Host) unregisterPunchSub(sessionID string, ch chan []*net.UDPAddr) {
	h.mu.Lock()
	list := h.punchSubs[sessionID]
	kept := list[:0]
	for _, c := range list {
		if c != ch {
			kept = append(kept, c)
		}
	}
	if len(kept) == 0 {
		delete(h.punchSubs, sessionID)
	} else {
		h.punchSubs[sessionID] = kept
	}
	h.mu.Unlock()
}

func (h *Host) deliverPunchSub(sessionID string, addrs []*net.UDPAddr) {
	if len(addrs) == 0 {
		return
	}
	h.mu.RLock()
	subs := append([]chan []*net.UDPAddr(nil), h.punchSubs[sessionID]...)
	h.mu.RUnlock()
	for _, ch := range subs {
		select {
		case ch <- addrs:
		default:
		}
	}
}

func parseUDPAddrList(raw []string) []*net.UDPAddr {
	out := make([]*net.UDPAddr, 0, len(raw))
	seen := make(map[string]struct{}, len(raw))
	for _, s := range raw {
		s = strings.TrimSpace(s)
		if s == "" || strings.HasPrefix(s, "[") {
			continue
		}
		a, err := net.ResolveUDPAddr("udp4", s)
		if err != nil || a == nil || a.IP == nil || a.IP.To4() == nil || a.Port <= 0 {
			continue
		}
		k := a.String()
		if _, dup := seen[k]; dup {
			continue
		}
		seen[k] = struct{}{}
		out = append(out, a)
	}
	return out
}

func parseUDPAddrListV6(raw []string) []*net.UDPAddr {
	out := make([]*net.UDPAddr, 0, len(raw))
	seen := make(map[string]struct{}, len(raw))
	for _, s := range raw {
		s = strings.TrimSpace(s)
		if s == "" || !strings.HasPrefix(s, "[") {
			continue
		}
		a, err := net.ResolveUDPAddr("udp6", s)
		if err != nil || a == nil || a.IP == nil || a.IP.To4() != nil || a.Port <= 0 {
			continue
		}
		k := a.String()
		if _, dup := seen[k]; dup {
			continue
		}
		seen[k] = struct{}{}
		out = append(out, a)
	}
	return out
}

func (h *Host) probePublicUDPAddrs() []string {
	servers := netutil.BuildSTUNServerList(h.cfg.ServerAddr, h.cfg.STUNAddr)
	if len(servers) == 0 {
		return nil
	}
	udpConn, err := netutil.ListenUDPForTarget(servers[0])
	if err != nil {
		return nil
	}
	defer udpConn.Close()
	return netutil.ProbeSTUNMulti(udpConn, servers, 750*time.Millisecond)
}

func (h *Host) signalLoop(serverAddr string) {
	defer h.wg.Done()
	backoff := 500 * time.Millisecond
	for {
		if h.ctx.Err() != nil {
			return
		}
		err := h.runSignalOnce(serverAddr)
		if h.ctx.Err() != nil {
			return
		}
		if err != nil {
			h.logger.Printf("signaling %s disconnected (%v), retrying in %v", serverAddr, err, backoff)
		}
		select {
		case <-h.ctx.Done():
			return
		case <-time.After(backoff):
		}
		if backoff < 10*time.Second {
			backoff *= 2
		}
	}
}

func (h *Host) runSignalOnce(serverAddr string) error {
	dialCtx, cancel := context.WithTimeout(h.ctx, 8*time.Second)
	defer cancel()

	conn, err := netutil.DialTCPPhysical(dialCtx, serverAddr, 8*time.Second)
	if err != nil {
		return err
	}
	defer conn.Close()

	regMarked := false
	defer func() {
		if regMarked {
			h.registeredCount.Add(-1)
		}
	}()

	stopWatch := make(chan struct{})
	defer close(stopWatch)
	go func() {
		select {
		case <-h.ctx.Done():
			_ = conn.Close()
		case <-stopWatch:
		}
	}()

	lanIPs := netutil.PhysicalIPv4Strings()
	lanIPv6s := netutil.GlobalIPv6Strings()
	meshIP := ""
	if ip, _, err := netutil.DetectMeshIPv4(); err == nil && ip != nil {
		meshIP = ip.String()
	}
	listenPort := pds1.ResolveDefaultPort(h.ListenAddr(), 21128)
	// NOTE: Do NOT register a closed temporary startup UDP port as PubUDPAddr — on Symmetric NATs,
	// advertising a stale closed port causes clients to burn NAT port allocations before our live
	// session punch socket sends its fresh punch_info! Live public UDP endpoints are sent per session.

	var writeMu sync.Mutex
	sendJSON := func(msg pds1.SignalMessage) error {
		b, err := json.Marshal(msg)
		if err != nil {
			return err
		}
		b = append(b, '\n')
		writeMu.Lock()
		defer writeMu.Unlock()
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		_, err = conn.Write(b)
		return err
	}

	sentToken := h.currentAuthToken()
	reg := pds1.SignalMessage{
		Type:       "register_host",
		AuthToken:  sentToken,
		DeviceCode: h.cfg.DeviceCode,
		HostName:   h.cfg.HostName,
		LanIPs:     lanIPs,
		LanIPv6s:   lanIPv6s,
		MeshIP:     meshIP,
		ListenPort: listenPort,
	}
	if err := sendJSON(reg); err != nil {
		return fmt.Errorf("send register_host: %w", err)
	}

	// Periodic ping heartbeat + hot ticket rotation detection.
	pingDone := make(chan struct{})
	defer close(pingDone)
	go func() {
		ticker := time.NewTicker(20 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-h.ctx.Done():
				return
			case <-pingDone:
				return
			case <-ticker.C:
				if latestTok := h.currentAuthToken(); latestTok != "" && latestTok != sentToken {
					sentToken = latestTok
					reg.AuthToken = latestTok
					_ = sendJSON(reg)
				}
				if err := sendJSON(pds1.SignalMessage{Type: "ping", TS: time.Now().UnixMilli()}); err != nil {
					_ = conn.Close()
					return
				}
			}
		}
	}()

	scanner := bufio.NewScanner(conn)
	scanner.Buffer(make([]byte, 0, 16*1024), 64*1024)
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var msg pds1.SignalMessage
		if err := json.Unmarshal([]byte(line), &msg); err != nil {
			continue
		}
		switch msg.Type {
		case "registered":
			if msg.OK {
				if !regMarked {
					regMarked = true
					h.registeredCount.Add(1)
				}
				h.logger.Printf("registered with signaling server %s (code=%s observed=%s mesh=%s lan=%v ipv6=%v)",
					serverAddr, h.cfg.DeviceCode, msg.ObservedIP, meshIP, lanIPs, lanIPv6s)
			} else {
				h.logger.Printf("signaling server %s rejected register_host (code=%s msg=%s), will retry with fresh ticket",
					serverAddr, msg.Code, msg.Message)
				return fmt.Errorf("register_host rejected: %s", msg.Code)
			}
		case "punch_info":
			if msg.SessionID != "" {
				candStrings := pds1.MergeUniqueAddrs(msg.PubUDPAddr, msg.PubUDPAddrs)
				combined := append(parseUDPAddrList(candStrings), parseUDPAddrListV6(candStrings)...)
				h.deliverPunchSub(msg.SessionID, combined)
			}
		case "incoming_session":
			if msg.RelayToken == "" {
				continue
			}
			explicitRelay := ""
			if strings.EqualFold(serverAddr, strings.TrimSpace(h.cfg.ServerAddr)) {
				explicitRelay = h.cfg.RelayAddr
			}
			relayTarget := pds1.ResolveRelayAddr(explicitRelay, serverAddr, msg.RelayAddr, msg.RelayPort)
			udpRelayTarget := ""
			if msg.UdpRelayPort > 0 {
				udpRelayTarget = pds1.ResolveUdpRelayAddr(explicitRelay, serverAddr, msg.RelayAddr, msg.UdpRelayPort)
			}
			clientCands := pds1.MergeUniqueAddrs(msg.ClientPubUDPAddr, msg.ClientPubUDPAddrs)
			h.logger.Printf("incoming session %s via %s from %q -> racing (preferRelay=%v p2p=%v udpRelay=%s tcpRelay=%s)",
				msg.SessionID, serverAddr, msg.ClientName, msg.PreferRelay, clientCands, udpRelayTarget, relayTarget)
			h.wg.Add(1)
			go func(m pds1.SignalMessage, rTarget, uTarget, sigSrv string, cands []string) {
				defer h.wg.Done()
				h.handleIncomingRace(m, rTarget, uTarget, sigSrv, cands, sendJSON)
			}(msg, relayTarget, udpRelayTarget, serverAddr, clientCands)
		case "pong", "punch_ack":
		}
	}
	if err := scanner.Err(); err != nil {
		return err
	}
	return io.EOF
}

// prefetchedConn replays already-peeked initial bytes before reading from the underlying net.Conn.
type prefetchedConn struct {
	net.Conn
	buf []byte
}

func (p *prefetchedConn) Read(b []byte) (int, error) {
	if len(p.buf) > 0 {
		n := copy(b, p.buf)
		p.buf = p.buf[n:]
		return n, nil
	}
	return p.Conn.Read(b)
}

func (h *Host) dialRelayConn(ctx context.Context, relayTarget, relayToken string) (net.Conn, error) {
	conn, err := netutil.DialTCPPhysical(ctx, relayTarget, 10*time.Second)
	if err != nil {
		return nil, err
	}
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if _, err := conn.Write(pds1.FormatRelayHelloLine(relayToken)); err != nil {
		_ = conn.Close()
		return nil, err
	}
	_ = conn.SetWriteDeadline(time.Time{})
	return conn, nil
}

func (h *Host) dialRelayAndServe(relayTarget, relayToken string) {
	dialCtx, cancel := context.WithTimeout(h.ctx, 10*time.Second)
	defer cancel()

	conn, err := h.dialRelayConn(dialCtx, relayTarget, relayToken)
	if err != nil {
		h.logger.Printf("relay dial %s failed: %v", relayTarget, err)
		return
	}
	h.serveSession(conn, "relay")
}

// handleIncomingRace runs parallel standby paths and accepts whichever delivers client PDS1 HELLO first:
//   Branch 1: Direct Public IPv4 UDP P2P Hole-Punch (unless PreferRelay)
//   Branch 2: Stateless PDUR UDP Blind Relay (:21129) with XOR-FEC + background P2P hot-upgrade
//   Branch 3: TCP Blind E2EE Relay (:21127) fallback for UDP-blocked firewalls & legacy clients
func (h *Host) handleIncomingRace(
	msg pds1.SignalMessage,
	relayTarget string,
	udpRelayTarget string,
	signalServer string,
	clientCandStrs []string,
	sendSignal func(pds1.SignalMessage) error,
) {
	raceCtx, raceCancel := context.WithCancel(h.ctx)
	defer raceCancel()

	type raceWin struct {
		conn  net.Conn
		route string
	}
	winCh := make(chan raceWin, 1)
	var winOnce sync.Once
	claimWin := func(c net.Conn, route string) bool {
		won := false
		winOnce.Do(func() {
			won = true
			winCh <- raceWin{conn: c, route: route}
			raceCancel()
		})
		if !won {
			_ = c.Close()
		}
		return won
	}

	var branchWG sync.WaitGroup

	// Branch 1a: Direct Public IPv4 UDP P2P Hole-Punch (Asymmetric Cross-Trajectory + 48-Socket Birthday Paradox!)
	clientV4Cands := parseUDPAddrList(clientCandStrs)
	clientV6Cands := parseUDPAddrListV6(clientCandStrs)
	if !msg.PreferRelay && len(clientV4Cands) > 0 && msg.SessionID != "" {
		branchWG.Add(1)
		go func() {
			defer branchWG.Done()
			servers := netutil.BuildSTUNServerList(signalServer, h.cfg.STUNAddr)
			targetForBind := signalServer
			if len(servers) > 0 {
				targetForBind = servers[0]
			}
			udpConn, err := netutil.ListenUDPForTarget(targetForBind)
			if err != nil {
				h.logger.Printf("session %s udp socket bind failed: %v", msg.SessionID, err)
				return
			}
			var transferUDP bool
			defer func() {
				if !transferUDP {
					_ = udpConn.Close()
				}
			}()

			// Fast-path: race cached UPnP IGD / NAT-PMP router port mapping (~5-15ms on LAN!) in parallel with
			// domestic-first multi-STUN (~65ms). If the router grants a public mapping, advertise it FIRST so
			// even a strict random-symmetric 5G phone connects on its very first probe!
			var upnpMapped netutil.PortMapping
			var upnpDone = make(chan struct{})
			go func() {
				defer close(upnpDone)
				if h.portMapper == nil || netutil.IsLoopbackAddr(signalServer) {
					return
				}
				if la, ok := udpConn.LocalAddr().(*net.UDPAddr); ok && la != nil && la.Port > 0 {
					if m, merr := h.portMapper.MapUDP(raceCtx, la.Port, 1800); merr == nil && m.ExternalAddr() != "" {
						upnpMapped = m
						h.logger.Printf("session %s router %s mapped %s -> :%d (full-cone pinhole)",
							msg.SessionID, m.Protocol, m.ExternalAddr(), la.Port)
					}
				}
			}()

			// Ultra-fast domestic-first STUN (zero-DNS raw IPs return in ~25ms even under Clash Verge TUN!)
			hostPubs := netutil.ProbeSTUNMulti(udpConn, servers, 900*time.Millisecond)
			select {
			case <-upnpDone:
			case <-time.After(150 * time.Millisecond):
			}
			if ext := upnpMapped.ExternalAddr(); ext != "" {
				hostPubs = pds1.MergeUniqueAddrs(ext, hostPubs)
			}
			if raceCtx.Err() != nil {
				return
			}
			h.logger.Printf("session %s IPv4 STUN candidates ready: hostV4=%v clientV4=%v", msg.SessionID, hostPubs, clientV4Cands)
			if len(hostPubs) > 0 {
				_ = sendSignal(pds1.SignalMessage{
					Type:        "punch_info",
					SessionID:   msg.SessionID,
					Role:        "host",
					PubUDPAddr:  hostPubs[0],
					PubUDPAddrs: hostPubs,
				})
			}

			rawExtraCh := h.registerPunchSub(msg.SessionID)
			defer h.unregisterPunchSub(msg.SessionID, rawExtraCh)
			extraV4Ch := make(chan []*net.UDPAddr, 8)
			go func() {
				defer close(extraV4Ch)
				for {
					select {
					case <-raceCtx.Done():
						return
					case batch := <-rawExtraCh:
						var filtered []*net.UDPAddr
						for _, a := range batch {
							if a != nil && a.IP != nil && a.IP.To4() != nil {
								filtered = append(filtered, a)
							}
						}
						if len(filtered) > 0 {
							select {
							case extraV4Ch <- filtered:
							default:
							}
						}
					}
				}
			}()

			winSock, peer, err := netutil.PunchUDPMulti(raceCtx, netutil.MultiPunchConfig{
				PrimaryConn:    udpConn,
				BindTarget:     targetForBind,
				PeerAddrs:      clientV4Cands,
				ExtraPeers:     extraV4Ch,
				SessionToken:   msg.SessionID,
				Role:           "host",
				AuxSocketCount: 127,
				Timeout:        4200 * time.Millisecond,
				LinearSpan:     220,
				RandomBurst:    512,
			})
			if err != nil || peer == nil || winSock == nil {
				if raceCtx.Err() == nil {
					h.logger.Printf("session %s IPv4 UDP multi-socket punch timed out (hostV4=%v clientV4=%v err=%v)",
						msg.SessionID, hostPubs, clientV4Cands, err)
				}
				return
			}
			// PunchUDPMulti already closed losing sockets (including udpConn if an aux socket won).
			transferUDP = true
			p2pConn, err := netutil.NewPds1UdpConn(winSock, peer)
			if err != nil {
				_ = winSock.Close()
				return
			}
			if claimWin(p2pConn, "p2p_udp") {
				h.logger.Printf("session %s UDP P2P multi-socket punch SUCCEEDED -> peer %s (direct!)", msg.SessionID, peer.String())
			}
		}()
	}

	// Branch 1b: Direct Public IPv6 Two-Way UDP Hole-Punch (zero NAT, per-IPv6 physical NIC binding via IPV6_UNICAST_IF!)
	// Binding one socket per physical global IPv6 address (up to 4) bypasses Windows Clash TUN AND guarantees that
	// every advertised IPv6 (permanent + RFC 4941 temporary) punches with an exact matching source IP!
	hostGlobalV6s := netutil.GlobalIPv6Strings()
	if !msg.PreferRelay && msg.SessionID != "" && (len(hostGlobalV6s) > 0 || len(clientV6Cands) > 0) {
		branchWG.Add(1)
		go func() {
			defer branchWG.Done()

			type boundV6Sock struct {
				ipStr string
				conn  *net.UDPConn
			}
			var socks []boundV6Sock
			for _, ip6Str := range hostGlobalV6s {
				if len(socks) >= 4 {
					break
				}
				ip6 := net.ParseIP(ip6Str)
				if ip6 == nil {
					continue
				}
				c6, err := netutil.ListenUDP6Physical(ip6, 0)
				if err != nil {
					continue
				}
				socks = append(socks, boundV6Sock{ipStr: ip6Str, conn: c6})
			}
			if len(socks) == 0 {
				// Loopback / fallback when host has no global IPv6 (e.g., unit tests on ::1)
				c6, err := net.ListenUDP("udp6", &net.UDPAddr{IP: net.IPv6zero, Port: 0})
				if err != nil {
					return
				}
				socks = append(socks, boundV6Sock{ipStr: "", conn: c6})
			}

			var hostV6Pubs []string
			for _, bs := range socks {
				port := bs.conn.LocalAddr().(*net.UDPAddr).Port
				if bs.ipStr != "" {
					hostV6Pubs = append(hostV6Pubs, fmt.Sprintf("[%s]:%d", bs.ipStr, port))
				}
			}
			if len(hostV6Pubs) > 0 && raceCtx.Err() == nil {
				_ = sendSignal(pds1.SignalMessage{
					Type:        "punch_info",
					SessionID:   msg.SessionID,
					Role:        "host",
					PubUDPAddr:  hostV6Pubs[0],
					PubUDPAddrs: hostV6Pubs,
				})
			}

			v6Ctx, v6Cancel := context.WithCancel(raceCtx)
			defer v6Cancel()

			// Fan out dynamically arriving client IPv6 candidates to every bound IPv6 puncher.
			rawExtraCh := h.registerPunchSub(msg.SessionID)
			defer h.unregisterPunchSub(msg.SessionID, rawExtraCh)
			perSockCh := make([]chan []*net.UDPAddr, len(socks))
			for i := range perSockCh {
				perSockCh[i] = make(chan []*net.UDPAddr, 8)
			}
			go func() {
				defer func() {
					for _, ch := range perSockCh {
						close(ch)
					}
				}()
				for {
					select {
					case <-v6Ctx.Done():
						return
					case batch := <-rawExtraCh:
						var filtered []*net.UDPAddr
						for _, a := range batch {
							if a != nil && a.IP != nil && a.IP.To4() == nil {
								filtered = append(filtered, a)
							}
						}
						if len(filtered) > 0 {
							for _, ch := range perSockCh {
								select {
								case ch <- filtered:
								default:
								}
							}
						}
					}
				}
			}()

			var (
				winV6Once sync.Once
				winSock   *net.UDPConn
				winPeer   *net.UDPAddr
				v6WG      sync.WaitGroup
			)
			for i, bs := range socks {
				v6WG.Add(1)
				go func(idx int, c6 *net.UDPConn, extraCh <-chan []*net.UDPAddr) {
					defer v6WG.Done()
					peer, err := netutil.PunchUDP(v6Ctx, netutil.PunchConfig{
						LocalConn:    c6,
						PeerAddrs:    clientV6Cands,
						ExtraPeers:   extraCh,
						SessionToken: msg.SessionID,
						Timeout:      3800 * time.Millisecond,
						Interval:     50 * time.Millisecond,
						SprayRange:   -1, // IPv6 has zero NAT port translation: punch exact advertised ports only!
					})
					if err != nil || peer == nil {
						return
					}
					winV6Once.Do(func() {
						winSock = c6
						winPeer = peer
						v6Cancel()
					})
				}(i, bs.conn, perSockCh[i])
			}
			v6WG.Wait()

			// Close all non-winning IPv6 sockets cleanly.
			for _, bs := range socks {
				if bs.conn != winSock {
					_ = bs.conn.Close()
				}
			}
			if winSock == nil || winPeer == nil {
				if raceCtx.Err() == nil && len(hostV6Pubs) > 0 {
					h.logger.Printf("session %s IPv6 UDP punch timed out (hostV6=%v clientV6=%v)", msg.SessionID, hostV6Pubs, clientV6Cands)
				}
				return
			}
			p2pV6Conn, err := netutil.NewPds1UdpConn(winSock, winPeer)
			if err != nil {
				_ = winSock.Close()
				return
			}
			if claimWin(p2pV6Conn, "p2p_v6") {
				h.logger.Printf("session %s IPv6 UDP hole-punch SUCCEEDED -> local=%s peer=%s (zero-NAT direct!)",
					msg.SessionID, winSock.LocalAddr().String(), winPeer.String())
			}
		}()
	}

	// Branch 2: Standby Stateless PDUR UDP Blind Relay (:21129) — skipped during pre-punch probes (zero relay traffic!)
	isPrePunch := strings.HasPrefix(strings.TrimSpace(msg.ClientName), "pangdu-pre-punch")
	if !isPrePunch && udpRelayTarget != "" && len(msg.RelayToken) >= 32 {
		branchWG.Add(1)
		go func() {
			defer branchWG.Done()
			rAddr, err := net.ResolveUDPAddr("udp4", udpRelayTarget)
			if err != nil || rAddr == nil {
				return
			}
			udpConn, err := netutil.ListenUDPForTarget(udpRelayTarget)
			if err != nil {
				return
			}
			var upgradeSess string
			var upgradePeers []*net.UDPAddr
			if !msg.PreferRelay && msg.SessionID != "" && len(clientCandStrs) > 0 {
				upgradeSess = msg.SessionID
				upgradePeers = parseUDPAddrList(clientCandStrs)
			}
			uConn, err := netutil.DialPDURRelay(
				raceCtx, udpConn, rAddr, msg.RelayToken, netutil.PDURRoleHost,
				12*time.Second, upgradeSess, upgradePeers,
				func(directPeer *net.UDPAddr) {
					h.logger.Printf("session %s HOT-UPGRADED from UDP relay -> direct P2P %s", msg.SessionID, directPeer.String())
				},
			)
			if err != nil {
				_ = udpConn.Close()
				return
			}

			// Wait for client's first byte of PDS1 HELLO so an unused UDP relay standby never claims victory prematurely.
			stopWatch := make(chan struct{})
			go func() {
				select {
				case <-raceCtx.Done():
					_ = uConn.SetReadDeadline(time.Now())
				case <-stopWatch:
				}
			}()
			_ = uConn.SetReadDeadline(time.Now().Add(12 * time.Second))
			first := make([]byte, 1)
			n, rerr := uConn.Read(first)
			close(stopWatch)
			if rerr != nil || n == 0 || raceCtx.Err() != nil {
				_ = uConn.Close()
				return
			}
			_ = uConn.SetReadDeadline(time.Time{})
			wrapped := &prefetchedConn{Conn: uConn, buf: first[:n]}
			if claimWin(wrapped, "relay_udp") {
				h.logger.Printf("session %s connected via PDUR UDP blind relay %s (FEC enabled)", msg.SessionID, udpRelayTarget)
			}
		}()
	}

	// Branch 3: Standby TCP Blind E2EE Relay (:21127) — skipped during pre-punch probes (zero relay traffic!)
	if !isPrePunch {
		branchWG.Add(1)
		go func() {
			defer branchWG.Done()
			dialCtx, cancel := context.WithTimeout(raceCtx, 10*time.Second)
			defer cancel()

			conn, err := h.dialRelayConn(dialCtx, relayTarget, msg.RelayToken)
			if err != nil {
				return
			}
			stopConnWatch := make(chan struct{})
			go func() {
				select {
				case <-raceCtx.Done():
					_ = conn.SetReadDeadline(time.Now())
				case <-stopConnWatch:
				}
			}()

			// Wait up to 12s for client to join relay and send first byte of PDS1 HELLO.
			_ = conn.SetReadDeadline(time.Now().Add(12 * time.Second))
			first := make([]byte, 1)
			n, err := conn.Read(first)
			close(stopConnWatch)
			if err != nil || n == 0 || raceCtx.Err() != nil {
				_ = conn.Close()
				return
			}
			_ = conn.SetReadDeadline(time.Time{})
			wrapped := &prefetchedConn{Conn: conn, buf: first[:n]}
			if claimWin(wrapped, "relay") {
				h.logger.Printf("session %s fell back to TCP blind relay %s", msg.SessionID, relayTarget)
			}
		}()
	}

	// Wait for either branch to win or both to finish without connecting (e.g. client went LAN direct).
	doneAll := make(chan struct{})
	go func() {
		branchWG.Wait()
		close(doneAll)
	}()

	helloWait := 15 * time.Second
	if isPrePunch {
		// Warm Pre-Punch Standby: hold the punched IPv6/IPv4 UDP tunnel alive (0% GPU/capture!) for up to 185s
		// until the mobile client clicks "60FPS 远控" and sends PDS1 HELLO on this exact socket!
		helloWait = 185 * time.Second
	}

	select {
	case win := <-winCh:
		// Wait briefly for the cancelled loser branch to unwind before serving.
		branchWG.Wait()
		h.serveSessionWithHelloTimeout(win.conn, win.route, helloWait)
	case <-doneAll:
		select {
		case win := <-winCh:
			h.serveSessionWithHelloTimeout(win.conn, win.route, helloWait)
		default:
			// Client likely connected directly via LAN/Mesh or aborted.
		}
	case <-h.ctx.Done():
		raceCancel()
		branchWG.Wait()
	}
}

// serveSession runs the exact PROTOCOL.md v1 HELLO -> X25519+HKDF+AES-256-GCM -> AUTH -> Stream lifecycle.
func (h *Host) serveSession(conn net.Conn, route string) {
	h.serveSessionWithHelloTimeout(conn, route, 15*time.Second)
}

func (h *Host) serveSessionWithHelloTimeout(conn net.Conn, route string, helloTimeout time.Duration) {
	h.activeSessions.Add(1)
	h.totalSessions.Add(1)
	defer func() {
		h.activeSessions.Add(-1)
		_ = conn.Close()
	}()

	if tc := unwrapTCPConn(conn); tc != nil {
		_ = tc.SetNoDelay(true)
		if route == "relay" {
			// Cap TCP send buffer on WAN relay to prevent multi-megabyte kernel bufferbloat!
			_ = tc.SetWriteBuffer(64 * 1024)
		}
	}

	sessCtx, sessCancel := context.WithCancel(h.ctx)
	defer sessCancel()

	go func() {
		<-sessCtx.Done()
		_ = conn.Close()
	}()

	// 1. Cleartext Client HELLO (0x01) — extended read deadline during Pre-Punch Standby (0 CPU/capture until HELLO!)
	if helloTimeout <= 0 {
		helloTimeout = 15 * time.Second
	}
	_ = conn.SetReadDeadline(time.Now().Add(helloTimeout))
	helloFrame, err := pds1.ReadFrame(conn)
	if err != nil {
		return
	}
	// Restore tight 15s handshake deadline for remaining HELLO/AUTH exchange.
	_ = conn.SetDeadline(time.Now().Add(15 * time.Second))
	if helloFrame.Type != pds1.FrameHello {
		h.logger.Printf("expected HELLO(0x01), got %s", pds1.FrameTypeName(helloFrame.Type))
		return
	}
	var clientHello pds1.ClientHello
	if err := pds1.DecodeJSONPayload(helloFrame, &clientHello); err != nil {
		h.logger.Printf("invalid client HELLO json: %v", err)
		return
	}
	if clientHello.Version != 1 {
		h.logger.Printf("unsupported protocol version: %d", clientHello.Version)
		return
	}
	clientPub, clientPubRaw, err := pds1.DecodePublicKeyBase64(clientHello.ClientPub)
	if err != nil {
		h.logger.Printf("invalid client X25519 pubkey: %v", err)
		return
	}

	// 2. Host ephemeral X25519 keypair + random 32-byte challenge -> Host HELLO (0x01)
	hostPriv, err := pds1.GenerateX25519Key()
	if err != nil {
		return
	}
	hostPubRaw := hostPriv.PublicKey().Bytes()
	challenge, err := pds1.GenerateChallengeHex()
	if err != nil {
		return
	}

	hostHello := pds1.HostHello{
		Version:    1,
		HostPub:    pds1.EncodePublicKeyBase64(hostPriv.PublicKey()),
		HostName:   h.cfg.HostName,
		DeviceCode: h.cfg.DeviceCode,
		Challenge:  challenge,
		Monitors:   h.cfg.Monitors,
	}
	if err := pds1.WriteJSONFrame(conn, pds1.FrameHello, 0, pds1.MonotonicMicros(), hostHello); err != nil {
		return
	}

	// 3. Derive directional AES-256-GCM keys & activate E2EE
	keys, err := pds1.DeriveSessionKeys(hostPriv, clientPub, clientPubRaw, hostPubRaw, challenge)
	if err != nil {
		h.logger.Printf("key derivation failed: %v", err)
		return
	}
	cipherSess, err := pds1.NewCipherSession(pds1.RoleHost, keys)
	if err != nil {
		return
	}
	secConn := pds1.NewSecureConn(conn, cipherSess)

	// 4. Encrypted AUTH (0x02) from Client
	authFrame, err := secConn.ReadEncrypted()
	if err != nil {
		h.logger.Printf("failed to read encrypted AUTH: %v", err)
		return
	}
	if authFrame.Type != pds1.FrameAuth {
		h.logger.Printf("expected encrypted AUTH(0x02), got %s", pds1.FrameTypeName(authFrame.Type))
		return
	}
	var authReq pds1.AuthRequest
	if err := pds1.DecodeJSONPayload(authFrame, &authReq); err != nil {
		return
	}

	if authReq.Mode != "password" || !pds1.VerifyAuthProof(h.cfg.Password, challenge, h.cfg.DeviceCode, authReq.Proof) {
		_ = secConn.WriteEncryptedJSON(pds1.FrameAuth, 0, pds1.MonotonicMicros(), pds1.AuthResponse{
			OK:      false,
			Code:    "wrong_password",
			Message: "连接密码不正确",
		})
		return
	}

	_ = conn.SetDeadline(time.Time{})

	preset := pds1.LookupPreset(clientHello.InitialPreset)
	mon := h.cfg.Monitors[0]
	streamW, streamH := clampResolution(mon.W, mon.H, preset.MaxLongEdge)
	targetFPS := preset.FPS
	if h.cfg.Synthetic && h.cfg.SyntheticFPS > 0 {
		targetFPS = h.cfg.SyntheticFPS
	}

	if err := secConn.WriteEncryptedJSON(pds1.FrameAuth, 0, pds1.MonotonicMicros(), pds1.AuthResponse{
		OK:     true,
		Route:  route,
		Width:  streamW,
		Height: streamH,
		FPS:    targetFPS,
	}); err != nil {
		return
	}

	_ = secConn.WriteEncryptedJSON(pds1.FrameControlEvent, 0, pds1.MonotonicMicros(), pds1.ControlEvent{
		Ev:       "route_info",
		Route:    route,
		Endpoint: conn.RemoteAddr().String(),
	})

	encoderTag := "sw-h264"
	if !h.cfg.Synthetic && h.cfg.CapExe != "" {
		encoderTag = "hw-h264"
	}
	_ = secConn.WriteEncryptedJSON(pds1.FrameControlEvent, 0, pds1.MonotonicMicros(), pds1.ControlEvent{
		Ev:      "video_meta",
		W:       streamW,
		H:       streamH,
		Monitor: mon.Index,
		Encoder: encoderTag,
		Preset:  preset.ID,
	})

	stats := &streamStats{}
	stats.fpsX10.Store(uint32(targetFPS * 10))
	stats.bitrateKbps.Store(uint32(preset.BitrateKbps))

	if h.cfg.Synthetic || strings.TrimSpace(h.cfg.CapExe) == "" {
		h.runSyntheticSession(sessCtx, sessCancel, secConn, clientHello, preset, stats)
	} else {
		h.runCapturePipeSession(sessCtx, sessCancel, secConn, route, clientHello, preset, stats)
	}
}

func unwrapTCPConn(c net.Conn) *net.TCPConn {
	switch v := c.(type) {
	case *net.TCPConn:
		return v
	case *prefetchedConn:
		return unwrapTCPConn(v.Conn)
	default:
		return nil
	}
}

type streamStats struct {
	fpsX10      atomic.Uint32
	bitrateKbps atomic.Uint32
	framesWin   atomic.Uint64
	bytesWin    atomic.Uint64
}

func (st *streamStats) recordVideo(payloadBytes int) {
	st.framesWin.Add(1)
	st.bytesWin.Add(uint64(payloadBytes))
}

func (st *streamStats) runStatsSampler(ctx context.Context) {
	ticker := time.NewTicker(500 * time.Millisecond)
	defer ticker.Stop()
	last := time.Now()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-ticker.C:
			dt := now.Sub(last).Seconds()
			last = now
			if dt <= 0 {
				continue
			}
			frames := st.framesWin.Swap(0)
			bytes := st.bytesWin.Swap(0)
			if frames > 0 {
				st.fpsX10.Store(uint32((float64(frames) / dt) * 10.0))
				st.bitrateKbps.Store(uint32((float64(bytes) * 8.0 / dt) / 1000.0))
			}
		}
	}
}

func clampResolution(w, h, maxLongEdge int) (int, int) {
	if w <= 0 || h <= 0 {
		w, h = 1920, 1080
	}
	if maxLongEdge <= 0 {
		return alignEven(w), alignEven(h)
	}
	longEdge := w
	if h > longEdge {
		longEdge = h
	}
	if longEdge <= maxLongEdge {
		return alignEven(w), alignEven(h)
	}
	scale := float64(maxLongEdge) / float64(longEdge)
	return alignEven(int(float64(w) * scale)), alignEven(int(float64(h) * scale))
}

func alignEven(v int) int {
	if v < 16 {
		return 16
	}
	return v &^ 1
}

func (h *Host) runSyntheticSession(
	ctx context.Context,
	cancel context.CancelFunc,
	secConn *pds1.SecureConn,
	clientHello pds1.ClientHello,
	initialPreset pds1.QualityPreset,
	stats *streamStats,
) {
	go stats.runStatsSampler(ctx)

	var (
		stateMu      sync.Mutex
		activePreset = initialPreset
		activeMonIdx = 0
		audioMuted   = !clientHello.WantAudio || !h.cfg.SyntheticAudio
	)
	idrCh := make(chan struct{}, 4)
	presetCh := make(chan pds1.QualityPreset, 4)

	mon0 := h.cfg.Monitors[0]
	w0, h0 := clampResolution(mon0.W, mon0.H, initialPreset.MaxLongEdge)
	gen := NewSyntheticH264Generator(w0, h0, 30)

	var mediaWG sync.WaitGroup
	mediaWG.Add(1)
	go func() {
		defer mediaWG.Done()
		fps := initialPreset.FPS
		if h.cfg.SyntheticFPS > 0 {
			fps = h.cfg.SyntheticFPS
		}
		if fps <= 0 {
			fps = 30
		}
		ticker := time.NewTicker(time.Second / time.Duration(fps))
		defer ticker.Stop()

		sendVideo := func(forceIDR bool) bool {
			nal, isKey := gen.NextFrame(forceIDR)
			var flags uint8
			if isKey {
				flags = pds1.FlagVideoKeyframe
			}
			f := pds1.Frame{
				Type:        pds1.FrameVideoH264,
				Flags:       flags,
				TimestampUs: pds1.MonotonicMicros(),
				Payload:     nal,
			}
			if err := secConn.WriteEncrypted(f); err != nil {
				cancel()
				return false
			}
			stats.recordVideo(len(nal))
			return true
		}

		if !sendVideo(true) {
			return
		}

		for {
			select {
			case <-ctx.Done():
				return
			case newPreset := <-presetCh:
				stateMu.Lock()
				mon := h.cfg.Monitors[activeMonIdx]
				stateMu.Unlock()
				nw, nh := clampResolution(mon.W, mon.H, newPreset.MaxLongEdge)
				gen.Resize(nw, nh)
				newFPS := newPreset.FPS
				if h.cfg.SyntheticFPS > 0 {
					newFPS = h.cfg.SyntheticFPS
				}
				if newFPS > 0 {
					ticker.Reset(time.Second / time.Duration(newFPS))
				}
				if !sendVideo(true) {
					return
				}
			case <-idrCh:
				if !sendVideo(true) {
					return
				}
			case <-ticker.C:
				if !sendVideo(false) {
					return
				}
			}
		}
	}()

	if clientHello.WantAudio && h.cfg.SyntheticAudio {
		mediaWG.Add(1)
		go func() {
			defer mediaWG.Done()
			audioGen := NewSyntheticAudioGenerator()
			ticker := time.NewTicker(20 * time.Millisecond)
			defer ticker.Stop()
			for {
				select {
				case <-ctx.Done():
					return
				case <-ticker.C:
					stateMu.Lock()
					muted := audioMuted
					stateMu.Unlock()
					if muted {
						continue
					}
					payload, err := audioGen.NextBlock()
					if err != nil {
						continue
					}
					err = secConn.WriteEncrypted(pds1.Frame{
						Type:        pds1.FrameAudioADPCM,
						Flags:       0,
						TimestampUs: pds1.MonotonicMicros(),
						Payload:     payload,
					})
					if err != nil {
						cancel()
						return
					}
				}
			}
		}()
	}

	for {
		f, err := secConn.ReadEncrypted()
		if err != nil {
			cancel()
			break
		}
		switch f.Type {
		case pds1.FramePing:
			if sendTs, err := pds1.DecodePingPayload(f.Payload); err == nil {
				pong := pds1.Frame{
					Type:        pds1.FramePong,
					TimestampUs: pds1.MonotonicMicros(),
					Payload:     pds1.EncodePongPayload(sendTs, stats.fpsX10.Load(), stats.bitrateKbps.Load()),
				}
				if err := secConn.WriteEncrypted(pong); err != nil {
					cancel()
				}
			}
		case pds1.FrameInputEvent:
		case pds1.FrameControlCmd:
			var cmd pds1.ControlCmd
			if err := pds1.DecodeJSONPayload(f, &cmd); err != nil {
				continue
			}
			switch cmd.Cmd {
			case "set_quality":
				p := pds1.LookupPreset(cmd.Preset)
				stateMu.Lock()
				activePreset = p
				mon := h.cfg.Monitors[activeMonIdx]
				stateMu.Unlock()
				nw, nh := clampResolution(mon.W, mon.H, p.MaxLongEdge)
				select {
				case presetCh <- p:
				default:
				}
				_ = secConn.WriteEncryptedJSON(pds1.FrameControlEvent, 0, pds1.MonotonicMicros(), pds1.ControlEvent{
					Ev:      "video_meta",
					W:       nw,
					H:       nh,
					Monitor: mon.Index,
					Encoder: "sw-h264",
					Preset:  p.ID,
				})
			case "request_idr":
				select {
				case idrCh <- struct{}{}:
				default:
				}
			case "list_monitors":
				_ = secConn.WriteEncryptedJSON(pds1.FrameControlEvent, 0, pds1.MonotonicMicros(), pds1.ControlEvent{
					Ev:   "monitors",
					List: h.cfg.Monitors,
				})
			case "select_monitor":
				if cmd.Index != nil && *cmd.Index >= 0 && *cmd.Index < len(h.cfg.Monitors) {
					stateMu.Lock()
					activeMonIdx = *cmd.Index
					p := activePreset
					mon := h.cfg.Monitors[activeMonIdx]
					stateMu.Unlock()
					nw, nh := clampResolution(mon.W, mon.H, p.MaxLongEdge)
					select {
					case presetCh <- p:
					default:
					}
					_ = secConn.WriteEncryptedJSON(pds1.FrameControlEvent, 0, pds1.MonotonicMicros(), pds1.ControlEvent{
						Ev:      "video_meta",
						W:       nw,
						H:       nh,
						Monitor: mon.Index,
						Encoder: "sw-h264",
						Preset:  p.ID,
					})
				}
			case "audio_mute":
				if cmd.Muted != nil {
					stateMu.Lock()
					audioMuted = *cmd.Muted
					stateMu.Unlock()
				}
			case "clipboard_set":
				h.mu.Lock()
				h.clipboardText = cmd.Text
				h.mu.Unlock()
			case "clipboard_get":
				h.mu.RLock()
				txt := h.clipboardText
				h.mu.RUnlock()
				_ = secConn.WriteEncryptedJSON(pds1.FrameControlEvent, 0, pds1.MonotonicMicros(), pds1.ControlEvent{
					Ev:   "clipboard_data",
					Text: txt,
				})
			}
		}
	}
	mediaWG.Wait()
}

func (h *Host) runCapturePipeSession(
	ctx context.Context,
	cancel context.CancelFunc,
	secConn *pds1.SecureConn,
	route string,
	clientHello pds1.ClientHello,
	initialPreset pds1.QualityPreset,
	stats *streamStats,
) {
	go stats.runStatsSampler(ctx)

	// Pass --preset directly so Frame 0 immediately starts in ultra_smooth on WAN relay (zero 1080p burst!).
	capArgs := []string{"--pipe", "--preset", initialPreset.ID}
	if !clientHello.WantAudio {
		capArgs = append(capArgs, "--no-audio")
	}
	cmd := exec.CommandContext(ctx, h.cfg.CapExe, capArgs...)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		h.logger.Printf("cap stdin pipe error: %v", err)
		return
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		h.logger.Printf("cap stdout pipe error: %v", err)
		return
	}
	cmd.Stderr = os.Stderr

	if err := cmd.Start(); err != nil {
		h.logger.Printf("failed to start capture helper %s: %v", h.cfg.CapExe, err)
		_ = secConn.WriteEncryptedJSON(pds1.FrameControlEvent, 0, pds1.MonotonicMicros(), pds1.ControlEvent{
			Ev:      "error",
			Code:    "capture_start_failed",
			Message: err.Error(),
		})
		return
	}
	defer func() {
		_ = stdin.Close()
		_ = cmd.Wait()
	}()

	var stdinMu sync.Mutex
	writePipe := func(f pds1.Frame) error {
		stdinMu.Lock()
		defer stdinMu.Unlock()
		return pds1.WriteFrame(stdin, f)
	}

	isWan := route == "relay" || route == "relay_udp" || route == "p2p_udp" || route == "p2p_v6"
	isRelay := route == "relay" || route == "relay_udp"
	videoCap := 8
	if isWan {
		videoCap = 2
	}

	// 3-lane outbound scheduler:
	//   1. prioCh  (cap 64): PONG & CONTROL_EVENT always preempt media
	//   2. videoCh (cap 2 on WAN / 8 on LAN): stale non-keyframes dropped cleanly + IDR recovery
	//   3. audioCh (cap 4): non-blocking drop-oldest so audio never stalls video or control
	prioCh := make(chan pds1.Frame, 64)
	videoCh := make(chan pds1.Frame, videoCap)
	audioCh := make(chan pds1.Frame, 4)

	enqueuePrio := func(f pds1.Frame) {
		select {
		case prioCh <- f:
		case <-ctx.Done():
		default:
			select {
			case <-prioCh:
			default:
			}
			select {
			case prioCh <- f:
			default:
			}
		}
	}

	var (
		congMu          sync.Mutex
		presetMaxKbps   = initialPreset.BitrateKbps
		currentKbps     = initialPreset.BitrateKbps
		lastStepChange  = time.Now()
		lastSmoothSince = time.Now()
		writeEmaMs      = 10.0
		droppedRecent   atomic.Int64
	)

	applyLiveBitrate := func(targetKbps int) {
		if targetKbps < 240 {
			targetKbps = 240
		}
		if f, err := pds1.NewJSONFrame(pds1.FrameControlCmd, 0, pds1.MonotonicMicros(), pds1.ControlCmd{
			Cmd:         "set_bitrate",
			BitrateKbps: targetKbps,
		}); err == nil {
			_ = writePipe(f)
		}
	}

	var pipeWG sync.WaitGroup

	// Single encrypted outbound writer goroutine with priority lane + WAN relay EMA congestion control.
	pipeWG.Add(1)
	go func() {
		defer pipeWG.Done()
		sendFrame := func(f pds1.Frame) bool {
			t0 := time.Now()
			if err := secConn.WriteEncrypted(f); err != nil {
				cancel()
				return false
			}
			if f.Type == pds1.FrameVideoH264 {
				stats.recordVideo(len(f.Payload))
				if isRelay {
					dtMs := float64(time.Since(t0).Microseconds()) / 1000.0
					congMu.Lock()
					writeEmaMs = writeEmaMs*0.75 + dtMs*0.25
					now := time.Now()
					drops := droppedRecent.Swap(0)
					if (writeEmaMs > 100.0 || drops > 0) && now.Sub(lastStepChange) >= 1500*time.Millisecond {
						nextKbps := currentKbps
						if currentKbps > 380 {
							nextKbps = 380
						} else if currentKbps > 240 {
							nextKbps = 240
						}
						if nextKbps != currentKbps {
							currentKbps = nextKbps
							lastStepChange = now
							lastSmoothSince = now
							applyLiveBitrate(currentKbps)
						}
					} else if writeEmaMs < 25.0 && drops == 0 {
						if now.Sub(lastSmoothSince) >= 4*time.Second && currentKbps < presetMaxKbps {
							nextKbps := currentKbps + 160
							if nextKbps > presetMaxKbps {
								nextKbps = presetMaxKbps
							}
							currentKbps = nextKbps
							lastStepChange = now
							lastSmoothSince = now
							applyLiveBitrate(currentKbps)
						}
					} else if writeEmaMs >= 35.0 {
						lastSmoothSince = now
					}
					congMu.Unlock()
				}
			}
			return true
		}

		for {
			// Always drain high-priority control/PONG frames first.
			select {
			case <-ctx.Done():
				return
			case f := <-prioCh:
				if !sendFrame(f) {
					return
				}
				continue
			default:
			}

			select {
			case <-ctx.Done():
				return
			case f := <-prioCh:
				if !sendFrame(f) {
					return
				}
			case f := <-videoCh:
				if !sendFrame(f) {
					return
				}
			case f := <-audioCh:
				if !sendFrame(f) {
					return
				}
			}
		}
	}()

	// Capture stdout -> 3-lane scheduler (with WAN stale-frame drop + throttled IDR recovery).
	pipeWG.Add(1)
	go func() {
		defer pipeWG.Done()
		br := bufio.NewReaderSize(stdout, 256*1024)
		droppingUntilIDR := false
		var lastIDRReq time.Time

		requestIDRThrottled := func() {
			now := time.Now()
			if now.Sub(lastIDRReq) < 800*time.Millisecond {
				return
			}
			lastIDRReq = now
			if f, err := pds1.NewJSONFrame(pds1.FrameControlCmd, 0, pds1.MonotonicMicros(), pds1.ControlCmd{
				Cmd: "request_idr",
			}); err == nil {
				_ = writePipe(f)
			}
		}

		for {
			f, err := pds1.ReadFrame(br)
			if err != nil {
				cancel()
				return
			}
			switch f.Type {
			case pds1.FrameControlEvent, pds1.FramePong:
				enqueuePrio(f)
			case pds1.FrameAudioADPCM:
				select {
				case audioCh <- f:
				default:
					// Drop oldest audio packet so audio never stalls video/control.
					select {
					case <-audioCh:
					default:
					}
					select {
					case audioCh <- f:
					default:
					}
				}
			case pds1.FrameVideoH264:
				isKey := (f.Flags & pds1.FlagVideoKeyframe) != 0
				if droppingUntilIDR {
					if !isKey {
						droppedRecent.Add(1)
						continue
					}
					droppingUntilIDR = false
				}
				if isWan {
					select {
					case videoCh <- f:
					default:
						// Queue full on WAN: evict stale queued frame.
						evictedKey := false
						select {
						case old := <-videoCh:
							evictedKey = (old.Flags & pds1.FlagVideoKeyframe) != 0
						default:
						}
						droppedRecent.Add(1)
						if isKey {
							// Keep this fresh IDR keyframe!
							select {
							case videoCh <- f:
							default:
							}
						} else {
							// Dropping a P-frame breaks decoder reference chain -> wait cleanly for next IDR!
							droppingUntilIDR = true
							_ = evictedKey
							requestIDRThrottled()
						}
					}
				} else {
					select {
					case videoCh <- f:
					case <-ctx.Done():
						return
					}
				}
			default:
				enqueuePrio(f)
			}
		}
	}()

	// Encrypted client stream -> Capture stdin (plus local priority PONG).
	for {
		f, err := secConn.ReadEncrypted()
		if err != nil {
			cancel()
			break
		}
		switch f.Type {
		case pds1.FramePing:
			if sendTs, err := pds1.DecodePingPayload(f.Payload); err == nil {
				pong := pds1.Frame{
					Type:        pds1.FramePong,
					TimestampUs: pds1.MonotonicMicros(),
					Payload:     pds1.EncodePongPayload(sendTs, stats.fpsX10.Load(), stats.bitrateKbps.Load()),
				}
				enqueuePrio(pong)
			}
		case pds1.FrameControlCmd:
			var cmd pds1.ControlCmd
			if pds1.DecodeJSONPayload(f, &cmd) == nil && cmd.Cmd == "set_quality" {
				p := pds1.LookupPreset(cmd.Preset)
				congMu.Lock()
				presetMaxKbps = p.BitrateKbps
				currentKbps = p.BitrateKbps
				lastStepChange = time.Now()
				lastSmoothSince = time.Now()
				congMu.Unlock()
			}
			if err := writePipe(f); err != nil {
				cancel()
			}
		case pds1.FrameInputEvent:
			if err := writePipe(f); err != nil {
				cancel()
			}
		}
	}
	pipeWG.Wait()
}
