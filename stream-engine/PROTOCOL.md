# PangduStream v1 (`PDS1`) — Clean-Room Wire Protocol & Interface Contract

> **Copyright (c) 2026 胖嘟 (Pangdu). Dual-licensed under GNU GPL-3.0-only OR Pangdu Commercial License.**
> 100% Original Clean-Room Self-Owned Architecture built strictly on OS native APIs (DXGI, Media Foundation, WASAPI, Win32 SendInput, ScreenCaptureKit, VideoToolbox, Android MediaCodec/AudioTrack) and IETF standards (X25519, HKDF-SHA256, AES-256-GCM, RFC 5389 STUN).

---

## 1. Frame Envelope (Used on Both Stdio/Pipe IPC and Encrypted Network Transport)

All multi-byte integers are **Big-Endian (Network Byte Order)**.

```
 0               1               2               3
+---------------+---------------+---------------+---------------+
| 'P' (0x50)    | 'D' (0x44)    | 'S' (0x53)    | '1' (0x31)    |  4B Magic
+---------------+---------------+---------------+---------------+
| FrameType(1B) | Flags (1B)    | Reserved (2B, 0x0000)         |  4B Type & Flags
+---------------+---------------+---------------+---------------+
| PayloadLength (4B uint32, max 8 MiB = 8,388,608)              |  4B Length
+---------------+---------------+---------------+---------------+
| TimestampUs (8B uint64, monotonic microseconds)               |  8B Timestamp
+---------------------------------------------------------------+
| Payload (PayloadLength bytes)                                 |  Variable
+---------------------------------------------------------------+
```
Total Header Size = **20 bytes**.

### Frame Types (`FrameType`)
| Code | Name | Direction | Payload Format |
| :---: | :--- | :---: | :--- |
| `0x01` | `HELLO` | Client ↔ Host | JSON handshake (cleartext ONLY before E2EE activation) |
| `0x02` | `AUTH` | Client ↔ Host | JSON challenge / HMAC-SHA256 proof (cleartext ONLY during handshake) |
| `0x03` | `ENCRYPTED` | Client ↔ Host | `Nonce (12B) \|\| AES-256-GCM Ciphertext+Tag` wrapping an inner `PDS1` frame |
| `0x10` | `VIDEO_H264` | Host → Client | Annex-B H.264 NAL units (`00 00 00 01 ...`). Flag `0x01` = Keyframe (`SPS+PPS+IDR`) |
| `0x11` | `AUDIO_ADPCM` | Host → Client | 4B header (`sampleRate uint16`, `channels uint8`, `flags uint8`) + stereo/mono IMA-ADPCM block (256-sample blocks; `flags=0x01` = raw PCM16LE fallback) |
| `0x20` | `INPUT_EVENT` | Client → Host | Compact JSON input event (mouse, key, unicode text, wheel) |
| `0x21` | `CONTROL_CMD` | Client → Host | JSON control command (`set_quality`, `request_idr`, `list_monitors`, `select_monitor`, `clipboard_get`, `clipboard_set`, `audio_mute`) |
| `0x22` | `CONTROL_EVENT` | Host → Client | JSON state update (`monitors`, `video_meta`, `clipboard_data`, `route_info`, `error`) |
| `0x30` | `PING` | Both | 8B client `sendTimeUs` (uint64) |
| `0x31` | `PONG` | Both | Echo of 8B `sendTimeUs` + 4B host `fpsX10` + 4B host `bitrateKbps` |

---

## 2. E2EE Handshake (`HELLO` + `AUTH` → `ENCRYPTED`)

1. **Client → Host (`HELLO`)**:
   ```json
   {
     "v": 1,
     "clientPub": "<base64 32-byte X25519 public key>",
     "clientName": "Android-Phone",
     "wantAudio": true,
     "initialPreset": "balanced"
   }
   ```
   *(Client sends `"initialPreset": "ultra_smooth"` automatically when connecting over WAN Relay, or `"balanced"` over LAN / Tailscale Mesh / P2P!)*

2. **Host → Client (`HELLO`)**:
   ```json
   {
     "v": 1,
     "hostPub": "<base64 32-byte X25519 public key>",
     "hostName": "LAPTOP-WIN",
     "deviceCode": "000000000",
     "challenge": "<hex 32-byte random nonce>",
     "monitors": [{"index": 0, "name": "DISPLAY1", "x": 0, "y": 0, "w": 1920, "h": 1080, "primary": true}]
   }
   ```

3. **Shared Key Derivation (Both Sides)**:
   - `sharedSecret = X25519(myPriv, peerPub)` (32 bytes)
   - `salt = SHA256("PDS1-KEY-V1|" + clientPubRaw + hostPubRaw + challengeUtf8)`
   - `c2hKey = HKDF-SHA256(ikm=sharedSecret, salt=salt, info="pds1-c2h-aes256gcm", len=32)`
   - `h2cKey = HKDF-SHA256(ikm=sharedSecret, salt=salt, info="pds1-h2c-aes256gcm", len=32)`
   - Every `ENCRYPTED (0x03)` frame uses a strictly monotonic 12-byte nonce (`4B directionPrefix ("C2H\0" or "H2C\0") || 8B big-endian sequence counter`) with AAD = `header[0..20]` of the outer `0x03` frame!

