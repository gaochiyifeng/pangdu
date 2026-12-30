// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the Apache License, Version 2.0.
// PangduStream v1 Client Engine: direct LAN/Mesh dial, multi-STUN + simultaneous UDP P2P hole-punching,
// signaling-assisted blind E2EE relay fallback, X25519 + HKDF-SHA256 + AES-256-GCM + password AUTH.

package stream

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"time"

	"pangdu.local/stream/pkg/netutil"
	"pangdu.local/stream/pkg/pds1"
)

// ClientConfig configures a PangduStream client connection attempt.
type ClientConfig struct {
	DirectAddr       string        // Optional direct host TCP address (e.g. "127.0.0.1:21128"); if ServerAddr is also set, tried first then falls back
	ServerAddr       string        // Primary signaling server TCP address (e.g. "127.0.0.1:21126")
	ExtraServerAddrs []string      // Optional additional signaling servers for failover when host is registered on another node
	RelayAddr        string        // Optional explicit relay TCP address override for primary ServerAddr
	AuthToken        string        // Optional static pdt1 relay auth ticket
	AuthTokenFile    string        // Optional file containing pdt1 relay auth ticket (hot-read on dial)
	DeviceCode       string        // Target device code (used with ServerAddr)
	Password         string        // Access password
	ClientName       string        // Reported in Client HELLO
	WantAudio        bool          // Request AUDIO_ADPCM stream
	InitialPreset    string        // Optional preset override; empty => "ultra_smooth" relay, "eco" p2p_udp, "balanced" lan/mesh
	ForceRelay       bool          // Skip direct LAN/Mesh/UDP-P2P attempts and force blind E2EE relay
	SkipLanProbe     bool          // Skip signaling-discovered LAN/Mesh TCP attempts (useful to test UDP P2P directly)
	Timeout          time.Duration // Connection + handshake timeout (default 10s)
}

func resolveClientAuthToken(cfg ClientConfig) string {
	if path := strings.TrimSpace(cfg.AuthTokenFile); path != "" {
		if raw, err := os.ReadFile(path); err == nil {
			if tok := strings.TrimSpace(string(raw)); tok != "" {
				return tok
			}
		}
	}
	if tok := strings.TrimSpace(cfg.AuthToken); tok != "" {
		return tok
	}
	return strings.TrimSpace(os.Getenv("PANGDU_RELAY_TICKET"))
}

func clientSignalServers(cfg ClientConfig) []string {
	seen := make(map[string]struct{}, 1+len(cfg.ExtraServerAddrs))
	out := make([]string, 0, 1+len(cfg.ExtraServerAddrs))
	add := func(raw string) {
		s := strings.TrimSpace(raw)
		if s == "" {
			return
		}
		if _, ok := seen[s]; ok {
			return
		}
		seen[s] = struct{}{}
		out = append(out, s)
	}
	add(cfg.ServerAddr)
	for _, extra := range cfg.ExtraServerAddrs {
		add(extra)
	}
	return out
}

// ClientSession represents an authenticated, E2EE-protected PDS1 client session.
type ClientSession struct {
	Conn      *pds1.SecureConn
	RawConn   net.Conn
	Route     string
	Endpoint  string
	HostHello pds1.HostHello
	AuthResp  pds1.AuthResponse
}

// Close closes the underlying session connection.
func (cs *ClientSession) Close() error {
	if cs.Conn != nil {
		return cs.Conn.Close()
	}
	if cs.RawConn != nil {
		return cs.RawConn.Close()
	}
	return nil
}

// SendPing transmits an encrypted PING (0x30) with the current monotonic microsecond timestamp.
func (cs *ClientSession) SendPing() (uint64, error) {
	ts := pds1.MonotonicMicros()
	err := cs.Conn.WriteEncrypted(pds1.Frame{
		Type:        pds1.FramePing,
		TimestampUs: ts,
		Payload:     pds1.EncodePingPayload(ts),
	})
	return ts, err
}

// SendControlCmd transmits an encrypted CONTROL_CMD (0x21).
func (cs *ClientSession) SendControlCmd(cmd pds1.ControlCmd) error {
	return cs.Conn.WriteEncryptedJSON(pds1.FrameControlCmd, 0, pds1.MonotonicMicros(), cmd)
}

