from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import hmac
import json
import re
import secrets
import time
from typing import Any, Optional

from fastapi import APIRouter, HTTPException, Request, Response
from fastapi.responses import JSONResponse

from .auth import EMAIL_RE, PASSWORD_RE, decode_access_token, ph, verify_totp, write_audit
from .db import db_conn, now
from .releases import control_state, canary_control_state, canary_reviewed, manifest_id, reviewed, verified_manifest
from fastapi.concurrency import run_in_threadpool
from .feedback import ApiError, KINDS, STATUSES, bearer, error_response, public_ticket, read_json_body, token_hash

router = APIRouter(prefix="/admin", tags=["admin"])

_step_up_cache: dict[str, float] = {}
_no_totp_actors: set[str] = set()

def get_admin_principal(request: Request, *, allow_support_read: bool = False) -> tuple[str, bool, str]:
    token = bearer(request)
    if not token:
        raise ApiError(401, "admin_required", "请使用管理员密钥登录。")
    settings = request.app.state.settings

    # 1. Check legacy admin token ONLY when explicitly enabled (disabled by default in production/open-source env)
    if settings.allow_legacy_admin_token and settings.admin_token and hmac.compare_digest(token, settings.admin_token):
        request.state.admin_has_totp = False
        return ("legacy_admin", True, "admin")

    # 2. Check JWT token
    try:
        payload = decode_access_token(token, settings.jwt_secret)
    except Exception:
        raise ApiError(401, "admin_required", "无效的管理员令牌。")

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT id, role, status, token_version, totp_secret FROM users WHERE id = ?", (payload["sub"],))
        user = cur.fetchone()
        if not user or user["status"] != "active":
            raise ApiError(401, "admin_required", "管理员不存在或已被停用。")
        if user["token_version"] != payload.get("ver"):
            raise ApiError(401, "admin_required", "令牌已失效。")
        role = user["role"]
        if role != "admin" and not (allow_support_read and role == "support"):
            raise ApiError(403, "forbidden", "需要管理员权限。")
        has_totp = bool(user["totp_secret"])
        request.state.admin_has_totp = has_totp
        if has_totp:
            _no_totp_actors.discard(user["id"])
        else:
            _no_totp_actors.add(user["id"])
        return (user["id"], False, role)


def get_admin_identity(request: Request) -> tuple[str, bool]:
    actor, is_legacy, _ = get_admin_principal(request)
    return actor, is_legacy

def require_step_up(actor_id: str, is_legacy: bool) -> None:
    if is_legacy or actor_id in _no_totp_actors:
        return
    ts = _step_up_cache.get(actor_id, 0)
    if time.time() - ts > 900:
        raise ApiError(403, "step_up_required", "敏感操作需要15分钟内二次验证，请先验证 TOTP。")

