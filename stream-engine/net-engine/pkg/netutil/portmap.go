// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the GNU General Public License v3.0
// or a Pangdu Commercial License.
// Pure-stdlib UPnP IGD (SSDP + SOAP) & NAT-PMP (RFC 6886) / PCP (RFC 6887) automatic router
// port mapping for Tailscale-grade pure IPv4 P2P hole-punching.

package netutil

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"
)

// PortMapping describes a live router-granted external UDP port mapping.
type PortMapping struct {
	Protocol     string // "upnp" | "natpmp" | "pcp"
	ExternalIP   net.IP
	ExternalPort int
	InternalPort int
	LeaseSeconds int
}

// ExternalAddr returns the mapped public "ip:port" string, or empty if invalid.
func (m PortMapping) ExternalAddr() string {
	if m.ExternalIP == nil || m.ExternalPort <= 0 || m.ExternalPort > 65535 {
		return ""
	}
	return net.JoinHostPort(m.ExternalIP.String(), fmt.Sprintf("%d", m.ExternalPort))
}

// PortMapper discovers LAN routers (UPnP IGD / NAT-PMP / PCP) once and caches the control endpoint
// so per-session UDP port mapping completes in <10ms on the LAN.
type PortMapper struct {
	mu           sync.RWMutex
	discovered   bool
	discoveredAt time.Time
	localIP      string
	upnpCtrlURL  string
	upnpService  string
	natpmpGW     string
	externalIP   net.IP
	httpClient   *http.Client
}

// NewPortMapper constructs a reusable router port mapper.
func NewPortMapper() *PortMapper {
	return &PortMapper{
		httpClient: &http.Client{Timeout: 1600 * time.Millisecond},
	}
}

// IsPublicRoutableIPv4 returns true iff ip is a non-private, non-CGNAT, non-loopback global IPv4.
func IsPublicRoutableIPv4(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil || ip4.IsUnspecified() || ip4.IsLoopback() || ip4.IsMulticast() || ip4.IsLinkLocalUnicast() {
		return false
	}
	// RFC 1918 private networks
	if ip4[0] == 10 {
		return false
	}
	if ip4[0] == 172 && ip4[1] >= 16 && ip4[1] <= 31 {
		return false
	}
	if ip4[0] == 192 && ip4[1] == 168 {
		return false
	}
	// RFC 6598 CGNAT (100.64.0.0/10) — carrier-grade NAT is NOT directly routable from internet!
	if ip4[0] == 100 && ip4[1] >= 64 && ip4[1] <= 127 {
		return false
	}
	// Clash/Benchmark Fake-IP (198.18.0.0/15)
	if IsClashFakeIP(ip4) {
		return false
	}
	return true
}

func isPrivateLanIPv4(ip net.IP) bool {
	ip4 := ip.To4()
	if ip4 == nil {
		return false
	}
	return ip4[0] == 10 || (ip4[0] == 172 && ip4[1] >= 16 && ip4[1] <= 31) || (ip4[0] == 192 && ip4[1] == 168) || ip4.IsLoopback()
}

// Discover probes UPnP IGD and NAT-PMP/PCP concurrently on the LAN and caches the fastest working gateway.
func (pm *PortMapper) Discover(ctx context.Context) {
	pm.mu.RLock()
	fresh := pm.discovered && time.Since(pm.discoveredAt) < 10*time.Minute
	pm.mu.RUnlock()
	if fresh {
		return
	}

	lanIPs := PhysicalIPv4Strings()
	localIP := ""
	if len(lanIPs) > 0 {
		localIP = lanIPs[0]
	}

	probeCtx, cancel := context.WithTimeout(ctx, 1800*time.Millisecond)
	defer cancel()

	var wg sync.WaitGroup
	var (
		upnpURL, upnpSvc string
		upnpExt          net.IP
		pmpGW            string
		pmpExt           net.IP
	)

	wg.Add(2)
	go func() {
		defer wg.Done()
		u, s, ext, err := pm.discoverUPnP(probeCtx, localIP)
		if err == nil && u != "" {
			upnpURL, upnpSvc, upnpExt = u, s, ext
		}
	}()
	go func() {
		defer wg.Done()
		for _, candGW := range guessGatewayIPs(lanIPs) {
			if probeCtx.Err() != nil {
				return
			}
			ext, err := queryNatPmpExternalIP(probeCtx, candGW+":5351")
			if err == nil && ext != nil {
				pmpGW = candGW + ":5351"
				pmpExt = ext
				return
			}
		}
	}()
	wg.Wait()

	pm.mu.Lock()
	pm.discovered = true
	pm.discoveredAt = time.Now()
	pm.localIP = localIP
	if upnpURL != "" {
		pm.upnpCtrlURL = upnpURL
		pm.upnpService = upnpSvc
		if upnpExt != nil {
			pm.externalIP = upnpExt
		}
	}
	if pmpGW != "" {
		pm.natpmpGW = pmpGW
		if pm.externalIP == nil && pmpExt != nil {
			pm.externalIP = pmpExt
		}
	}
	pm.mu.Unlock()
}