// SendInputEvent transmits an encrypted INPUT_EVENT (0x20).
func (cs *ClientSession) SendInputEvent(ev pds1.InputEvent) error {
	return cs.Conn.WriteEncryptedJSON(pds1.FrameInputEvent, 0, pds1.MonotonicMicros(), ev)
}

// DialClient connects to a PangduStream Host either directly or via pangdu-stream-server,
// performs full X25519 + HKDF-SHA256 + AES-256-GCM + password AUTH, and returns the active ClientSession.
func DialClient(ctx context.Context, cfg ClientConfig) (*ClientSession, error) {
	if cfg.Timeout <= 0 {
		cfg.Timeout = 10 * time.Second
	}
	if cfg.ClientName == "" {
		cfg.ClientName = "PangduStream-Client"
	}

	var (
		conn      net.Conn
		routeHint string
		endpoint  string
		err       error
	)

	directAddr := strings.TrimSpace(cfg.DirectAddr)
	sigServers := clientSignalServers(cfg)

	if directAddr != "" && !cfg.ForceRelay {
		directTimeout := cfg.Timeout
		if len(sigServers) > 0 && directTimeout > 1500*time.Millisecond {
			directTimeout = 1500 * time.Millisecond
		}
		conn, err = netutil.DialTCPPhysical(ctx, directAddr, directTimeout)
		if err == nil {
			endpoint = directAddr
			routeHint = netutil.ClassifyRoute(conn.RemoteAddr())
		} else if len(sigServers) == 0 {
			return nil, fmt.Errorf("direct dial %s: %w", directAddr, err)
		}
	}

	if conn == nil {
		if len(sigServers) > 0 {
			conn, routeHint, endpoint, err = dialViaSignaling(ctx, cfg, sigServers)
			if err != nil {
				return nil, err
			}
		} else {
			return nil, errors.New("stream: either DirectAddr or ServerAddr must be specified")
		}
	}

	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}

	// Auto-select initial preset: "ultra_smooth" relay/relay_udp, "eco" UDP P2P, "balanced" LAN/Mesh/IPv6.
	preset := strings.TrimSpace(cfg.InitialPreset)
	if preset == "" {
		switch routeHint {
		case "relay", "relay_udp":
			preset = "ultra_smooth"
		case "p2p_udp":
			preset = "eco"
		default:
			preset = "balanced"
		}
	}

	sess, err := performClientHandshake(conn, cfg, preset, routeHint, endpoint)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	return sess, nil
}

func dialViaSignaling(ctx context.Context, cfg ClientConfig, servers []string) (net.Conn, string, string, error) {
	if strings.TrimSpace(cfg.DeviceCode) == "" {
		return nil, "", "", errors.New("stream: DeviceCode is required when dialing via ServerAddr")
	}
	var lastErr error
	primaryServer := strings.TrimSpace(cfg.ServerAddr)
	for i, srv := range servers {
		relayOverride := ""
		if srv == primaryServer {
			relayOverride = cfg.RelayAddr
		}
		subCfg := cfg
		subCfg.ServerAddr = srv
		subCfg.RelayAddr = relayOverride
		if len(servers) > 1 && subCfg.Timeout > 6*time.Second && i < len(servers)-1 {
			subCfg.Timeout = 6 * time.Second
		}
		conn, route, ep, err := dialViaSingleSignaling(ctx, subCfg)
		if err == nil {
			return conn, route, ep, nil
		}
		lastErr = err
		if ctx.Err() != nil {
			return nil, "", "", ctx.Err()
		}
	}
	if lastErr != nil {
		return nil, "", "", lastErr
	}
	return nil, "", "", errors.New("stream: no signaling servers available")
}

