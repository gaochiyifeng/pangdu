"""Authenticated targeted beta distribution (admin push, invite codes, per-user delivery)."""
from __future__ import annotations

import base64
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import re
import secrets
from typing import Any
from urllib.parse import urlsplit

from fastapi import APIRouter, Depends, Request, Response
from fastapi.responses import FileResponse, JSONResponse, RedirectResponse

from .admin import get_admin_identity, require_step_up
from .auth import get_client_ip, get_current_user, write_audit
from .db import db_conn, now
from .feedback import ApiError, read_json_body

router = APIRouter(tags=["beta"])

PLATFORMS = {"android", "windows", "macos", "ios"}
APP_PLATFORMS = PLATFORMS | {"all"}
PLATFORM_EXTS = {
    "android": ".apk",
    "windows": ".zip",
    "macos": ".dmg",
    "ios": ".ipa",
}
ALLOWED_EXTS = {".apk", ".zip", ".dmg", ".ipa", ".exe", ".pkg"}
TARGET_MODES = {"specific", "admin_only"}
RELEASE_STATUSES = {"draft", "active", "paused", "revoked"}
MAX_BETA_UPLOAD_BYTES = 200 * 1024 * 1024  # 200 MiB
VERSION_RE = re.compile(r"^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$")
SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
INVITE_RE = re.compile(r"^[A-Z0-9][A-Z0-9-]{3,39}$")


def _beta_files_dir(data_dir: Path) -> Path:
    d = data_dir / "beta_files"
    d.mkdir(parents=True, exist_ok=True)
    return d


def _normalize_target_users(raw: Any) -> list[str]:
    if raw is None:
        return []
    if isinstance(raw, str):
        parts = re.split(r"[\s,;，；]+", raw.strip())
    elif isinstance(raw, list):
        parts = [str(item).strip() for item in raw]
    else:
        raise ApiError(400, "invalid_target_users", "指定账号列表格式不正确。")
    cleaned: list[str] = []
    seen: set[str] = set()
    for item in parts:
        val = item.strip().lower()
        if not val:
            continue
        if len(val) > 160:
            raise ApiError(400, "invalid_target_users", "单个指定账号过长。")
        if val not in seen:
            seen.add(val)
            cleaned.append(val)
    if len(cleaned) > 200:
        raise ApiError(400, "invalid_target_users", "单次最多指定 200 个账号。")
    return cleaned


def _validate_https_url(url: str) -> str:
    clean = url.strip()
    if not clean or len(clean) > 2048 or any(ord(c) < 32 for c in clean):
        raise ApiError(400, "invalid_url", "请填写有效的 HTTPS 下载地址。")
    parsed = urlsplit(clean)
    if parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password:
        raise ApiError(400, "invalid_url", "下载地址必须使用 HTTPS 且不能包含账号信息。")
    return clean


def _parse_release_meta(data: dict[str, Any], *, require_url_and_sha: bool) -> dict[str, Any]:
    platform = str(data.get("platform", "")).strip().lower()
    if platform not in PLATFORMS:
        raise ApiError(400, "invalid_platform", "平台仅支持 android / windows / macos / ios。")
    version_name = str(data.get("versionName", "")).strip()
    if not VERSION_RE.fullmatch(version_name):
        raise ApiError(400, "invalid_version", "版本号格式不正确（示例：0.014-b36）。")
    raw_code = data.get("versionCode")
    if isinstance(raw_code, bool) or not isinstance(raw_code, int) or not (1 <= raw_code <= 2_100_000_000):
        try:
            if isinstance(raw_code, str) and raw_code.strip().isdigit():
                raw_code = int(raw_code.strip())
            else:
                raise ValueError()
        except ValueError:
            raise ApiError(400, "invalid_version_code", "构建号必须为正整数。") from None
        if not (1 <= raw_code <= 2_100_000_000):
            raise ApiError(400, "invalid_version_code", "构建号超出有效范围。")
    notes = str(data.get("notes", "")).strip()
    if len(notes) > 4000 or "\x00" in notes:
        raise ApiError(400, "invalid_notes", "更新说明不能超过 4000 字。")
    target_mode = str(data.get("targetMode", "specific")).strip() or "specific"
    if target_mode not in TARGET_MODES:
        raise ApiError(400, "invalid_target_mode", "已关闭按范围群发；内测仅支持管理员永久自动获取，普通用户需由管理员手动批准或逐个定向发送。")
    target_users = _normalize_target_users(data.get("targetUsers", []))
    status = str(data.get("status", "active")).strip()
    if status not in RELEASE_STATUSES:
        raise ApiError(400, "invalid_status", "发布状态不正确。")
    forced = 1 if data.get("forced") else 0

    sha256_hex = str(data.get("sha256", "")).strip().lower()
    download_url = str(data.get("downloadUrl", "")).strip()
    size_bytes = data.get("sizeBytes", 0)
    if isinstance(size_bytes, bool) or not isinstance(size_bytes, int) or size_bytes < 0 or size_bytes > MAX_BETA_UPLOAD_BYTES:
        size_bytes = 0
    if require_url_and_sha:
        if not SHA256_RE.fullmatch(sha256_hex):
            raise ApiError(400, "invalid_sha256", "请填写 64 位 SHA-256 校验值。")
        download_url = _validate_https_url(download_url)

    return {
        "platform": platform,
        "version_name": version_name,
        "version_code": raw_code,
        "sha256": sha256_hex,
        "size_bytes": size_bytes,
        "download_url": download_url,
        "notes": notes,
        "target_mode": target_mode,
        "target_users": target_users,
        "forced": forced,
        "status": status,
    }


