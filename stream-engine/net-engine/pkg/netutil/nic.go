// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the Apache License, Version 2.0.
// Physical-NIC IPv4 enumeration (Clash/Mihomo/Wintun TUN immunity),
// RFC 6598 Tailscale/Headscale mesh detection, and NIC-bound UDP/TCP helpers.

package netutil

import (
	"context"
	"errors"
	"fmt"
	"net"
	"sort"
	"strings"
	"time"
)

var (
	// ErrNoPhysicalNIC indicates no active non-virtual physical IPv4 interface was found.
	ErrNoPhysicalNIC = errors.New("netutil: no active physical IPv4 interface found")

	// ErrNoMeshIP indicates no active RFC 6598 (100.64.0.0/10) Tailscale/Headscale IPv4 was found.
	ErrNoMeshIP = errors.New("netutil: no active 100.64.0.0/10 mesh IPv4 interface found")
)

// InterfaceIP describes a candidate network interface IPv4 binding.
type InterfaceIP struct {
	Name      string
	Flags     net.Flags
	IP        net.IP
	IsPrivate bool
	IsMesh    bool
	Priority  int
}

// IsClashFakeIP reports whether ip falls inside 198.18.0.0/15, used by Clash/Mihomo TUN fake-IP.
func IsClashFakeIP(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	return ip4[0] == 198 && (ip4[1] == 18 || ip4[1] == 19)
}

// IsMeshIPv4 reports whether ip falls inside RFC 6598 CGNAT / Tailscale / Headscale 100.64.0.0/10.
func IsMeshIPv4(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	return ip4[0] == 100 && ip4[1] >= 64 && ip4[1] <= 127
}

// IsPrivateRFC1918 reports whether ip is a private LAN IPv4 address (10/8, 172.16/12, 192.168/16).
func IsPrivateRFC1918(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	switch {
	case ip4[0] == 10:
		return true
	case ip4[0] == 172 && ip4[1] >= 16 && ip4[1] <= 31:
		return true
	case ip4[0] == 192 && ip4[1] == 168:
		return true
	default:
		return false
	}
}

var excludedSubstrings = []string{
	"clash",
	"mihomo",
	"wintun",
	"sing-box",
	"singbox",
	"nekobox",
	"v2ray",
	"xray",
	"shadowsocks",
	"tailscale",
	"headscale",
	"wireguard",
	"zerotier",
	"vethernet",
	"hyper-v",
	"vmware",
	"vmnet",
	"virtualbox",
	"vbox",
	"wsl",
	"docker",
	"loopback",
	"npcap",
	"teredo",
	"isatap",
	"hamachi",
	"radmin",
	"tunnel",
	"utun",
	"tap-windows",
	"openvpn",
	"nordlynx",
	"proton",
	"mullvad",
	"wg0",
	"tun0",
	"tun1",
	"tap0",
}

var excludedExactTokens = map[string]struct{}{
	"tun":  {},
	"tap":  {},
	"meta": {},
	"wg":   {},
	"lo":   {},
}

// IsExcludedInterfaceName reports whether an OS network interface name corresponds to
// a known virtual proxy, TUN/TAP, VPN, container, or hypervisor adapter.
func IsExcludedInterfaceName(name string) bool {
	lower := strings.ToLower(strings.TrimSpace(name))
	if lower == "" {
		return true
	}
	for _, sub := range excludedSubstrings {
		if strings.Contains(lower, sub) {
			return true
		}
	}
	tokens := strings.FieldsFunc(lower, func(r rune) bool {
		return r == ' ' || r == '-' || r == '_' || r == '/' || r == '\\' || r == '.' || r == '(' || r == ')'
	})
	for _, tok := range tokens {
		if _, bad := excludedExactTokens[tok]; bad {
			return true
		}
	}
	return false
}