func dialViaSingleSignaling(ctx context.Context, cfg ClientConfig) (net.Conn, string, string, error) {
	var (
		udpConn       *net.UDPConn
		clientPubUDPs []string
		transferUDP   bool
	)
	if !cfg.ForceRelay {
		servers := netutil.BuildSTUNServerList(cfg.ServerAddr, "")
		if len(servers) > 0 {
			if u, err := netutil.ListenUDPForTarget(servers[0]); err == nil {
				udpConn = u
				clientPubUDPs = netutil.ProbeSTUNMulti(udpConn, servers, 650*time.Millisecond)
			}
		}
	}
	defer func() {
		if udpConn != nil && !transferUDP {
			_ = udpConn.Close()
		}
	}()

	sigConn, err := netutil.DialTCPPhysical(ctx, cfg.ServerAddr, cfg.Timeout)
	if err != nil {
		return nil, "", "", fmt.Errorf("signaling dial %s: %w", cfg.ServerAddr, err)
	}
	defer sigConn.Close()

	_ = sigConn.SetDeadline(time.Now().Add(cfg.Timeout))
	primaryClientPub := ""
	if len(clientPubUDPs) > 0 {
		primaryClientPub = clientPubUDPs[0]
	}
	req := pds1.SignalMessage{
		Type:              "dial_peer",
		AuthToken:         resolveClientAuthToken(cfg),
		DeviceCode:        cfg.DeviceCode,
		ClientName:        cfg.ClientName,
		ClientPubUDPAddr:  primaryClientPub,
		ClientPubUDPAddrs: clientPubUDPs,
		PreferRelay:       cfg.ForceRelay,
	}
	b, err := json.Marshal(req)
	if err != nil {
		return nil, "", "", err
	}
	if _, err := sigConn.Write(append(b, '\n')); err != nil {
		return nil, "", "", fmt.Errorf("signaling write dial_peer: %w", err)
	}

	br := bufio.NewReader(sigConn)
	line, err := br.ReadString('\n')
	if err != nil {
		return nil, "", "", fmt.Errorf("signaling read dial_resp: %w", err)
	}
	var resp pds1.SignalMessage
	if err := json.Unmarshal([]byte(strings.TrimSpace(line)), &resp); err != nil {
		return nil, "", "", fmt.Errorf("invalid dial_resp json: %w", err)
	}
	if !resp.OK {
		return nil, "", "", fmt.Errorf("signaling dial_peer failed (%s): %s", resp.Code, resp.Message)
	}

	// Route priority (unless ForceRelay):
	// 1. Same-LAN IPv4 TCP -> 2. Tailscale Mesh TCP -> 2.5. Global Unicast IPv6 TCP ->
	// 3. Direct UDP P2P Hole Punch -> 4. Stateless PDUR UDP Blind Relay (with P2P hot-upgrade) -> 5. TCP Blind Relay.
	var hostCandAddrs []*net.UDPAddr
	if !cfg.ForceRelay {
		if !cfg.SkipLanProbe {
			port := resp.ListenPort
			if port <= 0 {
				port = 21128
			}
			for _, lanIP := range resp.LanIPs {
				target := net.JoinHostPort(lanIP, strconv.Itoa(port))
				if c, err := netutil.DialTCPPhysical(ctx, target, 1200*time.Millisecond); err == nil {
					return c, "lan", target, nil
				}
			}
			if strings.TrimSpace(resp.MeshIP) != "" {
				target := net.JoinHostPort(resp.MeshIP, strconv.Itoa(port))
				if c, err := netutil.DialTCPPhysical(ctx, target, 1500*time.Millisecond); err == nil {
					return c, "mesh", target, nil
				}
			}
			// Tier 2.5: Global Unicast IPv6 direct (zero NAT on home broadband / 5G cellular!)
			for _, ip6 := range resp.LanIPv6s {
				if c, err := netutil.DialTCPDirectIPv6(ctx, ip6, port, 1200*time.Millisecond); err == nil {
					return c, "p2p_v6", net.JoinHostPort(ip6, strconv.Itoa(port)), nil
				}
			}
		}

		// Tier 3: Direct UDP P2P Hole-Punch
		hostCands := pds1.MergeUniqueAddrs(resp.HostPubUDPAddr, resp.HostPubUDPAddrs)
		hostCandAddrs = parseUDPAddrList(hostCands)
		if udpConn != nil && resp.SessionID != "" {
			extraCh := make(chan []*net.UDPAddr, 8)
			punchCtx, punchCancel := context.WithTimeout(ctx, 2200*time.Millisecond)
			go func() {
				defer close(extraCh)
				_ = sigConn.SetReadDeadline(time.Now().Add(2400 * time.Millisecond))
				for punchCtx.Err() == nil {
					nextLine, rerr := br.ReadString('\n')
					if rerr != nil {
						return
					}
					var pm pds1.SignalMessage
					if json.Unmarshal([]byte(strings.TrimSpace(nextLine)), &pm) == nil && pm.Type == "punch_info" {
						more := parseUDPAddrList(pds1.MergeUniqueAddrs(pm.PubUDPAddr, pm.PubUDPAddrs))
						if len(more) > 0 {
							select {
							case extraCh <- more:
							default:
							}
						}
					}
				}
			}()

			peer, punchErr := netutil.PunchUDP(punchCtx, netutil.PunchConfig{
				LocalConn:    udpConn,
				PeerAddrs:    hostCandAddrs,
				ExtraPeers:   extraCh,
				SessionToken: resp.SessionID,
				Timeout:      2200 * time.Millisecond,
				Interval:     60 * time.Millisecond,
				SprayRange:   netutil.DefaultPunchSprayRange,
			})
			punchCancel()
			if punchErr == nil && peer != nil {
				if p2pConn, uerr := netutil.NewPds1UdpConn(udpConn, peer); uerr == nil {
					transferUDP = true
					return p2pConn, "p2p_udp", peer.String(), nil
				}
			}
		}
	}

	if resp.RelayToken == "" {
		return nil, "", "", errors.New("signaling response did not provide a relayToken")
	}

	// Tier 4: Stateless PDUR UDP Blind Relay (:21129) with XOR-FEC + background P2P hot-upgrade!
	if resp.UdpRelayPort > 0 {
		udpRelayTarget := pds1.ResolveUdpRelayAddr(cfg.RelayAddr, cfg.ServerAddr, resp.RelayAddr, resp.UdpRelayPort)
		if rAddr, rerr := net.ResolveUDPAddr("udp4", udpRelayTarget); rerr == nil && rAddr != nil {
			relayUDP := udpConn
			if relayUDP == nil {
				relayUDP, _ = netutil.ListenUDPForTarget(udpRelayTarget)
			}
			if relayUDP != nil {
				var upgradeSess string
				var upgradePeers []*net.UDPAddr
				if !cfg.ForceRelay && resp.SessionID != "" && len(hostCandAddrs) > 0 {
					upgradeSess = resp.SessionID
					upgradePeers = hostCandAddrs
				}
				uConn, uerr := netutil.DialPDURRelay(
					ctx, relayUDP, rAddr, resp.RelayToken, netutil.PDURRoleClient,
					3500*time.Millisecond, upgradeSess, upgradePeers, nil,
				)
				if uerr == nil {
					if relayUDP == udpConn {
						transferUDP = true
					}
					return uConn, "relay_udp", udpRelayTarget, nil
				}
				if relayUDP != udpConn {
					_ = relayUDP.Close()
				}
			}
		}
	}

	// Tier 5: Last-resort TCP Blind E2EE Relay (:21127) when outbound UDP is firewalled.
	relayTarget := pds1.ResolveRelayAddr(cfg.RelayAddr, cfg.ServerAddr, resp.RelayAddr, resp.RelayPort)
	relayConn, err := netutil.DialTCPPhysical(ctx, relayTarget, cfg.Timeout)
	if err != nil {
		return nil, "", "", fmt.Errorf("relay dial %s: %w", relayTarget, err)
	}
	_ = relayConn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if _, err := relayConn.Write(pds1.FormatRelayHelloLine(resp.RelayToken)); err != nil {
		_ = relayConn.Close()
		return nil, "", "", fmt.Errorf("relay token write: %w", err)
	}
	_ = relayConn.SetWriteDeadline(time.Time{})
	return relayConn, "relay", relayTarget, nil
}

