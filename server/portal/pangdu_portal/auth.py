from __future__ import annotations

import base64
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import hmac
import os
import re
import secrets
import struct
import threading
import time
from typing import Any, Optional
import urllib.request
import urllib.parse
import json

from argon2 import PasswordHasher
from argon2.exceptions import VerifyMismatchError
from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response
from fastapi.responses import JSONResponse
import jwt

from .db import db_conn, now
from .mail import Mailer
from .ratelimit import check_rate_limit

router = APIRouter(prefix="/auth", tags=["auth"])
ph = PasswordHasher()

EMAIL_RE = re.compile(r"^[a-zA-Z0-9_.+-]+@[a-zA-Z0-9-]+\.[a-zA-Z0-9-.]+$")
PASSWORD_RE = re.compile(r"^(?=.*[A-Za-z])(?=.*\d).{8,}$")


def email_matches_whitelist(email: str, whitelist: tuple[str, ...] | list[str]) -> bool:
    """Match ccapis-style suffix whitelist rules such as '@qq.com', '@gmail.com', '*.edu.cn'."""
    if not whitelist:
        return True
    if "@" not in email:
        return False
    domain = email.rsplit("@", 1)[1].lower()
    for raw in whitelist:
        rule = raw.strip().lower()
        if not rule:
            continue
        if rule.startswith("@"):
            if domain == rule[1:]:
                return True
        elif rule.startswith("*."):
            suffix = rule[1:]  # ".edu.cn"
            if domain.endswith(suffix) and len(domain) > len(suffix):
                return True
        elif domain == rule:
            return True
    return False

def get_client_ip(request: Request) -> str:
    # Uvicorn trusts the local proxy only and sets request.client.
    return request.client.host if request.client else "127.0.0.1"

def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()

