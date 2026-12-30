// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// Non-Windows physical-NIC UDP binding fallback.

//go:build !windows

package netutil

import (
	"net"
	"syscall"
)

func makePhysicalControl(_ net.IP) func(network, address string, c syscall.RawConn) error {
	return nil
}

func makePhysicalIPv6Control(_ net.IP) func(network, address string, c syscall.RawConn) error {
	return nil
}

func listenUDPOnPhysicalIP(physIP net.IP, port int) (*net.UDPConn, error) {
	return net.ListenUDP("udp4", &net.UDPAddr{IP: physIP, Port: port})
}

func listenUDP6OnPhysicalIP(physIP6 net.IP, port int) (*net.UDPConn, error) {
	return net.ListenUDP("udp6", &net.UDPAddr{IP: physIP6, Port: port})
}
