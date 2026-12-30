"""Short-lived HMAC-SHA256 relay authorization tickets & dynamic node provisioning.

All official signaling/relay connections require an authenticated user account.
- Regular users receive ONLY the single abstracted "官方中转" node (hiding real region/IP/other nodes).
- Administrators and users with active admin-granted beta releases dynamically receive the private multi-node pool.
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import secrets
import time
from typing import Any

from fastapi import APIRouter, Depends, Request, Response
from fastapi.responses import JSONResponse

from .auth import get_client_ip, get_current_user
from .db import db_conn
from .feedback import ApiError
from .ratelimit import check_rate_limit

router = APIRouter(tags=["relay"])

TICKET_PREFIX = "pdt1"
DEFAULT_TICKET_TTL = 900  # 15 minutes


def _b64url_encode(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def _b64url_decode(encoded: str) -> bytes:
    pad = "=" * ((4 - len(encoded) % 4) % 4)
    return base64.urlsafe_b64decode(encoded + pad)


def sign_relay_ticket(
    secret: str,
    *,
    user_id: str,
    tier: str,
    ttl_seconds: int = DEFAULT_TICKET_TTL,
    now_ts: int | None = None,
) -> tuple[str, int]:
    """Produce a compact self-verifying HMAC-SHA256 ticket: pdt1.<payload_b64url>.<sig_b64url>."""
    if not secret or len(secret.strip()) < 16:
        raise ValueError("Relay ticket secret is not configured.")
    iat = int(time.time()) if now_ts is None else int(now_ts)
    exp = iat + max(60, min(int(ttl_seconds), 3600))
    payload = {
        "v": 1,
        "uid": user_id,
        "tier": tier,
        "iat": iat,
        "exp": exp,
        "jti": secrets.token_hex(8),
    }
    payload_b64 = _b64url_encode(json.dumps(payload, separators=(",", ":"), sort_keys=True).encode("utf-8"))
    signing_input = f"{TICKET_PREFIX}.{payload_b64}".encode("ascii")
    sig = hmac.new(secret.encode("utf-8"), signing_input, hashlib.sha256).digest()
    return f"{TICKET_PREFIX}.{payload_b64}.{_b64url_encode(sig)}", exp


def verify_relay_ticket(secret: str, token: str, *, now_ts: int | None = None) -> dict[str, Any] | None:
    """Verify a pdt1 ticket in constant time. Returns payload dict or None."""
    if not secret or not isinstance(token, str):
        return None
    parts = token.strip().split(".")
    if len(parts) != 3 or parts[0] != TICKET_PREFIX:
        return None
    signing_input = f"{parts[0]}.{parts[1]}".encode("ascii")
    expected = hmac.new(secret.encode("utf-8"), signing_input, hashlib.sha256).digest()
    try:
        actual = _b64url_decode(parts[2])
        if len(actual) != 32 or not hmac.compare_digest(expected, actual):
            return None
        payload = json.loads(_b64url_decode(parts[1]).decode("utf-8"))
    except Exception:
        return None
    if not isinstance(payload, dict) or payload.get("v") != 1:
        return None
    uid = payload.get("uid")
    tier = payload.get("tier")
    iat = payload.get("iat")
    exp = payload.get("exp")
    if (
        not isinstance(uid, str) or not uid
        or tier not in ("official", "beta", "admin")
        or not isinstance(iat, int) or not isinstance(exp, int)
    ):
        return None
    now = int(time.time()) if now_ts is None else int(now_ts)
    if iat > now + 60 or exp < now - 30:
        return None
    return payload


def _parse_json_nodes(raw: str) -> list[dict[str, Any]]:
    if not raw or not raw.strip():
        return []
    try:
        parsed = json.loads(raw)
    except Exception:
        return []
    if isinstance(parsed, dict):
        return [parsed]
    if isinstance(parsed, list):
        return [item for item in parsed if isinstance(item, dict)]
    return []


def _normalize_node(raw: dict[str, Any], *, default_control: str, is_official: bool) -> dict[str, Any] | None:
    signal_addr = str(raw.get("signalAddr", raw.get("idServer", ""))).strip()
    relay_addr = str(raw.get("relayAddr", raw.get("relayServer", ""))).strip()
    control_url = str(raw.get("controlRelayUrl", default_control)).strip()
    if not signal_addr and not relay_addr and not control_url:
        return None
    udp_port = raw.get("udpRelayPort", 21129)
    if not isinstance(udp_port, int) or not (1 <= udp_port <= 65535):
        udp_port = 21129
    return {
        "id": "official" if is_official else str(raw.get("id", "node")).strip()[:32],
        "name": "官方中转" if is_official else str(raw.get("name", "内测节点")).strip()[:64],
        "region": "OFFICIAL" if is_official else str(raw.get("region", "BETA")).strip()[:16],
        "signalAddr": signal_addr,
        "relayAddr": relay_addr,
        "idServer": signal_addr,
        "relayServer": relay_addr,
        "udpRelayPort": udp_port,
        "controlRelayUrl": control_url,
        "enabled": True,
        "isPrimary": bool(raw.get("isPrimary", is_official)),
        "builtIn": True,
    }


@router.post("/relay/ticket")
async def issue_relay_ticket(request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    """Issue a short-lived HMAC relay ticket + authorized node list for the logged-in account."""
    settings = request.app.state.settings
    secret = settings.relay_ticket_secret or settings.jwt_secret
    ip = get_client_ip(request)

    with db_conn(settings.data_dir) as db:
        if not check_rate_limit(db, f"relay_ticket_ip:{ip}", limit=60, window=600):
            raise ApiError(429, "rate_limited", "请求中继凭据过于频繁，请稍后再试。")
        if not check_rate_limit(db, f"relay_ticket_usr:{user['id']}", limit=30, window=600):
            raise ApiError(429, "rate_limited", "当前账号请求中继凭据过于频繁，请稍后再试。")

        has_beta_grant = False
        if user.get("role") != "admin":
            row = db.execute(
                """SELECT 1 FROM beta_grants g
                   JOIN beta_releases r ON r.id = g.release_id
                   WHERE g.user_id = ? AND r.status = 'active'
                   LIMIT 1""",
                (user["id"],),
            ).fetchone()
            has_beta_grant = row is not None

    if user.get("role") == "admin":
        tier = "admin"
    elif has_beta_grant:
        tier = "beta"
    else:
        tier = "official"

    ttl = settings.relay_ticket_ttl
    ticket, exp = sign_relay_ticket(secret, user_id=user["id"], tier=tier, ttl_seconds=ttl)

    default_control = settings.relay_control_url or (settings.allowed_origin.rstrip("/") + "/pangdu-relay")
    official_raw = _parse_json_nodes(settings.relay_official_node_json)
    nodes: list[dict[str, Any]] = []
    if tier in ("admin", "beta"):
        beta_raw = _parse_json_nodes(settings.relay_beta_nodes_json)
        for item in beta_raw:
            n = _normalize_node(item, default_control=default_control, is_official=False)
            if n:
                nodes.append(n)
    if not nodes:
        for item in official_raw[:1]:
            n = _normalize_node(item, default_control=default_control, is_official=True)
            if n:
                nodes.append(n)
    if not nodes:
        nodes.append({
            "id": "official",
            "name": "官方中转",
            "region": "OFFICIAL",
            "signalAddr": "",
            "relayAddr": "",
            "idServer": "",
            "relayServer": "",
            "udpRelayPort": 21129,
            "controlRelayUrl": default_control,
            "enabled": True,
            "isPrimary": True,
            "builtIn": True,
        })
    elif not any(n["isPrimary"] for n in nodes):
        nodes[0]["isPrimary"] = True

    return JSONResponse({
        "ok": True,
        "ticket": ticket,
        "expiresAt": exp,
        "ttlSeconds": ttl,
        "tier": tier,
        "controlRelayUrl": default_control,
        "nodes": nodes,
    })
