from __future__ import annotations

import base64
import hashlib
import hmac
import secrets
import sqlite3
import struct
import sys
import time
from pathlib import Path
from uuid import uuid4

from argon2 import PasswordHasher
from fastapi.testclient import TestClient

from pangdu_portal import admin_cli
from pangdu_portal.app import PREFIX, Settings, create_app
from pangdu_portal.db import db_conn
from pangdu_portal.mail import Mailer


def totp(secret: str) -> str:
    key = base64.b32decode(secret + "=" * ((8 - len(secret) % 8) % 8))
    counter = struct.pack(">Q", int(time.time() // 30))
    digest = hmac.new(key, counter, hashlib.sha1).digest()
    offset = digest[-1] & 0x0F
    number = (struct.unpack(">I", digest[offset:offset + 4])[0] & 0x7FFFFFFF) % 1_000_000
    return f"{number:06d}"


def auth(token: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


def test_support_account_is_totp_gated_and_feedback_read_only(tmp_path: Path):
    settings = Settings(tmp_path, "receipt-test-0123456789-abcdef-!", "legacy-admin-0123456789-abcdef-!",
                        jwt_secret="jwt-test-0123456789-abcdef-1234567890", access_ttl=300, refresh_ttl=3600)
    client = TestClient(create_app(settings, mailer=Mailer(mock_mode=True)))
    seed = base64.b32encode(secrets.token_bytes(20)).decode("ascii").rstrip("=")
    with db_conn(tmp_path) as db:
        db.execute("INSERT INTO users(id,email,password_hash,nickname,role,status,token_version,totp_secret,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
                   ("sup_test", "support@example.invalid", PasswordHasher().hash("SupportPassword123"), "客服只读", "support", "active", 0, seed, "2026-12-01T00:00:00Z"))
        db.execute("INSERT INTO users(id,email,password_hash,nickname,role,status,token_version,totp_secret,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
                   ("adm_test", "admin@example.invalid", PasswordHasher().hash("AdminPassword123"), "管理员", "admin", "active", 0, seed, "2026-12-01T00:00:00Z"))

    submitted = client.post(PREFIX + "/feedback", json={
        "kind": "bug", "message": "测试用反馈内容，用于验证只读客服权限。", "contact": "reader@example.invalid",
        "platform": "web", "appVersion": "test", "osVersion": "test", "clientRequestId": str(uuid4()),
    })
    assert submitted.status_code == 201
    ticket_id = submitted.json()["id"]
    admin_headers = auth(settings.admin_token)
    assert client.patch(PREFIX + f"/admin/feedback/{ticket_id}", headers=admin_headers,
                        json={"status": "in_progress", "reply": "管理员测试回复。", "memo": "内部测试备注。"}).status_code == 200

    assert client.post(PREFIX + "/auth/login", json={"email": "support@example.invalid", "password": "SupportPassword123"}).json()["need_totp"] is True
    login = client.post(PREFIX + "/auth/login", json={"email": "support@example.invalid", "password": "SupportPassword123", "totp": totp(seed)})
    assert login.status_code == 200
    support_headers = auth(login.json()["access"])

    access = client.get(PREFIX + "/admin/access", headers=support_headers)
    assert access.status_code == 200
    assert access.json() == {"role": "support", "canManage": False, "canReadFeedback": True, "totpRequired": True}
    listing = client.get(PREFIX + "/admin/feedback", headers=support_headers).json()
    assert listing["total"] == 1
    ticket = listing["items"][0]
    assert ticket["message"].startswith("测试用反馈内容") and ticket["contact"] == "reader@example.invalid"
    assert "memo" not in ticket

    assert client.patch(PREFIX + f"/admin/feedback/{ticket_id}", headers=support_headers,
                        json={"status": "done", "reply": "不允许写入。"}).status_code == 403
    assert client.delete(PREFIX + f"/admin/feedback/{ticket_id}", headers=support_headers).status_code == 403
    for route in ("stats", "users", "releases", "announcements", "audit", "settings"):
        assert client.get(PREFIX + f"/admin/{route}", headers=support_headers).status_code == 403
    assert client.post(PREFIX + "/admin/step-up", headers=support_headers, json={"totp": totp(seed)}).status_code == 403

    admin_login = client.post(PREFIX + "/auth/login", json={"email": "admin@example.invalid", "password": "AdminPassword123", "totp": totp(seed)})
    assert admin_login.status_code == 200
    full_admin = auth(admin_login.json()["access"])
    assert client.get(PREFIX + "/admin/access", headers=full_admin).json()["canManage"] is True
    admin_ticket = client.get(PREFIX + "/admin/feedback", headers=full_admin).json()["items"][0]
    assert admin_ticket["memo"] == "内部测试备注。"
    assert client.get(PREFIX + "/admin/stats", headers=full_admin).status_code == 200


def test_local_cli_creates_explicit_support_role_without_escalating(tmp_path: Path, monkeypatch):
    monkeypatch.setattr(sys, "argv", ["pangdu-admin", "create-support", "--email", "support@example.invalid", "--data-dir", str(tmp_path)])
    monkeypatch.setattr(admin_cli.getpass, "getpass", lambda _prompt: "SupportPassword123")
    monkeypatch.setattr(admin_cli, "print_ascii_qr", lambda _uri: None)

    admin_cli.main()

    with sqlite3.connect(tmp_path / "feedback.sqlite3") as db:
        row = db.execute("SELECT role, status, totp_secret FROM users WHERE email=?", ("support@example.invalid",)).fetchone()
        audit = db.execute("SELECT action FROM audit_log WHERE target=(SELECT id FROM users WHERE email=?)", ("support@example.invalid",)).fetchone()
    assert row is not None and row[0:2] == ("support", "active") and row[2]
    assert audit == ("create_support",)


def test_admin_ui_hidden_by_default_and_legacy_token_disabled_in_hardened_mode(tmp_path: Path):
    hardened = Settings(
        tmp_path,
        "receipt-test-0123456789-abcdef-!",
        "legacy-admin-0123456789-abcdef-!",
        jwt_secret="jwt-test-0123456789-abcdef-1234567890",
        access_ttl=300,
        refresh_ttl=3600,
        expose_admin_ui=False,
        allow_legacy_admin_token=False,
    )
    client = TestClient(create_app(hardened, mailer=Mailer(mock_mode=True)))
    # Public pages stay reachable; admin UI assets stay isolated (404)
    assert client.get("/index.html").status_code == 200
    assert client.get("/admin.html").status_code == 404
    assert client.get("/admin.js").status_code == 404
    assert client.get("/pangdu/admin.html").status_code == 404
    # Static legacy admin token must be rejected when hardened
    assert client.get(PREFIX + "/admin/stats", headers=auth(hardened.admin_token)).status_code == 401

    exposed = Settings(
        tmp_path,
        "receipt-test-0123456789-abcdef-!",
        "legacy-admin-0123456789-abcdef-!",
        jwt_secret="jwt-test-0123456789-abcdef-1234567890",
        access_ttl=300,
        refresh_ttl=3600,
        expose_admin_ui=True,
        allow_legacy_admin_token=False,
    )
    exposed_client = TestClient(create_app(exposed, mailer=Mailer(mock_mode=True)))
    assert exposed_client.get("/admin.html").status_code == 200