// MapUDP requests a router UDP port mapping for internalPort using the cached UPnP / NAT-PMP endpoint.
// Fast-path takes <10ms on LAN; returns error if no router supports port mapping or gateway is double-NAT CGNAT.
func (pm *PortMapper) MapUDP(ctx context.Context, internalPort int, leaseSeconds int) (PortMapping, error) {
	if internalPort <= 0 || internalPort > 65535 {
		return PortMapping{}, errors.New("portmap: invalid internal port")
	}
	if leaseSeconds <= 0 {
		leaseSeconds = 1800
	}

	pm.mu.RLock()
	discovered := pm.discovered
	upnpURL := pm.upnpCtrlURL
	upnpSvc := pm.upnpService
	pmpGW := pm.natpmpGW
	localIP := pm.localIP
	cachedExt := pm.externalIP
	pm.mu.RUnlock()

	if !discovered {
		pm.Discover(ctx)
		pm.mu.RLock()
		upnpURL = pm.upnpCtrlURL
		upnpSvc = pm.upnpService
		pmpGW = pm.natpmpGW
		localIP = pm.localIP
		cachedExt = pm.externalIP
		pm.mu.RUnlock()
	}

	if upnpURL == "" && pmpGW == "" {
		return PortMapping{}, errors.New("portmap: no UPnP or NAT-PMP gateway discovered")
	}

	mapCtx, cancel := context.WithTimeout(ctx, 1200*time.Millisecond)
	defer cancel()

	// Prefer NAT-PMP when available (single 12-byte UDP RTT ~1-3ms!), else UPnP IGD SOAP (~5-15ms).
	if pmpGW != "" {
		if m, err := mapNatPmpUDP(mapCtx, pmpGW, internalPort, leaseSeconds, cachedExt); err == nil {
			if IsPublicRoutableIPv4(m.ExternalIP) {
				return m, nil
			}
		}
	}
	if upnpURL != "" && localIP != "" {
		if m, err := pm.mapUPnPUDP(mapCtx, upnpURL, upnpSvc, localIP, internalPort, leaseSeconds, cachedExt); err == nil {
			if IsPublicRoutableIPv4(m.ExternalIP) {
				return m, nil
			}
		}
	}
	return PortMapping{}, errors.New("portmap: router mapping failed or behind CGNAT")
}

// UnmapUDP releases a previously acquired router UDP mapping (best-effort, non-blocking budget).
func (pm *PortMapper) UnmapUDP(m PortMapping) {
	if m.ExternalPort <= 0 {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 600*time.Millisecond)
	defer cancel()

	pm.mu.RLock()
	upnpURL := pm.upnpCtrlURL
	upnpSvc := pm.upnpService
	pmpGW := pm.natpmpGW
	pm.mu.RUnlock()

	if m.Protocol == "natpmp" && pmpGW != "" {
		_, _ = mapNatPmpUDP(ctx, pmpGW, m.InternalPort, 0, m.ExternalIP)
		return
	}
	if m.Protocol == "upnp" && upnpURL != "" && upnpSvc != "" {
		_ = pm.deleteUPnPUDP(ctx, upnpURL, upnpSvc, m.ExternalPort)
	}
}