// IsMeshInterfaceName reports whether an interface name strongly indicates Tailscale/Headscale/WireGuard.
func IsMeshInterfaceName(name string) bool {
	lower := strings.ToLower(name)
	return strings.Contains(lower, "tailscale") ||
		strings.Contains(lower, "headscale") ||
		strings.Contains(lower, "wireguard") ||
		strings.Contains(lower, "ts-") ||
		strings.HasPrefix(lower, "ts") ||
		strings.HasPrefix(lower, "utun")
}

// IsPhysicalCandidate checks if a single (name, flags, ip) tuple is a valid physical IPv4 interface.
func IsPhysicalCandidate(name string, flags net.Flags, ip net.IP) bool {
	if flags&net.FlagUp == 0 {
		return false
	}
	if flags&net.FlagLoopback != 0 {
		return false
	}
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	if ip4.IsLoopback() || ip4.IsLinkLocalUnicast() || ip4.IsLinkLocalMulticast() || ip4.IsMulticast() || ip4.IsUnspecified() {
		return false
	}
	if IsClashFakeIP(ip4) || IsMeshIPv4(ip4) {
		return false
	}
	if IsExcludedInterfaceName(name) {
		return false
	}
	return true
}

func scorePhysicalInterface(name string, ip net.IP) int {
	score := 50
	lower := strings.ToLower(name)
	switch {
	case strings.Contains(lower, "ethernet") || strings.Contains(lower, "以太网") || strings.HasPrefix(lower, "eth") || strings.HasPrefix(lower, "en"):
		score += 40
	case strings.Contains(lower, "wi-fi") || strings.Contains(lower, "wifi") || strings.Contains(lower, "wlan") || strings.Contains(lower, "无线"):
		score += 35
	}
	if IsPrivateRFC1918(ip) {
		score += 20
		ip4 := ip.To4()
		if ip4 != nil && ip4[0] == 192 && ip4[1] == 168 {
			score += 5
		}
	} else {
		// Direct public IPv4 on a physical NIC is also highly usable.
		score += 25
	}
	return score
}

// FilterPhysicalIPv4 filters and prioritizes physical IPv4 candidates from an interface list.
func FilterPhysicalIPv4(candidates []InterfaceIP) []InterfaceIP {
	out := make([]InterfaceIP, 0, len(candidates))
	seen := make(map[string]struct{}, len(candidates))
	for _, c := range candidates {
		if !IsPhysicalCandidate(c.Name, c.Flags, c.IP) {
			continue
		}
		ip4 := c.IP.To4()
		key := ip4.String()
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		item := InterfaceIP{
			Name:      c.Name,
			Flags:     c.Flags,
			IP:        append(net.IP(nil), ip4...),
			IsPrivate: IsPrivateRFC1918(ip4),
			IsMesh:    false,
			Priority:  scorePhysicalInterface(c.Name, ip4),
		}
		out = append(out, item)
	}
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].Priority != out[j].Priority {
			return out[i].Priority > out[j].Priority
		}
		return out[i].Name < out[j].Name
	})
	return out
}

// DetectMeshFromList selects the best RFC 6598 (100.64.0.0/10) Tailscale/Headscale IPv4 from candidates.
func DetectMeshFromList(candidates []InterfaceIP) (net.IP, string) {
	var bestIP net.IP
	var bestName string
	bestScore := -1
	for _, c := range candidates {
		if c.Flags&net.FlagUp == 0 || c.Flags&net.FlagLoopback != 0 {
			continue
		}
		ip4 := c.IP.To4()
		if ip4 == nil || IsClashFakeIP(ip4) || !IsMeshIPv4(ip4) {
			continue
		}
		score := 10
		if IsMeshInterfaceName(c.Name) {
			score += 50
		}
		if strings.Contains(strings.ToLower(c.Name), "tailscale") || strings.Contains(strings.ToLower(c.Name), "headscale") {
			score += 30
		}
		if score > bestScore {
			bestScore = score
			bestIP = append(net.IP(nil), ip4...)
			bestName = c.Name
		}
	}
	return bestIP, bestName
}

