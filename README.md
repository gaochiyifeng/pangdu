<div align="center">
  <img src="desktop-windows/pangdu-dog.png" alt="Pangdu" width="112" />
  <h1>Pangdu</h1>
  <p>Cross-platform 60FPS remote desktop, mobile-to-PC AI CLI control, and multi-model AI workspace.</p>

  **English** · [简体中文](README_ZH.md) · [Releases](https://github.com/gaochiyifeng/pangdu/releases) · [Protocol Spec](stream-engine/PROTOCOL.md) · [Build Guide](docs/MULTI_PLATFORM_BUILD.md) · [Architecture & Security](docs/ARCHITECTURE_AND_SECURITY.md)
</div>

---

**Pangdu** combines a mobile multi-model AI client, on-device Android automation, remote orchestration of desktop AI coding CLIs, and bidirectional hardware-accelerated remote desktop (`PangduStream v1`) into a single self-hostable system.

## Architecture

```mermaid
flowchart LR
    Phone["Android / iOS App<br/>Remote Viewer · AI Chat · CLI Control"]
    PC["Windows / macOS Companion<br/>Screen Capture · Input · Local AI CLIs"]
    Server["Relay & Signaling Server (Optional)<br/>TCP :21126/:21127 · UDP :21126/:21129"]
    Portal["Account Portal (Optional)<br/>Email Auth · Relay Tickets · Device List"]

    Phone <-->|"Direct LAN / IPv6 / UDP P2P (E2EE)"| PC
    Phone <-->|"Encrypted UDP/TCP Relay (Fallback)"| Server
    PC <-->|"Encrypted UDP/TCP Relay (Fallback)"| Server
    Phone -.->|"Auth Ticket & Online PCs"| Portal
    PC -.->|"Auth Ticket & Heartbeat"| Portal
```

## Features

### Remote Desktop & Reverse Control
- **Phone → PC (60FPS)**: Hardware-accelerated capture and decoding across Windows (DXGI + Media Foundation), macOS (ScreenCaptureKit + VideoToolbox), Android (MediaCodec), and iOS/iPadOS (VideoToolbox + Metal), with system audio, clipboard sync, multi-monitor switching, zoom/magnifier, and virtual keyboard.
- **PC → PC (60FPS)**: Native Windows graphical viewer (Media Foundation H.264 decoder + WASAPI audio) connecting directly to remote Windows or macOS hosts with keyboard, mouse, IME text input, clipboard sync, quality presets, and multi-monitor switching.
- **PC → Android (No Root)**: View and control a paired Android phone from your Windows desktop using MediaProjection (with Accessibility fallback) and full mouse/keyboard input.

### Networking & Security
- **Direct First, Relay Fallback**: Connects over LAN, public IPv6, Tailscale/Headscale mesh, UPnP/NAT-PMP, or UDP hole punching, automatically falling back to an encrypted UDP/TCP relay when direct paths are blocked.
- **End-to-End Encryption**: Session keys are negotiated directly between endpoints (X25519 + HKDF-SHA256 + AES-256-GCM); relay servers only forward encrypted payloads.
- **VPN / Proxy Coexistence**: Binds physical network interfaces on Windows so local LAN discovery and direct P2P connections continue working alongside system VPN/TUN clients.
- **Credential Protection**: Tokens and access passwords are stored using Android Keystore, Windows DPAPI, and macOS Keychain, with per-install random passwords and manual approval defaults.

### AI Workspace & Remote CLI
- **Multi-Model Chat**: Bring your own API keys (Claude, Gemini, GPT, or OpenAI-compatible endpoints), switch models inside the same conversation, and track token usage.
- **Workspaces & On-Device Tasks**: Organize conversations with rendered artifacts (HTML, Mermaid, tables, JSON, code) and run on-device Android tasks.
- **Multi-PC AI CLI Control**: Launch and monitor Claude Code, Codex, and Gemini CLI sessions across multiple PCs from your phone, respond to approval prompts inline, and jump straight into remote desktop when needed.

### Optional Self-Hosted Portal
- **Authenticated Relay**: Enable short-lived HMAC relay tickets (`pdt1`) to restrict your self-hosted relay to signed-in accounts, with per-IP rate limiting and device-code conflict protection.
- **Account Device Discovery**: Signed-in PCs report online status so your phone can discover them automatically; desktop access passwords are never uploaded to the server.

## Supported Platforms

| Platform | Stack | Release Artifact | Workflow |
| :--- | :--- | :--- | :--- |
| **Android** | Kotlin · Jetpack Compose · MediaCodec | ARM64 `.apk` | [release.yml](.github/workflows/release.yml) |
| **Windows** | C# (.NET 4.8) · C++17 (DXGI/MF) · Go | Portable `.zip` | [release.yml](.github/workflows/release.yml) |
| **macOS** | Swift (ScreenCaptureKit/VideoToolbox) · Go | `.dmg` / `.zip` (`arm64` & `x86_64`) | [apple-build.yml](.github/workflows/apple-build.yml) |
| **iOS / iPadOS** | SwiftUI · VideoToolbox · Metal · CryptoKit | Unsigned `.ipa` | [apple-build.yml](.github/workflows/apple-build.yml) |
| **Linux Server** | Go · FastAPI (optional portal) · Docker | Static binary (`amd64` / `arm64`) | [release.yml](.github/workflows/release.yml) |

## Quick Start

### 1. Direct over LAN / IPv6 (No Server)
1. Download the [latest release](https://github.com/gaochiyifeng/pangdu/releases) for your desktop and mobile device.
2. Run `pangdu-link.exe` on Windows (keep `.runtime/stream/` in the same directory) or open `PangduStream.app` on macOS.
3. Scan the QR code or enter the device code and password in the mobile app.

### 2. Self-Host a Relay Server
Deploy on any Linux VPS (1 vCPU / 1 GB RAM is sufficient):

```bash
cd server
chmod +x install.sh
./install.sh --name="My-Node" --region="SELF" --domain="relay.example.com"
```

This starts `pangdu-stream-server` (TCP `21126/21127`, UDP `21126/21129`), `pangdu-relay`, and Caddy HTTPS, and prints a one-click `pangdu://setup?...` link and QR code.

To include the optional web portal with login-gated relay tickets:

```bash
./install.sh --with-portal --name="My-Node" --domain="portal.example.com"
docker exec -it pangdu-portal python3 -m pangdu_portal.admin_cli create-admin --email admin@example.com
```

## Building from Source

```bash
# Go transport engine & server tests
cd stream-engine/net-engine && go test ./...

# Android ARM64 APK
cd android && ./gradlew :app:assembleBetaRelease -Ppangdu.openSource=true -Ppangdu.releaseAbi=arm64-v8a -Ppangdu.slimApk=true --no-daemon

# Windows desktop companion (PowerShell)
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\desktop-windows\build.ps1 -OpenSource
```

For full cross-platform and Apple (macOS / iOS) build instructions, see [docs/MULTI_PLATFORM_BUILD.md](docs/MULTI_PLATFORM_BUILD.md) and [docs/APPLE_BUILD_GUIDE.md](docs/APPLE_BUILD_GUIDE.md).

## Repository Layout

| Directory | Contents |
| :--- | :--- |
| `android/` | Android app (AI workspace, 60FPS viewer, PC-to-Phone host, on-device automation) |
| `desktop-windows/` | Windows companion app (`pangdu-link.exe`), pairing, AI CLI hub, and PC-to-Phone controller |
| `stream-engine/` | `PangduStream v1` capture engines (Windows C++, macOS Swift), iOS viewer, and Go network/P2P core |
| `server/` | Linux relay/signaling server, optional FastAPI account portal, Docker & `install.sh` deployment |
| `docs/` | Build guides, architecture/security overview, and static landing page |
| `tools/` | Pre-commit and CI repository audit scripts |

## License

Dual-licensed under **[GNU GPL-3.0](LICENSE)** (for personal and open-source use) and a **Pangdu Commercial License** (for closed-source commercial or OEM redistribution). Brand names and artwork are reserved under [NOTICE](NOTICE); third-party runtime notices are in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