def _user_eligible(user: dict[str, Any], row: Any, db: Any = None) -> bool:
    if row["status"] != "active":
        return False
    role = user.get("role", "user")
    # Administrators ALWAYS receive every active beta release automatically (never scoped).
    if role == "admin":
        return True
    mode = row["target_mode"]
    if mode == "admin_only":
        return False
    # Non-admins ONLY receive releases explicitly dispatched to them by an administrator.
    if db is not None and user.get("id"):
        if db.execute(
            "SELECT 1 FROM beta_grants WHERE release_id = ? AND user_id = ?",
            (row["id"], user["id"]),
        ).fetchone():
            return True
    if mode == "specific":
        try:
            targets = set(json.loads(row["target_users"] or "[]"))
        except Exception:
            targets = set()
        email = str(user.get("email", "")).strip().lower()
        uid = str(user.get("id", "")).strip().lower()
        return email in targets or uid in targets
    return False


def _api_prefix_for(request: Request) -> str:
    return "/pangdu/api/v1" if request.url.path.startswith("/pangdu/") else "/api/v1"


def _serialize_release(
    row: Any,
    request: Request,
    *,
    include_admin_fields: bool = False,
    stats: dict[str, int] | None = None,
) -> dict[str, Any]:
    stored = bool(row["stored_file"])
    prefix = _api_prefix_for(request)
    if stored:
        origin = request.app.state.settings.allowed_origin.rstrip("/")
        if prefix.startswith("/pangdu/") and request.app.state.settings.legacy_origin:
            origin = request.app.state.settings.legacy_origin.rstrip("/")
        effective_url = f"{origin}{prefix}/beta/download/{row['id']}"
        download_path = f"{prefix}/beta/download/{row['id']}"
    else:
        effective_url = row["download_url"]
        download_path = row["download_url"]

    item: dict[str, Any] = {
        "id": row["id"],
        "platform": row["platform"],
        "versionName": row["version_name"],
        "versionCode": row["version_code"],
        "sha256": row["sha256"],
        "sizeBytes": row["size_bytes"],
        "fileName": row["file_name"] or f"pangdu-{row['platform']}-{row['version_name']}{PLATFORM_EXTS.get(row['platform'], '')}",
        "downloadUrl": effective_url,
        "downloadPath": download_path,
        "requiresAuthDownload": stored,
        "notes": row["notes"],
        "targetMode": row["target_mode"],
        "forced": bool(row["forced"]),
        "status": row["status"],
        "updatedAt": row["updated_at"],
    }
    if include_admin_fields:
        try:
            targets = json.loads(row["target_users"] or "[]")
        except Exception:
            targets = []
        item["targetUsers"] = targets
        item["storedLocally"] = stored
        item["createdBy"] = row["created_by"]
        item["createdAt"] = row["created_at"]
        item["stats"] = stats or {"checked": 0, "downloaded": 0, "installed": 0}
    return item


# ---------------------------------------------------------------------------
# Authenticated user endpoints (opt-in beta track, invite redemption & check)
# ---------------------------------------------------------------------------

