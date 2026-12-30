// Copyright (c) 2026 Pangdu (胖嘟). Licensed under the GNU General Public License v3.0
// or a Pangdu Commercial License.

package netutil

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestIsPublicRoutableIPv4(t *testing.T) {
	if !IsPublicRoutableIPv4(net.ParseIP("114.114.114.114")) {
		t.Fatal("expected 114.114.114.114 to be public")
	}
	for _, priv := range []string{"127.0.0.1", "10.0.0.1", "172.16.5.1", "192.168.1.1", "100.64.0.1", "198.18.0.1"} {
		if IsPublicRoutableIPv4(net.ParseIP(priv)) {
			t.Fatalf("expected %s to NOT be public routable", priv)
		}
	}
}

func TestNatPmpExternalIPAndMapRoundTrip(t *testing.T) {
	srv, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("listen mock natpmp: %v", err)
	}
	defer srv.Close()

	go func() {
		buf := make([]byte, 64)
		for {
			n, cli, rerr := srv.ReadFromUDP(buf)
			if rerr != nil {
				return
			}
			if n >= 2 && buf[0] == 0 && buf[1] == 0 {
				// External IP = 203.0.113.42
				resp := make([]byte, 12)
				resp[0], resp[1] = 0, 128
				resp[8], resp[9], resp[10], resp[11] = 203, 0, 113, 42
				_, _ = srv.WriteToUDP(resp, cli)
			} else if n >= 12 && buf[0] == 0 && buf[1] == 1 {
				intPort := binary.BigEndian.Uint16(buf[4:6])
				lease := binary.BigEndian.Uint32(buf[8:12])
				resp := make([]byte, 16)
				resp[0], resp[1] = 0, 129
				binary.BigEndian.PutUint16(resp[8:10], intPort)
				binary.BigEndian.PutUint16(resp[10:12], intPort)
				binary.BigEndian.PutUint32(resp[12:16], lease)
				_, _ = srv.WriteToUDP(resp, cli)
			}
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()

	pm := NewPortMapper()
	pm.mu.Lock()
	pm.discovered = true
	pm.discoveredAt = time.Now()
	pm.natpmpGW = srv.LocalAddr().String()
	pm.mu.Unlock()

	m, err := pm.MapUDP(ctx, 41234, 1800)
	if err != nil {
		t.Fatalf("MapUDP via mock NAT-PMP failed: %v", err)
	}
	if m.Protocol != "natpmp" || m.ExternalAddr() != "203.0.113.42:41234" {
		t.Fatalf("unexpected mapping: %+v", m)
	}
}

func TestUPnPIGDDiscoveryAndMapRoundTrip(t *testing.T) {
	var addCalled atomic.Bool
	var delCalled atomic.Bool

	mux := http.NewServeMux()
	mux.HandleFunc("/rootDesc.xml", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/xml")
		_, _ = io.WriteString(w, `<?xml version="1.0"?><root><device><serviceList><service>`+
			`<serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType>`+
			`<controlURL>/ctl/IPConn</controlURL></service></serviceList></device></root>`)
	})
	mux.HandleFunc("/ctl/IPConn", func(w http.ResponseWriter, r *http.Request) {
		act := r.Header.Get("SOAPACTION")
		switch {
		case strings.Contains(act, "GetExternalIPAddress"):
			_, _ = io.WriteString(w, `<u:GetExternalIPAddressResponse><NewExternalIPAddress>198.51.100.88</NewExternalIPAddress></u:GetExternalIPAddressResponse>`)
		case strings.Contains(act, "AddPortMapping"):
			addCalled.Store(true)
			_, _ = io.WriteString(w, `<u:AddPortMappingResponse/>`)
		case strings.Contains(act, "DeletePortMapping"):
			delCalled.Store(true)
			_, _ = io.WriteString(w, `<u:DeletePortMappingResponse/>`)
		default:
			w.WriteHeader(http.StatusBadRequest)
		}
	})
	ts := httptest.NewServer(mux)
	defer ts.Close()

	ssdpSrv, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.ParseIP("127.0.0.1"), Port: 0})
	if err != nil {
		t.Fatalf("listen mock ssdp: %v", err)
	}
	defer ssdpSrv.Close()

	go func() {
		buf := make([]byte, 2048)
		for {
			n, cli, rerr := ssdpSrv.ReadFromUDP(buf)
			if rerr != nil {
				return
			}
			if strings.Contains(string(buf[:n]), "M-SEARCH") {
				resp := fmt.Sprintf("HTTP/1.1 200 OK\r\nLOCATION: %s/rootDesc.xml\r\nST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n", ts.URL)
				_, _ = ssdpSrv.WriteToUDP([]byte(resp), cli)
			}
		}
	}()

	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	pm := NewPortMapper()
	cURL, svc, extIP, err := pm.discoverUPnPAddr(ctx, "127.0.0.1", ssdpSrv.LocalAddr().String())
	if err != nil {
		t.Fatalf("discoverUPnPAddr failed: %v", err)
	}
	if !strings.HasSuffix(cURL, "/ctl/IPConn") || !strings.Contains(svc, "WANIPConnection:1") || extIP.String() != "198.51.100.88" {
		t.Fatalf("unexpected discovery: url=%s svc=%s ext=%v", cURL, svc, extIP)
	}

	pm.mu.Lock()
	pm.discovered = true
	pm.discoveredAt = time.Now()
	pm.localIP = "127.0.0.1"
	pm.upnpCtrlURL = cURL
	pm.upnpService = svc
	pm.externalIP = extIP
	pm.mu.Unlock()

	m, err := pm.MapUDP(ctx, 45678, 1800)
	if err != nil {
		t.Fatalf("MapUDP via mock UPnP failed: %v", err)
	}
	if m.Protocol != "upnp" || m.ExternalAddr() != "198.51.100.88:45678" || !addCalled.Load() {
		t.Fatalf("unexpected upnp map result: %+v addCalled=%v", m, addCalled.Load())
	}
	pm.UnmapUDP(m)
	if !delCalled.Load() {
		t.Fatal("expected DeletePortMapping on UnmapUDP")
	}
}
