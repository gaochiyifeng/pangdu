# Contributing to Pangdu

Thank you for helping build a 100% clean-room, self-hosted cross-device AI OS!

## Repository Layout

- `android/` — Android app (Kotlin + Compose + native `MediaCodec` 60FPS `PangduStream` viewer + Mika)
- `desktop-windows/` — Windows single-file companion (`pangdu-link.exe`, C# .NET Framework 4.8)
- `stream-engine/` — Clean-room `PangduStream v1` (`PROTOCOL.md`, C++17 `win-capture/`, pure Go 1.26 `net-engine/`, quantitative `qa-audit/`)
- `server/` — One-click Docker stack (`pangdu-stream-server` + `pangdu_relay` + Caddy + optional `headscale` & `portal`)
- `docs/` — Multi-platform build guides and security architecture
- `tools/` — Zero-secret & zero-AGPL pre-push auditor (`verify_opensource_clean.py`)

## Pre-PR Checklist

1. Run the strict scanner: `python tools/verify_opensource_clean.py`
2. Run full quantitative engine audit: `python stream-engine/qa-audit/run_audit.py --gates 1,2,3,4,5`
3. Keep personal servers, API keys, private assets, and copyleft dependencies out of the repository.
