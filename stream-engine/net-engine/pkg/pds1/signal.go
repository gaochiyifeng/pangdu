// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// JSON-line signaling & blind relay handshake schemas for pangdu-stream-server.

package pds1

import (
	"fmt"
	"net"
	"strconv"
	"strings"
)

// SignalMessage is the JSON-line message envelope on TCP :21126 signaling connections.
type SignalMessage struct {
	Type string `json:"type"`

	// Optional short-lived HMAC-SHA256 auth ticket issued by pangdu-portal (pdt1.<payload>.<sig>)
	AuthToken string `json:"authToken,omitempty"`

	// Host registration fields
	DeviceCode  string   `json:"deviceCode,omitempty"`
	HostName    string   `json:"hostName,omitempty"`
	LanIPs      []string `json:"lanIps,omitempty"`
	LanIPv6s    []string `json:"lanIpv6s,omitempty"`
	MeshIP      string   `json:"meshIp,omitempty"`
	ListenPort  int      `json:"listenPort,omitempty"`
	PubUDPAddr  string   `json:"pubUdpAddr,omitempty"`
	PubUDPAddrs []string `json:"pubUdpAddrs,omitempty"`
	ObservedIP  string   `json:"observedIp,omitempty"`

	// Dial / incoming session / UDP punch coordination fields
	SessionID         string   `json:"sessionId,omitempty"`
	ClientName        string   `json:"clientName,omitempty"`
	ClientPubUDPAddr  string   `json:"clientPubUdpAddr,omitempty"`
	ClientPubUDPAddrs []string `json:"clientPubUdpAddrs,omitempty"`
	HostPubUDPAddr    string   `json:"hostPubUdpAddr,omitempty"`
	HostPubUDPAddrs   []string `json:"hostPubUdpAddrs,omitempty"`
	LocalUDPAddr      string   `json:"localUdpAddr,omitempty"`
	Role              string   `json:"role,omitempty"`
	PreferRelay       bool     `json:"preferRelay,omitempty"`
	RelayToken        string   `json:"relayToken,omitempty"`
	RelayAddr         string   `json:"relayAddr,omitempty"`
	RelayPort         int      `json:"relayPort,omitempty"`
	UdpRelayPort      int      `json:"udpRelayPort,omitempty"`

	// Heartbeat & status fields
	TS      int64  `json:"ts,omitempty"`
	OK      bool   `json:"ok,omitempty"`
	Code    string `json:"code,omitempty"`
	Message string `json:"message,omitempty"`
}

// RelayHello is the single JSON line sent by each peer upon connecting to TCP :21127 blind relay.
type RelayHello struct {
	Token string `json:"token"`
}

// ResolveRelayAddr determines the concrete host:port to dial for the blind relay.
func ResolveRelayAddr(explicitRelay, signalAddr, serverRelayAddr string, serverRelayPort int) string {
	if s := strings.TrimSpace(explicitRelay); s != "" {
		return s
	}
	if s := strings.TrimSpace(serverRelayAddr); s != "" {
		if h, p, err := net.SplitHostPort(s); err == nil && h != "" && h != "0.0.0.0" && h != "::" && p != "" && p != "0" {
			return s
		}
	}
	host := "127.0.0.1"
	if h, _, err := net.SplitHostPort(strings.TrimSpace(signalAddr)); err == nil && h != "" {
		host = h
	}
	port := serverRelayPort
	if port <= 0 {
		port = 21127
	}
	return net.JoinHostPort(host, strconv.Itoa(port))
}

// ResolveUdpRelayAddr determines the concrete host:port for stateless PDUR UDP blind relay.
func ResolveUdpRelayAddr(explicitRelay, signalAddr, serverRelayAddr string, serverUdpRelayPort int) string {
	host := ""
	if s := strings.TrimSpace(explicitRelay); s != "" {
		if h, _, err := net.SplitHostPort(s); err == nil && h != "" && h != "0.0.0.0" && h != "::" {
			host = h
		}
	}
	if host == "" {
		if s := strings.TrimSpace(serverRelayAddr); s != "" {
			if h, _, err := net.SplitHostPort(s); err == nil && h != "" && h != "0.0.0.0" && h != "::" {
				host = h
			}
		}
	}
	if host == "" {
		if h, _, err := net.SplitHostPort(strings.TrimSpace(signalAddr)); err == nil && h != "" {
			host = h
		} else {
			host = "127.0.0.1"
		}
	}
	port := serverUdpRelayPort
	if port <= 0 {
		port = 21129
	}
	return net.JoinHostPort(host, strconv.Itoa(port))
}

// ResolveDefaultPort extracts the port from a host:port string, or returns fallback.
func ResolveDefaultPort(addr string, fallback int) int {
	_, p, err := net.SplitHostPort(addr)
	if err != nil {
		return fallback
	}
	v, err := strconv.Atoi(p)
	if err != nil || v <= 0 {
		return fallback
	}
	return v
}

// FormatRelayHelloLine builds the exact newline-terminated JSON line for the blind relay.
func FormatRelayHelloLine(token string) []byte {
	return []byte(fmt.Sprintf("{\"token\":%q}\n", token))
}

// MergeUniqueAddrs merges a primary address string with a list of address strings, preserving order and deduplicating.
func MergeUniqueAddrs(primary string, extras []string) []string {
	seen := make(map[string]struct{}, 1+len(extras))
	out := make([]string, 0, 1+len(extras))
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
	add(primary)
	for _, e := range extras {
		add(e)
	}
	return out
}