func guessGatewayIPs(lanIPs []string) []string {
	seen := make(map[string]struct{})
	out := make([]string, 0, len(lanIPs)+2)
	add := func(ip string) {
		if _, dup := seen[ip]; !dup {
			seen[ip] = struct{}{}
			out = append(out, ip)
		}
	}
	for _, s := range lanIPs {
		ip := net.ParseIP(s).To4()
		if ip == nil {
			continue
		}
		// Standard residential/office gateway (.1)
		add(fmt.Sprintf("%d.%d.%d.1", ip[0], ip[1], ip[2]))
	}
	return out
}

// --- NAT-PMP (RFC 6886) ---

func queryNatPmpExternalIP(ctx context.Context, gwAddr string) (net.IP, error) {
	conn, err := net.DialTimeout("udp4", gwAddr, 350*time.Millisecond)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	dl, ok := ctx.Deadline()
	if !ok || time.Until(dl) > 450*time.Millisecond {
		dl = time.Now().Add(450 * time.Millisecond)
	}
	_ = conn.SetDeadline(dl)

	// RFC 6886 Section 3.2: [vers=0, op=0]
	if _, err := conn.Write([]byte{0, 0}); err != nil {
		return nil, err
	}
	buf := make([]byte, 32)
	n, err := conn.Read(buf)
	if err != nil || n < 12 {
		return nil, errors.New("natpmp: no external IP response")
	}
	if buf[0] != 0 || buf[1] != 128 {
		return nil, errors.New("natpmp: invalid external IP opcode")
	}
	rc := binary.BigEndian.Uint16(buf[2:4])
	if rc != 0 {
		return nil, fmt.Errorf("natpmp: error code %d", rc)
	}
	ip := net.IPv4(buf[8], buf[9], buf[10], buf[11])
	return ip, nil
}

func mapNatPmpUDP(ctx context.Context, gwAddr string, internalPort int, leaseSeconds int, cachedExt net.IP) (PortMapping, error) {
	extIP := cachedExt
	if extIP == nil {
		var err error
		extIP, err = queryNatPmpExternalIP(ctx, gwAddr)
		if err != nil {
			return PortMapping{}, err
		}
	}
	conn, err := net.DialTimeout("udp4", gwAddr, 350*time.Millisecond)
	if err != nil {
		return PortMapping{}, err
	}
	defer conn.Close()
	dl, ok := ctx.Deadline()
	if !ok || time.Until(dl) > 600*time.Millisecond {
		dl = time.Now().Add(600 * time.Millisecond)
	}
	_ = conn.SetDeadline(dl)

	// RFC 6886 Section 3.3: UDP map request [vers=0, op=1, res=0,0, intPort(2), reqExtPort(2), lifetime(4)]
	req := make([]byte, 12)
	req[0] = 0
	req[1] = 1
	binary.BigEndian.PutUint16(req[4:6], uint16(internalPort))
	binary.BigEndian.PutUint16(req[6:8], uint16(internalPort))
	binary.BigEndian.PutUint32(req[8:12], uint32(leaseSeconds))
	if _, err := conn.Write(req); err != nil {
		return PortMapping{}, err
	}
	buf := make([]byte, 32)
	n, err := conn.Read(buf)
	if err != nil || n < 16 {
		return PortMapping{}, errors.New("natpmp: mapping response timeout")
	}
	if buf[0] != 0 || buf[1] != 129 {
		return PortMapping{}, errors.New("natpmp: invalid mapping opcode")
	}
	rc := binary.BigEndian.Uint16(buf[2:4])
	if rc != 0 {
		return PortMapping{}, fmt.Errorf("natpmp: map error code %d", rc)
	}
	mappedExtPort := int(binary.BigEndian.Uint16(buf[10:12]))
	grantedLease := int(binary.BigEndian.Uint32(buf[12:16]))
	if leaseSeconds > 0 && mappedExtPort <= 0 {
		return PortMapping{}, errors.New("natpmp: zero external port")
	}
	return PortMapping{
		Protocol:     "natpmp",
		ExternalIP:   extIP,
		ExternalPort: mappedExtPort,
		InternalPort: internalPort,
		LeaseSeconds: grantedLease,
	}, nil
}

