# Changelog

## v0.014-cleanroom (2026-12-29)

### Highlights
- **Same-Account Automatic PC Discovery (Plan A · Zero-Password Server Directory)**:
  - Portal `/api/v1/devices` (`POST /heartbeat`, `GET /`, `DELETE /{device_code}`) backed by SQLite `005_account_devices.sql` with strict per-user isolation, 180s online TTL, and hard `400 password_forbidden` rejection of any password field.
  - Windows companion automatically reports signed-in heartbeats (LAN IPv4, Global IPv6, Tailscale Mesh IP, ports); Android `DeviceHubScreen` renders an automatic same-account PC list with 1-tap connect for paired PCs, single-prompt first-time password bind for new phones, and remote unbind.
- **Mandatory-Login Relay Auth (`pdt1`) & Zero-Hardcoded-Endpoint Clients**:
  - Short-lived HMAC-SHA256 `pdt1` tickets enforced on both `pangdu-stream-server` (`-require-auth`) and `pangdu_relay` (`--require-auth`) with per-IP limits, per-user quotas, and `device_code_in_use` anti-hijack.
  - Strict admin-only per-user beta grants and dynamic role-based relay provisioning; all production clients stripped of hardcoded IPs/keys/personal defaults.
- **5-Platform Automated Cloud Builds Verified Green (`ci.yml`, `release.yml`, `apple-build.yml`)**:
  - Linux `pangdu-stream-server`, Windows companion (1,500+ checks + ZXing QR on English `windows-latest`), Android (72+ unit tests + R8 ARM64), macOS (`arm64` 5.9 MB + `x86_64` 6.4 MB `.dmg`/`.zip` on `macos-latest`), and iOS unsigned `.ipa` (168 KB).
  - Open-source repository uses Pangdu Dog branding exclusively with zero private character artwork (`verify_opensource_clean.py`).
- **100% Clean-Room Bidirectional `PangduStream v1` (`PDS1` + `PDSR1`) 60FPS + Audio Engine (GNU GPL-3.0 + Commercial Dual-License, Zero-AGPL)**:
  - **Windows C++17 `pangdu-stream-cap.exe`** (~430 KB, zero third-party DLLs): DXGI Desktop Duplication (`2.4 ms`) + Media Foundation GPU H.264 (`10.7 ms`, **76+ FPS @ 1080p**) + WASAPI IMA-ADPCM Audio (with 0 kbps silence suppression) + Per-Monitor V2 DPI Win32 `SendInput`.
  - **Pure Go 1.26 stdlib `net-engine/`** (zero external deps): X25519 + HKDF-SHA256 + AES-256-GCM E2EE (`7.9993` bits/byte ciphertext entropy), **PDUR Stateless UDP Blind Relay (`:21126/:21129`)**, **PDU1 v2 Inline XOR-FEC (`K=4`)**, **Global Unicast IPv6 Two-Way UDP Hole Punching (`p2p_v6`)**, **Pure-stdlib UPnP IGD + NAT-PMP Automatic Router Port Mapping**, **128-Socket Dual-Side Birthday-Paradox + Symmetric-NAT Stride IPv4 UDP Hole Punching (`PunchUDPMulti`)**, **Pre-Punched Warm Tunnel Pool (`WarmPunchPool`)**, **Continuous Periodic DISCO Background Relay → Direct Hot-Upgrade**, **Zero-Root E2EE PC-to-Phone Reverse Control (`PDSR1`)**, **Windows `IP_UNICAST_IF` Physical-NIC binding (blocks Clash/Mihomo TUN `198.18.0.0/15`)**, Tailscale/Headscale `100.64.x.x` Mesh auto-direct, and single **3.0 MB** static Linux server.
  - **Android Native MediaCodec Viewer**: GPU `TextureView` + `Matrix` 0-pixel-error 50%–400% zoom, full-bleed display cutout support, 2.6× `PixelCopy` Loupe, full PC keyboard + Chinese IME bar, multi-monitor switching, live RTT/FPS/Mbps HUD.
  - **macOS & iOS Native Swift Engines**: `ScreenCaptureKit` + `VideoToolbox` + `Metal` + `CryptoKit` with automated GitHub Actions build workflow (`apple-build.yml`).
- **Editorial "Morning Mist" UI & R8 + ART Baseline Profile Silkiness**:
  - Refined light ("Morning Mist") & layered obsidian dark design system (`MuseDesign.kt`, `Theme.kt`), `AnimatedContent` spring subpage transitions, press-scale haptic feedback, `LazyColumn` virtualized main tabs, nodpi WebP avatar assets (37× RAM reduction), and R8 + `baseline.prof` build (~34.6 MB ARM64 APK).
- **Hardened Self-Hosted Portal & Admin-Only Beta Distribution**:
  - Registered users default to `stable` and can apply for beta access across Web, Android, and Windows; only TOTP-verified admins (`admin_cli.py`) can upload builds, review applications, grant per-user downloads, or revoke access.
  - Optional no-SMTP registration mode (`PANGDU_ALLOW_NO_SMTP=1`) for private deployments.
- **AI Workbench (`Spaces & Artifacts`), Multi-PC AI CLI Commander, Optional Plugin Registry & One-Click `server/install.sh` (`pangdu://setup?...`)**.
