"""End-to-end tests for authenticated targeted beta distribution & admin push."""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import secrets
import struct
import time
from pathlib import Path

from argon2 import PasswordHasher
from fastapi.testclient import TestClient

from pangdu_portal.app import PREFIX, PUBLIC, Settings, create_app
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


def _seed_user(tmp_path: Path, uid: str, email: str, password: str, role: str = "user", totp_secret: str | None = None, track: str = "stable") -> None:
    with db_conn(tmp_path) as db:
        db.execute(
            "INSERT INTO users(id,email,password_hash,nickname,role,status,release_track,token_version,totp_secret,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
            (uid, email, PasswordHasher().hash(password), uid, role, "active", track, 0, totp_secret, "2026-12-01T00:00:00Z"),
        )


def test_single_admin_beta_upload_targeted_delivery_and_invites(tmp_path: Path):
    settings = Settings(
        data_dir=tmp_path,
        receipt_secret="r" * 48,
        admin_token="a" * 48,
        jwt_secret="j" * 48,
        access_ttl=300,
        refresh_ttl=3600,
        expose_admin_ui=True,
    )
    client = TestClient(create_app(settings, mailer=Mailer(mock_mode=True)))

    admin_seed = base64.b32encode(secrets.token_bytes(20)).decode("ascii").rstrip("=")
    sup_seed = base64.b32encode(secrets.token_bytes(20)).decode("ascii").rstrip("=")
    _seed_user(tmp_path, "adm_beta_only", "admin@example.invalid", "AdminPass123", role="admin", totp_secret=admin_seed)
    _seed_user(tmp_path, "sup_beta_only", "support@example.invalid", "SupportPass123", role="support", totp_secret=sup_seed)
    _seed_user(tmp_path, "usr_normal", "normal@example.invalid", "NormalPass123", role="user")
    _seed_user(tmp_path, "usr_vip", "vip@example.invalid", "VipPass123", role="user")

    admin_login = client.post(PREFIX + "/auth/login", json={"email": "admin@example.invalid", "password": "AdminPass123", "totp": totp(admin_seed)})
    assert admin_login.status_code == 200
    admin_hdr = auth(admin_login.json()["access"])

    sup_login = client.post(PREFIX + "/auth/login", json={"email": "support@example.invalid", "password": "SupportPass123", "totp": totp(sup_seed)})
    sup_hdr = auth(sup_login.json()["access"])

    normal_login = client.post(PREFIX + "/auth/login", json={"email": "normal@example.invalid", "password": "NormalPass123"})
    assert normal_login.status_code == 200 and normal_login.json()["user"]["release_track"] == "stable"
    normal_hdr = auth(normal_login.json()["access"])

    vip_login = client.post(PREFIX + "/auth/login", json={"email": "vip@example.invalid", "password": "VipPass123"})
    vip_hdr = auth(vip_login.json()["access"])

    # Support cannot access admin beta API
    assert client.get(PREFIX + "/admin/beta/releases", headers=sup_hdr).status_code == 403

    # Broad scope modes (all_logged_in / testers) are strictly rejected (no mass broadcast!)
    assert client.post(PREFIX + "/admin/step-up", headers=admin_hdr, json={"totp": totp(admin_seed)}).status_code == 200
    for forbidden_mode in ("all_logged_in", "testers"):
        bad_resp = client.post(PREFIX + "/admin/beta/releases", headers=admin_hdr, json={
            "platform": "android",
            "versionName": "0.014-bad",
            "versionCode": 99,
            "sha256": "a" * 64,
            "sizeBytes": 100,
            "downloadUrl": "https://portal.example.com/files/bad.apk",
            "targetMode": forbidden_mode,
        })
        assert bad_resp.status_code == 400 and bad_resp.json()["error"]["code"] == "invalid_target_mode"

    # Admin uploads a stored APK (default specific mode, empty targetUsers -> admin ALWAYS sees it; normal users NEVER see it unless granted)
    apk_bytes = b"PK\x03\x04fake-pangdu-beta-apk-payload-40"
    apk_sha = hashlib.sha256(apk_bytes).hexdigest()
    meta_b64 = base64.b64encode(json.dumps({
        "platform": "android",
        "versionName": "0.014-b40",
        "versionCode": 40,
        "notes": "修复远控缩放点击 + 内测隔离分发",
        "targetMode": "specific",
        "forced": True,
        "fileName": "pangdu-v0.014-b40.apk",
    }).encode("utf-8")).decode("ascii")

    uploaded = client.post(
        PREFIX + "/admin/beta/upload",
        headers={**admin_hdr, "Content-Type": "application/octet-stream", "X-Beta-Meta": meta_b64},
        content=apk_bytes,
    )
    assert uploaded.status_code == 201, uploaded.text
    rel = uploaded.json()["release"]
    assert rel["sha256"] == apk_sha
    assert rel["sizeBytes"] == len(apk_bytes)
    assert rel["requiresAuthDownload"] is True
    assert rel["forced"] is True

    # Normal user (even if release_track were 'beta') does NOT see or download ungranted beta!
    assert client.patch(PREFIX + "/admin/users/usr_normal", headers=admin_hdr, json={"releaseTrack": "beta"}).status_code == 200
    check_normal = client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=normal_hdr).json()
    assert check_normal["eligible"] is False and check_normal["updateAvailable"] is False and check_normal["release"] is None
    assert client.get(PREFIX + f"/beta/download/{rel['id']}", headers=normal_hdr).status_code == 403

    # Self-service invite redemption is disabled (403)
    assert client.post(PREFIX + "/auth/me/beta/redeem", headers=normal_hdr, json={"code": "PANGDU-TEST-01"}).status_code == 403

    # Admin ALWAYS sees and downloads every active beta release (even with release_track='stable' and empty targetUsers!)
    check_admin = client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=admin_hdr).json()
    assert check_admin["eligible"] is True and check_admin["updateAvailable"] is True
    assert check_admin["release"]["versionCode"] == 40
    admin_dl = client.get(PREFIX + f"/beta/download/{rel['id']}", headers=admin_hdr)
    assert admin_dl.status_code == 200 and admin_dl.content == apk_bytes and admin_dl.headers["X-Pangdu-Sha256"] == apk_sha

    # Admin cannot leave beta track (permanently on beta)
    assert client.post(PREFIX + "/auth/me/beta/leave", headers=admin_hdr, json={}).status_code == 400

    # Admin dispatches stored APK to normal user explicitly -> normal user can now check & download!
    assert client.post(PREFIX + "/admin/beta/grants", headers=admin_hdr, json={
        "releaseId": rel["id"], "user": "normal@example.invalid", "note": "定向发放 Build 40",
    }).status_code == 201
    check_beta = client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=normal_hdr).json()
    assert check_beta["eligible"] is True and check_beta["updateAvailable"] is True
    dl = client.get(PREFIX + f"/beta/download/{rel['id']}", headers=normal_hdr)
    assert dl.status_code == 200 and dl.content == apk_bytes and dl.headers["X-Pangdu-Sha256"] == apk_sha

    # Switching release to admin_only blocks non-admins immediately (even with prior grant), while admin STILL downloads it!
    assert client.patch(PREFIX + f"/admin/beta/releases/{rel['id']}", headers=admin_hdr, json={"targetMode": "admin_only"}).status_code == 200
    assert client.get(PREFIX + f"/beta/download/{rel['id']}", headers=normal_hdr).status_code == 403
    assert client.get(PREFIX + f"/beta/download/{rel['id']}", headers=admin_hdr).status_code == 200
    assert client.patch(PREFIX + f"/admin/beta/releases/{rel['id']}", headers=admin_hdr, json={"targetMode": "specific"}).status_code == 200

    # Admin checks telemetry receipts & grants list
    listing = client.get(PREFIX + "/admin/beta/releases", headers=admin_hdr).json()
    assert listing["testerCount"] == 2  # admin + normal (explicitly granted)
    assert any(g["email"] == "normal@example.invalid" and g["releaseId"] == rel["id"] for g in listing["grants"])
    stats = listing["releases"][0]["stats"]
    assert stats["checked"] >= 2 and stats["downloaded"] >= 2

    # Admin creates a Windows beta release targeted specifically to vip@example.invalid via URL
    win_sha = "b" * 64
    win_rel = client.post(PREFIX + "/admin/beta/releases", headers=admin_hdr, json={
        "platform": "windows",
        "versionName": "0.014-b77",
        "versionCode": 77,
        "sha256": win_sha,
        "sizeBytes": 3584416,
        "downloadUrl": "https://portal.example.com/files/pangdu-link-b77.zip",
        "notes": "Windows 内测定向下发",
        "targetMode": "specific",
        "targetUsers": ["vip@example.invalid"],
    })
    assert win_rel.status_code == 201
    assert client.get(PUBLIC + "/beta/check?platform=windows&versionCode=14", headers=admin_hdr).json()["updateAvailable"] is True
    assert client.get(PUBLIC + "/beta/check?platform=windows&versionCode=14", headers=vip_hdr).json()["updateAvailable"] is True
    assert client.get(PUBLIC + "/beta/check?platform=windows&versionCode=14", headers=normal_hdr).json()["updateAvailable"] is False

    # Emergency pause immediately blocks download for everyone
    assert client.patch(PREFIX + f"/admin/beta/releases/{rel['id']}", headers=admin_hdr, json={"status": "paused"}).status_code == 200
    assert client.get(PREFIX + f"/beta/download/{rel['id']}", headers=normal_hdr).status_code == 403
    assert client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=normal_hdr).json()["updateAvailable"] is False

    # Admin directly creates a brand-new normal user account without SMTP
    created_u = client.post(PREFIX + "/admin/users", headers=admin_hdr, json={
        "email": "direct_beta@example.invalid",
        "password": "DirectBeta123",
        "nickname": "内测一号",
        "releaseTrack": "stable",
    })
    assert created_u.status_code == 201 and created_u.json()["user"]["release_track"] == "stable"
    direct_login = client.post(PREFIX + "/auth/login", json={"email": "direct_beta@example.invalid", "password": "DirectBeta123"})
    assert direct_login.status_code == 200 and direct_login.json()["user"]["release_track"] == "stable"

    # Registered normal user CANNOT push beta releases or approve applications (strictly admin-only!)
    assert client.post(PREFIX + "/admin/beta/releases", headers=vip_hdr, json={}).status_code == 403
    assert client.post(PREFIX + "/admin/beta/grants", headers=vip_hdr, json={}).status_code == 403

    # Stage a specific-only Android release with 0 initial targets (admin will manually dispatch it)
    priv_rel_resp = client.post(PREFIX + "/admin/beta/releases", headers=admin_hdr, json={
        "platform": "android",
        "versionName": "0.014-b41-priv",
        "versionCode": 41,
        "sha256": "c" * 64,
        "sizeBytes": 1024,
        "downloadUrl": "https://portal.example.com/files/b41.apk",
        "notes": "仅管理员手动发放的私密内测版",
        "targetMode": "specific",
        "targetUsers": [],
    })
    assert priv_rel_resp.status_code == 201
    priv_rel_id = priv_rel_resp.json()["release"]["id"]

    # vip applies for beta
    app_resp = client.post(PREFIX + "/auth/me/beta/apply", headers=vip_hdr, json={
        "platform": "android",
        "deviceInfo": "iQOO 13 Android 15",
        "reason": "想帮忙测 60FPS 远控和 UDP 中继",
    })
    assert app_resp.status_code == 201
    app_id = app_resp.json()["application"]["id"]
    # Duplicate pending application blocked
    assert client.post(PREFIX + "/auth/me/beta/apply", headers=vip_hdr, json={"platform": "android"}).status_code == 409
    # Still CANNOT see or download priv_rel_id before admin approves!
    assert client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=vip_hdr).json()["updateAvailable"] is False
    assert client.get(PREFIX + f"/beta/download/{priv_rel_id}", headers=vip_hdr).status_code == 403
    # Non-admin / support CANNOT approve applications!
    assert client.post(PREFIX + f"/admin/beta/applications/{app_id}/review", headers=vip_hdr, json={"decision": "approve"}).status_code == 403
    assert client.post(PREFIX + f"/admin/beta/applications/{app_id}/review", headers=sup_hdr, json={"decision": "approve"}).status_code == 403

    # Admin approves application AND explicitly dispatches priv_rel_id to vip!
    rev = client.post(PREFIX + f"/admin/beta/applications/{app_id}/review", headers=admin_hdr, json={
        "decision": "approve",
        "adminNote": "欢迎测试 b41！",
        "releaseId": priv_rel_id,
    })
    assert rev.status_code == 200
    my_app = client.get(PREFIX + "/auth/me/beta/application", headers=vip_hdr).json()
    assert my_app["application"]["status"] == "approved" and my_app["application"]["adminNote"] == "欢迎测试 b41！"

    # Now vip sees b41 immediately, while normal still does NOT!
    chk_vip_b41 = client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=vip_hdr).json()
    assert chk_vip_b41["updateAvailable"] is True and chk_vip_b41["release"]["id"] == priv_rel_id
    assert client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=normal_hdr).json()["updateAvailable"] is False

    # Admin revokes explicit grant -> vip loses access immediately, while admin STILL sees b41!
    assert client.delete(PREFIX + f"/admin/beta/grants/{priv_rel_id}/usr_vip", headers=admin_hdr).status_code == 200
    assert client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=vip_hdr).json()["updateAvailable"] is False
    assert client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=admin_hdr).json()["release"]["id"] == priv_rel_id

    # Admin directly sends priv_rel_id to normal@example.invalid via POST /admin/beta/grants
    assert client.post(PREFIX + "/admin/beta/grants", headers=admin_hdr, json={
        "releaseId": priv_rel_id, "user": "normal@example.invalid", "note": "定向发给你测",
    }).status_code == 201
    assert client.get(PREFIX + "/beta/check?platform=android&versionCode=35", headers=normal_hdr).json()["release"]["id"] == priv_rel_id

    # Delete stored release removes file on disk
    stored_files = list((tmp_path / "beta_files").glob("*"))
    assert len(stored_files) == 1
    assert client.delete(PREFIX + f"/admin/beta/releases/{rel['id']}", headers=admin_hdr).status_code == 200
    assert list((tmp_path / "beta_files").glob("*")) == []
