from __future__ import annotations

import base64
from datetime import datetime, timezone
import hashlib
import hmac
import json
import re
import secrets
import sqlite3
import time
from typing import Any, Optional
from uuid import UUID

from fastapi import APIRouter, Request, Response
from fastapi.responses import JSONResponse

from .db import db_conn, now

STATUSES = {"received", "planned", "in_progress", "done", "declined"}
KINDS = {"bug", "feature", "other"}
MAX_BODY = 32_768
ID_RE = re.compile(r"^PD-[0-9]{8}-[A-F0-9]{16}$")

class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str):
        self.status, self.code, self.message = status, code, message

def error_response(status: int, code: str, message: str) -> JSONResponse:
    return JSONResponse({"error": {"code": code, "message": message}}, status_code=status)

def receipt_token(settings: Any, ticket_id: str, request_id: str) -> str:
    digest = hmac.new(settings.receipt_secret.encode(), f"receipt-v1\0{ticket_id}\0{request_id}".encode(), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(digest).decode().rstrip("=")

def token_hash(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()

def bearer(request: Request) -> str:
    value = request.headers.get("authorization", "")
    if not value.startswith("Bearer ") or len(value) > 520 or not value.isascii():
        return ""
    return value[7:]

def public_ticket(row: sqlite3.Row) -> dict[str, str]:
    result = {"id": row["id"], "status": row["status"], "createdAt": row["created_at"], "updatedAt": row["updated_at"]}
    if row["reply"]:
        result["reply"] = row["reply"]
    return result

def normalize(data: Any) -> dict[str, str]:
    if not isinstance(data, dict):
        raise ApiError(400, "invalid_request", "请提交有效的反馈内容。")
    allowed = {"kind", "message", "contact", "platform", "appVersion", "osVersion", "clientRequestId", "userId"}
    if set(data) - allowed:
        raise ApiError(400, "unknown_field", "包含不支持的反馈字段。")
    limits = {"message": (10, 4000), "contact": (0, 200), "appVersion": (1, 40), "osVersion": (0, 80)}
    clean: dict[str, str] = {}
    for key, (low, high) in limits.items():
        value = data.get(key, "")
        if not isinstance(value, str):
            raise ApiError(400, "invalid_field", "反馈字段格式不正确。")
        value = value.strip()
        if not low <= len(value) <= high or "\x00" in value:
            raise ApiError(400, "invalid_field", "内容需为 10–4000 字，其他字段请按页面长度限制填写。")
        clean[key] = value
    if not isinstance(data.get("kind"), str) or data["kind"] not in KINDS or not isinstance(data.get("platform"), str) or data["platform"] not in {"android", "ios", "web"}:
        raise ApiError(400, "invalid_field", "请选择有效的建议类型和平台。")
    try:
        request_id = str(UUID(data["clientRequestId"]))
    except (ValueError, TypeError, KeyError, AttributeError):
        raise ApiError(400, "invalid_request_id", "请求编号无效，请重新打开反馈页面。") from None
    clean.update(kind=data["kind"], platform=data["platform"], clientRequestId=request_id)
    if "userId" in data and isinstance(data["userId"], str):
        clean["userId"] = data["userId"]
    return clean

def rate_limit(settings: Any, request: Request, purpose: str, limit: int, window: int) -> None:
    address = request.client.host if request.client else "unknown"
    bucket = hmac.new(settings.receipt_secret.encode(), f"rate-v1\0{purpose}\0{address}".encode(), hashlib.sha256).hexdigest()
    start = int(time.time()) // window * window
    with db_conn(settings.data_dir) as db:
        db.execute("BEGIN IMMEDIATE")
        db.execute("DELETE FROM rate_limits WHERE window_start < ?", (int(time.time()) - 86400,))
        row = db.execute("SELECT hits FROM rate_limits WHERE bucket=? AND window_start=?", (bucket, start)).fetchone()
        if row and row["hits"] >= limit:
            raise ApiError(429, "rate_limited", "提交或查询较频繁，请稍后再试。")
        db.execute("INSERT INTO rate_limits(bucket,window_start,hits) VALUES(?,?,1) ON CONFLICT(bucket,window_start) DO UPDATE SET hits=hits+1", (bucket, start))

async def read_json_body(request: Request) -> Any:
    data = bytearray()
    async for chunk in request.stream():
        data.extend(chunk)
        if len(data) > MAX_BODY:
            raise ApiError(413, "body_too_large", "反馈内容过大，请精简后再提交。")
    try:
        return json.loads(data)
    except (ValueError, UnicodeDecodeError):
        raise ApiError(400, "invalid_json", "提交内容格式不正确。") from None

def lookup(settings: Any, request: Request, ticket_id: str) -> sqlite3.Row:
    rate_limit(settings, request, "lookup", settings.read_limit, settings.read_window)
    with db_conn(settings.data_dir) as db:
        row = db.execute("SELECT * FROM feedback WHERE id=?", (ticket_id,)).fetchone() if ID_RE.fullmatch(ticket_id) else None
    supplied = token_hash(bearer(request))
    expected = row["token_hash"] if row else "0" * 64
    if not hmac.compare_digest(supplied, expected) or row is None:
        raise ApiError(404, "feedback_not_found", "没有找到对应反馈，请检查编号和查询凭证。")
    return row

def replay_receipt(settings: Any, prior: sqlite3.Row | None, clean: dict[str, str],
                   fingerprint: str) -> JSONResponse:
    """Preserve retries from the original standalone portal without changing its rows."""
    conflict = ApiError(409, "request_conflict", "请求编号已经使用，请重新提交。")
    if prior is None:
        raise conflict
    if not hmac.compare_digest(prior["payload_hash"], fingerprint):
        # The pre-account service hashed compact UTF-8 JSON. New writes stay HMAC-only.
        if prior["user_id"] is not None or "userId" in clean:
            raise conflict
        compact = json.dumps(clean, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        if not hmac.compare_digest(prior["payload_hash"], hashlib.sha256(compact.encode()).hexdigest()):
            raise conflict
    token = receipt_token(settings, prior["id"], prior["request_id"])
    # A restored database can have a different receipt configuration. Never return
    # an unusable token or overwrite the hash that still validates the original.
    if not hmac.compare_digest(prior["token_hash"], token_hash(token)):
        raise conflict
    return JSONResponse({"id": prior["id"], "status": prior["status"],
                         "createdAt": prior["created_at"], "lookupToken": token})


router = APIRouter(tags=["feedback"])

@router.post("/feedback")
async def submit_feedback(request: Request) -> Response:
    settings = request.app.state.settings
    data = await read_json_body(request)
    clean = normalize(data)
    fingerprint = hmac.new(settings.receipt_secret.encode(), json.dumps(clean, sort_keys=True).encode(), hashlib.sha256).hexdigest()
    with db_conn(settings.data_dir) as db:
        prior = db.execute("SELECT * FROM feedback WHERE request_id=?", (clean["clientRequestId"],)).fetchone()
    if prior:
        return replay_receipt(settings, prior, clean, fingerprint)

    rate_limit(settings, request, "submit", settings.submit_limit, settings.submit_window)
    ticket_id = "PD-" + datetime.now(timezone.utc).strftime("%Y%m%d") + "-" + secrets.token_hex(8).upper()
    token = receipt_token(settings, ticket_id, clean["clientRequestId"])
    stamp = now()
    # Older clients may include userId in the payload. Only an authenticated
    # identity can link a ticket to an account.
    user_id = None
    if request.headers.get("Authorization"):
        from .auth import get_current_user
        user_id = get_current_user(request)["id"]
    try:
        with db_conn(settings.data_dir) as db:
            db.execute("INSERT INTO feedback(id,request_id,payload_hash,token_hash,kind,message,contact,platform,app_version,os_version,status,created_at,updated_at,user_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (ticket_id, clean["clientRequestId"], fingerprint, token_hash(token), clean["kind"], clean["message"], clean["contact"], clean["platform"], clean["appVersion"], clean["osVersion"], "received", stamp, stamp, user_id))
    except sqlite3.IntegrityError:
        with db_conn(settings.data_dir) as db:
            prior = db.execute("SELECT * FROM feedback WHERE request_id=?", (clean["clientRequestId"],)).fetchone()
        return replay_receipt(settings, prior, clean, fingerprint)

    return JSONResponse({"id": ticket_id, "status": "received", "createdAt": stamp, "lookupToken": token}, status_code=201)

@router.get("/feedback/{ticket_id}")
async def get_feedback(ticket_id: str, request: Request) -> Response:
    settings = request.app.state.settings
    row = lookup(settings, request, ticket_id)
    return JSONResponse(public_ticket(row))

@router.delete("/feedback/{ticket_id}")
async def delete_own_feedback(ticket_id: str, request: Request) -> Response:
    settings = request.app.state.settings
    row = lookup(settings, request, ticket_id)
    with db_conn(settings.data_dir) as db:
        db.execute("DELETE FROM feedback WHERE id=?", (row["id"],))
    return JSONResponse({"deleted": True})
