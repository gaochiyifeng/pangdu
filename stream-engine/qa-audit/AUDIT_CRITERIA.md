# PangduStream v1 (`PDS1`) — Strict Quantitative QA Audit Criteria

> **Independent, Zero-Compromise Verification Contract**
> Executed by `qa-audit/run_audit.py`. No builder claim is trusted without reproducible machine-verified measurement.

---

## Global Verdict & Exit Codes

| Overall Verdict | Process Exit Code | Condition |
| :--- | :---: | :--- |
| **`PASS`** | `0` | **Every** selected gate reports `PASS` with `0` failures and `0` `NOT_READY` checks. |
| **`FAIL`** | `1` | **Any** single gate or sub-check fails a compliance, correctness, security, or quantitative threshold. |
| **`NOT_READY`** | `2` | `0` hard failures, but one or more required build artifacts or source packages have not been delivered yet. |

> **Rule of Precedence**: A real `FAIL` is never masked by `NOT_READY`. If Gate 1 fails while Gate 2 is `NOT_READY`, the overall verdict is **`FAIL` (exit code `1`)**.

---

## Gate 1 — Clean-Room & Zero-License-Taint / Zero-Leak Compliance Audit

**Scope**:
- Recursively scans all files (source text **and** compiled `.exe`/`.dll`/`.so`/`.jar`/`.dex` binaries) under:
  1. `D:\手机端中转聊天软件\02-开发工作区\工程\pangdu-stream\`
  2. `D:\pocket-assistant-android\app\src\main\java\cn\pocket\assistant\stream\`
  3. `D:\pocket-assistant-android\app\src\test\java\cn\pocket\assistant\stream\` (when present)
- **Self-Exclusions (strictly limited to these 3 audit files + VCS/pycache metadata)**:
  - `qa-audit/run_audit.py`
  - `qa-audit/AUDIT_CRITERIA.md`
  - `qa-audit/audit_report.json` (or custom `--json-out` path)
  - `.git/`, `__pycache__/`

**Hard PASS/FAIL Thresholds**:

| Check | Hard Threshold | Severity on Violation |
| :--- | :---: | :---: |
| Forbidden third-party / copyleft tokens (6 patterns, case-insensitive, defined in `run_audit.py`) | **`0` matches** (source & binaries) | **IMMEDIATE FAIL** |
| Hardcoded personal VPS IPv4 addresses (3 IPs, defined in `run_audit.py`) | **`0` matches** (source & binaries) | **IMMEDIATE FAIL** |
| Hardcoded personal domains (2 domains, case-insensitive, defined in `run_audit.py`) | **`0` matches** (source & binaries) | **IMMEDIATE FAIL** |
| Hardcoded personal credential / relay token (1 secret, case-insensitive, defined in `run_audit.py`) | **`0` matches** (source & binaries) | **IMMEDIATE FAIL** |
| Hardcoded author username (1 username, case-insensitive, defined in `run_audit.py`) in source, docs, scripts, configs, Android files, or final `.exe`/`.dll` binaries (catches missing Go `-trimpath`) | **`0` matches** | **IMMEDIATE FAIL** |
| Author username only inside transient MSVC/CMake build scratch (`CMakeFiles/**`, `CMakeCache.txt`, `*.tlog`, `*.pdb`) | `0` preferred | `WARN` (must clean build dir before release) |

---

## Gate 2 — Windows C++ Capture & Hardware H.264 Benchmark

**Target Artifact**: `D:\手机端中转聊天软件\02-开发工作区\工程\pangdu-stream\win-capture\bin\pangdu-stream-cap.exe`

| Sub-Check | Metric / Assertion | Hard Threshold |
| :--- | :--- | :---: |
| **2.1 `--list-monitors`** | Process exit code (timeout `15 s`) | `== 0` |
| | Valid JSON stdout (array or `{"monitors": [...]}`) | `true` |
| | Detected monitor count | **`>= 1`** |
| | Every detected monitor width `w` | **`>= 640`** |
| | Every detected monitor height `h` | **`>= 480`** |
| **2.2 `--self-test`** | Process exit code (timeout `30 s`) | `== 0` |
| | Valid JSON stdout | `true` |
| | `ok` boolean field | **`== true`** |
| | `frames` encoded count | **`>= 60`** |
| | `keyframes` count | **`>= 1`** |
| | `effectiveFps` | **`>= 50.0` FPS** |
| | `avgEncodeMs` | **`0.0 <= avgEncodeMs <= 18.0` ms** |
| **2.3 Real Annex-B H.264 Verification** | 4-byte Annex-B start code (`00 00 00 01`) | **Present** |
| | SPS NAL unit (type `7`, forbidden_zero_bit `== 0`) | **Present (`>= 4 B`)** |
| | PPS NAL unit (type `8`, forbidden_zero_bit `== 0`) | **Present (`>= 2 B`)** |
| | IDR NAL unit (type `5`, forbidden_zero_bit `== 0`) | **Present (`>= 16 B`)** |
| | Independent live `PDS1` `0x10` stdout pipe check (or decoded `--self-test` bitstream sample) | **Bit-level verified** |

---

## Gate 3 — Go Network, STUN, Clash-Bypass, Tailscale & Full E2E 60FPS Loopback + Relay

**Target Workspace**: `D:\手机端中转聊天软件\02-开发工作区\工程\pangdu-stream\net-engine\`
**Required Go Toolchain**: Go 1.26 at `D:\手机端中转聊天软件\02-开发工作区\工程\pc\pangdu-live\build\compare-net\go`
**Required Live Binaries**: `pangdu-stream-server.exe`, `pangdu-stream-host.exe`, `pangdu-stream-probe.exe`, plus real `win-capture/bin/pangdu-stream-cap.exe`

| Sub-Check | Metric / Assertion | Hard Threshold |
| :--- | :--- | :---: |
| **3.1 Go Unit Tests & Vet** | `go test -v -count=1 ./...` exit code | `== 0` |
| | Executed & passed test count (`--- PASS:`) | **`>= 1`** (empty suite fails) |
| | Failed test count (`--- FAIL:`) | **`== 0`** |
| | `go vet ./...` exit code | `== 0` |
| **3.2 Clash-Bypass & Mesh Audit** | Virtual proxy exclusion (`clash`, `wintun`, `mihomo`, `198.18.0.0/15`) | **Present in source** |
| | Tailscale/Headscale CGNAT (`100.64.0.0/10` / `meshIp`) detection | **Present in source** |
| | Explicit physical-NIC socket binding (`LocalAddr` / `Dialer` / `ListenUDP`) | **Present in source** |
| | RFC 5389 STUN magic cookie (`0x2112A442`) | **Present in source** |
| **3.3 Live RFC 5389 STUN** | UDP Binding Request (`0x0001`) to `pangdu-stream-server` (`21126` / `3478`) | **Valid `0x0101` response** |
| | Matching magic cookie + 12-byte TxID + `XOR-MAPPED-ADDRESS` / `MAPPED-ADDRESS` | **`127.0.0.1` + exact port** |
| **3.4(a) Direct LAN Loopback (`127.0.0.1:21128`)** | Host backed by **real** `pangdu-stream-cap.exe` (live DXGI + H.264) | **Verified** |
| | Wrong-password `AUTH` test (independent Python `PDS1` client) | **Rejected (`ok == false`, `0` video frames leaked)** |
| | Valid-password `AUTH` test (real X25519 + HKDF-SHA256 + AES-256-GCM + HMAC) | **`ok == true`** |
| | Sustained received live H.264 FPS (over `>= 3.5 s` steady-state) | **`>= 45.0` FPS** |
| | Total live H.264 frames received during benchmark window | **`>= 150` frames** |
| | Median `PING (0x30)` / `PONG (0x31)` RTT (`>= 10` samples) | **`<= 15.0` ms** |
| | Valid decrypted Annex-B keyframes (`flag 0x01` + NAL `7`/`8`/`5`) | **`>= 1`** |
| | `pangdu-stream-probe.exe` direct loopback run | **Exit code `0`, auth PASS** |
| **3.4(b) Blind E2EE Relay (`pangdu-stream-server.exe`)** | End-to-end relay session via `pangdu-stream-server` (`TCP 21126`/`21127`) | **Auth PASS** |
| | Live encrypted H.264 frames received end-to-end | **`>= 10` frames, `>= 1` valid keyframe** |
| | Zero-plaintext wiretap inspection of raw relay TCP stream | **`0` leaked passwords, `0` cleartext `AUTH`/`VIDEO_H264` headers, `0` raw Annex-B SPS/PPS/IDR bytes** |
| | Post-`HELLO` relay payload Shannon entropy | **`>= 7.5` bits/byte** |

---

## Gate 4 — Android Pure-Kotlin `MediaCodec` 60FPS Viewer & Protocol Audit

**Target Package**: `D:\pocket-assistant-android\app\src\main\java\cn\pocket\assistant\stream\`
**Test Package**: `D:\pocket-assistant-android\app\src\test\java\cn\pocket\assistant\stream\`

| Sub-Check | Metric / Assertion | Hard Threshold |
| :--- | :--- | :---: |
| **4.1 Clean Pure-Kotlin Verification** | Flutter / third-party native viewer imports or references in `cn.pocket.assistant.stream` | **`== 0`** |
| | Native Android `android.media.MediaCodec` + `video/avc` + `Surface` | **Present** |
| **4.2 Gradle Unit Tests** | `.\gradlew.bat :app:testDebugUnitTest --rerun -Ppangdu.openSource=true --tests "cn.pocket.assistant.stream.*"` exit code | **`== 0`** |
| | Parsed JUnit XML (`TEST-cn.pocket.assistant.stream.*.xml`) test count | **`>= 1`** |
| | Failed + errored + skipped tests | **`== 0` (100% PASS)** |
| **4.3 UX Parity Feature Audit (`PangduStreamActivity.kt` + integrated package components)** | All **12** mandatory features present & wired (comments stripped): | **`12 / 12` PASS** |

**12 Mandatory UX Parity Items**:
1. **Direct-Touch Mode** — Absolute pointer mapping (`mm` / `mb`) & mode switch
2. **Trackpad Mode** — Relative delta pointer mapping (`mr`) & trackpad mode switch
3. **50–400% Zoom** — Pinch/transform zoom clamped to `0.5f..4.0f` (`50%..400%`)
4. **Spot-Zoom Loupe** — Magnifier / loupe overlay for precision touch targeting
5. **4-Tier Quality Pills** — All 4 presets (`ultra_smooth`, `eco`, `balanced`, `original`) wired to `set_quality`
6. **Full Virtual Keyboard** — Modifier & special keys (`Esc`, `Tab`, `Ctrl`, `Alt`, `Return`, Arrows, etc.) wired to `vk`
7. **Chinese IME** — Android soft keyboard / IME text entry wired to Unicode `txt` event
8. **Bidirectional Clipboard** — `ClipboardManager` + `clipboard_get` + `clipboard_set` + `clipboard_data`
9. **Multi-Monitor Switch** — Monitor list UI wired to `select_monitor`
10. **Screenshot** — Remote frame capture (`PixelCopy` / `Bitmap` / `MediaStore`) & save
11. **Audio Mute Toggle** — Mute control wired to `audio_mute` + local audio playback mute
12. **Live RTT / FPS / Mbps HUD** — Real-time telemetry HUD showing RTT (ms), FPS, and bitrate (Mbps/kbps)

---

## Gate 5 — Cross-Language Crypto Vector Parity (`PROTOCOL.md` ↔ Python ↔ Go ↔ Kotlin)

**Target Files**:
- Go: `D:\手机端中转聊天软件\02-开发工作区\工程\pangdu-stream\net-engine\pkg\pds1\crypto.go` (and sibling `pkg/pds1/*.go`)
- Kotlin: `D:\pocket-assistant-android\app\src\main\java\cn\pocket\assistant\stream\PangduStreamProtocol.kt` (and sibling stream crypto files)

| Parity Dimension | Required Specification (`PROTOCOL.md`) | Hard Threshold |
| :--- | :--- | :---: |
| **Frame Envelope** | Magic `PDS1`, 20B Big-Endian header, max payload `8,388,608` B, codes `0x01..0x31` | **Exact match (Go == Kotlin)** |
| **Key Exchange** | RFC 7748 X25519 raw 32-byte keys (Kotlin MUST handle X.509 SPKI 44B→32B & little-endian `u` or use raw 32B BC params) | **Exact match (Go == Kotlin)** |
| **Salt Derivation** | `SHA256("PDS1-KEY-V1\|" \|\| clientPubRaw(32B) \|\| hostPubRaw(32B) \|\| challengeUtf8)` | **Exact match & order** |
| **HKDF-SHA256 Keys** | `c2hKey` info = `"pds1-c2h-aes256gcm"` (32B), `h2cKey` info = `"pds1-h2c-aes256gcm"` (32B) | **Exact match** |
| **12B Nonce & Sequence** | `"C2H\0"` / `"H2C\0"` (4B) `\|\|` 8B Big-Endian strictly monotonic counter; compatible start/replay rules across Go & Kotlin | **Exact match & compatible** |
| **20B AAD & AES-256-GCM** | AAD = outer `0x03` header `header[0..20]` (`payloadLen = 12 + len(inner) + 16`), 16B GCM tag | **Exact match** |
| **Auth Proof HMAC** | `hex(HMAC-SHA256(utf8(password), "pds1-auth-v1\|" \|\| challenge \|\| "\|" \|\| deviceCode))`, constant-time host check | **Exact match** |
| **Live Wire / Vector Parity** | Python reference ↔ Go live handshake (Gate 3) + compiled vector check | **100% bit-exact** |

### Canonical RFC 7748 + `PDS1` Golden Test Vector

Inputs:
- `clientPriv` = `77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a`
- `hostPriv` = `5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb`
- `challenge` = `"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"` (64 UTF-8 bytes)
- `deviceCode` = `"000000000"`
- `password` = `"PangduAudit!2026"`
- `innerFrame` = `PDS1` `PING (0x30)`, `flags=0`, `ts=123456789`, `payload=uint64_be(987654321)`
- `seq` = `0`, direction = `C2H`

Expected Outputs (all lowercase hex):
- `clientPub` = `8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a`
- `hostPub` = `de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f`
- `sharedSecret` = `4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742`
- `salt` = `e569fdd015a594735c22c30cbb039119b8f1cf6efb5f2868bc4bfb1ef1c88492`
- `c2hKey` = `3f1bb5c8fdd9b206a3bb5e82d419fb8499e9300966e1597d47a8ac5cbb811088`
- `h2cKey` = `d74fc195b03405d56025c6adf6c5a7843f2909fd1c4d6db6004727816e5e0e94`
- `authProof` = `33e2212f7359eb5aa222147e9950b56e0cbacc2856b2ef8a122e3081a6f01fee`
- `nonce0` = `433248000000000000000000`
- `outerHeaderAAD` = `50445331030000000000003800000000075bcd15`
- `ciphertextAndTag` = `2cbdb919980512c08940f2ea6924b5d4c8df99e4ceca897a7fe7ef2d28aa8c2584486dcb11ad861277f647eb`

---

## Execution

```powershell
# Run all 5 gates and write JSON report to qa-audit/audit_report.json
python "D:\手机端中转聊天软件\02-开发工作区\工程\pangdu-stream\qa-audit\run_audit.py"

# Run specific gates with verbose subprocess output
python "D:\手机端中转聊天软件\02-开发工作区\工程\pangdu-stream\qa-audit\run_audit.py" --gates 1,2,3,4,5 --verbose
```
