// Copyright (c) 2026 Pangdu (胖嘟).
// Licensed under the GNU General Public License v3.0 (GPL-3.0) or a Pangdu Commercial License.
// PangduStream v1 Client-Pipe Viewer Bridge: dials a remote Windows/macOS PangduStream Host
// with full E2EE (LAN / IPv6 / UDP P2P / PDUR UDP Relay / TCP Relay) and bridges decrypted
// PDS1 media/control/input frames with `pangdu-stream-cap.exe --view-pipe`.

package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"pangdu.local/stream/pkg/pds1"
	"pangdu.local/stream/pkg/stream"
)

type viewerRunConfig struct {
	DirectAddr       string
	DeviceCode       string
	Password         string
	ServerAddr       string
	ExtraServerAddrs []string
	RelayAddr        string
	AuthToken        string
	AuthTokenFile    string
	ViewerExe        string
	CapExeFallback   string
	Preset           string
	NoAudio          bool
	ForceRelay       bool
	Title            string
	HeadlessFrames   int
}

func normalizeDirectAddr(raw string) string {
	s := strings.TrimSpace(raw)
	if s == "" {
		return ""
	}
	if _, _, err := net.SplitHostPort(s); err == nil {
		return s
	}
	return net.JoinHostPort(strings.Trim(s, "[]"), "21128")
}

func resolveViewerExecutable(explicit, fallback string) (string, error) {
	candidates := make([]string, 0, 6)
	if s := strings.TrimSpace(explicit); s != "" {
		candidates = append(candidates, s)
	}
	if s := strings.TrimSpace(fallback); s != "" {
		candidates = append(candidates, s)
	}
	exeName := "pangdu-stream-cap"
	if runtime.GOOS == "windows" {
		exeName += ".exe"
	}
	if selfPath, err := os.Executable(); err == nil {
		dir := filepath.Dir(selfPath)
		candidates = append(candidates,
			filepath.Join(dir, exeName),
			filepath.Join(dir, "..", "..", "win-capture", "bin", exeName),
		)
	}
	for _, c := range candidates {
		if c == "" {
			continue
		}
		if st, err := os.Stat(c); err == nil && !st.IsDir() {
			return c, nil
		}
	}
	return "", fmt.Errorf("viewer helper %s not found; pass -viewer-exe", exeName)
}

type viewerSessionReadyEvent struct {
	Ev         string             `json:"ev"`
	HostName   string             `json:"hostName,omitempty"`
	DeviceCode string             `json:"deviceCode,omitempty"`
	Route      string             `json:"route,omitempty"`
	Endpoint   string             `json:"endpoint,omitempty"`
	Preset     string             `json:"preset,omitempty"`
	Audio      bool               `json:"audio"`
	Width      int                `json:"w,omitempty"`
	Height     int                `json:"h,omitempty"`
	Monitors   []pds1.MonitorInfo `json:"list,omitempty"`
}

type viewerStatsEvent struct {
	Ev          string `json:"ev"`
	RttMs       int64  `json:"rttMs"`
	FpsX10      uint32 `json:"fpsX10"`
	BitrateKbps uint32 `json:"bitrateKbps"`
}