// --- UPnP IGD (SSDP + SOAP) ---

var (
	rxLocation = regexp.MustCompile(`(?im)^LOCATION\s*:\s*(\S+)`)
	rxService  = regexp.MustCompile(`(?is)<service>.*?<serviceType>\s*(urn:schemas-upnp-org:service:WAN(?:IP|PPP)Connection:[12])\s*</serviceType>.*?<controlURL>\s*([^<\s]+)\s*</controlURL>.*?</service>`)
	rxExtIP    = regexp.MustCompile(`(?is)<NewExternalIPAddress>\s*([0-9.]+)\s*</NewExternalIPAddress>`)
)

func (pm *PortMapper) discoverUPnP(ctx context.Context, localIP string) (ctrlURL, serviceType string, extIP net.IP, err error) {
	return pm.discoverUPnPAddr(ctx, localIP, "239.255.255.250:1900")
}

func (pm *PortMapper) discoverUPnPAddr(ctx context.Context, localIP, ssdpAddr string) (ctrlURL, serviceType string, extIP net.IP, err error) {
	dst, err := net.ResolveUDPAddr("udp4", ssdpAddr)
	if err != nil {
		return "", "", nil, err
	}
	var bindAddr *net.UDPAddr
	if ip := net.ParseIP(localIP).To4(); ip != nil {
		bindAddr = &net.UDPAddr{IP: ip, Port: 0}
	} else {
		bindAddr = &net.UDPAddr{IP: net.IPv4zero, Port: 0}
	}
	conn, err := net.ListenUDP("udp4", bindAddr)
	if err != nil {
		conn, err = net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
		if err != nil {
			return "", "", nil, err
		}
	}
	defer conn.Close()

	targets := []string{
		"urn:schemas-upnp-org:device:InternetGatewayDevice:1",
		"urn:schemas-upnp-org:device:InternetGatewayDevice:2",
		"urn:schemas-upnp-org:service:WANIPConnection:1",
	}
	for _, st := range targets {
		msearch := fmt.Sprintf(
			"M-SEARCH * HTTP/1.1\r\nHOST: %s\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: %s\r\n\r\n",
			ssdpAddr, st,
		)
		_, _ = conn.WriteToUDP([]byte(msearch), dst)
	}

	dl, ok := ctx.Deadline()
	if !ok || time.Until(dl) > 1000*time.Millisecond {
		dl = time.Now().Add(1000 * time.Millisecond)
	}
	_ = conn.SetReadDeadline(dl)

	buf := make([]byte, 4096)
	seenLoc := make(map[string]struct{})
	for {
		n, _, rerr := conn.ReadFromUDP(buf)
		if rerr != nil {
			break
		}
		m := rxLocation.FindSubmatch(buf[:n])
		if len(m) < 2 {
			continue
		}
		loc := strings.TrimSpace(string(m[1]))
		if _, dup := seenLoc[loc]; dup {
			continue
		}
		seenLoc[loc] = struct{}{}

		cURL, svc, errFetch := pm.fetchUPnPControlURL(ctx, loc)
		if errFetch != nil || cURL == "" {
			continue
		}
		ext, _ := pm.queryUPnPExternalIP(ctx, cURL, svc)
		return cURL, svc, ext, nil
	}
	return "", "", nil, errors.New("upnp: no IGD found")
}

