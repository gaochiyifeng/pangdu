"""Same-account automatic PC discovery directory (zero access-password storage).

Security invariants (Plan A):
- Strictly isolated by authenticated user_id (JWT required on every endpoint).
- Never accepts, logs, or persists any remote-desktop access password.
- Each mobile device still authenticates to a newly discovered PC once with the PC's
  access password over X25519 + AES-256-GCM E2EE; the server only holds device metadata
  and online heartbeat timestamps.
"""
from __future__ import annotations

import ipaddress
import json
import re
import time
from typing import Any

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from .auth import get_client_ip, get_current_user
from .db import db_conn
from .feedback import ApiError
from .ratelimit import check_rate_limit

router = APIRouter(tags=["devices"])

ONLINE_TTL_SECONDS = 180
MAX_DEVICES_PER_USER = 24
ALLOWED_PLATFORMS = frozenset({"windows", "macos", "linux"})
FORBIDDEN_PASSWORD_KEYS = frozenset({"password", "access_password", "accessPassword", "secret", "passcode"})


def _clean_device_code(raw: Any) -> str:
    digits = "".join(ch for ch in str(raw or "") if ch.isdigit())
    if not (6 <= len(digits) <= 12):
        raise ApiError(400, "invalid_device_code", "设备码格式不正确（需为 6–12 位数字）。")
    return digits


def _clean_ip_list(raw: Any, *, family: int, limit: int) -> list[str]:
    if not isinstance(raw, list):
        return []
    out: list[str] = []
    seen: set[str] = set()
    for item in raw:
        text = str(item or "").strip().split("%")[0]
        if not text or text in seen:
            continue
        try:
            addr = ipaddress.ip_address(text)
        except ValueError:
            continue
        if addr.version != family or addr.is_loopback or addr.is_unspecified or addr.is_multicast:
            continue
        if family == 6 and addr.is_link_local:
            continue
        norm = str(addr)
        if norm not in seen:
            seen.add(norm)
            out.append(norm)
        if len(out) >= limit:
            break
    return out


def _clean_optional_ip(raw: Any) -> str:
    text = str(raw or "").strip().split("%")[0]
    if not text:
        return ""
    try:
        addr = ipaddress.ip_address(text)
    except ValueError:
        return ""
    if addr.is_loopback or addr.is_unspecified or addr.is_multicast:
        return ""
    return str(addr)


def _clean_port(raw: Any, default: int) -> int:
    try:
        p = int(raw)
        if 1 <= p <= 65535:
            return p
    except (TypeError, ValueError):
        pass
    return default


def _parse_json_list(raw: str) -> list[str]:
    try:
        parsed = json.loads(raw or "[]")
        if isinstance(parsed, list):
            return [str(x) for x in parsed if isinstance(x, str)]
    except Exception:
        pass
    return []