func collectSystemCandidates() ([]InterfaceIP, error) {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil, err
	}
	candidates := make([]InterfaceIP, 0, len(ifaces)*2)
	for _, iface := range ifaces {
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip4 := ip.To4(); ip4 != nil {
				candidates = append(candidates, InterfaceIP{
					Name:  iface.Name,
					Flags: iface.Flags,
					IP:    ip4,
				})
			}
		}
	}
	return candidates, nil
}

// EnumeratePhysicalIPv4 returns all active physical IPv4 interfaces, excluding Clash/Mihomo/Wintun/198.18.0.0/15
// and RFC 6598 mesh interfaces.
func EnumeratePhysicalIPv4() ([]InterfaceIP, error) {
	candidates, err := collectSystemCandidates()
	if err != nil {
		return nil, err
	}
	return FilterPhysicalIPv4(candidates), nil
}

// PhysicalIPv4Strings returns just the string list of active physical IPv4 addresses.
func PhysicalIPv4Strings() []string {
	list, err := EnumeratePhysicalIPv4()
	if err != nil {
		return nil
	}
	out := make([]string, 0, len(list))
	for _, item := range list {
		out = append(out, item.IP.String())
	}
	return out
}

// DetectMeshIPv4 detects an active Tailscale/Headscale RFC 6598 (100.64.0.0/10) interface IPv4.
func DetectMeshIPv4() (net.IP, string, error) {
	candidates, err := collectSystemCandidates()
	if err != nil {
		return nil, "", err
	}
	ip, name := DetectMeshFromList(candidates)
	if ip == nil {
		return nil, "", ErrNoMeshIP
	}
	return ip, name, nil
}

// PrimaryPhysicalIPv4 selects the primary active physical IPv4 address for WAN/LAN binding.
// Even when Clash TUN captures the default route (198.18.0.1), this always returns a verified physical NIC IPv4.
func PrimaryPhysicalIPv4() (net.IP, error) {
	phys, err := EnumeratePhysicalIPv4()
	if err != nil {
		return nil, err
	}
	if len(phys) == 0 {
		return nil, ErrNoPhysicalNIC
	}

	// Probe OS routing table via an unconnected UDP dial; accept it ONLY if it matches a verified physical NIC.
	if conn, dialErr := net.DialTimeout("udp4", "223.5.5.5:53", 300*time.Millisecond); dialErr == nil {
		localIP := conn.LocalAddr().(*net.UDPAddr).IP.To4()
		_ = conn.Close()
		if localIP != nil && !IsClashFakeIP(localIP) && !IsMeshIPv4(localIP) {
			for _, p := range phys {
				if p.IP.Equal(localIP) {
					return p.IP, nil
				}
			}
		}
	}
	return phys[0].IP, nil
}

// ListenUDPPhysical binds a UDP4 socket explicitly to the primary physical NIC IPv4 address
// (with Winsock IP_UNICAST_IF on Windows) so STUN and P2P hole-punching packets bypass
// Clash/Mihomo TUN virtual interfaces even when TUN holds a metric-0 default route.
func ListenUDPPhysical(port int) (*net.UDPConn, net.IP, error) {
	physIP, err := PrimaryPhysicalIPv4()
	if err != nil {
		return nil, nil, err
	}
	conn, err := listenUDPOnPhysicalIP(physIP, port)
	if err != nil {
		return nil, nil, fmt.Errorf("netutil: listen udp on physical NIC %s:%d: %w", physIP, port, err)
	}
	return conn, physIP, nil
}