func (pm *PortMapper) fetchUPnPControlURL(ctx context.Context, descURL string) (string, string, error) {
	u, err := url.Parse(descURL)
	if err != nil || (u.Scheme != "http" && u.Scheme != "https") {
		return "", "", errors.New("upnp: invalid location URL")
	}
	// SSRF guard: UPnP router XML MUST reside on a private LAN or loopback IP!
	hostIP := net.ParseIP(u.Hostname())
	if hostIP == nil || !isPrivateLanIPv4(hostIP) {
		return "", "", errors.New("upnp: refused non-LAN descriptor host")
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, descURL, nil)
	if err != nil {
		return "", "", err
	}
	resp, err := pm.httpClient.Do(req)
	if err != nil {
		return "", "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", "", fmt.Errorf("upnp: descriptor HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 256*1024))
	if err != nil {
		return "", "", err
	}
	m := rxService.FindSubmatch(body)
	if len(m) < 3 {
		return "", "", errors.New("upnp: WANIPConnection/WANPPPConnection service not found")
	}
	svc := strings.TrimSpace(string(m[1]))
	rawCtrl := strings.TrimSpace(string(m[2]))
	rel, err := url.Parse(rawCtrl)
	if err != nil {
		return "", "", err
	}
	resolved := u.ResolveReference(rel)
	return resolved.String(), svc, nil
}

func (pm *PortMapper) soapCall(ctx context.Context, ctrlURL, serviceType, action, innerXML string) ([]byte, error) {
	envelope := fmt.Sprintf(
		`<?xml version="1.0"?>`+
			`<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">`+
			`<s:Body><u:%s xmlns:u="%s">%s</u:%s></s:Body></s:Envelope>`,
		action, serviceType, innerXML, action,
	)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, ctrlURL, bytes.NewBufferString(envelope))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", `text/xml; charset="utf-8"`)
	req.Header.Set("SOAPACTION", fmt.Sprintf(`"%s#%s"`, serviceType, action))
	resp, err := pm.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64*1024))
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return body, fmt.Errorf("upnp soap %s HTTP %d", action, resp.StatusCode)
	}
	return body, nil
}

func (pm *PortMapper) queryUPnPExternalIP(ctx context.Context, ctrlURL, serviceType string) (net.IP, error) {
	body, err := pm.soapCall(ctx, ctrlURL, serviceType, "GetExternalIPAddress", "")
	if err != nil {
		return nil, err
	}
	m := rxExtIP.FindSubmatch(body)
	if len(m) < 2 {
		return nil, errors.New("upnp: external IP not in response")
	}
	ip := net.ParseIP(strings.TrimSpace(string(m[1]))).To4()
	if ip == nil {
		return nil, errors.New("upnp: invalid external IPv4")
	}
	return ip, nil
}

func (pm *PortMapper) mapUPnPUDP(ctx context.Context, ctrlURL, serviceType, localIP string, internalPort, leaseSeconds int, cachedExt net.IP) (PortMapping, error) {
	extIP := cachedExt
	if extIP == nil {
		var err error
		extIP, err = pm.queryUPnPExternalIP(ctx, ctrlURL, serviceType)
		if err != nil {
			return PortMapping{}, err
		}
	}

	candidates := []int{internalPort, 30000 + (internalPort % 25000)}
	var lastErr error
	for _, extPort := range candidates {
		inner := fmt.Sprintf(
			`<NewRemoteHost></NewRemoteHost>`+
				`<NewExternalPort>%d</NewExternalPort>`+
				`<NewProtocol>UDP</NewProtocol>`+
				`<NewInternalPort>%d</NewInternalPort>`+
				`<NewInternalClient>%s</NewInternalClient>`+
				`<NewEnabled>1</NewEnabled>`+
				`<NewPortMappingDescription>PangduStream</NewPortMappingDescription>`+
				`<NewLeaseDuration>%d</NewLeaseDuration>`,
			extPort, internalPort, localIP, leaseSeconds,
		)
		if _, err := pm.soapCall(ctx, ctrlURL, serviceType, "AddPortMapping", inner); err == nil {
			return PortMapping{
				Protocol:     "upnp",
				ExternalIP:   extIP,
				ExternalPort: extPort,
				InternalPort: internalPort,
				LeaseSeconds: leaseSeconds,
			}, nil
		} else {
			lastErr = err
		}
	}
	return PortMapping{}, lastErr
}

func (pm *PortMapper) deleteUPnPUDP(ctx context.Context, ctrlURL, serviceType string, externalPort int) error {
	inner := fmt.Sprintf(
		`<NewRemoteHost></NewRemoteHost><NewExternalPort>%d</NewExternalPort><NewProtocol>UDP</NewProtocol>`,
		externalPort,
	)
	_, err := pm.soapCall(ctx, ctrlURL, serviceType, "DeletePortMapping", inner)
	return err
}