func runViewerMode(parentCtx context.Context, cfg viewerRunConfig) int {
	viewerExe, err := resolveViewerExecutable(cfg.ViewerExe, cfg.CapExeFallback)
	if err != nil {
		fmt.Fprintf(os.Stderr, "PANGDU_VIEWER_ERROR: %v\n", err)
		return 2
	}

	clientName := "Pangdu-PC"
	if hn, herr := os.Hostname(); herr == nil && strings.TrimSpace(hn) != "" {
		clientName = "Pangdu-" + strings.TrimSpace(hn)
	}

	dialCtx, dialCancel := context.WithTimeout(parentCtx, 15*time.Second)
	sess, err := stream.DialClient(dialCtx, stream.ClientConfig{
		DirectAddr:       normalizeDirectAddr(cfg.DirectAddr),
		ServerAddr:       strings.TrimSpace(cfg.ServerAddr),
		ExtraServerAddrs: cfg.ExtraServerAddrs,
		RelayAddr:        strings.TrimSpace(cfg.RelayAddr),
		AuthToken:        cfg.AuthToken,
		AuthTokenFile:    cfg.AuthTokenFile,
		DeviceCode:       strings.TrimSpace(cfg.DeviceCode),
		Password:         cfg.Password,
		ClientName:       clientName,
		WantAudio:        !cfg.NoAudio,
		InitialPreset:    strings.TrimSpace(cfg.Preset),
		ForceRelay:       cfg.ForceRelay,
		Timeout:          12 * time.Second,
	})
	dialCancel()
	if err != nil {
		fmt.Fprintf(os.Stderr, "PANGDU_VIEWER_ERROR: %v\n", err)
		return 2
	}
	defer sess.Close()

	displayHost := strings.TrimSpace(cfg.Title)
	if displayHost == "" {
		displayHost = strings.TrimSpace(sess.HostHello.HostName)
	}
	if displayHost == "" {
		displayHost = strings.TrimSpace(sess.HostHello.DeviceCode)
	}
	if displayHost == "" {
		displayHost = sess.Endpoint
	}

	connInfo, _ := json.Marshal(map[string]string{
		"host":     displayHost,
		"route":    sess.Route,
		"endpoint": sess.Endpoint,
	})
	fmt.Fprintf(os.Stderr, "PANGDU_VIEWER_CONNECTED: %s\n", string(connInfo))

	ctx, cancel := context.WithCancel(parentCtx)
	defer cancel()

	viewerArgs := []string{"--view-pipe", "--title", displayHost}
	if cfg.NoAudio {
		viewerArgs = append(viewerArgs, "--no-audio")
	}
	if cfg.HeadlessFrames > 0 {
		viewerArgs = append(viewerArgs, "--headless", "--max-frames", fmt.Sprintf("%d", cfg.HeadlessFrames))
	}

	cmd := exec.CommandContext(ctx, viewerExe, viewerArgs...)
	viewerStdin, err := cmd.StdinPipe()
	if err != nil {
		fmt.Fprintf(os.Stderr, "PANGDU_VIEWER_ERROR: open viewer stdin: %v\n", err)
		return 3
	}
	viewerStdout, err := cmd.StdoutPipe()
	if err != nil {
		fmt.Fprintf(os.Stderr, "PANGDU_VIEWER_ERROR: open viewer stdout: %v\n", err)
		return 3
	}
	cmd.Stderr = os.Stderr

	if err := cmd.Start(); err != nil {
		fmt.Fprintf(os.Stderr, "PANGDU_VIEWER_ERROR: launch viewer helper: %v\n", err)
		return 3
	}

	var pipeMu sync.Mutex
	writeViewerFrame := func(f pds1.Frame) error {
		pipeMu.Lock()
		defer pipeMu.Unlock()
		return pds1.WriteFrame(viewerStdin, f)
	}
	writeViewerJSON := func(v any) error {
		payload, jerr := json.Marshal(v)
		if jerr != nil {
			return jerr
		}
		return writeViewerFrame(pds1.Frame{
			Type:        pds1.FrameControlEvent,
			TimestampUs: pds1.MonotonicMicros(),
			Payload:     payload,
		})
	}

	// Send initial session metadata & monitor list immediately so the viewer UI hydrates on Frame 0.
	initialPreset := strings.TrimSpace(cfg.Preset)
	if initialPreset == "" {
		switch sess.Route {
		case "relay", "relay_udp":
			initialPreset = "ultra_smooth"
		case "p2p_udp":
			initialPreset = "eco"
		default:
			initialPreset = "balanced"
		}
	}
	_ = writeViewerJSON(viewerSessionReadyEvent{
		Ev:         "session_ready",
		HostName:   displayHost,
		DeviceCode: sess.HostHello.DeviceCode,
		Route:      sess.Route,
		Endpoint:   sess.Endpoint,
		Preset:     initialPreset,
		Audio:      !cfg.NoAudio,
		Width:      sess.AuthResp.Width,
		Height:     sess.AuthResp.Height,
		Monitors:   sess.HostHello.Monitors,
	})

	var wg sync.WaitGroup

	// 1. Downlink pump: encrypted remote Host -> viewer stdin
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			f, rerr := sess.Conn.ReadEncrypted()
			if rerr != nil {
				if ctx.Err() == nil {
					_ = writeViewerJSON(pds1.ControlEvent{
						Ev:      "disconnected",
						Message: rerr.Error(),
					})
				}
				pipeMu.Lock()
				_ = viewerStdin.Close()
				pipeMu.Unlock()
				cancel()
				return
			}
			switch f.Type {
			case pds1.FrameVideoH264, pds1.FrameAudioADPCM, pds1.FrameControlEvent:
				if werr := writeViewerFrame(f); werr != nil {
					cancel()
					return
				}
			case pds1.FramePong:
				if sendTs, fpsX10, kbps, perr := pds1.DecodePongPayload(f.Payload); perr == nil {
					nowUs := pds1.MonotonicMicros()
					var rttMs int64
					if nowUs >= sendTs {
						rttMs = int64((nowUs - sendTs) / 1000)
					}
					_ = writeViewerJSON(viewerStatsEvent{
						Ev:          "stats",
						RttMs:       rttMs,
						FpsX10:      fpsX10,
						BitrateKbps: kbps,
					})
				}
			}
		}
	}()

	// 2. Uplink pump: viewer stdout -> encrypted remote Host
	wg.Add(1)
	go func() {
		defer wg.Done()
		for {
			f, rerr := pds1.ReadFrame(viewerStdout)
			if rerr != nil {
				if !errors.Is(rerr, io.EOF) && ctx.Err() == nil {
					fmt.Fprintf(os.Stderr, "[viewer] stdout pipe closed: %v\n", rerr)
				}
				cancel()
				_ = sess.Close()
				return
			}
			switch f.Type {
			case pds1.FrameInputEvent, pds1.FrameControlCmd, pds1.FramePing:
				if werr := sess.Conn.WriteEncrypted(f); werr != nil {
					cancel()
					return
				}
			}
		}
	}()

	// 3. Periodic RTT & stats probe
	wg.Add(1)
	go func() {
		defer wg.Done()
		ticker := time.NewTicker(1500 * time.Millisecond)
		defer ticker.Stop()
		// Immediate first ping after short settle
		select {
		case <-ctx.Done():
			return
		case <-time.After(350 * time.Millisecond):
			_, _ = sess.SendPing()
		}
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				if _, perr := sess.SendPing(); perr != nil {
					return
				}
			}
		}
	}()

	waitErr := cmd.Wait()
	cancel()
	_ = sess.Close()
	pipeMu.Lock()
	_ = viewerStdin.Close()
	pipeMu.Unlock()
	wg.Wait()

	if waitErr != nil && parentCtx.Err() == nil {
		if ee, ok := waitErr.(*exec.ExitError); ok && ee.ExitCode() != 0 {
			return ee.ExitCode()
		}
	}
	return 0
}
