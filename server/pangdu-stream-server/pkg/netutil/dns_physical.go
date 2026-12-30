// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Zero-dependency RFC 1035 physical-NIC DNS A-record resolver (bypasses Clash/Mihomo TUN Fake-IP
// 198.18.0.0/15 DNS hijacking at the kernel level using IP_UNICAST_IF physical UDP/53 queries).

package netutil

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

var (
	physicalDNSServers = []string{
		"223.5.5.5:53",
		"119.29.29.29:53",
	}

	physDNSMu    sync.RWMutex
	physDNSCache = map[string]physDNSEntry{}
)

type physDNSEntry struct {
	ip        net.IP
	expiresAt time.Time
}

func buildDNSQueryA(txID uint16, host string) ([]byte, error) {
	clean := strings.TrimSuffix(strings.TrimSpace(strings.ToLower(host)), ".")
	if clean == "" || len(clean) > 253 {
		return nil, errors.New("netutil: invalid dns hostname")
	}
	labels := strings.Split(clean, ".")
	buf := make([]byte, 0, 64)
	buf = binary.BigEndian.AppendUint16(buf, txID)
	buf = binary.BigEndian.AppendUint16(buf, 0x0100) // Standard query, RD=1
	buf = binary.BigEndian.AppendUint16(buf, 1)      // QDCOUNT=1
	buf = binary.BigEndian.AppendUint16(buf, 0)      // ANCOUNT=0
	buf = binary.BigEndian.AppendUint16(buf, 0)      // NSCOUNT=0
	buf = binary.BigEndian.AppendUint16(buf, 0)      // ARCOUNT=0
	for _, lbl := range labels {
		if len(lbl) == 0 || len(lbl) > 63 {
			return nil, errors.New("netutil: invalid dns label")
		}
		buf = append(buf, byte(len(lbl)))
		buf = append(buf, lbl...)
	}
	buf = append(buf, 0)
	buf = binary.BigEndian.AppendUint16(buf, 1) // QTYPE=A
	buf = binary.BigEndian.AppendUint16(buf, 1) // QCLASS=IN
	return buf, nil
}

func skipDNSName(pkt []byte, off int) (int, bool) {
	jumped := false
	jumps := 0
	for off < len(pkt) {
		l := int(pkt[off])
		if l == 0 {
			return off + 1, true
		}
		if l&0xC0 == 0xC0 {
			if off+1 >= len(pkt) {
				return 0, false
			}
			return off + 2, true
		}
		if l&0xC0 != 0 {
			return 0, false
		}
		off += 1 + l
		if jumped {
			jumps++
			if jumps > 16 {
				return 0, false
			}
		}
	}
	return 0, false
}

func parseDNSResponseA(pkt []byte, expectedTx uint16) net.IP {
	if len(pkt) < 12 {
		return nil
	}
	if binary.BigEndian.Uint16(pkt[0:2]) != expectedTx {
		return nil
	}
	flags := binary.BigEndian.Uint16(pkt[2:4])
	if flags&0x8000 == 0 { // Must be QR=1 (response)
		return nil
	}
	if flags&0x000F != 0 { // RCODE must be NOERROR
		return nil
	}
	qdCount := int(binary.BigEndian.Uint16(pkt[4:6]))
	anCount := int(binary.BigEndian.Uint16(pkt[6:8]))
	off := 12
	for i := 0; i < qdCount; i++ {
		var ok bool
		off, ok = skipDNSName(pkt, off)
		if !ok || off+4 > len(pkt) {
			return nil
		}
		off += 4 // QTYPE + QCLASS
	}
	for i := 0; i < anCount; i++ {
		var ok bool
		off, ok = skipDNSName(pkt, off)
		if !ok || off+10 > len(pkt) {
			return nil
		}
		rrType := binary.BigEndian.Uint16(pkt[off : off+2])
		rrClass := binary.BigEndian.Uint16(pkt[off+2 : off+4])
		rdLen := int(binary.BigEndian.Uint16(pkt[off+8 : off+10]))
		off += 10
		if off+rdLen > len(pkt) {
			return nil
		}
		if rrType == 1 && rrClass == 1 && rdLen == 4 {
			ip := net.IPv4(pkt[off], pkt[off+1], pkt[off+2], pkt[off+3]).To4()
			if ip != nil && !ip.IsLoopback() && !ip.IsUnspecified() && !IsClashFakeIP(ip) {
				return ip
			}
		}
		off += rdLen
	}
	return nil
}