// NewPhysicalDialer creates a net.Dialer bound explicitly to the primary physical NIC IPv4 address
// (with Winsock IP_UNICAST_IF on Windows so TCP bypasses Clash/Mihomo TUN default routes).
func NewPhysicalDialer(timeout time.Duration) (*net.Dialer, net.IP, error) {
	physIP, err := PrimaryPhysicalIPv4()
	if err != nil {
		return nil, nil, err
	}
	d := &net.Dialer{
		Timeout:   timeout,
		KeepAlive: 30 * time.Second,
		LocalAddr: &net.TCPAddr{IP: physIP, Port: 0},
		Control:   makePhysicalControl(physIP),
	}
	return d, physIP, nil
}

func isLoopbackTarget(addr string) bool {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = addr
	}
	host = strings.Trim(host, "[]")
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

// IsLoopbackAddr reports whether addr targets a loopback host (127.0.0.1, ::1, localhost).
func IsLoopbackAddr(addr string) bool {
	return isLoopbackTarget(addr)
}

// IsGlobalUnicastIPv6 reports whether ip is a routable global unicast IPv6 address (2000::/3),
// excluding IPv4-mapped, link-local, ULA, loopback, Teredo (2001::/32), 6to4 (2002::/16), and doc (2001:db8::/32).
func IsGlobalUnicastIPv6(ip net.IP) bool {
	if ip == nil || ip.To4() != nil {
		return false
	}
	ip16 := ip.To16()
	if ip16 == nil {
		return false
	}
	if ip16.IsLoopback() || ip16.IsLinkLocalUnicast() || ip16.IsLinkLocalMulticast() || ip16.IsMulticast() || ip16.IsUnspecified() {
		return false
	}
	// Must be within 2000::/3 global unicast allocation.
	if ip16[0]&0xE0 != 0x20 {
		return false
	}
	// Exclude Teredo (2001:0000::/32), doc (2001:0db8::/32), and legacy 6to4 (2002::/16).
	if ip16[0] == 0x20 && ip16[1] == 0x01 && ip16[2] == 0x00 && ip16[3] == 0x00 {
		return false
	}
	if ip16[0] == 0x20 && ip16[1] == 0x01 && ip16[2] == 0x0d && ip16[3] == 0xb8 {
		return false
	}
	if ip16[0] == 0x20 && ip16[1] == 0x02 {
		return false
	}
	return true
}

// EnumerateGlobalIPv6 returns active global unicast IPv6 addresses bound on physical NICs.
func EnumerateGlobalIPv6() ([]InterfaceIP, error) {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil, err
	}
	out := make([]InterfaceIP, 0, 4)
	seen := make(map[string]struct{}, 4)
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		if IsExcludedInterfaceName(iface.Name) {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if !IsGlobalUnicastIPv6(ip) {
				continue
			}
			s := ip.String()
			if _, dup := seen[s]; dup {
				continue
			}
			seen[s] = struct{}{}
			out = append(out, InterfaceIP{
				Name:     iface.Name,
				Flags:    iface.Flags,
				IP:       append(net.IP(nil), ip.To16()...),
				Priority: scorePhysicalInterface(iface.Name, ip),
			})
		}
	}
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].Priority != out[j].Priority {
			return out[i].Priority > out[j].Priority
		}
		return out[i].Name < out[j].Name
	})
	return out, nil
}

// GlobalIPv6Strings returns string representations of active physical global unicast IPv6 addresses.
func GlobalIPv6Strings() []string {
	list, err := EnumerateGlobalIPv6()
	if err != nil {
		return nil
	}
	out := make([]string, 0, len(list))
	for _, item := range list {
		out = append(out, item.IP.String())
	}
	return out
}

// ListenUDP6Physical binds a UDP6 socket explicitly to a specific physical global unicast IPv6
// address (with Winsock IPV6_UNICAST_IF on Windows) so IPv6 hole-punching and direct streams
// bypass Clash/Mihomo TUN routes and always emit packets from the exact advertised IPv6 source.
func ListenUDP6Physical(physIP6 net.IP, port int) (*net.UDPConn, error) {
	if physIP6 == nil || physIP6.To4() != nil || !IsGlobalUnicastIPv6(physIP6) {
		return nil, errors.New("netutil: invalid physical global IPv6 address")
	}
	return listenUDP6OnPhysicalIP(physIP6, port)
}