@router.post("/step-up")
async def step_up(request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    if is_legacy:
        return JSONResponse({"ok": True, "validSeconds": 900, "totpRequired": False})

    data = await read_json_body(request)
    totp = str(data.get("totp", "")).strip()
    settings = request.app.state.settings

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT totp_secret FROM users WHERE id = ?", (actor_id,))
        row = cur.fetchone()
        if not row or not row["totp_secret"]:
            _no_totp_actors.add(actor_id)
            return JSONResponse({"ok": True, "validSeconds": 900, "totpRequired": False})
        if not verify_totp(row["totp_secret"], totp):
            raise ApiError(400, "bad_totp", "二次验证码错误。")

    _step_up_cache[actor_id] = time.time()
    return JSONResponse({"ok": True, "validSeconds": 900, "totpRequired": True})


@router.get("/access")
async def admin_access(request: Request) -> Response:
    _, _, role = get_admin_principal(request, allow_support_read=True)
    return JSONResponse({
        "role": role,
        "canManage": role == "admin",
        "canReadFeedback": True,
        "totpRequired": bool(getattr(request.state, "admin_has_totp", False)),
    })

@router.get("/feedback")
async def admin_list_feedback(request: Request, status: str = "", kind: str = "", q: str = "", page: int = 1) -> Response:
    _, _, role = get_admin_principal(request, allow_support_read=True)
    if status and status not in STATUSES or kind and kind not in KINDS or len(q) > 100 or page < 1 or page > 100000:
        raise ApiError(400, "invalid_filter", "筛选条件不正确。")
    clauses, args = [], []
    for key, value in (("status", status), ("kind", kind)):
        if value:
            clauses.append(key + "=?")
            args.append(value)
    if q:
        clauses.append("(id LIKE ? ESCAPE '\\' OR message LIKE ? ESCAPE '\\')")
        escaped = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        args += ["%" + escaped + "%"] * 2
    where = " WHERE " + " AND ".join(clauses) if clauses else ""
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        total = db.execute("SELECT COUNT(*) FROM feedback" + where, args).fetchone()[0]
        rows = db.execute("SELECT * FROM feedback" + where + " ORDER BY created_at DESC, id DESC LIMIT 30 OFFSET ?", args + [(page - 1) * 30]).fetchall()
    result = []
    for row in rows:
        item = public_ticket(row)
        item.update(
            kind=row["kind"],
            message=row["message"],
            contact=row["contact"],
            platform=row["platform"],
            appVersion=row["app_version"],
            osVersion=row["os_version"],
        )
        if role == "admin" and "memo" in row.keys() and row["memo"]:
            item["memo"] = row["memo"]
        result.append(item)
    return JSONResponse({"items": result, "total": total, "page": page, "pageSize": 30})

@router.patch("/feedback/{ticket_id}")
async def admin_update_feedback(ticket_id: str, request: Request) -> Response:
    actor_id, _ = get_admin_identity(request)
    data = await read_json_body(request)
    if (
        not isinstance(data, dict)
        or not ({"status", "reply"} <= set(data) <= {"status", "reply", "memo"})
        or not isinstance(data.get("status"), str)
        or data["status"] not in STATUSES
        or not isinstance(data.get("reply"), str)
        or len(data["reply"]) > 4000
        or "\x00" in data["reply"]
        or ("memo" in data and (not isinstance(data["memo"], str) or len(data["memo"]) > 4000 or "\x00" in data["memo"]))
    ):
        raise ApiError(400, "invalid_update", "请选择状态，回复与内部备注最多 4000 字。")
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        if "memo" in data:
            changed = db.execute(
                "UPDATE feedback SET status=?,reply=?,memo=?,updated_at=? WHERE id=?",
                (data["status"], data["reply"].strip(), data["memo"].strip(), now(), ticket_id),
            ).rowcount
        else:
            changed = db.execute(
                "UPDATE feedback SET status=?,reply=?,updated_at=? WHERE id=?",
                (data["status"], data["reply"].strip(), now(), ticket_id),
            ).rowcount
        row = db.execute("SELECT * FROM feedback WHERE id=?", (ticket_id,)).fetchone()
        if changed:
            write_audit(db, actor=actor_id, action="update_feedback", target=ticket_id)
    if not changed or row is None:
        raise ApiError(404, "feedback_not_found", "反馈不存在。")
    res = public_ticket(row)
    if "memo" in row.keys() and row["memo"]:
        res["memo"] = row["memo"]
    return JSONResponse(res)

@router.delete("/feedback/{ticket_id}")
async def admin_delete_feedback(ticket_id: str, request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        changed = db.execute("DELETE FROM feedback WHERE id=?", (ticket_id,)).rowcount
        if changed:
            write_audit(db, actor=actor_id, action="delete_feedback", target=ticket_id)
    if not changed:
        raise ApiError(404, "feedback_not_found", "反馈不存在。")
    return JSONResponse({"deleted": True})

@router.get("/stats")
async def get_stats(request: Request) -> Response:
    get_admin_identity(request)
    settings = request.app.state.settings
    today = datetime.now(timezone.utc).strftime("%Y-%m-%d")

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT COUNT(*) FROM users")
        total_users = cur.fetchone()[0]

        cur = db.execute("SELECT COUNT(*) FROM users WHERE created_at >= ?", (today,))
        new_users_today = cur.fetchone()[0]

        cur = db.execute("SELECT COUNT(*) FROM feedback WHERE status IN ('received', 'in_progress')")
        pending_feedback = cur.fetchone()[0]

        cur = db.execute("SELECT version, SUM(count) as total_downloads FROM downloads GROUP BY version")
        downloads = {r["version"]: r["total_downloads"] for r in cur.fetchall()}

    return JSONResponse({
        "totalUsers": total_users,
        "newUsersToday": new_users_today,
        "pendingFeedback": pending_feedback,
        "downloads": downloads,
    })

@router.get("/users")
async def list_users(request: Request, q: str = "", status: str = "", track: str = "", page: int = 1, page_size: int = 20) -> Response:
    get_admin_identity(request)
    if status and status not in ("active", "disabled"):
        raise ApiError(400, "invalid_filter", "用户状态筛选条件不正确。")
    if track and track not in ("stable", "beta"):
        raise ApiError(400, "invalid_filter", "渠道筛选条件不正确。")
    settings = request.app.state.settings
    offset = max(0, (page - 1) * page_size)

    clauses: list[str] = []
    args: list[Any] = []
    if status:
        clauses.append("status = ?")
        args.append(status)
    if track:
        clauses.append("release_track = ?")
        args.append(track)
    if q:
        term = f"%{q.strip().lower()}%"
        clauses.append("(email LIKE ? OR nickname LIKE ?)")
        args.extend([term, term])
    where = (" WHERE " + " AND ".join(clauses)) if clauses else ""

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT COUNT(*) FROM users" + where, args)
        total = cur.fetchone()[0]
        cur = db.execute(
            "SELECT id, email, nickname, role, status, release_track, token_version, created_at, last_login_at FROM users"
            + where
            + " ORDER BY created_at DESC LIMIT ? OFFSET ?",
            args + [page_size, offset],
        )
        items = [dict(r) for r in cur.fetchall()]

    return JSONResponse({"total": total, "page": page, "pageSize": page_size, "items": items})

@router.post("/users")
async def admin_create_user(request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)

    data = await read_json_body(request)
    email = str(data.get("email", "")).strip().lower()
    password = str(data.get("password", ""))
    nickname = str(data.get("nickname", "")).strip()[:64]
    track = str(data.get("releaseTrack", "beta")).strip()

    if not EMAIL_RE.match(email):
        raise ApiError(400, "invalid_email", "邮箱格式不正确。")
    if not PASSWORD_RE.match(password):
        raise ApiError(400, "weak_password", "密码至少 8 位且包含英文字母和数字。")
    if track not in ("stable", "beta"):
        raise ApiError(400, "invalid_track", "渠道仅支持 stable 或 beta。")

    settings = request.app.state.settings
    user_id = "usr_" + secrets.token_hex(12)
    pwd_hash = ph.hash(password)
    with db_conn(settings.data_dir) as db:
        if db.execute("SELECT 1 FROM users WHERE email = ?", (email,)).fetchone():
            raise ApiError(409, "email_taken", "该邮箱已存在。")
        db.execute(
            "INSERT INTO users (id, email, password_hash, nickname, role, status, release_track, token_version, created_at, last_login_at) VALUES (?, ?, ?, ?, 'user', 'active', ?, 0, ?, NULL)",
            (user_id, email, pwd_hash, nickname, track, now()),
        )
        write_audit(db, actor=actor_id, action="create_user", target=f"{user_id}:{track}", ip=request.client.host if request.client else "")

    return JSONResponse({
        "ok": True,
        "user": {"id": user_id, "email": email, "nickname": nickname, "role": "user", "status": "active", "release_track": track},
    }, status_code=201)

@router.patch("/users/{user_id}")
async def update_user(user_id: str, request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)

    data = await read_json_body(request)
    settings = request.app.state.settings

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT id, status, role FROM users WHERE id = ?", (user_id,))
        user = cur.fetchone()
        if not user:
            raise ApiError(404, "user_not_found", "用户不存在。")

        if "status" in data:
            new_status = str(data["status"])
            if new_status in ("active", "disabled"):
                db.execute("UPDATE users SET status = ? WHERE id = ?", (new_status, user_id))
                write_audit(db, actor=actor_id, action="update_user_status", target=user_id, ip=request.client.host if request.client else "")

        if "releaseTrack" in data:
            new_track = str(data["releaseTrack"]).strip()
            if new_track not in ("stable", "beta"):
                raise ApiError(400, "invalid_track", "渠道仅支持 stable 或 beta。")
            db.execute("UPDATE users SET release_track = ? WHERE id = ?", (new_track, user_id))
            write_audit(db, actor=actor_id, action="update_user_track", target=f"{user_id}:{new_track}", ip=request.client.host if request.client else "")

        if data.get("forceLogout"):
            db.execute("UPDATE users SET token_version = token_version + 1 WHERE id = ?", (user_id,))
            db.execute("UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL", (now(), user_id))
            write_audit(db, actor=actor_id, action="force_logout", target=user_id, ip=request.client.host if request.client else "")

    return JSONResponse({"ok": True})

@router.get("/releases")
async def list_releases(request: Request) -> Response:
    actor, is_legacy_admin = get_admin_identity(request)
    settings = request.app.state.settings
    legacy = request.url.path.startswith("/pangdu/")
    try:
        candidate = await run_in_threadpool(verified_manifest, settings, legacy)
    except ApiError:
        candidate = None
    try:
        canary_candidate = None if legacy else await run_in_threadpool(verified_manifest, settings, canary=True)
    except ApiError:
        canary_candidate = None
    with db_conn(settings.data_dir) as db:
        db.execute("BEGIN")
        cur = db.execute("SELECT version, channel, sha256, notes, forced, published_at FROM releases ORDER BY published_at DESC")
        items = [dict(r) for r in cur.fetchall()]
        control = None if legacy else control_state(db)
        published = candidate
        if control:
            control["canManage"] = not is_legacy_admin
            control["candidate"] = candidate
            control["registration"] = registration_state(candidate, items)
            control["manifest"] = manifest_id(candidate) if candidate else ""
            control["pending"] = None
            if control["paused"] or not candidate or not reviewed(db, candidate):
                published = None
            pending = db.execute("SELECT * FROM release_pending WHERE channel='stable'").fetchone()
            if pending:
                valid = valid_requester(db, pending, control["manifest"])
                control["pending"] = {"requester": pending["requester"], "expiresAt": pending["expires_at"],
                                      "own": actor == pending["requester"], "valid": valid}
            canary = canary_control_state(db)
            canary_pending = db.execute("SELECT * FROM release_canary_pending WHERE channel='canary'").fetchone()
            canary_items = [dict(r) for r in db.execute(
                "SELECT version,channel,sha256 FROM releases WHERE channel='canary'").fetchall()]
            canary_is_reviewed = bool(canary_candidate and canary_reviewed(db, canary_candidate))
            canary.update(canManage=not is_legacy_admin, candidate=canary_candidate,
                          manifest=manifest_id(canary_candidate) if canary_candidate else "",
                          registration=registration_state(canary_candidate, canary_items, "canary"),
                          published=canary_candidate if canary_is_reviewed and not canary["paused"] else None,
                          bucketCount=settings.canary_buckets, pending=None)
            if canary_pending:
                valid = bool(canary_candidate and valid_requester(db, canary_pending, canary["manifest"]))
                canary["pending"] = {"requester": canary_pending["requester"],
                                     "expiresAt": canary_pending["expires_at"],
                                     "own": actor == canary_pending["requester"], "valid": valid}
            control["canary"] = canary
    return JSONResponse({"releases": items, "published": published, "control": control})


def registration_state(candidate, items, channel="stable"):
    if not candidate:
        return "unavailable"
    row = next((r for r in items if r["version"] == candidate["versionName"] and r["channel"] == channel), None)
    if not row:
        return "missing"
    return "match" if row["sha256"] == candidate["sha256"] else "mismatch"


def valid_requester(db, pending, manifest: str) -> bool:
    return bool(pending and pending["manifest"] == manifest and pending["expires_at"] > time.time()
                and db.execute("""SELECT 1 FROM users WHERE id=? AND role='admin' AND status='active'
                                  AND token_version=?""",
                               (pending["requester"], pending["requester_version"])).fetchone())


@router.post("/releases/availability")
async def change_availability(request: Request) -> Response:
    actor, shared = get_admin_identity(request)
    if shared or request.url.path.startswith("/pangdu/"):
        raise ApiError(403, "named_admin_required", "请在主站使用管理员账号操作。")
    require_step_up(actor, False)
    data = await read_json_body(request)
    if (not isinstance(data, dict) or set(data) != {"action", "revision", "manifest"}
            or data["action"] not in ("pause", "request", "approve", "cancel")
            or type(data["revision"]) is not int or not isinstance(data["manifest"], str)):
        raise ApiError(400, "invalid_control", "请核对操作和渠道状态。")
    settings = request.app.state.settings
    action = data["action"]
    candidate = await run_in_threadpool(verified_manifest, settings) if action in ("request", "approve") else None
    with db_conn(settings.data_dir) as db:
        db.execute("BEGIN IMMEDIATE")
        current = control_state(db)
        pending = db.execute("SELECT * FROM release_pending WHERE channel='stable'").fetchone()
        if current["revision"] != data["revision"]:
            raise ApiError(409, "control_changed", "渠道状态已变更，请刷新后重试。")
        paused = current["paused"]
        target = "stable"
        audit = "pause_release" if action == "pause" else "cancel_release"
        principal = db.execute("""SELECT token_version FROM users WHERE id=? AND status='active'
                                  AND role='admin'""", (actor,)).fetchone()
        if not principal or principal["token_version"] != decode_access_token(bearer(request), settings.jwt_secret)["ver"]:
            raise ApiError(403, "named_admin_required", "请重新验证当前管理员身份。")
        if candidate:
            digest = manifest_id(candidate)
            row = db.execute("SELECT version, channel, sha256 FROM releases WHERE version=?",
                             (candidate["versionName"],)).fetchall()
            if digest != data["manifest"] or registration_state(candidate, row) != "match":
                raise ApiError(409, "release_changed", "安装包与登记资料不一致，请重新核对。")
            if not paused and reviewed(db, candidate):
                raise ApiError(409, "already_published", "当前版本已经开放下载。")
            target = "stable/" + candidate["versionName"] + "/" + digest
            if action == "request":
                if pending:
                    raise ApiError(409, "review_pending", "请先处理已有复核申请。")
                expiry = min(int(time.time()) + 1800, candidate["expiresAt"])
                db.execute("INSERT INTO release_pending VALUES ('stable',?,?,?,?)",
                           (digest, actor, principal["token_version"], expiry))
                audit = "request_release"
            else:
                if not valid_requester(db, pending, digest):
                    raise ApiError(409, "review_invalid", "申请已失效，请取消后重新提交。")
                if actor == pending["requester"]:
                    raise ApiError(403, "separate_reviewer", "需由另一位管理员复核。")
                db.execute("UPDATE reviewed_releases SET active=0 WHERE active=1")
                db.execute("INSERT OR REPLACE INTO reviewed_releases VALUES (?,?,?,?,1)",
                           (digest, pending["requester"], actor, now()))
                audit = "resume_release" if paused else "approve_release"
                paused = False
        elif action == "cancel" and not pending:
            raise ApiError(409, "review_missing", "当前没有待复核的申请。")
        elif action == "pause":
            paused = True
        if action != "request":
            db.execute("DELETE FROM release_pending WHERE channel='stable'")
        db.execute("UPDATE release_control SET paused=?, revision=revision+1, updated_at=? WHERE channel='stable'",
                   (int(paused), now()))
        write_audit(db, actor=actor, action=audit, target=target)
    return JSONResponse({"ok": True})


@router.post("/releases/canary/availability")
async def change_canary_availability(request: Request) -> Response:
    actor, shared = get_admin_identity(request)
    if shared or request.url.path.startswith("/pangdu/"):
        raise ApiError(403, "named_admin_required", "请在主站使用管理员账号操作。")
    require_step_up(actor, False)
    data = await read_json_body(request)
    if (not isinstance(data, dict) or set(data) != {"action", "revision", "manifest"}
            or data["action"] not in ("pause", "request", "approve", "cancel")
            or type(data["revision"]) is not int or not isinstance(data["manifest"], str)):
        raise ApiError(400, "invalid_control", "请核对灰度操作和状态。")
    settings = request.app.state.settings
    action = data["action"]
    candidate = await run_in_threadpool(verified_manifest, settings, canary=True) if action in ("request", "approve") else None
    with db_conn(settings.data_dir) as db:
        db.execute("BEGIN IMMEDIATE")
        current = canary_control_state(db)
        pending = db.execute("SELECT * FROM release_canary_pending WHERE channel='canary'").fetchone()
        if current["revision"] != data["revision"]:
            raise ApiError(409, "control_changed", "灰度状态已变更，请刷新后重试。")
        paused = current["paused"]
        target = "canary"
        audit = "pause_canary_release" if action == "pause" else "cancel_canary_release"
        principal = db.execute("SELECT token_version FROM users WHERE id=? AND status='active' AND role='admin'",
                               (actor,)).fetchone()
        token = decode_access_token(bearer(request), settings.jwt_secret)
        if not principal or principal["token_version"] != token["ver"]:
            raise ApiError(403, "named_admin_required", "请重新验证当前管理员身份。")
        if candidate:
            digest = manifest_id(candidate)
            row = db.execute("SELECT version,channel,sha256 FROM releases WHERE version=? AND channel='canary'",
                             (candidate["versionName"],)).fetchall()
            if digest != data["manifest"] or registration_state(candidate, row, "canary") != "match":
                raise ApiError(409, "release_changed", "灰度安装包与登记资料不一致，请重新核对。")
            if not paused and canary_reviewed(db, candidate):
                raise ApiError(409, "already_published", "当前灰度候选已经开放。")
            target = "canary/" + candidate["versionName"] + "/" + digest
            if action == "request":
                if pending:
                    raise ApiError(409, "review_pending", "请先处理已有灰度复核申请。")
                expiry = min(int(time.time()) + 1800, candidate["expiresAt"])
                db.execute("INSERT INTO release_canary_pending VALUES ('canary',?,?,?,?)",
                           (digest, actor, principal["token_version"], expiry))
                audit = "request_canary_release"
            else:
                if not valid_requester(db, pending, digest):
                    raise ApiError(409, "review_invalid", "灰度申请已失效，请取消后重新提交。")
                if actor == pending["requester"]:
                    raise ApiError(403, "separate_reviewer", "需由另一位管理员复核灰度候选。")
                db.execute("UPDATE reviewed_canary_releases SET active=0 WHERE active=1")
                db.execute("INSERT OR REPLACE INTO reviewed_canary_releases VALUES (?,?,?,?,1)",
                           (digest, pending["requester"], actor, now()))
                audit = "approve_canary_release"
                paused = False
        elif action == "cancel" and not pending:
            raise ApiError(409, "review_missing", "当前没有待复核的灰度申请。")
        elif action == "pause":
            paused = True
        if action != "request":
            db.execute("DELETE FROM release_canary_pending WHERE channel='canary'")
        db.execute("UPDATE release_canary_control SET paused=?,revision=revision+1,updated_at=? WHERE channel='canary'",
                   (int(paused), now()))
        write_audit(db, actor=actor, action=audit, target=target)
    return JSONResponse({"ok": True})

@router.put("/releases")
async def put_release(request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)

    data = await read_json_body(request)
    version = str(data.get("version", "")).strip()
    channel = str(data.get("channel", "stable")).strip()
    sha256 = str(data.get("sha256", "")).strip()
    notes = str(data.get("notes", "")).strip()
    forced = 1 if data.get("forced") else 0
    published_at = str(data.get("publishedAt") or now())

    if not (1 <= len(version) <= 64 and 1 <= len(channel) <= 48 and re.fullmatch(r"[0-9a-fA-F]{64}", sha256)):
        raise ApiError(400, "invalid_release", "请填写版本号、渠道和 64 位 SHA-256。")
    sha256 = sha256.lower()

    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        db.execute(
            "INSERT OR REPLACE INTO releases (version, channel, sha256, notes, forced, published_at) VALUES (?, ?, ?, ?, ?, ?)",
            (version, channel, sha256, notes, forced, published_at),
        )
        write_audit(db, actor=actor_id, action="publish_release", target=version)

    return JSONResponse({"ok": True})

@router.get("/announcements")
async def list_announcements(request: Request) -> Response:
    get_admin_identity(request)
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT id, title, body, status, popup, starts_at, ends_at, created_at FROM announcements ORDER BY created_at DESC")
        items = [dict(r) for r in cur.fetchall()]
    return JSONResponse({"announcements": items})

@router.post("/announcements")
async def create_announcement(request: Request) -> Response:
    actor_id, _ = get_admin_identity(request)
    data = await read_json_body(request)
    ann_id = "ann_" + secrets.token_hex(8)
    title = str(data.get("title", "")).strip()
    ann_body = str(data.get("body", "")).strip()
    status = str(data.get("status", "draft")).strip()
    popup = 1 if data.get("popup") else 0
    starts_at = data.get("startsAt")
    ends_at = data.get("endsAt")

    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        db.execute(
            "INSERT INTO announcements (id, title, body, status, popup, starts_at, ends_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            (ann_id, title, ann_body, status, popup, starts_at, ends_at, now()),
        )
        write_audit(db, actor=actor_id, action="create_announcement", target=ann_id)

    return JSONResponse({"id": ann_id}, status_code=201)

@router.delete("/announcements/{ann_id}")
async def delete_announcement(ann_id: str, request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)

    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        db.execute("DELETE FROM announcements WHERE id = ?", (ann_id,))
        write_audit(db, actor=actor_id, action="delete_announcement", target=ann_id)
    return JSONResponse({"ok": True})

@router.get("/audit")
async def list_audit(request: Request, actor: str = "", page: int = 1, page_size: int = 50) -> Response:
    get_admin_identity(request)
    settings = request.app.state.settings
    offset = max(0, (page - 1) * page_size)

    with db_conn(settings.data_dir) as db:
        if actor:
            cur = db.execute("SELECT id, actor, action, target, ip, at FROM audit_log WHERE actor = ? ORDER BY id DESC LIMIT ? OFFSET ?", (actor, page_size, offset))
        else:
            cur = db.execute("SELECT id, actor, action, target, ip, at FROM audit_log ORDER BY id DESC LIMIT ? OFFSET ?", (page_size, offset))
        items = [dict(r) for r in cur.fetchall()]

    return JSONResponse({"items": items})

@router.get("/settings")
async def get_settings(request: Request) -> Response:
    get_admin_identity(request)
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT key, value FROM site_settings")
        items = {r["key"]: r["value"] for r in cur.fetchall()}
    return JSONResponse({"settings": items})

@router.put("/settings")
async def put_setting(request: Request) -> Response:
    actor_id, is_legacy = get_admin_identity(request)
    require_step_up(actor_id, is_legacy)

    data = await read_json_body(request)
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        for k, v in data.items():
            db.execute("INSERT OR REPLACE INTO site_settings (key, value) VALUES (?, ?)", (str(k), str(v)))
            write_audit(db, actor=actor_id, action="update_setting", target=str(k))
    return JSONResponse({"ok": True})
