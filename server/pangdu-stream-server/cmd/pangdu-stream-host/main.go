// Copyright (c) 2026 Pangdu (胖嘟).
// Licensed under the GNU General Public License v3.0 (GPL-3.0) or a Pangdu Commercial License.
// PangduStream v1 Host Daemon (Windows / macOS / Cross-Platform).

package main

import (
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/signal"
	"strings"
	"syscall"

	"pangdu.local/stream/pkg/netutil"
	"pangdu.local/stream/pkg/stream"
)

// SHA-256 of the revoked legacy macOS fixed default password (lowercased).
const legacyRevokedDefaultHashHex = "d3ee7763249af95d30a30eef3966af75785356aba684cd1d9f10e90bc80f61e2"

func isRevokedLegacyPassword(pw string) bool {
	sum := sha256.Sum256([]byte(strings.ToLower(strings.TrimSpace(pw))))
	return hex.EncodeToString(sum[:]) == legacyRevokedDefaultHashHex
}

func validateHostPassword(pw string) error {
	clean := strings.TrimSpace(pw)
	if len(clean) < 4 {
		return errors.New("access password must be at least 4 characters (use -password-stdin or -password-file)")
	}
	if isRevokedLegacyPassword(clean) {
		return errors.New("refusing to start with revoked legacy default password; rotate your host access password before starting remote access")
	}
	return nil
}

func validateClientPassword(pw string) error {
	clean := strings.TrimSpace(pw)
	if len(clean) < 4 {
		return errors.New("access password must be at least 4 characters (use -password-stdin or -password-file)")
	}
	return nil
}

func resolvePasswordWithValidator(flagPw string, useStdin bool, pwFile string, stdin io.Reader, validate func(string) error) (string, bool, error) {
	if useStdin {
		if stdin == nil {
			return "", false, errors.New("-password-stdin requested without readable stdin")
		}
		reader := bufio.NewReader(io.LimitReader(stdin, 4096))
		line, err := reader.ReadString('\n')
		if err != nil && !errors.Is(err, io.EOF) {
			return "", false, fmt.Errorf("read password from stdin: %w", err)
		}
		pw := strings.TrimSpace(strings.TrimRight(line, "\r\n"))
		return pw, false, validate(pw)
	}
	if path := strings.TrimSpace(pwFile); path != "" {
		raw, err := os.ReadFile(path)
		if err != nil {
			return "", false, fmt.Errorf("read password file %q: %w", path, err)
		}
		pw := strings.TrimSpace(string(raw))
		return pw, false, validate(pw)
	}
	pw := strings.TrimSpace(flagPw)
	return pw, pw != "", validate(pw)
}

func resolvePassword(flagPw string, useStdin bool, pwFile string, stdin io.Reader) (string, bool, error) {
	return resolvePasswordWithValidator(flagPw, useStdin, pwFile, stdin, validateHostPassword)
}