// DialTCPDirectIPv6 dials a global unicast IPv6 host:port directly on a physical IPv6 NIC when available.
func DialTCPDirectIPv6(ctx context.Context, ipStr string, port int, timeout time.Duration) (net.Conn, error) {
	ip := net.ParseIP(strings.Trim(strings.TrimSpace(ipStr), "[]"))
	if !IsGlobalUnicastIPv6(ip) || port <= 0 || port > 65535 {
		return nil, errors.New("netutil: invalid global IPv6 target")
	}
	if timeout <= 0 {
		timeout = 1500 * time.Millisecond
	}
	target := net.JoinHostPort(ip.String(), fmt.Sprintf("%d", port))
	if locals, err := EnumerateGlobalIPv6(); err == nil && len(locals) > 0 {
		d := &net.Dialer{
			Timeout:   timeout,
			KeepAlive: 30 * time.Second,
			LocalAddr: &net.TCPAddr{IP: locals[0].IP, Port: 0},
			Control:   makePhysicalIPv6Control(locals[0].IP),
		}
		if c, dialErr := d.DialContext(ctx, "tcp6", target); dialErr == nil {
			return c, nil
		}
	}
	d := &net.Dialer{Timeout: timeout, KeepAlive: 30 * time.Second}
	return d.DialContext(ctx, "tcp6", target)
}

// NewPhysicalUDPBatchOpener resolves the physical NIC (and Winsock IP_UNICAST_IF index) ONCE
// and returns a fast closure for opening many UDP4 sockets (e.g. 127 Birthday-Paradox punch sockets)
// in <5ms instead of enumerating OS interfaces 250+ times on every punch attempt.
func NewPhysicalUDPBatchOpener(targetAddr string) (func() (*net.UDPConn, error), error) {
	if isLoopbackTarget(targetAddr) {
		addr := &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0}
		return func() (*net.UDPConn, error) {
			return net.ListenUDP("udp4", addr)
		}, nil
	}
	physIP, err := PrimaryPhysicalIPv4()
	if err != nil {
		if errors.Is(err, ErrNoPhysicalNIC) {
			addr := &net.UDPAddr{IP: net.IPv4zero, Port: 0}
			return func() (*net.UDPConn, error) {
				return net.ListenUDP("udp4", addr)
			}, nil
		}
		return nil, err
	}
	lc := net.ListenConfig{Control: makePhysicalControl(physIP)}
	bindAddr := fmt.Sprintf("%s:0", physIP.String())
	return func() (*net.UDPConn, error) {
		pc, lerr := lc.ListenPacket(context.Background(), "udp4", bindAddr)
		if lerr != nil {
			return nil, lerr
		}
		uc, ok := pc.(*net.UDPConn)
		if !ok {
			_ = pc.Close()
			return nil, fmt.Errorf("netutil: unexpected packet conn type %T", pc)
		}
		return uc, nil
	}, nil
}

// ListenUDPForTarget binds a loopback UDP4 socket when targetAddr is loopback,
// or a physical-NIC-bound UDP4 socket (strictly bypassing Clash/Mihomo TUN) otherwise.
func ListenUDPForTarget(targetAddr string) (*net.UDPConn, error) {
	if isLoopbackTarget(targetAddr) {
		return net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	}
	conn, _, err := ListenUDPPhysical(0)
	if err == nil {
		return conn, nil
	}
	// Only fall back to 0.0.0.0 when no physical IPv4 interface exists at all (e.g. isolated container).
	if !errors.Is(err, ErrNoPhysicalNIC) {
		return nil, err
	}
	return net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
}

