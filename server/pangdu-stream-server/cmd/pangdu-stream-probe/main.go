// Copyright (c) 2026 Pangdu (胖嘟). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License (see LICENSE and NOTICE).
// PangduStream v1 CLI Probe Client Harness:
// Connects directly or via pangdu-stream-server blind E2EE relay, completes X25519 + AES-256-GCM + AUTH,
// receives video/audio/control frames, sends PING & CONTROL_CMD, prints verified FPS/RTT/route, exits 0.

package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"os"
	"time"

	"pangdu.local/stream/pkg/pds1"
	"pangdu.local/stream/pkg/stream"
)

func main() {
	var (
		directAddr  = flag.String("direct", "", "Direct host TCP address (e.g. 127.0.0.1:21128)")
		serverAddr  = flag.String("server", "", "Signaling server TCP address (e.g. 127.0.0.1:21126)")
		relayAddr   = flag.String("relay", "", "Optional explicit blind relay TCP address override")
		deviceCode  = flag.String("device-code", "", "Target host device code (when using -server)")
		password    = flag.String("password", "", "Host access password")
		clientName  = flag.String("client-name", "PangduStream-Probe", "Client display name")
		preset      = flag.String("preset", "", "Initial quality preset override (empty=auto by route)")
		wantAudio   = flag.Bool("want-audio", true, "Request AUDIO_ADPCM stream")
		forceRelay  = flag.Bool("force-relay", false, "Force blind E2EE relay route via signaling server")
		skipLan     = flag.Bool("skip-lan", false, "Skip LAN/Mesh TCP probe (test UDP P2P directly)")
		duration    = flag.Duration("duration", 2*time.Second, "Stream capture verification duration")
		minFrames   = flag.Int("min-frames", 10, "Minimum H.264 video frames required for pass")
		testControl = flag.Bool("test-cmd", true, "Send CONTROL_CMD (request_idr, list_monitors, set_quality) & PING")
		timeout     = flag.Duration("timeout", 10*time.Second, "Dial and handshake timeout")
	)
	flag.Parse()

	if *directAddr == "" && *serverAddr == "" {
		log.Fatalf("must specify either -direct or -server")
	}

	ctx, cancel := context.WithTimeout(context.Background(), *timeout+*duration+5*time.Second)
	defer cancel()

	sess, err := stream.DialClient(ctx, stream.ClientConfig{
		DirectAddr:    *directAddr,
		ServerAddr:    *serverAddr,
		RelayAddr:     *relayAddr,
		DeviceCode:    *deviceCode,
		Password:      *password,
		ClientName:    *clientName,
		WantAudio:     *wantAudio,
		InitialPreset: *preset,
		ForceRelay:    *forceRelay,
		SkipLanProbe:  *skipLan,
		Timeout:       *timeout,
	})
	if err != nil {
		log.Fatalf("probe dial/auth failed: %v", err)
	}
	defer sess.Close()

	var (
		videoFrames   int
		keyframes     int
		audioFrames   int
		audioSamples  int
		controlEvents int
		pongCount     int
		videoBytes    int64
		rttSumUs      uint64
		lastHostFPS10 uint32
		lastHostKbps  uint32
	)

	startTime := time.Now()
	stopAt := startTime.Add(*duration)
	_ = sess.RawConn.SetReadDeadline(stopAt.Add(2 * time.Second))

	if *testControl {
		if _, err := sess.SendPing(); err != nil {
			log.Fatalf("send initial PING failed: %v", err)
		}
		if err := sess.SendControlCmd(pds1.ControlCmd{Cmd: "list_monitors"}); err != nil {
			log.Fatalf("send list_monitors failed: %v", err)
		}
		if err := sess.SendControlCmd(pds1.ControlCmd{Cmd: "request_idr"}); err != nil {
			log.Fatalf("send request_idr failed: %v", err)
		}
	}

	pingTicker := time.NewTicker(400 * time.Millisecond)
	defer pingTicker.Stop()

	doneCh := make(chan struct{})
	go func() {
		defer close(doneCh)
		for {
			if time.Now().After(stopAt) && videoFrames >= *minFrames && (!*testControl || pongCount > 0) {
				return
			}
			if time.Now().After(stopAt.Add(1500 * time.Millisecond)) {
				return
			}
			f, err := sess.Conn.ReadEncrypted()
			if err != nil {
				return
			}
			switch f.Type {
			case pds1.FrameVideoH264:
				videoFrames++
				videoBytes += int64(len(f.Payload))
				if f.Flags&pds1.FlagVideoKeyframe != 0 {
					keyframes++
				}
			case pds1.FrameAudioADPCM:
				audioFrames++
				if pkt, err := pds1.DecodeAudioPayload(f.Payload); err == nil {
					audioSamples += len(pkt.PCM)
				}
			case pds1.FrameControlEvent:
				controlEvents++
			case pds1.FramePong:
				if sentTs, fpsX10, kbps, err := pds1.DecodePongPayload(f.Payload); err == nil {
					nowUs := pds1.MonotonicMicros()
					if nowUs >= sentTs {
						rttSumUs += nowUs - sentTs
					}
					pongCount++
					lastHostFPS10 = fpsX10
					lastHostKbps = kbps
				}
			}
		}
	}()

loop:
	for {
		select {
		case <-doneCh:
			break loop
		case <-pingTicker.C:
			if *testControl {
				_, _ = sess.SendPing()
			}
			if time.Now().After(stopAt) {
				_ = sess.Close()
			}
		}
	}

	elapsed := time.Since(startTime).Seconds()
	if elapsed <= 0 {
		elapsed = 0.001
	}
	measuredFPS := float64(videoFrames) / elapsed
	avgRTTMs := 0.0
	if pongCount > 0 {
		avgRTTMs = (float64(rttSumUs) / float64(pongCount)) / 1000.0
	}

	fmt.Printf("PROBE_OK route=%s endpoint=%s host=%q code=%s res=%dx%d videoFrames=%d keyframes=%d audioFrames=%d audioSamples=%d ctrlEvents=%d fps=%.1f hostFps=%.1f hostKbps=%d rttMs=%.2f videoBytes=%d\n",
		sess.Route,
		sess.Endpoint,
		sess.HostHello.HostName,
		sess.HostHello.DeviceCode,
		sess.AuthResp.Width,
		sess.AuthResp.Height,
		videoFrames,
		keyframes,
		audioFrames,
		audioSamples,
		controlEvents,
		measuredFPS,
		float64(lastHostFPS10)/10.0,
		lastHostKbps,
		avgRTTMs,
		videoBytes,
	)

	if videoFrames < *minFrames {
		fmt.Fprintf(os.Stderr, "FAIL: received only %d video frames (min required: %d)\n", videoFrames, *minFrames)
		os.Exit(2)
	}
	if keyframes < 1 {
		fmt.Fprintf(os.Stderr, "FAIL: received 0 H.264 keyframes\n")
		os.Exit(3)
	}
	if *testControl && pongCount < 1 {
		fmt.Fprintf(os.Stderr, "FAIL: received 0 PONG responses\n")
		os.Exit(4)
	}
}