@router.post("/auth/me/beta/redeem")
async def redeem_beta_invite(request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    raise ApiError(
        403,
        "beta_admin_dispatch_only",
        "已关闭自助邀请码通道；请提交内测申请，由管理员审核后逐个定向发放内测版本。",
    )


@router.post("/auth/me/beta/apply")
async def apply_for_beta(request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    """Registered users may ONLY apply for beta access; only an administrator can approve and send a build."""
    if user.get("role") == "admin":
        raise ApiError(400, "already_admin", "管理员账号已自动具备全部内测权限，无需申请。")
    data = await read_json_body(request)
    platform = str(data.get("platform", "android")).strip().lower()
    if platform not in APP_PLATFORMS:
        raise ApiError(400, "invalid_platform", "申请平台仅支持 android / windows / macos / ios / all。")
    device_info = str(data.get("deviceInfo", "")).strip()[:160]
    reason = str(data.get("reason", "")).strip()[:500]
    if "\x00" in device_info or "\x00" in reason:
        raise ApiError(400, "invalid_input", "申请内容包含非法字符。")

    settings = request.app.state.settings
    ip = get_client_ip(request)
    app_id = "bapp_" + secrets.token_hex(8)
    ts = now()

    with db_conn(settings.data_dir) as db:
        existing = db.execute(
            "SELECT id, created_at FROM beta_applications WHERE user_id = ? AND status = 'pending' LIMIT 1",
            (user["id"],),
        ).fetchone()
        if existing:
            raise ApiError(409, "already_pending", "你已有一条待管理员审核的内测申请，请耐心等待发放。")
        db.execute(
            """INSERT INTO beta_applications (
                 id, user_id, email, nickname, platform, device_info, reason,
                 status, admin_note, assigned_release_id, reviewed_by, created_at, reviewed_at
               ) VALUES (?, ?, ?, ?, ?, ?, ?, 'pending', '', '', '', ?, '')""",
            (app_id, user["id"], user["email"], user.get("nickname", ""), platform, device_info, reason, ts),
        )
        write_audit(db, actor=user["id"], action="apply_beta", target=f"{app_id}:{platform}", ip=ip)

    return JSONResponse({
        "ok": True,
        "application": {
            "id": app_id,
            "platform": platform,
            "deviceInfo": device_info,
            "reason": reason,
            "status": "pending",
            "adminNote": "",
            "createdAt": ts,
        },
    }, status_code=201)


@router.get("/auth/me/beta/application")
async def get_my_beta_application(request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        rows = db.execute(
            "SELECT * FROM beta_applications WHERE user_id = ? ORDER BY created_at DESC LIMIT 5",
            (user["id"],),
        ).fetchall()
    history = [
        {
            "id": r["id"],
            "platform": r["platform"],
            "deviceInfo": r["device_info"],
            "reason": r["reason"],
            "status": r["status"],
            "adminNote": r["admin_note"],
            "assignedReleaseId": r["assigned_release_id"],
            "createdAt": r["created_at"],
            "reviewedAt": r["reviewed_at"],
        }
        for r in rows
    ]
    return JSONResponse({
        "releaseTrack": user.get("release_track", "stable"),
        "role": user.get("role", "user"),
        "application": history[0] if history else None,
        "history": history,
    })


@router.post("/auth/me/beta/leave")
async def leave_beta_track(request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    if user.get("role") == "admin":
        raise ApiError(400, "admin_always_beta", "管理员账号永久默认保持内测通道。")
    settings = request.app.state.settings
    ip = get_client_ip(request)
    with db_conn(settings.data_dir) as db:
        db.execute("UPDATE users SET release_track = 'stable' WHERE id = ?", (user["id"],))
        write_audit(db, actor=user["id"], action="leave_beta_track", target=user["id"], ip=ip)
    return JSONResponse({"ok": True, "releaseTrack": "stable"})


@router.get("/beta/check")
async def check_beta_update(
    request: Request,
    platform: str = "android",
    versionCode: int = 0,
    user: dict[str, Any] = Depends(get_current_user),
) -> Response:
    plat = platform.strip().lower()
    if plat not in PLATFORMS:
        raise ApiError(400, "invalid_platform", "平台参数无效。")
    if versionCode < 0 or versionCode > 2_100_000_000:
        versionCode = 0

    settings = request.app.state.settings
    selected = None
    with db_conn(settings.data_dir) as db:
        rows = db.execute(
            "SELECT * FROM beta_releases WHERE platform = ? AND status = 'active' ORDER BY version_code DESC, updated_at DESC",
            (plat,),
        ).fetchall()
        for row in rows:
            if _user_eligible(user, row, db):
                selected = row
                break
        if selected is not None:
            db.execute(
                """INSERT INTO beta_receipts(release_id, user_id, action, client_version_code, at)
                   VALUES (?, ?, 'checked', ?, ?)
                   ON CONFLICT(release_id, user_id, action) DO UPDATE SET client_version_code=excluded.client_version_code, at=excluded.at""",
                (selected["id"], user["id"], versionCode, now()),
            )

    serialized = _serialize_release(selected, request) if selected is not None else None
    update_available = bool(selected is not None and selected["version_code"] > versionCode)
    return JSONResponse({
        "eligible": selected is not None,
        "releaseTrack": user.get("release_track", "stable"),
        "role": user.get("role", "user"),
        "updateAvailable": update_available,
        "release": serialized,
    })


@router.get("/beta/list")
async def list_my_beta_releases(
    request: Request,
    user: dict[str, Any] = Depends(get_current_user),
) -> Response:
    settings = request.app.state.settings
    items: list[dict[str, Any]] = []
    seen_platforms: set[str] = set()
    with db_conn(settings.data_dir) as db:
        rows = db.execute(
            "SELECT * FROM beta_releases WHERE status = 'active' ORDER BY version_code DESC, updated_at DESC"
        ).fetchall()
        for row in rows:
            if row["platform"] in seen_platforms:
                continue
            if _user_eligible(user, row, db):
                seen_platforms.add(row["platform"])
                items.append(_serialize_release(row, request))
    return JSONResponse({
        "releaseTrack": user.get("release_track", "stable"),
        "role": user.get("role", "user"),
        "items": items,
    })


@router.get("/beta/download/{release_id}")
async def download_beta_release(
    release_id: str,
    request: Request,
    user: dict[str, Any] = Depends(get_current_user),
) -> Response:
    if not re.fullmatch(r"beta_[0-9a-f]{12,24}", release_id):
        raise ApiError(404, "not_found", "内测版本不存在。")
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        row = db.execute("SELECT * FROM beta_releases WHERE id = ?", (release_id,)).fetchone()
        if not row or not _user_eligible(user, row, db):
            raise ApiError(403, "beta_forbidden", "当前账号无权下载此内测版本，或该版本已暂停/撤回。")
        db.execute(
            """INSERT INTO beta_receipts(release_id, user_id, action, client_version_code, at)
               VALUES (?, ?, 'downloaded', 0, ?)
               ON CONFLICT(release_id, user_id, action) DO UPDATE SET at=excluded.at""",
            (row["id"], user["id"], now()),
        )
        db.execute(
            """INSERT INTO downloads (version, day, count) VALUES (?, ?, 1)
               ON CONFLICT(version, day) DO UPDATE SET count = count + 1""",
            (f"beta-{row['platform']}-{row['version_name']}", datetime.now(timezone.utc).strftime("%Y-%m-%d")),
        )

    if row["stored_file"]:
        files_dir = _beta_files_dir(settings.data_dir).resolve()
        candidate = (files_dir / row["stored_file"]).resolve()
        if candidate.parent != files_dir or not candidate.is_file() or candidate.is_symlink():
            raise ApiError(404, "file_missing", "内测安装包文件不存在。")
        fname = row["file_name"] or candidate.name
        media = "application/vnd.android.package-archive" if fname.endswith(".apk") else "application/octet-stream"
        return FileResponse(
            candidate,
            filename=fname,
            media_type=media,
            headers={"X-Pangdu-Sha256": row["sha256"]},
        )

    return RedirectResponse(url=row["download_url"], status_code=302)


@router.post("/beta/receipt")
async def report_beta_receipt(
    request: Request,
    user: dict[str, Any] = Depends(get_current_user),
) -> Response:
    data = await read_json_body(request)
    release_id = str(data.get("releaseId", "")).strip()
    action = str(data.get("action", "installed")).strip()
    version_code = data.get("versionCode", 0)
    if action not in {"downloaded", "installed"} or not re.fullmatch(r"beta_[0-9a-f]{12,24}", release_id):
        raise ApiError(400, "invalid_receipt", "回执参数不正确。")
    if not isinstance(version_code, int) or isinstance(version_code, bool) or version_code < 0:
        version_code = 0

    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        row = db.execute("SELECT * FROM beta_releases WHERE id = ?", (release_id,)).fetchone()
        if not row or not _user_eligible(user, row, db):
            raise ApiError(403, "beta_forbidden", "当前账号无权提交此版本回执。")
        db.execute(
            """INSERT INTO beta_receipts(release_id, user_id, action, client_version_code, at)
               VALUES (?, ?, ?, ?, ?)
               ON CONFLICT(release_id, user_id, action) DO UPDATE SET client_version_code=excluded.client_version_code, at=excluded.at""",
            (release_id, user["id"], action, version_code, now()),
        )
    return JSONResponse({"ok": True})


# ---------------------------------------------------------------------------
# Admin Beta Push Console APIs (Single TOTP-verified admin supported!)
# ---------------------------------------------------------------------------

@router.get("/admin/beta/releases")
async def admin_list_beta(request: Request) -> Response:
    get_admin_identity(request)
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        rows = db.execute("SELECT * FROM beta_releases ORDER BY updated_at DESC, version_code DESC").fetchall()
        receipt_rows = db.execute(
            "SELECT release_id, action, COUNT(*) as cnt FROM beta_receipts GROUP BY release_id, action"
        ).fetchall()
        stats_map: dict[str, dict[str, int]] = {}
        for r in receipt_rows:
            bucket = stats_map.setdefault(r["release_id"], {"checked": 0, "downloaded": 0, "installed": 0})
            bucket[r["action"]] = r["cnt"]

        grant_rows = db.execute(
            "SELECT release_id, COUNT(*) as cnt FROM beta_grants GROUP BY release_id"
        ).fetchall()
        for gr in grant_rows:
            bucket = stats_map.setdefault(gr["release_id"], {"checked": 0, "downloaded": 0, "installed": 0, "granted": 0})
            bucket["granted"] = gr["cnt"]

        grant_detail_rows = db.execute(
            """SELECT g.release_id, g.user_id, g.note, g.granted_at,
                      u.email, u.nickname, r.platform, r.version_name, r.version_code
               FROM beta_grants g
               LEFT JOIN users u ON u.id = g.user_id
               LEFT JOIN beta_releases r ON r.id = g.release_id
               ORDER BY g.granted_at DESC
               LIMIT 200"""
        ).fetchall()
        grants = [
            {
                "releaseId": gd["release_id"],
                "userId": gd["user_id"],
                "email": gd["email"] or gd["user_id"],
                "nickname": gd["nickname"] or "",
                "platform": gd["platform"] or "",
                "versionName": gd["version_name"] or "",
                "versionCode": gd["version_code"] or 0,
                "note": gd["note"] or "",
                "grantedAt": gd["granted_at"],
            }
            for gd in grant_detail_rows
        ]

        app_rows = db.execute(
            """SELECT * FROM beta_applications
               ORDER BY CASE status WHEN 'pending' THEN 0 WHEN 'approved' THEN 1 ELSE 2 END, created_at DESC
               LIMIT 100"""
        ).fetchall()
        applications = [
            {
                "id": a["id"],
                "userId": a["user_id"],
                "email": a["email"],
                "nickname": a["nickname"],
                "platform": a["platform"],
                "deviceInfo": a["device_info"],
                "reason": a["reason"],
                "status": a["status"],
                "adminNote": a["admin_note"],
                "assignedReleaseId": a["assigned_release_id"],
                "reviewedBy": a["reviewed_by"],
                "createdAt": a["created_at"],
                "reviewedAt": a["reviewed_at"],
            }
            for a in app_rows
        ]
        pending_apps = sum(1 for a in applications if a["status"] == "pending")

        invites = [
            {
                "code": r["code"],
                "label": r["label"],
                "maxUses": r["max_uses"],
                "usedCount": r["used_count"],
                "expiresAt": r["expires_at"],
                "revoked": bool(r["revoked"]),
                "createdBy": r["created_by"],
                "createdAt": r["created_at"],
            }
            for r in db.execute("SELECT * FROM beta_invites ORDER BY created_at DESC LIMIT 50").fetchall()
        ]
        tester_count = db.execute(
            """SELECT COUNT(DISTINCT uid) FROM (
                 SELECT id AS uid FROM users WHERE status = 'active' AND role = 'admin'
                 UNION
                 SELECT g.user_id AS uid FROM beta_grants g
                 JOIN beta_releases r ON r.id = g.release_id
                 WHERE r.status = 'active'
               )"""
        ).fetchone()[0]
        total_users = db.execute("SELECT COUNT(*) FROM users WHERE status = 'active'").fetchone()[0]

    items = [
        _serialize_release(r, request, include_admin_fields=True, stats=stats_map.get(r["id"]))
        for r in rows
    ]
    return JSONResponse({
        "releases": items,
        "applications": applications,
        "pendingApplications": pending_apps,
        "grants": grants,
        "invites": invites,
        "testerCount": tester_count,
        "totalActiveUsers": total_users,
    })


@router.get("/admin/beta/applications")
async def admin_list_beta_applications(request: Request, status: str = "") -> Response:
    get_admin_identity(request)
    if status and status not in ("pending", "approved", "rejected"):
        raise ApiError(400, "invalid_filter", "状态筛选条件不正确。")
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        if status:
            rows = db.execute(
                "SELECT * FROM beta_applications WHERE status = ? ORDER BY created_at DESC LIMIT 100",
                (status,),
            ).fetchall()
        else:
            rows = db.execute(
                "SELECT * FROM beta_applications ORDER BY CASE status WHEN 'pending' THEN 0 ELSE 1 END, created_at DESC LIMIT 100"
            ).fetchall()
    return JSONResponse({
        "applications": [
            {
                "id": a["id"],
                "userId": a["user_id"],
                "email": a["email"],
                "nickname": a["nickname"],
                "platform": a["platform"],
                "deviceInfo": a["device_info"],
                "reason": a["reason"],
                "status": a["status"],
                "adminNote": a["admin_note"],
                "assignedReleaseId": a["assigned_release_id"],
                "reviewedBy": a["reviewed_by"],
                "createdAt": a["created_at"],
                "reviewedAt": a["reviewed_at"],
            }
            for a in rows
        ]
    })


@router.post("/admin/beta/applications/{app_id}/review")
async def admin_review_beta_application(app_id: str, request: Request) -> Response:
    """Only an administrator (with TOTP step-up) can approve/reject beta applications and dispatch a build."""
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    data = await read_json_body(request)

    decision = str(data.get("decision", "")).strip().lower()
    if decision not in ("approve", "reject"):
        raise ApiError(400, "invalid_decision", "审批决定仅支持 approve 或 reject。")
    admin_note = str(data.get("adminNote", "")).strip()[:500]
    release_id = str(data.get("releaseId", "")).strip()
    grant_tester_track = bool(data.get("grantTesterTrack", False))

    settings = request.app.state.settings
    ip = get_client_ip(request)
    ts = now()
    with db_conn(settings.data_dir) as db:
        app_row = db.execute("SELECT * FROM beta_applications WHERE id = ?", (app_id,)).fetchone()
        if not app_row:
            raise ApiError(404, "application_not_found", "内测申请不存在。")
        if decision == "approve":
            if release_id:
                rel = db.execute("SELECT id, status FROM beta_releases WHERE id = ?", (release_id,)).fetchone()
                if not rel:
                    raise ApiError(404, "release_not_found", "指定的内测版本不存在。")
                db.execute(
                    """INSERT OR REPLACE INTO beta_grants(release_id, user_id, granted_by, note, granted_at)
                       VALUES (?, ?, ?, ?, ?)""",
                    (release_id, app_row["user_id"], actor_id, admin_note, ts),
                )
            if grant_tester_track:
                db.execute("UPDATE users SET release_track = 'beta' WHERE id = ?", (app_row["user_id"],))
            db.execute(
                """UPDATE beta_applications
                   SET status = 'approved', admin_note = ?, assigned_release_id = ?, reviewed_by = ?, reviewed_at = ?
                   WHERE id = ?""",
                (admin_note, release_id, actor_id, ts, app_id),
            )
            write_audit(db, actor=actor_id, action="approve_beta_application", target=f"{app_id}:{app_row['user_id']}:{release_id}", ip=ip)
        else:
            db.execute(
                """UPDATE beta_applications
                   SET status = 'rejected', admin_note = ?, reviewed_by = ?, reviewed_at = ?
                   WHERE id = ?""",
                (admin_note, actor_id, ts, app_id),
            )
            write_audit(db, actor=actor_id, action="reject_beta_application", target=f"{app_id}:{app_row['user_id']}", ip=ip)

    return JSONResponse({"ok": True, "status": "approved" if decision == "approve" else "rejected"})


@router.post("/admin/beta/grants")
async def admin_send_beta_to_user(request: Request) -> Response:
    """Admin explicitly sends a specific beta release directly to a user account (by email or userId)."""
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    data = await read_json_body(request)

    release_id = str(data.get("releaseId", "")).strip()
    target_user = str(data.get("user", "")).strip().lower()
    note = str(data.get("note", "")).strip()[:500]
    if not release_id or not target_user:
        raise ApiError(400, "invalid_grant", "请选择要发放的内测版本并填写目标用户邮箱或 ID。")

    settings = request.app.state.settings
    ip = get_client_ip(request)
    ts = now()
    with db_conn(settings.data_dir) as db:
        rel = db.execute("SELECT id, version_name, platform FROM beta_releases WHERE id = ?", (release_id,)).fetchone()
        if not rel:
            raise ApiError(404, "release_not_found", "内测版本不存在。")
        u = db.execute(
            "SELECT id, email, status FROM users WHERE lower(email) = ? OR lower(id) = ? LIMIT 1",
            (target_user, target_user),
        ).fetchone()
        if not u:
            raise ApiError(404, "user_not_found", "未找到该注册用户。")
        db.execute(
            """INSERT OR REPLACE INTO beta_grants(release_id, user_id, granted_by, note, granted_at)
               VALUES (?, ?, ?, ?, ?)""",
            (release_id, u["id"], actor_id, note, ts),
        )
        write_audit(db, actor=actor_id, action="send_beta_to_user", target=f"{release_id}->{u['id']}", ip=ip)

    return JSONResponse({"ok": True, "releaseId": release_id, "userId": u["id"], "email": u["email"]}, status_code=201)


@router.delete("/admin/beta/grants/{release_id}/{user_id}")
async def admin_revoke_beta_grant(release_id: str, user_id: str, request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    settings = request.app.state.settings
    ip = get_client_ip(request)
    with db_conn(settings.data_dir) as db:
        changed = db.execute(
            "DELETE FROM beta_grants WHERE release_id = ? AND user_id = ?",
            (release_id, user_id),
        ).rowcount
        if not changed:
            raise ApiError(404, "grant_not_found", "未找到该定向发放记录。")
        write_audit(db, actor=actor_id, action="revoke_beta_grant", target=f"{release_id}->{user_id}", ip=ip)
    return JSONResponse({"ok": True})


@router.post("/admin/beta/releases")
async def admin_create_beta_release(request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    data = await read_json_body(request)
    meta = _parse_release_meta(data, require_url_and_sha=True)

    release_id = "beta_" + secrets.token_hex(8)
    ts = now()
    fname = Path(urlsplit(meta["download_url"]).path).name or f"pangdu-{meta['platform']}-{meta['version_name']}{PLATFORM_EXTS.get(meta['platform'], '')}"

    settings = request.app.state.settings
    ip = get_client_ip(request)
    with db_conn(settings.data_dir) as db:
        db.execute(
            """INSERT INTO beta_releases (
                 id, platform, version_name, version_code, sha256, size_bytes,
                 download_url, stored_file, file_name, notes, target_mode, target_users,
                 forced, status, created_by, created_at, updated_at
               ) VALUES (?, ?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
            (
                release_id,
                meta["platform"],
                meta["version_name"],
                meta["version_code"],
                meta["sha256"],
                meta["size_bytes"],
                meta["download_url"],
                fname,
                meta["notes"],
                meta["target_mode"],
                json.dumps(meta["target_users"], ensure_ascii=False),
                meta["forced"],
                meta["status"],
                actor_id,
                ts,
                ts,
            ),
        )
        write_audit(db, actor=actor_id, action="create_beta_release", target=f"{release_id}:{meta['platform']}:{meta['version_name']}", ip=ip)
        row = db.execute("SELECT * FROM beta_releases WHERE id = ?", (release_id,)).fetchone()

    return JSONResponse({"ok": True, "release": _serialize_release(row, request, include_admin_fields=True)}, status_code=201)


@router.post("/admin/beta/upload")
async def admin_upload_beta_release(request: Request) -> Response:
    """Stream raw package bytes (application/octet-stream) with base64 UTF-8 JSON in X-Beta-Meta header."""
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)

    raw_meta_hdr = request.headers.get("X-Beta-Meta", "").strip()
    if not raw_meta_hdr or len(raw_meta_hdr) > 16384:
        raise ApiError(400, "missing_meta", "缺少内测包元数据头 X-Beta-Meta。")
    try:
        meta_obj = json.loads(base64.b64decode(raw_meta_hdr, validate=True).decode("utf-8"))
        if not isinstance(meta_obj, dict):
            raise ValueError()
    except Exception:
        raise ApiError(400, "invalid_meta", "内测包元数据解析失败。") from None

    meta = _parse_release_meta(meta_obj, require_url_and_sha=False)
    orig_name = str(meta_obj.get("fileName", "")).strip()
    safe_orig = re.sub(r"[^A-Za-z0-9._-]", "_", Path(orig_name).name) if orig_name else ""
    ext = Path(safe_orig).suffix.lower() if safe_orig else PLATFORM_EXTS.get(meta["platform"], ".bin")
    if ext not in ALLOWED_EXTS:
        ext = PLATFORM_EXTS.get(meta["platform"], ".zip")

    release_id = "beta_" + secrets.token_hex(8)
    stored_name = f"{release_id}{ext}"
    display_name = safe_orig if safe_orig.endswith(ext) else f"pangdu-{meta['platform']}-{meta['version_name']}-b{meta['version_code']}{ext}"

    settings = request.app.state.settings
    files_dir = _beta_files_dir(settings.data_dir)
    part_path = files_dir / f".{stored_name}.part"
    final_path = files_dir / stored_name

    hasher = hashlib.sha256()
    received = 0
    try:
        with part_path.open("wb") as sink:
            async for chunk in request.stream():
                if not chunk:
                    continue
                received += len(chunk)
                if received > MAX_BETA_UPLOAD_BYTES:
                    raise ApiError(413, "file_too_large", "内测包超过 200 MB 上限。")
                hasher.update(chunk)
                sink.write(chunk)
        if received <= 0:
            raise ApiError(400, "empty_upload", "上传的文件为空。")
        digest = hasher.hexdigest()
        if meta["sha256"] and meta["sha256"] != digest:
            raise ApiError(400, "sha256_mismatch", "上传文件的实际 SHA-256 与填写值不一致。")
        part_path.replace(final_path)
    except Exception:
        if part_path.exists():
            part_path.unlink(missing_ok=True)
        raise

    ts = now()
    ip = get_client_ip(request)
    try:
        with db_conn(settings.data_dir) as db:
            db.execute(
                """INSERT INTO beta_releases (
                     id, platform, version_name, version_code, sha256, size_bytes,
                     download_url, stored_file, file_name, notes, target_mode, target_users,
                     forced, status, created_by, created_at, updated_at
                   ) VALUES (?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    release_id,
                    meta["platform"],
                    meta["version_name"],
                    meta["version_code"],
                    digest,
                    received,
                    stored_name,
                    display_name,
                    meta["notes"],
                    meta["target_mode"],
                    json.dumps(meta["target_users"], ensure_ascii=False),
                    meta["forced"],
                    meta["status"],
                    actor_id,
                    ts,
                    ts,
                ),
            )
            write_audit(db, actor=actor_id, action="upload_beta_release", target=f"{release_id}:{meta['platform']}:{meta['version_name']}", ip=ip)
            row = db.execute("SELECT * FROM beta_releases WHERE id = ?", (release_id,)).fetchone()
    except Exception:
        final_path.unlink(missing_ok=True)
        raise

    return JSONResponse({"ok": True, "release": _serialize_release(row, request, include_admin_fields=True)}, status_code=201)


@router.patch("/admin/beta/releases/{release_id}")
async def admin_update_beta_release(release_id: str, request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    data = await read_json_body(request)

    settings = request.app.state.settings
    ip = get_client_ip(request)
    with db_conn(settings.data_dir) as db:
        row = db.execute("SELECT * FROM beta_releases WHERE id = ?", (release_id,)).fetchone()
        if not row:
            raise ApiError(404, "not_found", "内测版本不存在。")

        status = str(data.get("status", row["status"])).strip()
        if status not in RELEASE_STATUSES:
            raise ApiError(400, "invalid_status", "发布状态不正确。")
        target_mode = str(data.get("targetMode", row["target_mode"])).strip() or "specific"
        if target_mode not in TARGET_MODES:
            raise ApiError(400, "invalid_target_mode", "已关闭按范围群发；内测仅支持管理员永久自动获取，普通用户需由管理员手动批准或逐个定向发送。")
        if "targetUsers" in data:
            target_users = _normalize_target_users(data["targetUsers"])
        else:
            target_users = json.loads(row["target_users"] or "[]")
        notes = str(data.get("notes", row["notes"])).strip()
        if len(notes) > 4000 or "\x00" in notes:
            raise ApiError(400, "invalid_notes", "更新说明不能超过 4000 字。")
        forced = int(bool(data["forced"])) if "forced" in data else row["forced"]

        db.execute(
            """UPDATE beta_releases
               SET status = ?, target_mode = ?, target_users = ?, notes = ?, forced = ?, updated_at = ?
               WHERE id = ?""",
            (status, target_mode, json.dumps(target_users, ensure_ascii=False), notes, forced, now(), release_id),
        )
        write_audit(db, actor=actor_id, action="update_beta_release", target=f"{release_id}:{status}", ip=ip)
        updated = db.execute("SELECT * FROM beta_releases WHERE id = ?", (release_id,)).fetchone()

    return JSONResponse({"ok": True, "release": _serialize_release(updated, request, include_admin_fields=True)})


@router.delete("/admin/beta/releases/{release_id}")
async def admin_delete_beta_release(release_id: str, request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)

    settings = request.app.state.settings
    ip = get_client_ip(request)
    stored_file = ""
    with db_conn(settings.data_dir) as db:
        row = db.execute("SELECT stored_file FROM beta_releases WHERE id = ?", (release_id,)).fetchone()
        if not row:
            raise ApiError(404, "not_found", "内测版本不存在。")
        stored_file = row["stored_file"]
        db.execute("DELETE FROM beta_receipts WHERE release_id = ?", (release_id,))
        db.execute("DELETE FROM beta_grants WHERE release_id = ?", (release_id,))
        db.execute("DELETE FROM beta_releases WHERE id = ?", (release_id,))
        write_audit(db, actor=actor_id, action="delete_beta_release", target=release_id, ip=ip)

    if stored_file:
        files_dir = _beta_files_dir(settings.data_dir).resolve()
        candidate = (files_dir / stored_file).resolve()
        if candidate.parent == files_dir and candidate.is_file():
            candidate.unlink(missing_ok=True)

    return JSONResponse({"ok": True})


@router.post("/admin/beta/invites")
async def admin_create_beta_invite(request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    data = await read_json_body(request)

    raw_code = str(data.get("code", "")).strip().upper()
    if raw_code:
        if not INVITE_RE.fullmatch(raw_code):
            raise ApiError(400, "invalid_invite", "邀请码仅支持大写字母、数字和连字符（4-40 位）。")
        code = raw_code
    else:
        code = "PANGDU-" + secrets.token_hex(2).upper() + "-" + secrets.token_hex(2).upper()

    label = str(data.get("label", "")).strip()[:80]
    max_uses = data.get("maxUses", 10)
    if isinstance(max_uses, bool) or not isinstance(max_uses, int) or not (1 <= max_uses <= 10000):
        raise ApiError(400, "invalid_max_uses", "可用次数须在 1 到 10000 之间。")
    expires_days = data.get("expiresDays", 30)
    expires_at: str | None = None
    if expires_days is not None and expires_days != 0:
        if isinstance(expires_days, bool) or not isinstance(expires_days, int) or not (1 <= expires_days <= 365):
            raise ApiError(400, "invalid_expires_days", "有效天数须在 1 到 365 之间。")
        expires_at = (datetime.now(timezone.utc) + timedelta(days=expires_days)).isoformat(timespec="seconds").replace("+00:00", "Z")

    settings = request.app.state.settings
    ip = get_client_ip(request)
    with db_conn(settings.data_dir) as db:
        if db.execute("SELECT 1 FROM beta_invites WHERE code = ?", (code,)).fetchone():
            raise ApiError(409, "invite_exists", "该邀请码已存在，请换一个或留空自动生成。")
        db.execute(
            """INSERT INTO beta_invites (code, label, max_uses, used_count, expires_at, revoked, created_by, created_at)
               VALUES (?, ?, ?, 0, ?, 0, ?, ?)""",
            (code, label, max_uses, expires_at, actor_id, now()),
        )
        write_audit(db, actor=actor_id, action="create_beta_invite", target=code, ip=ip)

    return JSONResponse({
        "ok": True,
        "invite": {
            "code": code,
            "label": label,
            "maxUses": max_uses,
            "usedCount": 0,
            "expiresAt": expires_at,
            "revoked": False,
        },
    }, status_code=201)


@router.delete("/admin/beta/invites/{code}")
async def admin_revoke_beta_invite(code: str, request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    clean_code = code.strip().upper()
    settings = request.app.state.settings
    ip = get_client_ip(request)
    with db_conn(settings.data_dir) as db:
        changed = db.execute("UPDATE beta_invites SET revoked = 1 WHERE code = ?", (clean_code,)).rowcount
        if not changed:
            raise ApiError(404, "invite_not_found", "内测邀请码不存在。")
        write_audit(db, actor=actor_id, action="revoke_beta_invite", target=clean_code, ip=ip)
    return JSONResponse({"ok": True})
