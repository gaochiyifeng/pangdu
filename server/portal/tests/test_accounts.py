from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3
import time

import pytest
from fastapi.testclient import TestClient
from pangdu_portal.app import PREFIX, Settings, create_app
from pangdu_portal.db import init_db
from pangdu_portal.mail import Mailer

def generate_totp(secret: str) -> str:
    import base64
    import hashlib
    import hmac
    import struct
    clean = secret.strip().replace(" ", "").upper()
    secret_bytes = base64.b32decode(clean + "=" * ((8 - len(clean) % 8) % 8), casefold=True)
    step = int(time.time() // 30)
    msg = struct.pack(">Q", step)
    h = hmac.new(secret_bytes, msg, hashlib.sha1).digest()
    offset = h[-1] & 0x0F
    otp = (struct.unpack(">I", h[offset : offset + 4])[0] & 0x7FFFFFFF) % 1_000_000
    return f"{otp:06d}"

@pytest.fixture
def portal_setup(tmp_path):
    settings = Settings(
        data_dir=tmp_path,
        receipt_secret="receipt-secret-test-32-chars-at-least-!",
        admin_token="admin-token-test-32-chars-at-least--!",
        jwt_secret="jwt-secret-test-32-chars-at-least---!",
        access_ttl=60,
        refresh_ttl=3600,
    )
    mailer = Mailer(mock_mode=True)
    app = create_app(settings, mailer=mailer)
    return settings, mailer, TestClient(app)

def test_migration_preserves_existing_feedback(tmp_path):
    # 1. Create a legacy v0 database with 3 feedback records
    db_file = tmp_path / "feedback.sqlite3"
    with sqlite3.connect(db_file) as db:
        db.executescript("""
            CREATE TABLE feedback (
                id TEXT PRIMARY KEY, request_id TEXT UNIQUE NOT NULL,
                payload_hash TEXT NOT NULL, token_hash TEXT NOT NULL,
                kind TEXT NOT NULL, message TEXT NOT NULL, contact TEXT NOT NULL,
                platform TEXT NOT NULL, app_version TEXT NOT NULL, os_version TEXT NOT NULL,
                status TEXT NOT NULL, reply TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL, updated_at TEXT NOT NULL
            );
            INSERT INTO feedback VALUES ('PD-20261117-0001', 'req-1', 'h1', 't1', 'feature', 'm1', '', 'android', '0.012', '', 'received', '', '2026-11-17T00:00:00Z', '2026-11-17T00:00:00Z');
            INSERT INTO feedback VALUES ('PD-20261117-0002', 'req-2', 'h2', 't2', 'bug', 'm2', '', 'android', '0.012', '', 'received', '', '2026-11-17T00:00:00Z', '2026-11-17T00:00:00Z');
            INSERT INTO feedback VALUES ('PD-20261117-0003', 'req-3', 'h3', 't3', 'other', 'm3', '', 'android', '0.012', '', 'received', '', '2026-11-17T00:00:00Z', '2026-11-17T00:00:00Z');
        """)

    # 2. Run init_db (which runs migrations)
    init_db(tmp_path)

    # 3. Verify all migrations ran, new controls default closed, and prior rows remain intact
    with sqlite3.connect(db_file) as db:
        cur = db.execute("SELECT MAX(version) FROM schema_version")
        assert cur.fetchone()[0] == 5
        assert db.execute("SELECT paused FROM release_canary_control WHERE channel='canary'").fetchone()[0] == 1
        assert db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='beta_releases'").fetchone() is not None
        assert db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='beta_applications'").fetchone() is not None

        cur = db.execute("PRAGMA table_info(feedback)")
        columns = [c[1] for c in cur.fetchall()]
        assert "user_id" in columns

        cur = db.execute("SELECT COUNT(*) FROM feedback")
        assert cur.fetchone()[0] == 3

    # 4. Idempotence: running init_db again doesn't crash or duplicate
    init_db(tmp_path)
    with sqlite3.connect(db_file) as db:
        cur = db.execute("SELECT COUNT(*) FROM feedback")
        assert cur.fetchone()[0] == 3

def test_full_auth_lifecycle(portal_setup):
    settings, mailer, client = portal_setup
    email = "testuser@example.com"

    # Step 1: Send registration code
    res = client.post(PREFIX + "/auth/code", json={"email": "invalid-email", "purpose": "register"})
    assert res.status_code == 400 and res.json()["code"] == "invalid_email"

    res = client.post(PREFIX + "/auth/code", json={"email": email, "purpose": "register"})
    assert res.status_code == 200
    assert res.json()["sent"] is True and res.json()["cooldown"] == 60
    assert len(mailer.sent_messages) == 1
    assert "验证码" in mailer.sent_messages[0]["subject"]

    # Cooldown check
    res_cooldown = client.post(PREFIX + "/auth/code", json={"email": email, "purpose": "register"})
    assert res_cooldown.status_code == 429
    assert res_cooldown.json()["code"] == "cooldown"

    # Extract code from mail
    import re
    code = re.search(r"(\d{6})", mailer.sent_messages[0]["text"]).group(1)

    # Step 2: Register validation
    # Weak password
    res = client.post(PREFIX + "/auth/register", json={"email": email, "code": code, "password": "weak"})
    assert res.status_code == 400 and res.json()["code"] == "weak_password"

    # Wrong code
    res = client.post(PREFIX + "/auth/register", json={"email": email, "code": "999999", "password": "Password123"})
    assert res.status_code == 400 and res.json()["code"] == "code_invalid"

    # Correct registration
    res = client.post(PREFIX + "/auth/register", json={"email": email, "code": code, "password": "Password123", "nickname": "Tester"})
    assert res.status_code == 200
    data = res.json()
    assert "access" in data and "refresh" in data
    assert data["user"]["email"] == email
    assert data["user"]["nickname"] == "Tester"
    access_token = data["access"]
    refresh_token = data["refresh"]

    # Code cannot be reused
    res_reuse = client.post(PREFIX + "/auth/register", json={"email": email, "code": code, "password": "Password123"})
    assert res_reuse.status_code == 400

    # Step 3: Access /me with bearer
    res_me = client.get(PREFIX + "/auth/me", headers={"Authorization": f"Bearer {access_token}"})
    assert res_me.status_code == 200
    assert res_me.json()["user"]["email"] == email

    # Step 4: Refresh token
    res_refresh = client.post(PREFIX + "/auth/refresh", json={"refresh": refresh_token})
    assert res_refresh.status_code == 200
    new_tokens = res_refresh.json()
    new_access = new_tokens["access"]
    new_refresh = new_tokens["refresh"]

    # Immediate concurrent retry within grace window returns same tokens without revoking sessions
    res_concurrent = client.post(PREFIX + "/auth/refresh", json={"refresh": refresh_token})
    assert res_concurrent.status_code == 200
    assert res_concurrent.json()["access"] == new_access
    assert res_concurrent.json()["refresh"] == new_refresh

    # Simulate grace window expiry (>30s): replay attack with old refresh token revokes ALL sessions!
    client.app.state.refresh_grace_cache.clear()
    res_replay = client.post(PREFIX + "/auth/refresh", json={"refresh": refresh_token})
    assert res_replay.status_code == 401
    assert res_replay.json()["code"] == "refresh_invalid"

    # Now even new_refresh is revoked due to replay attack mitigation
    res_revoked = client.post(PREFIX + "/auth/refresh", json={"refresh": new_refresh})
    assert res_revoked.status_code == 401

    # Step 5: Login again
    res_login = client.post(PREFIX + "/auth/login", json={"email": email, "password": "Password123"})
    assert res_login.status_code == 200
    logged_in = res_login.json()
    cur_access = logged_in["access"]

    # Step 6: Change password
    res_pwd = client.post(PREFIX + "/auth/me/password", headers={"Authorization": f"Bearer {cur_access}"},
                          json={"old": "Password123", "new": "NewPassword456"})
    assert res_pwd.status_code == 200

    # Old access token must now be rejected because token_version incremented!
    res_old_access = client.get(PREFIX + "/auth/me", headers={"Authorization": f"Bearer {cur_access}"})
    assert res_old_access.status_code == 401

    # Login with new password
    res_login_new = client.post(PREFIX + "/auth/login", json={"email": email, "password": "NewPassword456"})
    assert res_login_new.status_code == 200

def test_password_reset_flow(portal_setup):
    settings, mailer, client = portal_setup
    email = "reset_user@example.com"

    # Register user first
    res = client.post(PREFIX + "/auth/code", json={"email": email, "purpose": "register"})
    import re
    code = re.search(r"(\d{6})", mailer.sent_messages[-1]["text"]).group(1)
    client.post(PREFIX + "/auth/register", json={"email": email, "code": code, "password": "InitialPassword123"})

    # Request reset
    res_reset = client.post(PREFIX + "/auth/reset", json={"email": email})
    assert res_reset.status_code == 200
    assert res_reset.json()["sent"] is True

    reset_msg = [m for m in mailer.sent_messages if "重置密码" in m["subject"]][-1]
    token = reset_msg["text"].split("token=")[-1].split()[0]

    # Reset with weak password
    res_confirm = client.post(PREFIX + "/auth/reset/confirm", json={"token": token, "password": "123"})
    assert res_confirm.status_code == 400

    # Reset with valid password
    res_confirm = client.post(PREFIX + "/auth/reset/confirm", json={"token": token, "password": "BrandNewPassword123"})
    assert res_confirm.status_code == 200

    # Old password no longer works
    assert client.post(PREFIX + "/auth/login", json={"email": email, "password": "InitialPassword123"}).status_code == 400

    # New password works
    assert client.post(PREFIX + "/auth/login", json={"email": email, "password": "BrandNewPassword123"}).status_code == 200

def test_admin_and_step_up(portal_setup):
    settings, mailer, client = portal_setup
    import base64
    import secrets
    totp_sec = base64.b32encode(secrets.token_bytes(20)).decode("ascii").rstrip("=")

    # Create admin in database
    from argon2 import PasswordHasher
    pwd_h = PasswordHasher().hash("AdminPassword123")
    with sqlite3.connect(settings.data_dir / "feedback.sqlite3") as db:
        db.execute(
            "INSERT INTO users (id, email, password_hash, nickname, role, status, token_version, totp_secret, created_at) VALUES ('adm_1', 'admin@example.com', ?, 'Admin', 'admin', 'active', 0, ?, '2026-11-17T00:00:00Z')",
            (pwd_h, totp_sec),
        )

    # 1. Login without TOTP prompts need_totp
    res = client.post(PREFIX + "/auth/login", json={"email": "admin@example.com", "password": "AdminPassword123"})
    assert res.status_code == 200 and res.json().get("need_totp") is True

    # 2. Login with valid TOTP succeeds
    code = generate_totp(totp_sec)
    res = client.post(PREFIX + "/auth/login", json={"email": "admin@example.com", "password": "AdminPassword123", "totp": code})
    assert res.status_code == 200
    admin_access = res.json()["access"]

    # 3. Admin stats
    res_stats = client.get(PREFIX + "/admin/stats", headers={"Authorization": f"Bearer {admin_access}"})
    assert res_stats.status_code == 200
    assert "totalUsers" in res_stats.json()

    # 4. Sensitive action (PUT /admin/releases) requires step-up first
    res_rel = client.put(PREFIX + "/admin/releases", headers={"Authorization": f"Bearer {admin_access}"},
                         json={"version": "0.012", "sha256": "ab" * 32, "notes": "Initial release"})
    assert res_rel.status_code == 403
    assert res_rel.json()["error"]["code"] == "step_up_required"

    # 5. Do step-up
    res_stepup = client.post(PREFIX + "/admin/step-up", headers={"Authorization": f"Bearer {admin_access}"},
                             json={"totp": generate_totp(totp_sec)})
    assert res_stepup.status_code == 200

    # 6. Now sensitive action succeeds
    res_rel = client.put(PREFIX + "/admin/releases", headers={"Authorization": f"Bearer {admin_access}"},
                         json={"version": "0.012", "sha256": "ab" * 32, "notes": "Initial release"})
    assert res_rel.status_code == 200

    # 7. Check site-config & download
    assert client.get(PREFIX + "/site-config").status_code == 200
    res_dl = client.get(PREFIX + "/download/latest", follow_redirects=False)
    # Registering metadata alone must never make a missing APK downloadable.
    assert res_dl.status_code == 503
    assert res_dl.json()["error"]["code"] == "release_unavailable"


def test_feedback_memo_and_user_status_filter(portal_setup):
    settings, mailer, client = portal_setup
    import uuid
    req_id = str(uuid.uuid4())
    sub = client.post(
        PREFIX + "/feedback",
        json={
            "kind": "bug",
            "message": "语音通话打断后希望能保留上一段识别文字",
            "contact": "user@example.com",
            "platform": "android",
            "appVersion": "0.013",
            "osVersion": "Android 14",
            "clientRequestId": req_id,
        },
    )
    assert sub.status_code == 201
    ticket_id = sub.json()["id"]
    lookup_token = sub.json()["lookupToken"]

    admin_headers = {"Authorization": f"Bearer {settings.admin_token}"}
    upd = client.patch(
        f"{PREFIX}/admin/feedback/{ticket_id}",
        headers=admin_headers,
        json={"status": "in_progress", "reply": "已在 v0.013 跟进修复。", "memo": "内部排期：语音组跟进"},
    )
    assert upd.status_code == 200
    assert upd.json()["memo"] == "内部排期：语音组跟进"

    # Public lookup must see reply but NEVER memo
    pub = client.get(f"{PREFIX}/feedback/{ticket_id}", headers={"Authorization": f"Bearer {lookup_token}"})
    assert pub.status_code == 200
    pub_data = pub.json()
    assert pub_data["status"] == "in_progress"
    assert pub_data["reply"] == "已在 v0.013 跟进修复。"
    assert "memo" not in pub_data

    # Admin list sees memo
    adm_list = client.get(f"{PREFIX}/admin/feedback", headers=admin_headers)
    assert adm_list.status_code == 200
    found = [i for i in adm_list.json()["items"] if i["id"] == ticket_id][0]
    assert found["memo"] == "内部排期：语音组跟进"


def test_admin_without_totp_password_only(portal_setup):
    settings, mailer, client = portal_setup
    from argon2 import PasswordHasher
    pwd_h = PasswordHasher().hash("AdminPassNoTotp9")
    with sqlite3.connect(settings.data_dir / "feedback.sqlite3") as db:
        db.execute(
            "INSERT INTO users (id, email, password_hash, nickname, role, status, token_version, totp_secret, created_at) "
            "VALUES ('adm_nototp', 'nototp@example.com', ?, 'Admin', 'admin', 'active', 0, NULL, '2026-12-28T00:00:00Z')",
            (pwd_h,),
        )

    # 1. Login directly with email + password (no TOTP required)
    res = client.post(PREFIX + "/auth/login", json={"email": "nototp@example.com", "password": "AdminPassNoTotp9"})
    assert res.status_code == 200
    body = res.json()
    assert not body.get("need_totp")
    assert body["user"]["role"] == "admin"
    hdr = {"Authorization": f"Bearer {body['access']}"}

    # 2. /admin/access reports totpRequired=False
    acc = client.get(PREFIX + "/admin/access", headers=hdr)
    assert acc.status_code == 200
    assert acc.json()["totpRequired"] is False
    assert acc.json()["canManage"] is True

    # 3. Sensitive mutation succeeds directly without /admin/step-up or TOTP
    rel = client.put(
        PREFIX + "/admin/releases",
        headers=hdr,
        json={"version": "0.015", "sha256": "cd" * 32, "notes": "Password-only admin test"},
    )
    assert rel.status_code == 200

    # 4. /admin/step-up also returns ok=True without requiring a TOTP code
    su = client.post(PREFIX + "/admin/step-up", headers=hdr, json={})
    assert su.status_code == 200 and su.json()["ok"] is True and su.json()["totpRequired"] is False


def test_concurrent_refresh_preserves_multidevice_sessions_and_respects_logout(portal_setup):
    settings, mailer, client = portal_setup
    email = "multidevice@example.com"
    client.post(PREFIX + "/auth/code", json={"email": email, "purpose": "register"})
    import re
    code = re.search(r"(\d{6})", mailer.sent_messages[-1]["text"]).group(1)
    r_phone = client.post(PREFIX + "/auth/register", json={"email": email, "code": code, "password": "Password123"})
    assert r_phone.status_code == 200
    phone_refresh = r_phone.json()["refresh"]

    # Second device (PC) logs in on the same account
    r_pc = client.post(PREFIX + "/auth/login", json={"email": email, "password": "Password123"})
    assert r_pc.status_code == 200
    pc_refresh = r_pc.json()["refresh"]

    # Phone wakes up after upgrade and fires 3 concurrent /auth/refresh calls with the same old token
    res1 = client.post(PREFIX + "/auth/refresh", json={"refresh": phone_refresh})
    res2 = client.post(PREFIX + "/auth/refresh", json={"refresh": phone_refresh})
    res3 = client.post(PREFIX + "/auth/refresh", json={"refresh": phone_refresh})
    assert res1.status_code == 200 and res2.status_code == 200 and res3.status_code == 200
    assert res1.json() == res2.json() == res3.json()
    new_phone_refresh = res1.json()["refresh"]

    # PC session must remain completely intact!
    res_pc = client.post(PREFIX + "/auth/refresh", json={"refresh": pc_refresh})
    assert res_pc.status_code == 200

    # Explicitly logging out new_phone_refresh invalidates grace cache immediately
    client.post(PREFIX + "/auth/logout", json={"refresh": new_phone_refresh})
    res_after_logout = client.post(PREFIX + "/auth/refresh", json={"refresh": phone_refresh})
    assert res_after_logout.status_code == 401
