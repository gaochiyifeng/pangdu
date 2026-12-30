# Frontend vs. Backend Architecture & Security Boundaries

| Layer | Owns | Must NEVER Contain |
| :--- | :--- | :--- |
| **Frontend / Client** *(Android, Desktop, Public Static Web)* | • `Spaces & Artifacts` AI Workbench & native `MediaCodec` 60FPS `SurfaceView`<br>• User's own LLM API keys (Android Keystore / Windows DPAPI; direct to LLM vendor)<br>• X25519 + AES-256-GCM E2EE keys & paired device trust store | • Author's personal VPS IPs, domains, or relay keys<br>• Signing private keys, Admin Tokens, SMTP passwords |
| **Local PC Host** *(`pangdu-link` + `pangdu-stream-host` + `pangdu-stream-cap`)* | • DXGI + Media Foundation hardware H.264 capture, WASAPI audio, DPI-aware SendInput<br>• ConPTY AI CLI sessions & local LLM secret redaction<br>• Physical-NIC binding (Clash TUN bypass) + Tailscale `100.64.x.x` Mesh detection | • Unauthenticated `0.0.0.0` admin ports<br>• Silent execution of LLM commands without user confirmation |
| **Self-Hosted Core Server** *(`pangdu-stream-server` + `pangdu_relay`)* | • Stateless device signaling (`:21126`), RFC 5389 STUN (`UDP :21126/:3478`), blind E2EE stream relay (`:21127`), & blind E2EE tunnel relay (`Caddy :443`) | • Plaintext logging of screen video, audio, keystrokes, or terminal streams |
| **Optional Portal Backend** *(`server/portal/`, OFF by default)* | • Public download/help pages (`index`, `download`, `help`, `licenses`, `privacy`)<br>• Optional team JWT auth + mandatory TOTP 2FA | • Publicly exposed `admin.html` (`PANGDU_EXPOSE_ADMIN_UI=0`)<br>• Static admin token bypassing 2FA (`PANGDU_ALLOW_LEGACY_ADMIN_TOKEN=0`) |