// ResolveIPv4Physical resolves a hostname to a real IPv4 address directly via physical-NIC
// UDP/53 queries (IP_UNICAST_IF -> 223.5.5.5 / 119.29.29.29), completely immune to Clash/Mihomo
// TUN Fake-IP (198.18.0.0/15) DNS hijacking.
func ResolveIPv4Physical(ctx context.Context, host string) (net.IP, error) {
	clean := strings.Trim(strings.TrimSpace(host), "[]")
	if clean == "" {
		return nil, errors.New("netutil: empty host")
	}
	if ip := net.ParseIP(clean); ip != nil {
		if ip4 := ip.To4(); ip4 != nil {
			if IsClashFakeIP(ip4) {
				return nil, fmt.Errorf("netutil: refused Clash Fake-IP literal %s", ip4)
			}
			return ip4, nil
		}
		return nil, fmt.Errorf("netutil: non-IPv4 literal %s", clean)
	}
	if strings.EqualFold(clean, "localhost") {
		return net.IPv4(127, 0, 0, 1), nil
	}

	key := strings.ToLower(clean)
	now := time.Now()
	physDNSMu.RLock()
	if ent, ok := physDNSCache[key]; ok && now.Before(ent.expiresAt) {
		physDNSMu.RUnlock()
		return append(net.IP(nil), ent.ip...), nil
	}
	physDNSMu.RUnlock()

	// Fast check: system resolver when NOT hijacked to Clash Fake-IP (198.18.0.0/15).
	// For UDP/53 + raw-IP DoH fallback (immune to Clash dns-hijack: any:53 + strict-route!), race both cleanly!
	type dnsRes struct {
		ip net.IP
	}
	resCh := make(chan dnsRes, 2)
	rctx, rcancel := context.WithTimeout(ctx, 1800*time.Millisecond)
	defer rcancel()

	// Branch A: Raw physical UDP/53 (223.5.5.5 / 119.29.29.29 via IP_UNICAST_IF)
	go func() {
		ip := queryUDP53Physical(rctx, key)
		if ip != nil {
			resCh <- dnsRes{ip: ip}
		} else {
			resCh <- dnsRes{}
		}
	}()

	// Branch B: Raw-IP AliDNS DoH (https://223.5.5.5/resolve via IP_UNICAST_IF TCP/443 — immune to dns-hijack: any:53!)
	go func() {
		ip := queryAliDoHPhysical(rctx, key)
		if ip != nil {
			resCh <- dnsRes{ip: ip}
		} else {
			resCh <- dnsRes{}
		}
	}()

	for i := 0; i < 2; i++ {
		select {
		case <-rctx.Done():
			i = 2
		case r := <-resCh:
			if r.ip != nil {
				physDNSMu.Lock()
				physDNSCache[key] = physDNSEntry{ip: append(net.IP(nil), r.ip...), expiresAt: time.Now().Add(5 * time.Minute)}
				physDNSMu.Unlock()
				return r.ip, nil
			}
		}
	}

	// Final fallback to system resolver ONLY if it returns a non-Fake-IP IPv4!
	if ips, lerr := net.DefaultResolver.LookupIP(ctx, "ip4", key); lerr == nil {
		for _, ip := range ips {
			if ip4 := ip.To4(); ip4 != nil && !IsClashFakeIP(ip4) {
				return ip4, nil
			}
		}
	}
	return nil, fmt.Errorf("netutil: physical DNS resolve %s failed (possible Clash Fake-IP hijack)", key)
}

func queryUDP53Physical(ctx context.Context, key string) net.IP {
	var txBytes [2]byte
	_, _ = rand.Read(txBytes[:])
	txID := binary.BigEndian.Uint16(txBytes[:])
	query, err := buildDNSQueryA(txID, key)
	if err != nil {
		return nil
	}
	udp, _, err := ListenUDPPhysical(0)
	if err != nil {
		return nil
	}
	defer udp.Close()

	deadline := time.Now().Add(700 * time.Millisecond)
	if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}
	_ = udp.SetDeadline(deadline)

	for _, srv := range physicalDNSServers {
		if dst, rerr := net.ResolveUDPAddr("udp4", srv); rerr == nil {
			_, _ = udp.WriteToUDP(query, dst)
		}
	}

	buf := make([]byte, 1500)
	for time.Now().Before(deadline) {
		if ctx.Err() != nil {
			return nil
		}
		n, _, rerr := udp.ReadFromUDP(buf)
		if rerr != nil {
			break
		}
		if ip := parseDNSResponseA(buf[:n], txID); ip != nil {
			return ip
		}
	}
	return nil
}

func queryAliDoHPhysical(ctx context.Context, key string) net.IP {
	d, _, err := NewPhysicalDialer(1500 * time.Millisecond)
	if err != nil {
		return nil
	}
	tr := &http.Transport{
		DialContext: func(c context.Context, _, addr string) (net.Conn, error) {
			return d.DialContext(c, "tcp4", addr)
		},
		TLSClientConfig:   &tls.Config{ServerName: "dns.alidns.com"},
		DisableKeepAlives: true,
	}
	defer tr.CloseIdleConnections()

	reqURL := "https://223.5.5.5/resolve?name=" + url.QueryEscape(key) + "&type=A"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, reqURL, nil)
	if err != nil {
		return nil
	}
	req.Host = "dns.alidns.com"
	client := &http.Client{Transport: tr, Timeout: 1700 * time.Millisecond}
	resp, err := client.Do(req)
	if err != nil {
		return nil
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, 8192))
	if err != nil {
		return nil
	}
	var parsed struct {
		Status int `json:"Status"`
		Answer []struct {
			Type int    `json:"type"`
			Data string `json:"data"`
		} `json:"Answer"`
	}
	if err := json.Unmarshal(body, &parsed); err != nil || parsed.Status != 0 {
		return nil
	}
	for _, a := range parsed.Answer {
		if a.Type == 1 {
			if ip := net.ParseIP(strings.TrimSpace(a.Data)); ip != nil {
				if ip4 := ip.To4(); ip4 != nil && !ip4.IsLoopback() && !ip4.IsUnspecified() && !IsClashFakeIP(ip4) {
					return ip4
				}
			}
		}
	}
	return nil
}

// ResolveUDPAddrPhysical resolves host:port to a real IPv4 *net.UDPAddr bypassing Clash Fake-IP DNS.
func ResolveUDPAddrPhysical(ctx context.Context, addr string) (*net.UDPAddr, error) {
	host, portStr, err := net.SplitHostPort(strings.TrimSpace(addr))
	if err != nil {
		return nil, err
	}
	if isLoopbackTarget(addr) {
		return net.ResolveUDPAddr("udp4", addr)
	}
	ip, err := ResolveIPv4Physical(ctx, host)
	if err != nil {
		return nil, err
	}
	port, err := net.LookupPort("udp", portStr)
	if err != nil || port <= 0 || port > 65535 {
		return nil, fmt.Errorf("netutil: invalid udp port %q", portStr)
	}
	return &net.UDPAddr{IP: ip, Port: port}, nil
}
