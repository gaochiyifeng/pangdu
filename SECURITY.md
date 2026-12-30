# Security Policy & Deployment Hardening

## Architecture Security Guarantees

1. **Zero Personal Infrastructure & Zero Copyleft Core**: Open-source builds (`-Ppangdu.openSource=true` / `-OpenSource`) ship with empty relay pools, empty update feeds, no embedded API keys, and our 100% clean-room `PangduStream v1` engine.
2. **End-to-End Encryption (E2EE)**: Every 60FPS video frame, WASAPI audio block, mouse/keyboard/IME input, clipboard payload, and terminal stream is encrypted end-to-end with **X25519 + HKDF-SHA256 + AES-256-GCM** (verified ciphertext Shannon entropy `>= 7.99` bits/byte, 20B outer header AAD, monotonic replay-protected nonces). Self-hosted relay servers never see plaintext pixels or inputs.
3. **LLM Secret Sanitization**: Both Android (`AiSetupGuide.sanitizeSecretsForLlm`) and Windows (`CommanderHub.SanitizeSecretsForLlm`) strip Bearer tokens, `sk-*` API keys, `password=...` fields, and PEM private keys before any prompt leaves the device.
4. **Safe Open-Source Defaults**:
   - Windows open-source builds default to `RequireManualPairApproval = true`, `RemoteDesktopAutoAccept = false`, `AiPermissionMode = "smart"`, and `AgentPermissionMode = "workspace"`.
   - Android optional peripheral plugins default to **OFF** in open-source mode.
   - Portal admin UI (`admin.html` / `admin.js`) defaults to **HIDDEN** (`PANGDU_EXPOSE_ADMIN_UI=0`), and static legacy admin token bypass defaults to **DISABLED** (`PANGDU_ALLOW_LEGACY_ADMIN_TOKEN=0`).

## Pre-Push Audit
Run `python tools/verify_opensource_clean.py` to enforce zero personal data and zero unauthorized code.