func isMeshTarget(addr string) bool {
	host, _, err := net.SplitHostPort(addr)
	if err != nil {
		host = addr
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	return ip != nil && IsMeshIPv4(ip)
}

// DialTCPPhysical dials a TCP endpoint using the physical NIC when targeting LAN/WAN,
// while transparently using loopback or mesh routing when targeting 127.0.0.1/localhost or 100.64.0.0/10.
func DialTCPPhysical(ctx context.Context, addr string, timeout time.Duration) (net.Conn, error) {
	if timeout <= 0 {
		timeout = 8 * time.Second
	}
	baseDialer := &net.Dialer{
		Timeout:   timeout,
		KeepAlive: 30 * time.Second,
	}
	if isLoopbackTarget(addr) {
		return baseDialer.DialContext(ctx, "tcp", addr)
	}
	if isMeshTarget(addr) {
		if meshIP, _, err := DetectMeshIPv4(); err == nil && meshIP != nil {
			meshDialer := &net.Dialer{
				Timeout:   timeout,
				KeepAlive: 30 * time.Second,
				LocalAddr: &net.TCPAddr{IP: meshIP, Port: 0},
			}
			if c, err := meshDialer.DialContext(ctx, "tcp4", addr); err == nil {
				return c, nil
			}
		}
		return baseDialer.DialContext(ctx, "tcp4", addr)
	}

	// Resolve hostname via physical-NIC DNS (IP_UNICAST_IF -> 223.5.5.5 / 119.29.29.29) so Clash TUN
	// Fake-IP DNS (198.18.0.0/15) can never hijack configured relay domains!
	dialTarget := addr
	if host, port, splitErr := net.SplitHostPort(strings.TrimSpace(addr)); splitErr == nil && net.ParseIP(strings.Trim(host, "[]")) == nil {
		if realIP, rerr := ResolveIPv4Physical(ctx, host); rerr == nil && realIP != nil {
			dialTarget = net.JoinHostPort(realIP.String(), port)
		}
	}

	if d, physIP, err := NewPhysicalDialer(timeout); err == nil {
		c, dialErr := d.DialContext(ctx, "tcp4", dialTarget)
		if dialErr == nil {
			return c, nil
		}
		// Never silently fall back onto a Clash/Mihomo TUN virtual interface (198.18.0.0/15)
		// when a real physical NIC exists — that causes 198.18.0.1 forced-reset loops!
		c2, fallbackErr := baseDialer.DialContext(ctx, "tcp", dialTarget)
		if fallbackErr != nil {
			return nil, dialErr
		}
		if ta, ok := c2.LocalAddr().(*net.TCPAddr); ok && IsClashFakeIP(ta.IP) {
			_ = c2.Close()
			return nil, fmt.Errorf("netutil: physical NIC %s dial failed (%v) and refused Clash TUN fallback %s", physIP, dialErr, ta.IP)
		}
		return c2, nil
	}
	c, err := baseDialer.DialContext(ctx, "tcp", dialTarget)
	if err == nil {
		if ta, ok := c.LocalAddr().(*net.TCPAddr); ok && IsClashFakeIP(ta.IP) {
			_ = c.Close()
			return nil, fmt.Errorf("netutil: refused Clash TUN interface %s", ta.IP)
		}
	}
	return c, err
}

// ClassifyRoute classifies a direct connection's route label ("lan", "mesh", or "p2p").
func ClassifyRoute(remoteAddr net.Addr) string {
	if remoteAddr == nil {
		return "lan"
	}
	var ip net.IP
	switch v := remoteAddr.(type) {
	case *net.TCPAddr:
		ip = v.IP
	case *net.UDPAddr:
		ip = v.IP
	default:
		host, _, err := net.SplitHostPort(remoteAddr.String())
		if err == nil {
			ip = net.ParseIP(host)
		}
	}
	if ip == nil {
		return "lan"
	}
	if IsMeshIPv4(ip) {
		return "mesh"
	}
	if ip.IsLoopback() || IsPrivateRFC1918(ip) || ip.IsLinkLocalUnicast() {
		return "lan"
	}
	return "p2p"
}