@router.post("/devices/heartbeat")
async def device_heartbeat(request: Request, user: dict[str, Any] = Depends(get_current_user)):
    settings = request.app.state.settings
    ip = get_client_ip(request)
    try:
        body = await request.json()
    except Exception:
        raise ApiError(400, "invalid_json", "请求体不是有效的 JSON。")
    if not isinstance(body, dict):
        raise ApiError(400, "invalid_json", "请求体必须为 JSON 对象。")

    # Hard guardrail: never accept or store any remote access password on the server.
    for key in body.keys():
        if str(key).strip() in FORBIDDEN_PASSWORD_KEYS:
            raise ApiError(400, "password_forbidden", "安全策略禁止向服务器上传电脑访问密码。")

    device_code = _clean_device_code(body.get("device_code", body.get("deviceCode")))
    host_name = re.sub(r"[\r\n\t]+", " ", str(body.get("host_name", body.get("hostName")) or "")).strip()[:64]
    if not host_name:
        host_name = f"PC-{device_code[-4:]}"
    platform = str(body.get("platform") or "windows").strip().lower()
    if platform not in ALLOWED_PLATFORMS:
        platform = "windows"
    app_version = re.sub(r"[^A-Za-z0-9._+-]", "", str(body.get("app_version", body.get("appVersion")) or ""))[:32]
    lan_ips = _clean_ip_list(body.get("lan_ips", body.get("lanIps")), family=4, limit=8)
    lan_ipv6s = _clean_ip_list(body.get("lan_ipv6s", body.get("lanIpv6s")), family=6, limit=6)
    mesh_ip = _clean_optional_ip(body.get("mesh_ip", body.get("meshIp")))
    stream_port = _clean_port(body.get("stream_port", body.get("streamPort")), 21128)
    control_port = _clean_port(body.get("control_port", body.get("controlPort")), 21120)
    host_id = re.sub(r"[^A-Za-z0-9_-]", "", str(body.get("host_id", body.get("hostId")) or ""))[:64]

    now_ts = int(time.time())
    with db_conn(settings.data_dir) as db:
        check_rate_limit(db, f"dev_hb_ip:{ip}", limit=120, window=60)
        check_rate_limit(db, f"dev_hb_usr:{user['id']}", limit=120, window=60)

        existing = db.execute(
            "SELECT 1 FROM account_devices WHERE user_id = ? AND device_code = ?",
            (user["id"], device_code),
        ).fetchone()
        if not existing:
            cnt_row = db.execute(
                "SELECT COUNT(*) AS c FROM account_devices WHERE user_id = ?",
                (user["id"],),
            ).fetchone()
            if cnt_row and int(cnt_row["c"]) >= MAX_DEVICES_PER_USER:
                raise ApiError(400, "device_limit_reached", f"单账号最多登记 {MAX_DEVICES_PER_USER} 台电脑，请先解绑旧设备。")

        db.execute(
            """
            INSERT INTO account_devices (
                user_id, device_code, host_name, platform, app_version,
                lan_ips_json, lan_ipv6s_json, mesh_ip, stream_port, control_port,
                host_id, last_seen_at, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(user_id, device_code) DO UPDATE SET
                host_name = excluded.host_name,
                platform = excluded.platform,
                app_version = excluded.app_version,
                lan_ips_json = excluded.lan_ips_json,
                lan_ipv6s_json = excluded.lan_ipv6s_json,
                mesh_ip = excluded.mesh_ip,
                stream_port = excluded.stream_port,
                control_port = excluded.control_port,
                host_id = CASE WHEN excluded.host_id <> '' THEN excluded.host_id ELSE account_devices.host_id END,
                last_seen_at = excluded.last_seen_at
            """,
            (
                user["id"],
                device_code,
                host_name,
                platform,
                app_version,
                json.dumps(lan_ips, separators=(",", ":")),
                json.dumps(lan_ipv6s, separators=(",", ":")),
                mesh_ip,
                stream_port,
                control_port,
                host_id,
                now_ts,
                now_ts,
            ),
        )

    return JSONResponse(
        {
            "ok": True,
            "device_code": device_code,
            "host_name": host_name,
            "last_seen_at": now_ts,
            "online_ttl_sec": ONLINE_TTL_SECONDS,
        }
    )


@router.get("/devices")
async def list_account_devices(request: Request, user: dict[str, Any] = Depends(get_current_user)):
    settings = request.app.state.settings
    ip = get_client_ip(request)
    now_ts = int(time.time())
    with db_conn(settings.data_dir) as db:
        check_rate_limit(db, f"dev_list_ip:{ip}", limit=60, window=60)
        rows = db.execute(
            """
            SELECT device_code, host_name, platform, app_version,
                   lan_ips_json, lan_ipv6s_json, mesh_ip,
                   stream_port, control_port, host_id, last_seen_at, created_at
            FROM account_devices
            WHERE user_id = ?
            ORDER BY last_seen_at DESC
            """,
            (user["id"],),
        ).fetchall()

    devices = []
    for row in rows:
        last_seen = int(row["last_seen_at"] or 0)
        is_online = (now_ts - last_seen) <= ONLINE_TTL_SECONDS
        devices.append(
            {
                "device_code": row["device_code"],
                "host_name": row["host_name"],
                "platform": row["platform"],
                "app_version": row["app_version"],
                "lan_ips": _parse_json_list(row["lan_ips_json"]),
                "lan_ipv6s": _parse_json_list(row["lan_ipv6s_json"]),
                "mesh_ip": row["mesh_ip"],
                "stream_port": int(row["stream_port"] or 21128),
                "control_port": int(row["control_port"] or 21120),
                "host_id": row["host_id"],
                "last_seen_at": last_seen,
                "online": is_online,
            }
        )
    devices.sort(key=lambda d: (0 if d["online"] else 1, -d["last_seen_at"]))
    return JSONResponse(
        {
            "ok": True,
            "server_time": now_ts,
            "online_ttl_sec": ONLINE_TTL_SECONDS,
            "devices": devices,
        }
    )


@router.delete("/devices/{device_code}")
async def delete_account_device(
    device_code: str,
    request: Request,
    user: dict[str, Any] = Depends(get_current_user),
):
    settings = request.app.state.settings
    ip = get_client_ip(request)
    clean_code = _clean_device_code(device_code)
    with db_conn(settings.data_dir) as db:
        check_rate_limit(db, f"dev_del_ip:{ip}", limit=30, window=60)
        cur = db.execute(
            "DELETE FROM account_devices WHERE user_id = ? AND device_code = ?",
            (user["id"], clean_code),
        )
    return JSONResponse({"ok": True, "removed": cur.rowcount > 0, "device_code": clean_code})
