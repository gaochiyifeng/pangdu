#!/usr/bin/env bash
# Pangdu Self-Hosted Server — 30-Second One-Click Installer (100% Clean-Room, Zero-AGPL)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

WITH_HEADSCALE=0
WITH_PORTAL=0
NODE_NAME="${NODE_NAME:-My-Pangdu-Node}"
NODE_REGION="${NODE_REGION:-SELF}"
PUBLIC_DOMAIN="${PUBLIC_DOMAIN:-}"
PUBLIC_HOST="${PUBLIC_HOST:-}"

for arg in "$@"; do
  case "$arg" in
    --with-headscale) WITH_HEADSCALE=1 ;;
    --with-portal) WITH_PORTAL=1 ;;
    --name=*) NODE_NAME="${arg#*=}" ;;
    --region=*) NODE_REGION="${arg#*=}" ;;
    --domain=*) PUBLIC_DOMAIN="${arg#*=}" ;;
    --host=*) PUBLIC_HOST="${arg#*=}" ;;
  esac
done

echo "============================================================"
echo "  Pangdu Clean-Room Self-Hosted Server Installer"
echo "  Pure Go Stdlib Signaling/STUN/E2EE Relay (GPL-3.0 + Commercial)"
echo "============================================================"

if ! command -v docker >/dev/null 2>&1; then
  echo "[!] Docker is not installed. Installing via official get.docker.com script..."
  curl -fsSL https://get.docker.com | sh
fi

if ! docker compose version >/dev/null 2>&1; then
  echo "[!] Docker Compose v2 plugin is required." >&2
  exit 1
fi

if [ -z "$PUBLIC_HOST" ]; then
  DETECTED_IP="$(curl -4 -fsS --max-time 4 https://api.ipify.org 2>/dev/null || hostname -I | awk '{print $1}')"
  if [ -t 0 ]; then
    read -r -p "Public IPv4 or domain [${DETECTED_IP}]: " INPUT_HOST
    PUBLIC_HOST="${INPUT_HOST:-$DETECTED_IP}"
  else
    PUBLIC_HOST="$DETECTED_IP"
  fi
fi

if [ -z "$PUBLIC_DOMAIN" ] && [ -t 0 ]; then
  read -r -p "HTTPS domain for control tunnel (leave blank for LAN/Mesh only): " PUBLIC_DOMAIN
fi

rand_secret() {
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex 24
  else
    python3 -c 'import secrets; print(secrets.token_hex(24))'
  fi
}

rand_b64_key() {
  python3 -c 'import base64, secrets; print(base64.b64encode(secrets.token_bytes(32)).decode())'
}

mkdir -p ./data/caddy_data ./data/caddy_config ./data/headscale ./data/portal

if [ ! -f .env ]; then
  cat > .env <<EOF
NODE_NAME=${NODE_NAME}
NODE_REGION=${NODE_REGION}
PUBLIC_HOST=${PUBLIC_HOST}
PUBLIC_DOMAIN=${PUBLIC_DOMAIN:-:80}
STREAM_SIGNAL_PORT=21126
STREAM_RELAY_PORT=21127
STREAM_UDP_RELAY_PORT=21129
HEADSCALE_STUN_PORT=3479
STREAM_SERVER_KEY=$(rand_b64_key)
PANGDU_RELAY_REQUIRE_AUTH=${WITH_PORTAL}
PANGDU_RELAY_TICKET_SECRET=$(rand_secret)$(rand_secret)
PANGDU_ADMIN_TOKEN=$(rand_secret)
PANGDU_RECEIPT_SECRET=$(rand_secret)
PANGDU_JWT_SECRET=$(rand_secret)
PANGDU_EXPOSE_ADMIN_UI=0
PANGDU_ALLOW_LEGACY_ADMIN_TOKEN=0
PANGDU_ALLOW_NO_SMTP=0
EOF
  chmod 600 .env
  echo "[+] Generated fresh .env with unique 48-char random secrets."
fi

# shellcheck disable=SC1091
source .env

if [ ! -f Caddyfile ]; then
  cp Caddyfile.example Caddyfile
fi

if [ "$WITH_HEADSCALE" -eq 1 ] && [ ! -f headscale-config.yaml ]; then
  sed "s|__PUBLIC_HOST__|${PUBLIC_HOST}|g; s|__PUBLIC_DOMAIN__|${PUBLIC_DOMAIN:-$PUBLIC_HOST}|g" \
    headscale-config.example.yaml > headscale-config.yaml
fi

PROFILES=()
[ "$WITH_HEADSCALE" -eq 1 ] && PROFILES+=(--profile headscale)
[ "$WITH_PORTAL" -eq 1 ] && PROFILES+=(--profile portal)

echo "[+] Building and starting Pangdu containers..."
docker compose "${PROFILES[@]}" up -d --build

CTRL_URL=""
if [ -n "${PUBLIC_DOMAIN:-}" ] && [ "${PUBLIC_DOMAIN}" != ":80" ]; then
  CTRL_URL="https://${PUBLIC_DOMAIN}/pangdu-relay"
fi

SETUP_URI="$(python3 - "$NODE_NAME" "$NODE_REGION" "${PUBLIC_HOST}:${STREAM_SIGNAL_PORT:-21126}" "${PUBLIC_HOST}:${STREAM_RELAY_PORT:-21127}" "${STREAM_SERVER_KEY}" "$CTRL_URL" <<'PY'
import sys, urllib.parse
name, region, id_srv, rel_srv, key, ctrl = sys.argv[1:7]
q = {"name": name, "region": region, "id": id_srv, "relay": rel_srv, "key": key}
if ctrl:
    q["control"] = ctrl
print("pangdu://setup?" + urllib.parse.urlencode(q))
PY
)"

echo ""
echo "============================================================"
echo "  ✓ Pangdu Clean-Room Server is LIVE!"
echo "============================================================"
echo "  Stream Signaling : ${PUBLIC_HOST}:${STREAM_SIGNAL_PORT:-21126} (TCP + UDP STUN/PDUR)"
echo "  Stream TCP Relay : ${PUBLIC_HOST}:${STREAM_RELAY_PORT:-21127} (TCP Blind E2EE)"
echo "  Stream UDP Relay : ${PUBLIC_HOST}:${STREAM_UDP_RELAY_PORT:-21129} (UDP PDUR + XOR-FEC)"
if [ -n "$CTRL_URL" ]; then
  echo "  Control Tunnel   : ${CTRL_URL} (HTTPS/WSS 443)"
fi
echo ""
echo "  Open these firewall / security-group ports:"
echo "    - TCP 21126, 21127"
echo "    - UDP 21126, 21129 (IPv4/IPv6 UDP STUN, P2P hole-punching & PDUR UDP blind relay)"
echo "    - TCP 80, 443 (if using HTTPS domain for control tunnel)"
echo ""
echo "  One-Click Import URI (paste in Android or Windows Pangdu):"
echo "  ${SETUP_URI}"
echo ""
if command -v qrencode >/dev/null 2>&1; then
  qrencode -t ANSIUTF8 "$SETUP_URI"
fi
echo "============================================================"
