// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Windows-specific Winsock IP_UNICAST_IF helper so physical-NIC sockets bypass lower-metric
// Clash/Mihomo/Wintun TUN default routes (0.0.0.0/0 metric 0) at the kernel level.

//go:build windows

package netutil

import (
	"context"
	"encoding/binary"
	"fmt"
	"net"
	"syscall"
)

const (
	winIPUnicastIf   = 31 // IPPROTO_IP / IP_UNICAST_IF (network byte order)
	winIPProtoIPv6   = 41 // IPPROTO_IPV6 (ws2ipdef.h)
	winIPv6UnicastIf = 31 // IPPROTO_IPV6 / IPV6_UNICAST_IF (host byte order)
)

func findInterfaceIndexForIPv4(target net.IP) int {
	ip4 := target.To4()
	if ip4 == nil {
		return 0
	}
	ifaces, err := net.Interfaces()
	if err != nil {
		return 0
	}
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
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip != nil && ip4.Equal(ip.To4()) {
				return iface.Index
			}
		}
	}
	return 0
}

func findInterfaceIndexForIPv6(target net.IP) int {
	if target == nil || target.To4() != nil {
		return 0
	}
	ip16 := target.To16()
	if ip16 == nil {
		return 0
	}
	ifaces, err := net.Interfaces()
	if err != nil {
		return 0
	}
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
		for _, a := range addrs {
			var ip net.IP
			switch v := a.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip != nil && ip.To4() == nil && ip16.Equal(ip.To16()) {
				return iface.Index
			}
		}
	}
	return 0
}

func ipUnicastIfValue(ifIdx int) int {
	// Winsock IP_UNICAST_IF expects the 32-bit interface index in network byte order (big-endian).
	var b [4]byte
	binary.BigEndian.PutUint32(b[:], uint32(ifIdx))
	return int(binary.LittleEndian.Uint32(b[:]))
}

func makePhysicalControl(physIP net.IP) func(network, address string, c syscall.RawConn) error {
	ifIdx := findInterfaceIndexForIPv4(physIP)
	if ifIdx <= 0 {
		return nil
	}
	optVal := ipUnicastIfValue(ifIdx)
	return func(network, address string, c syscall.RawConn) error {
		_ = c.Control(func(fd uintptr) {
			// Best-effort: if the host OS restricts IP_UNICAST_IF, source-IP binding still succeeds.
			_ = syscall.SetsockoptInt(syscall.Handle(fd), syscall.IPPROTO_IP, winIPUnicastIf, optVal)
		})
		return nil
	}
}

func makePhysicalIPv6Control(physIP6 net.IP) func(network, address string, c syscall.RawConn) error {
	ifIdx := findInterfaceIndexForIPv6(physIP6)
	if ifIdx <= 0 {
		return nil
	}
	// Winsock IPV6_UNICAST_IF expects the interface index in HOST byte order (plain int).
	return func(network, address string, c syscall.RawConn) error {
		_ = c.Control(func(fd uintptr) {
			_ = syscall.SetsockoptInt(syscall.Handle(fd), winIPProtoIPv6, winIPv6UnicastIf, ifIdx)
		})
		return nil
	}
}

func listenUDPOnPhysicalIP(physIP net.IP, port int) (*net.UDPConn, error) {
	lc := net.ListenConfig{Control: makePhysicalControl(physIP)}
	pc, err := lc.ListenPacket(context.Background(), "udp4", fmt.Sprintf("%s:%d", physIP.String(), port))
	if err != nil {
		return nil, err
	}
	uc, ok := pc.(*net.UDPConn)
	if !ok {
		_ = pc.Close()
		return nil, fmt.Errorf("netutil: unexpected packet conn type %T", pc)
	}
	return uc, nil
}

func listenUDP6OnPhysicalIP(physIP6 net.IP, port int) (*net.UDPConn, error) {
	lc := net.ListenConfig{Control: makePhysicalIPv6Control(physIP6)}
	pc, err := lc.ListenPacket(context.Background(), "udp6", fmt.Sprintf("[%s]:%d", physIP6.String(), port))
	if err != nil {
		return nil, err
	}
	uc, ok := pc.(*net.UDPConn)
	if !ok {
		_ = pc.Close()
		return nil, fmt.Errorf("netutil: unexpected packet conn type %T", pc)
	}
	return uc, nil
}