func main() {
	var (
		listenAddr     = flag.String("listen", ":21128", "Direct TCP listen address for LAN / Tailscale Mesh")
		deviceCode     = flag.String("device-code", "", "Host device code")
		password       = flag.String("password", "", "Deprecated: access password on CLI (prefer -password-stdin or -password-file)")
		passwordStdin  = flag.Bool("password-stdin", false, "Read access password from first line of stdin (recommended; hidden from process list)")
		passwordFile   = flag.String("password-file", "", "Read access password from a 0600 file (hidden from process list)")
		hostName       = flag.String("host-name", "", "Host display name (defaults to OS hostname)")
		serverAddr     = flag.String("server", "", "Optional pangdu-stream-server TCP signaling address (e.g. host:21126)")
		extraServers   = flag.String("extra-servers", "", "Optional comma-separated extra signaling server addresses")
		relayAddr      = flag.String("relay", "", "Optional explicit blind relay TCP address (e.g. host:21127)")
		stunAddr       = flag.String("stun", "", "Optional STUN UDP address (defaults to -server when set)")
		authTokenFile  = flag.String("auth-token-file", os.Getenv("PANGDU_RELAY_TICKET_FILE"), "Optional file containing short-lived pdt1 relay auth ticket")
		capExe         = flag.String("cap-exe", "", "Path to pangdu-stream-cap.exe (spawned with --pipe)")
		synthetic      = flag.Bool("synthetic", false, "Enable headless synthetic Annex-B H.264 + ADPCM stream mode")
		syntheticFPS   = flag.Int("synthetic-fps", 0, "Override synthetic FPS (0 = follow client quality preset)")
		syntheticAudio = flag.Bool("synthetic-audio", true, "Emit synthetic IMA-ADPCM blocks in synthetic mode")
		viewMode       = flag.Bool("view", false, "Run as graphical PC-to-PC remote desktop viewer client (spawns viewer --view-pipe)")
		directAddr     = flag.String("direct", "", "Viewer mode: direct host address (ip or ip:21128); tried first when combined with -server")
		viewerExe      = flag.String("viewer-exe", "", "Viewer mode: path to pangdu-stream-cap.exe (defaults to -cap-exe or sibling executable)")
		preset         = flag.String("preset", "", "Viewer mode: initial quality preset (ultra_smooth|eco|balanced|original; empty=auto)")
		noAudio        = flag.Bool("no-audio", false, "Viewer mode: disable remote audio playback")
		forceRelay     = flag.Bool("force-relay", false, "Viewer mode: skip LAN/P2P and force blind E2EE relay")
		viewTitle      = flag.String("title", "", "Viewer mode: optional window title target label")
		headlessFrames = flag.Int("headless-frames", 0, "Viewer mode: headless verification decoding N frames then exiting")
	)
	flag.Parse()

	var extras []string
	for _, part := range strings.Split(*extraServers, ",") {
		if p := strings.TrimSpace(part); p != "" {
			extras = append(extras, p)
		}
	}

	if *viewMode {
		resolvedPassword, usedCliFlag, err := resolvePasswordWithValidator(*password, *passwordStdin, *passwordFile, os.Stdin, validateClientPassword)
		if err != nil {
			fmt.Fprintf(os.Stderr, "PANGDU_VIEWER_ERROR: %v\n", err)
			os.Exit(2)
		}
		if usedCliFlag {
			log.Printf("WARNING: passing -password on command line is deprecated; use -password-stdin or -password-file")
		}
		ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
		defer stop()
		code := runViewerMode(ctx, viewerRunConfig{
			DirectAddr:       *directAddr,
			DeviceCode:       *deviceCode,
			Password:         resolvedPassword,
			ServerAddr:       *serverAddr,
			ExtraServerAddrs: extras,
			RelayAddr:        *relayAddr,
			AuthToken:        os.Getenv("PANGDU_RELAY_TICKET"),
			AuthTokenFile:    *authTokenFile,
			ViewerExe:        *viewerExe,
			CapExeFallback:   *capExe,
			Preset:           *preset,
			NoAudio:          *noAudio,
			ForceRelay:       *forceRelay,
			Title:            *viewTitle,
			HeadlessFrames:   *headlessFrames,
		})
		os.Exit(code)
	}

	resolvedPassword, usedCliFlag, err := resolvePassword(*password, *passwordStdin, *passwordFile, os.Stdin)
	if err != nil {
		log.Fatalf("pangdu-stream-host password check failed: %v", err)
	}
	if usedCliFlag {
		log.Printf("WARNING: passing -password on command line is deprecated and visible to local process listings; use -password-stdin or -password-file")
	}

	host := stream.NewHost(stream.HostConfig{
		ListenAddr:       *listenAddr,
		DeviceCode:       *deviceCode,
		Password:         resolvedPassword,
		HostName:         *hostName,
		ServerAddr:       *serverAddr,
		ExtraServerAddrs: extras,
		RelayAddr:        *relayAddr,
		STUNAddr:         *stunAddr,
		AuthToken:        os.Getenv("PANGDU_RELAY_TICKET"),
		AuthTokenFile:    *authTokenFile,
		CapExe:           *capExe,
		Synthetic:        *synthetic,
		SyntheticFPS:     *syntheticFPS,
		SyntheticAudio:   *syntheticAudio,
	})

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if err := host.Start(ctx); err != nil {
		log.Fatalf("pangdu-stream-host failed to start: %v", err)
	}

	lanIPs := netutil.PhysicalIPv4Strings()
	meshIP := ""
	if ip, _, err := netutil.DetectMeshIPv4(); err == nil && ip != nil {
		meshIP = ip.String()
	}
	log.Printf("pangdu-stream-host listening on %s (code=%s synthetic=%v capExe=%q lan=%v mesh=%q server=%q)",
		host.ListenAddr(), *deviceCode, *synthetic, *capExe, lanIPs, meshIP, *serverAddr)

	<-ctx.Done()
	log.Printf("shutting down pangdu-stream-host...")
	_ = host.Close()
}
