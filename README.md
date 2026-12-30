<div align="center">
  <img src="docs/assets/hero-banner-en.png" alt="Pangdu — Cross-Device AI Hub &amp; 60FPS Native Remote Engine" width="100%" />

  <br/><br/>

  [![License](https://img.shields.io/badge/License-GPL--3.0_%2B_Commercial-5243E8?style=flat-square)](LICENSE)
  [![Platforms](https://img.shields.io/badge/Platforms-Android_|_Windows_|_macOS_|_iOS_|_Linux-0284C7?style=flat-square)](https://github.com/gaochiyifeng/pangdu/releases)
  [![Security](https://img.shields.io/badge/E2EE-X25519_%2B_AES--256--GCM-16A34A?style=flat-square)](docs/ARCHITECTURE_AND_SECURITY.md)

  **English** · [简体中文](README_ZH.md) · [Releases](https://github.com/gaochiyifeng/pangdu/releases) · [Build Guide](docs/MULTI_PLATFORM_BUILD.md) · [Protocol](stream-engine/PROTOCOL.md)
</div>

---

**Pangdu** is a self-hosted **cross-device AI workspace** and **60FPS native bidirectional remote control engine** (`PangduStream v1`, zero AGPL dependencies).

## Features

- **60FPS Native Remote Control** — Clean-room GPU capture & hardware decode across Windows, macOS, Android, and iOS, supporting both Phone → PC and rootless PC → Phone control.
- **Direct P2P & Encrypted Relay** — LAN / IPv6 / UPnP / 128-socket IPv4 UDP hole punching with automatic X25519 + AES-256-GCM blind relay fallback.
- **Multi-Model AI & CLI Hub** — BYOK multi-model chat, on-device Android automation, and mobile orchestration of Claude Code / Codex / Gemini CLI across multiple PCs.
- **Self-Hosted & Hardened** — One-command 3 MB Go server (`server/install.sh`), optional `pdt1` login-gated relay, Keystore / DPAPI / Keychain credential protection, and automated zero-leak CI.

## Platforms

| Platform | Stack | Package |
| :--- | :--- | :--- |
| **Android** | Kotlin Compose · MediaCodec 60FPS | ARM64 `.apk` |
| **Windows** | C# (.NET 4.8) · C++17 DXGI/MF · Go | Portable `.zip` |
| **macOS** | Swift ScreenCaptureKit · VideoToolbox · Go | `.dmg` / `.zip` |
| **iOS / iPadOS** | SwiftUI · VideoToolbox · Metal · CryptoKit | Unsigned `.ipa` |
| **Linux Server** | Pure Go stdlib · FastAPI Portal (optional) | Static binary / Docker |

## Quick Start

**Direct LAN / IPv6 (No server needed)**
1. Download the [latest release](https://github.com/gaochiyifeng/pangdu/releases) for your desktop and mobile device.
2. Launch `pangdu-link.exe` (Windows) or `PangduStream.app` (macOS) and scan the QR code from the phone app.

**Self-Hosted Relay Server (30s)**
```bash
cd server && chmod +x install.sh
./install.sh --name="My-Node" --region="SELF" --domain="relay.example.com"
```

## License

Dual-licensed under **[GNU GPL-3.0](LICENSE)** (free for personal & open-source use) and a **Pangdu Commercial License** (required for closed-source commercial or OEM redistribution; brand & artwork reserved per [NOTICE](NOTICE)).
