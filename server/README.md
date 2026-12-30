# Pangdu Self-Hosted Server Stack (Clean-Room Zero-AGPL)

Deploy your own zero-knowledge E2EE signaling, STUN, 60FPS stream relay, and control tunnel in 30 seconds on any 1 vCPU / 1 GB RAM Linux VPS.

## Quick Start

```bash
chmod +x install.sh
./install.sh --name="My-Node" --region="SELF" --domain="relay.example.com"
```

## Optional Profiles

- **Add Self-Hosted Headscale + Embedded DERP (Tailscale Mesh)**:
  ```bash
  ./install.sh --with-headscale --domain="relay.example.com"
  ```
- **Add Optional Public Download & Help Portal**:
  ```bash
  ./install.sh --with-portal --domain="portal.example.com"
  ```
  > Security default: `PANGDU_EXPOSE_ADMIN_UI=0` and `PANGDU_ALLOW_LEGACY_ADMIN_TOKEN=0`.

## Required Firewall / Security Group Ports

| Port | Protocol | Service | Purpose |
| :---: | :---: | :--- | :--- |
| `21126` | TCP + **UDP** | `pangdu-stream-server` | Stream signaling, device rendezvous & RFC 5389 STUN |
| `21129` | **UDP** | `pangdu-stream-server` | Stateless `PDUR` UDP blind E2EE relay (`XOR-FEC`) & alternate STUN |
| `21127` | TCP | `pangdu-stream-server` | Blind zero-knowledge E2EE 60FPS TCP stream relay fallback |
| `80, 443` | TCP | `caddy` + `pangdu-relay` | Automatic HTTPS & blind E2EE control tunnel |
| `3479` *(optional)* | UDP | `headscale` | STUN for `--with-headscale` Mesh mode |