func performClientHandshake(conn net.Conn, cfg ClientConfig, preset, routeHint, endpoint string) (*ClientSession, error) {
	_ = conn.SetDeadline(time.Now().Add(cfg.Timeout))

	clientPriv, err := pds1.GenerateX25519Key()
	if err != nil {
		return nil, err
	}
	clientPubRaw := clientPriv.PublicKey().Bytes()

	// 1. Client -> Host cleartext HELLO (0x01)
	clientHello := pds1.ClientHello{
		Version:       1,
		ClientPub:     pds1.EncodePublicKeyBase64(clientPriv.PublicKey()),
		ClientName:    cfg.ClientName,
		WantAudio:     cfg.WantAudio,
		InitialPreset: preset,
	}
	if err := pds1.WriteJSONFrame(conn, pds1.FrameHello, 0, pds1.MonotonicMicros(), clientHello); err != nil {
		return nil, fmt.Errorf("write client HELLO: %w", err)
	}

	// 2. Host -> Client cleartext HELLO (0x01)
	hostHelloFrame, err := pds1.ReadFrame(conn)
	if err != nil {
		return nil, fmt.Errorf("read host HELLO: %w", err)
	}
	if hostHelloFrame.Type != pds1.FrameHello {
		return nil, fmt.Errorf("expected host HELLO(0x01), got %s", pds1.FrameTypeName(hostHelloFrame.Type))
	}
	var hostHello pds1.HostHello
	if err := pds1.DecodeJSONPayload(hostHelloFrame, &hostHello); err != nil {
		return nil, fmt.Errorf("decode host HELLO: %w", err)
	}
	if hostHello.Version != 1 {
		return nil, fmt.Errorf("unsupported host protocol version %d", hostHello.Version)
	}
	hostPub, hostPubRaw, err := pds1.DecodePublicKeyBase64(hostHello.HostPub)
	if err != nil {
		return nil, fmt.Errorf("decode host X25519 pubkey: %w", err)
	}

	// 3. Derive shared E2EE keys & activate CipherSession
	keys, err := pds1.DeriveSessionKeys(clientPriv, hostPub, clientPubRaw, hostPubRaw, hostHello.Challenge)
	if err != nil {
		return nil, fmt.Errorf("derive E2EE keys: %w", err)
	}
	cipherSess, err := pds1.NewCipherSession(pds1.RoleClient, keys)
	if err != nil {
		return nil, err
	}
	secConn := pds1.NewSecureConn(conn, cipherSess)

	// 4. Client -> Host encrypted AUTH (0x02)
	proof := pds1.ComputeAuthProof(cfg.Password, hostHello.Challenge, hostHello.DeviceCode)
	if err := secConn.WriteEncryptedJSON(pds1.FrameAuth, 0, pds1.MonotonicMicros(), pds1.AuthRequest{
		Mode:  "password",
		Proof: proof,
	}); err != nil {
		return nil, fmt.Errorf("write encrypted AUTH: %w", err)
	}

	// 5. Host -> Client encrypted AUTH response (0x02)
	authRespFrame, err := secConn.ReadEncrypted()
	if err != nil {
		return nil, fmt.Errorf("read encrypted AUTH response: %w", err)
	}
	if authRespFrame.Type != pds1.FrameAuth {
		return nil, fmt.Errorf("expected encrypted AUTH(0x02), got %s", pds1.FrameTypeName(authRespFrame.Type))
	}
	var authResp pds1.AuthResponse
	if err := pds1.DecodeJSONPayload(authRespFrame, &authResp); err != nil {
		return nil, fmt.Errorf("decode AUTH response: %w", err)
	}
	if !authResp.OK {
		return nil, fmt.Errorf("authentication rejected (%s): %s", authResp.Code, authResp.Message)
	}

	_ = conn.SetDeadline(time.Time{})

	finalRoute := authResp.Route
	if finalRoute == "" {
		finalRoute = routeHint
	}
	return &ClientSession{
		Conn:      secConn,
		RawConn:   conn,
		Route:     finalRoute,
		Endpoint:  endpoint,
		HostHello: hostHello,
		AuthResp:  authResp,
	}, nil
}