4. **Client → Host (`AUTH`, sent inside `ENCRYPTED` frame!)**:
   ```json
   {
     "mode": "password",
     "proof": "<hex HMAC-SHA256(key=utf8(accessPassword), msg='pds1-auth-v1|' + challenge + '|' + deviceCode)>"
   }
   ```
   - Host verifies HMAC in constant time. On success, Host replies inside `ENCRYPTED` with `AUTH`:
   ```json
   {"ok": true, "route": "lan|mesh|p2p|relay", "width": 1920, "height": 1080, "fps": 60}
   ```
   - On failure, Host replies `{"ok": false, "code": "wrong_password", "message": "连接密码不正确"}` and closes the connection.

---

## 3. Quality Presets (`CONTROL_CMD: set_quality`)

| Preset ID | Label | Target Bitrate | Target FPS | Max Long Edge |
| :--- | :--- | :---: | :---: | :---: |
| `ultra_smooth` | 极速抗卡 | `620 kbps` | `20 FPS` | `1280` |
| `eco` | 省流 30F | `1500 kbps` | `30 FPS` | `1600` |
| `balanced` | 均衡 60F | `4000 kbps` | `60 FPS` | `1920` |
| `original` | 原画 60F | `10000 kbps` | `60 FPS` | `0` (native) |

---

## 4. Input & Control JSON Schemas

### `INPUT_EVENT (0x20)`
- **Mouse Move (Absolute)**: `{"t":"mm","x":0.5234,"y":0.4120}` (`x, y` normalized `0.0..1.0` within active monitor)
- **Mouse Move (Relative Trackpad)**: `{"t":"mr","dx":12,"dy":-8}`
- **Mouse Button**: `{"t":"mb","b":"left|right|middle","d":true|false,"x":0.52,"y":0.41}`
- **Mouse Wheel**: `{"t":"mw","dx":0,"dy":-120}`
- **Virtual Key**: `{"t":"vk","code":"VK_RETURN","d":true|false,"ctrl":false,"alt":false,"shift":false,"win":false}`
- **Unicode Text / Chinese IME**: `{"t":"txt","s":"你好世界"}`

### `CONTROL_CMD (0x21)`
- `{"cmd":"set_quality","preset":"ultra_smooth|eco|balanced|original"}`
- `{"cmd":"request_idr"}`
- `{"cmd":"select_monitor","index":0}`
- `{"cmd":"audio_mute","muted":true|false}`
- `{"cmd":"clipboard_get"}`
- `{"cmd":"clipboard_set","text":"..."}`

### `CONTROL_EVENT (0x22)`
- `{"ev":"video_meta","w":1920,"h":1080,"monitor":0,"encoder":"hw-h264|sw-h264","preset":"balanced"}`
- `{"ev":"monitors","list":[...]}`
- `{"ev":"clipboard_data","text":"..."}`
- `{"ev":"route_info","route":"lan|mesh|p2p|relay","endpoint":"..."}`

---

## 5. Ports, NAT Traversal & Signaling (`pangdu-stream-server`)

- **Host Direct Listen**: TCP & UDP `21128` (LAN IPv4 + Global Unicast IPv6 + Tailscale/Headscale `100.64.x.x` Mesh direct).
- **Server Signaling, STUN & Blind Relay**:
  - `TCP 21126` (JSON-line rendezvous + peer registration + live P2P `punch_info` coordination; server acts as matchmaker only for P2P);
  - `UDP 21126` & `UDP 21129` (RFC 5389 STUN + stateless 21-byte `PDUR` UDP blind relay with `PDU1 v2` inline XOR-FEC `K=4`);
  - `TCP 21127` (Last-resort blind E2EE TCP relay fallback — pairs two sessions by random 32-byte `relayToken`, copies encrypted bytes blindly with zero inspection).
- **Next-Gen Multi-Layer NAT Traversal**:
  - **IPv6 Two-Way UDP Hole Punching (`p2p_v6`)**: Both ends advertise `[globalIPv6]:localPort` via signaling and simultaneously punch exact ports to pierce home IPv6 SPI firewalls with zero NAT translation.
  - **IPv4 Asymmetric Cross-Trajectory + 48-Socket Birthday-Paradox (`PunchUDPMulti` / `UdpPuncher.punchMulti`)**: Domestic-first fast multi-STUN (~65ms, highest port first, zero stale startup port poisoning); Host sweeps ascending while Client sweeps descending with a 2-pass `+1` parity flip (crossing linear Symmetric ↔ Symmetric NAT trajectories) plus 48 local UDP sockets probing the peer anchor and random high ports (Birthday-Paradox traversal for Cone ↔ Random-Symmetric NATs), finalized with a race-free 2-Way Confirmed Pair Lock (`PROBE → ACK → ACK`).
  - **Pre-Punched Warm Tunnel Pool (`WarmPunchPool`)**: Pre-punches direct IPv6/IPv4 UDP tunnels ahead of remote-control launch with 0 relay traffic and 0% host capture load (`14B` `PDU1` keepalive every 3s), enabling instant ~0.3s direct takeover when starting a session.
- **Physical-NIC Binding Rule (Clash TUN Immunity)**:
  - Host and Client enumerate active physical interfaces (Wi-Fi / Ethernet / Hotspot), excluding virtual proxy adapters (`clash`, `wintun`, `mihomo`, `198.18.0.0/15`), and explicitly bind WAN STUN / P2P sockets to the physical local IPv4 address (with Winsock `IP_UNICAST_IF` on Windows so packets bypass metric-0 TUN default routes at the kernel level).
  - Tailscale / Headscale `100.64.0.0/10` is detected separately as `meshIp` and prioritized immediately after same-LAN IPv4!
