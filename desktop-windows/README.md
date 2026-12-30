# Pangdu Windows Companion (`pangdu-link.exe`)

Single-file native Windows 10/11 companion (C# .NET Framework 4.8) hosting:
- Zero-consent E2EE LAN & self-hosted relay tunnel (`:21120`)
- Automatic Tailscale / Headscale `100.64.0.0/10` Mesh IP discovery (`LanNetwork.BestMeshAddress`)
- Clean-room 60FPS H.264 + WASAPI audio bridge (`PangduStreamHostBridge.cs` -> `pangdu-stream-host.exe` + `pangdu-stream-cap.exe`)
- Multi-CLI AI Commander (Claude Code / Codex / Antigravity / Gemini / ConPTY) with LLM secret redaction & PowerShell prose guard
- One-click `pangdu://setup?...` self-hosted server import

## Build & Test (Pure Open-Source Mode)

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build.ps1 -OpenSource -QrLibrary path\to\QRCoder.dll -ZxingJar path\to\core-3.5.3.jar
```

License: **GNU GPL-3.0 + Pangdu Commercial Dual-License** (see `../LICENSE`, `../NOTICE`, and `THIRD_PARTY_NOTICES.txt`).