def verify_totp(secret: str, code: str, window: int = 1) -> bool:
    try:
        clean_secret = secret.strip().replace(" ", "").upper()
        padding = (8 - len(clean_secret) % 8) % 8
        secret_bytes = base64.b32decode(clean_secret + "=" * padding, casefold=True)
        current_step = int(time.time() // 30)
        code_str = str(code).strip()
        for step in range(current_step - window, current_step + window + 1):
            msg = struct.pack(">Q", step)
            h = hmac.new(secret_bytes, msg, hashlib.sha1).digest()
            offset = h[-1] & 0x0F
            otp = (struct.unpack(">I", h[offset : offset + 4])[0] & 0x7FFFFFFF) % 1_000_000
            if f"{otp:06d}" == code_str:
                return True
        return False
    except Exception:
        return False

def verify_turnstile(token: str, remote_ip: str, secret: str) -> bool:
    if not secret:
        return True
    try:
        data = urllib.parse.urlencode({"secret": secret, "response": token, "remoteip": remote_ip}).encode("utf-8")
        req = urllib.request.Request("https://challenges.cloudflare.com/turnstile/v0/siteverify", data=data, method="POST")
        with urllib.request.urlopen(req, timeout=5) as resp:
            res = json.loads(resp.read().decode("utf-8"))
            return bool(res.get("success"))
    except Exception:
        return False

def create_access_token(user_id: str, token_version: int, secret: str, ttl: int = 86400) -> str:
    payload = {
        "sub": user_id,
        "ver": token_version,
        "exp": int(time.time()) + ttl,
        "iat": int(time.time()),
    }
    return jwt.encode(payload, secret, algorithm="HS256")

def decode_access_token(token: str, secret: str) -> dict[str, Any]:
    return jwt.decode(token, secret, algorithms=["HS256"])

def write_audit(db: Any, actor: str, action: str, target: str = "", ip: str = "") -> None:
    db.execute(
        "INSERT INTO audit_log (actor, action, target, ip, at) VALUES (?, ?, ?, ?, ?)",
        (actor, action, target, ip, now()),
    )

@router.post("/code")
async def send_code(request: Request) -> Response:
    body = await request.json()
    email = str(body.get("email", "")).strip().lower()
    purpose = str(body.get("purpose", "")).strip()

    if not EMAIL_RE.match(email):
        return JSONResponse({"code": "invalid_email", "message": "邮箱格式不正确"}, status_code=400)
    if purpose == "reset":
        return await request_reset(request)
    if purpose != "register":
        return JSONResponse({"code": "invalid_purpose", "message": "无效的目的"}, status_code=400)

    settings = request.app.state.settings
    mailer: Mailer = request.app.state.mailer
    ip = get_client_ip(request)

    if settings.email_suffix_whitelist and not email_matches_whitelist(email, settings.email_suffix_whitelist):
        allowed = "、".join(settings.email_suffix_whitelist)
        return JSONResponse({"code": "email_domain_not_allowed", "message": f"仅支持以下邮箱注册：{allowed}"}, status_code=400)

    # Check Turnstile if configured
    if settings.turnstile_secret and not verify_turnstile(body.get("turnstile", ""), ip, settings.turnstile_secret):
        return JSONResponse({"code": "turnstile_failed", "message": "人机验证未通过"}, status_code=400)

    with db_conn(settings.data_dir) as db:
        # Tighter anti-abuse rate limits
        if not check_rate_limit(db, f"code_ip:{ip}", limit=8, window=3600):
            return JSONResponse({"code": "rate_limited", "message": "请求过于频繁，请稍后再试"}, status_code=429)
        if not check_rate_limit(db, f"code_email:{email}", limit=3, window=3600):
            return JSONResponse({"code": "rate_limited", "message": "该邮箱发码次数超限，请1小时后再试"}, status_code=429)

        # Check 60s cooldown
        cur = db.execute("SELECT sent_at FROM email_codes WHERE email = ? AND purpose = ?", (email, purpose))
        row = cur.fetchone()
        now_ts = int(time.time())
        if row:
            try:
                sent_ts = int(datetime.fromisoformat(row["sent_at"]).timestamp())
                elapsed = now_ts - sent_ts
                if elapsed < 60:
                    return JSONResponse({"code": "cooldown", "cooldown": 60 - elapsed, "message": "请稍后再试"}, status_code=429)
            except Exception:
                pass

        # Generate 6-digit code
        code = f"{secrets.randbelow(1_000_000):06d}"
        code_h = hash_token(code)
        expires_at = datetime.fromtimestamp(now_ts + 900, tz=timezone.utc).isoformat()

        if not mailer.send_register_code(email, code):
            return JSONResponse({"code": "mail_failed", "message": "邮件发送失败，请稍后重试"}, status_code=500)

        db.execute(
            "INSERT OR REPLACE INTO email_codes (email, purpose, code_hash, attempts, sent_at, expires_at) VALUES (?, ?, ?, 0, ?, ?)",
            (email, purpose, code_h, now(), expires_at),
        )

    return JSONResponse({"sent": True, "cooldown": 60})

@router.post("/register")
async def register(request: Request) -> Response:
    body = await request.json()
    email = str(body.get("email", "")).strip().lower()
    code = str(body.get("code", "")).strip()
    password = str(body.get("password", ""))
    nickname = str(body.get("nickname", "")).strip()
    ip = get_client_ip(request)

    if not EMAIL_RE.match(email):
        return JSONResponse({"code": "invalid_email", "message": "邮箱格式不正确"}, status_code=400)
    if not PASSWORD_RE.match(password):
        return JSONResponse({"code": "weak_password", "message": "密码至少8位且包含字母和数字"}, status_code=400)

    settings = request.app.state.settings
    if settings.email_suffix_whitelist and not email_matches_whitelist(email, settings.email_suffix_whitelist):
        allowed = "、".join(settings.email_suffix_whitelist)
        return JSONResponse({"code": "email_domain_not_allowed", "message": f"仅支持以下邮箱注册：{allowed}"}, status_code=400)
    if settings.turnstile_secret and not verify_turnstile(body.get("turnstile", ""), ip, settings.turnstile_secret):
        return JSONResponse({"code": "turnstile_failed", "message": "人机验证未通过"}, status_code=400)

    with db_conn(settings.data_dir) as db:
        if not check_rate_limit(db, f"reg_ip:{ip}", limit=5, window=3600):
            return JSONResponse({"code": "rate_limited", "message": "注册频率超限，请稍后再试"}, status_code=429)

        # Check existing email
        cur = db.execute("SELECT id FROM users WHERE email = ?", (email,))
        if cur.fetchone():
            return JSONResponse({"code": "email_taken", "message": "该邮箱已注册"}, status_code=400)

        mailer: Mailer = request.app.state.mailer
        skip_email_code = bool(settings.allow_no_smtp and mailer.mock_mode)
        if not skip_email_code:
            # Check code
            cur = db.execute("SELECT code_hash, attempts, expires_at FROM email_codes WHERE email = ? AND purpose = 'register'", (email,))
            code_row = cur.fetchone()
            if not code_row:
                return JSONResponse({"code": "code_invalid", "message": "未找到验证码"}, status_code=400)

            if code_row["attempts"] >= 5:
                db.execute("DELETE FROM email_codes WHERE email = ? AND purpose = 'register'", (email,))
                return JSONResponse({"code": "too_many_attempts", "message": "验证码尝试次数过多，已作废"}, status_code=400)

            if datetime.fromisoformat(code_row["expires_at"]).timestamp() < time.time():
                return JSONResponse({"code": "code_expired", "message": "验证码已过期"}, status_code=400)

            if hash_token(code) != code_row["code_hash"]:
                db.execute("UPDATE email_codes SET attempts = attempts + 1 WHERE email = ? AND purpose = 'register'", (email,))
                return JSONResponse({"code": "code_invalid", "message": "验证码不正确"}, status_code=400)

            # Code matched -> delete it
            db.execute("DELETE FROM email_codes WHERE email = ? AND purpose = 'register'", (email,))

        # Create user
        user_id = "usr_" + secrets.token_hex(12)
        pwd_hash = ph.hash(password)
        db.execute(
            "INSERT INTO users (id, email, password_hash, nickname, role, status, token_version, created_at, last_login_at) VALUES (?, ?, ?, ?, 'user', 'active', 0, ?, ?)",
            (user_id, email, pwd_hash, nickname, now(), now()),
        )

        # Create session
        session_id = "sess_" + secrets.token_hex(16)
        refresh_token = secrets.token_hex(32)
        refresh_h = hash_token(refresh_token)
        expires_at = datetime.fromtimestamp(time.time() + settings.refresh_ttl, tz=timezone.utc).isoformat()
        db.execute(
            "INSERT INTO sessions (id, user_id, refresh_hash, user_agent, ip, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            (session_id, user_id, refresh_h, request.headers.get("User-Agent", ""), ip, now(), expires_at),
        )

        write_audit(db, actor=user_id, action="register", target=user_id, ip=ip)
        access_token = create_access_token(user_id, 0, settings.jwt_secret, settings.access_ttl)

        user_info = {"id": user_id, "email": email, "nickname": nickname, "role": "user", "status": "active", "release_track": "stable"}
        return JSONResponse({"access": access_token, "refresh": refresh_token, "user": user_info})

@router.post("/login")
async def login(request: Request) -> Response:
    body = await request.json()
    email = str(body.get("email", "")).strip().lower()
    password = str(body.get("password", ""))
    totp = str(body.get("totp", "")).strip()
    ip = get_client_ip(request)

    settings = request.app.state.settings
    if settings.turnstile_secret and not verify_turnstile(body.get("turnstile", ""), ip, settings.turnstile_secret):
        return JSONResponse({"code": "turnstile_failed", "message": "人机验证未通过"}, status_code=400)

    with db_conn(settings.data_dir) as db:
        if not check_rate_limit(db, f"login_ip:{ip}", limit=15, window=3600):
            return JSONResponse({"code": "rate_limited", "message": "登录过于频繁"}, status_code=429)

        cur = db.execute("SELECT id, email, password_hash, nickname, role, status, token_version, totp_secret, release_track FROM users WHERE email = ?", (email,))
        user = cur.fetchone()
        if not user:
            return JSONResponse({"code": "bad_credentials", "message": "账号或密码错误"}, status_code=400)

        if user["status"] != "active":
            return JSONResponse({"code": "disabled", "message": "账号已被停用"}, status_code=403)

        try:
            ph.verify(user["password_hash"], password)
        except VerifyMismatchError:
            return JSONResponse({"code": "bad_credentials", "message": "账号或密码错误"}, status_code=400)

        # Check TOTP only when this account explicitly has totp_secret configured
        if user["totp_secret"]:
            if not totp:
                return JSONResponse({"need_totp": True, "message": "请输入二次验证码"}, status_code=200)
            if not verify_totp(user["totp_secret"], totp):
                return JSONResponse({"code": "bad_credentials", "message": "二次验证码错误"}, status_code=400)

        session_id = "sess_" + secrets.token_hex(16)
        refresh_token = secrets.token_hex(32)
        refresh_h = hash_token(refresh_token)
        expires_at = datetime.fromtimestamp(time.time() + settings.refresh_ttl, tz=timezone.utc).isoformat()
        db.execute(
            "INSERT INTO sessions (id, user_id, refresh_hash, user_agent, ip, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            (session_id, user["id"], refresh_h, request.headers.get("User-Agent", ""), ip, now(), expires_at),
        )
        db.execute("UPDATE users SET last_login_at = ? WHERE id = ?", (now(), user["id"]))

        write_audit(db, actor=user["id"], action="login", target=user["id"], ip=ip)
        access_token = create_access_token(user["id"], user["token_version"], settings.jwt_secret, settings.access_ttl)

        user_info = {
            "id": user["id"],
            "email": user["email"],
            "nickname": user["nickname"],
            "role": user["role"],
            "status": user["status"],
            "release_track": user["release_track"] or "stable",
        }
        return JSONResponse({"access": access_token, "refresh": refresh_token, "user": user_info})

@router.post("/refresh")
async def refresh_session(request: Request) -> Response:
    body = await request.json()
    refresh_token = str(body.get("refresh", "")).strip()
    if not refresh_token:
        return JSONResponse({"code": "refresh_invalid", "message": "刷新令牌缺失"}, status_code=401)

    settings = request.app.state.settings
    refresh_h = hash_token(refresh_token)
    ip = get_client_ip(request)
    grace_seconds = max(0, int(getattr(settings, "refresh_grace_seconds", 30)))
    grace_cache = getattr(request.app.state, "refresh_grace_cache", None)
    grace_lock = getattr(request.app.state, "refresh_grace_lock", None)
    if grace_cache is None or grace_lock is None:
        grace_cache = {}
        grace_lock = threading.Lock()
        request.app.state.refresh_grace_cache = grace_cache
        request.app.state.refresh_grace_lock = grace_lock

    with grace_lock:
        now_ts = time.time()
        expired_keys = [k for k, v in grace_cache.items() if v["expires_at"] <= now_ts]
        for k in expired_keys:
            grace_cache.pop(k, None)

        if grace_seconds > 0 and refresh_h in grace_cache:
            cached = grace_cache[refresh_h]
            with db_conn(settings.data_dir) as db:
                sess_row = db.execute(
                    "SELECT revoked_at, expires_at FROM sessions WHERE id = ?",
                    (cached["new_session_id"],),
                ).fetchone()
                user_row = db.execute(
                    "SELECT status, token_version FROM users WHERE id = ?",
                    (cached["user_id"],),
                ).fetchone()
                if (
                    sess_row
                    and sess_row["revoked_at"] is None
                    and datetime.fromisoformat(sess_row["expires_at"]).timestamp() >= now_ts
                    and user_row
                    and user_row["status"] == "active"
                    and user_row["token_version"] == cached["token_version"]
                ):
                    return JSONResponse({"access": cached["access"], "refresh": cached["refresh"]})
                # The replacement session was explicitly revoked (e.g. logout/password change); drop cache.
                grace_cache.pop(refresh_h, None)

        with db_conn(settings.data_dir) as db:
            cur = db.execute("SELECT id, user_id, expires_at, revoked_at FROM sessions WHERE refresh_hash = ?", (refresh_h,))
            session = cur.fetchone()
            if not session:
                return JSONResponse({"code": "refresh_invalid", "message": "无效的刷新令牌"}, status_code=401)

            # Detect reuse of revoked session outside grace window -> revoke ALL sessions for this user!
            if session["revoked_at"] is not None:
                db.execute("UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL", (now(), session["user_id"]))
                for k in [k for k, v in grace_cache.items() if v["user_id"] == session["user_id"]]:
                    grace_cache.pop(k, None)
                write_audit(db, actor=session["user_id"], action="token_reuse_revocation", target=session["user_id"], ip=ip)
                return JSONResponse({"code": "refresh_invalid", "message": "检测到令牌重放攻击，所有会话已吊销"}, status_code=401)

            if datetime.fromisoformat(session["expires_at"]).timestamp() < time.time():
                return JSONResponse({"code": "refresh_invalid", "message": "刷新令牌已过期"}, status_code=401)

            # Revoke old session and issue new one
            db.execute("UPDATE sessions SET revoked_at = ? WHERE id = ?", (now(), session["id"]))

            cur = db.execute("SELECT id, status, token_version FROM users WHERE id = ?", (session["user_id"],))
            user = cur.fetchone()
            if not user or user["status"] != "active":
                return JSONResponse({"code": "disabled", "message": "用户不存在或已被停用"}, status_code=403)

            new_refresh = secrets.token_hex(32)
            new_refresh_h = hash_token(new_refresh)
            new_session_id = "sess_" + secrets.token_hex(16)
            expires_at = datetime.fromtimestamp(time.time() + settings.refresh_ttl, tz=timezone.utc).isoformat()
            db.execute(
                "INSERT INTO sessions (id, user_id, refresh_hash, user_agent, ip, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                (new_session_id, user["id"], new_refresh_h, request.headers.get("User-Agent", ""), ip, now(), expires_at),
            )

            access_token = create_access_token(user["id"], user["token_version"], settings.jwt_secret, settings.access_ttl)
            if grace_seconds > 0:
                grace_cache[refresh_h] = {
                    "user_id": user["id"],
                    "token_version": user["token_version"],
                    "new_session_id": new_session_id,
                    "access": access_token,
                    "refresh": new_refresh,
                    "expires_at": time.time() + grace_seconds,
                }
            return JSONResponse({"access": access_token, "refresh": new_refresh})

@router.post("/logout")
async def logout(request: Request) -> Response:
    body = await request.json()
    refresh_token = str(body.get("refresh", "")).strip()
    if refresh_token:
        settings = request.app.state.settings
        with db_conn(settings.data_dir) as db:
            db.execute("UPDATE sessions SET revoked_at = ? WHERE refresh_hash = ?", (now(), hash_token(refresh_token)))
    return JSONResponse({"ok": True})

@router.post("/reset")
async def request_reset(request: Request) -> Response:
    body = await request.json()
    email = str(body.get("email", "")).strip().lower()
    # Always return {"sent": True} to prevent user enumeration
    if not EMAIL_RE.match(email):
        return JSONResponse({"sent": True})

    settings = request.app.state.settings
    ip = get_client_ip(request)
    mailer: Mailer = request.app.state.mailer

    with db_conn(settings.data_dir) as db:
        if not check_rate_limit(db, f"reset_ip:{ip}", limit=20, window=3600):
            return JSONResponse({"code": "rate_limited", "message": "重置密码请求过多"}, status_code=429)

        cur = db.execute("SELECT id FROM users WHERE email = ?", (email,))
        user = cur.fetchone()
        if user:
            reset_token = secrets.token_hex(32)
            token_h = hash_token(reset_token)
            expires_at = datetime.fromtimestamp(time.time() + 1800, tz=timezone.utc).isoformat()
            db.execute("INSERT OR REPLACE INTO password_resets (token_hash, user_id, expires_at, used_at) VALUES (?, ?, ?, NULL)",
                       (token_h, user["id"], expires_at))
            reset_url = f"{settings.portal_base_url}/reset.html?token={reset_token}"
            if not mailer.send_reset_link(email, reset_url):
                db.execute("DELETE FROM password_resets WHERE token_hash = ?", (token_h,))

    return JSONResponse({"sent": True})

@router.post("/reset/confirm")
async def confirm_reset(request: Request) -> Response:
    body = await request.json()
    token = str(body.get("token", "")).strip()
    password = str(body.get("password", ""))

    if not PASSWORD_RE.match(password):
        return JSONResponse({"code": "weak_password", "message": "密码至少8位且包含字母和数字"}, status_code=400)

    token_h = hash_token(token)
    settings = request.app.state.settings
    ip = get_client_ip(request)

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT token_hash, user_id, expires_at, used_at FROM password_resets WHERE token_hash = ?", (token_h,))
        row = cur.fetchone()
        if not row or row["used_at"] is not None or datetime.fromisoformat(row["expires_at"]).timestamp() < time.time():
            return JSONResponse({"code": "token_invalid", "message": "重置链接无效或已过期"}, status_code=400)

        # Mark token used
        db.execute("UPDATE password_resets SET used_at = ? WHERE token_hash = ?", (now(), token_h))
        # Update user password & increment token_version to invalidate all active JWTs
        pwd_hash = ph.hash(password)
        db.execute("UPDATE users SET password_hash = ?, token_version = token_version + 1 WHERE id = ?", (pwd_hash, row["user_id"]))
        # Revoke all user sessions
        db.execute("UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL", (now(), row["user_id"]))

        write_audit(db, actor=row["user_id"], action="reset_password", target=row["user_id"], ip=ip)

    return JSONResponse({"ok": True})

def get_current_user(request: Request) -> dict[str, Any]:
    auth_header = request.headers.get("Authorization", "")
    if not auth_header.startswith("Bearer "):
        raise HTTPException(status_code=401, detail={"code": "unauthorized", "message": "未登录"})
    token = auth_header[7:].strip()
    settings = request.app.state.settings
    try:
        payload = decode_access_token(token, settings.jwt_secret)
    except Exception:
        raise HTTPException(status_code=401, detail={"code": "unauthorized", "message": "令牌无效或已过期"})

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT id, email, nickname, role, status, token_version, release_track FROM users WHERE id = ?", (payload["sub"],))
        user = cur.fetchone()
        if not user or user["status"] != "active":
            raise HTTPException(status_code=401, detail={"code": "unauthorized", "message": "用户不存在或被禁用"})
        if user["token_version"] != payload.get("ver"):
            raise HTTPException(status_code=401, detail={"code": "unauthorized", "message": "令牌已失效，请重新登录"})
        res = dict(user)
        res["release_track"] = res.get("release_track") or "stable"
        return res

@router.get("/me")
async def get_me(user: dict[str, Any] = Depends(get_current_user)) -> Response:
    return JSONResponse({"user": user})

@router.post("/me/password")
async def change_password(request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    body = await request.json()
    old_pwd = str(body.get("old", ""))
    new_pwd = str(body.get("new", ""))

    if not PASSWORD_RE.match(new_pwd):
        return JSONResponse({"code": "weak_password", "message": "密码至少8位且包含字母和数字"}, status_code=400)

    settings = request.app.state.settings
    ip = get_client_ip(request)

    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT password_hash FROM users WHERE id = ?", (user["id"],))
        row = cur.fetchone()
        try:
            ph.verify(row["password_hash"], old_pwd)
        except VerifyMismatchError:
            return JSONResponse({"code": "bad_credentials", "message": "原密码不正确"}, status_code=400)

        new_hash = ph.hash(new_pwd)
        db.execute("UPDATE users SET password_hash = ?, token_version = token_version + 1 WHERE id = ?", (new_hash, user["id"]))
        # Revoke all sessions
        db.execute("UPDATE sessions SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL", (now(), user["id"]))
        write_audit(db, actor=user["id"], action="change_password", target=user["id"], ip=ip)

    return JSONResponse({"ok": True})

@router.get("/me/sessions")
async def list_sessions(request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        cur = db.execute("SELECT id, user_agent, ip, created_at, expires_at FROM sessions WHERE user_id = ? AND revoked_at IS NULL ORDER BY created_at DESC", (user["id"],))
        rows = [dict(r) for r in cur.fetchall()]
    return JSONResponse({"sessions": rows})

@router.delete("/me/sessions/{session_id}")
async def revoke_session(session_id: str, request: Request, user: dict[str, Any] = Depends(get_current_user)) -> Response:
    settings = request.app.state.settings
    with db_conn(settings.data_dir) as db:
        db.execute("UPDATE sessions SET revoked_at = ? WHERE id = ? AND user_id = ?", (now(), session_id, user["id"]))
    return JSONResponse({"ok": True})
