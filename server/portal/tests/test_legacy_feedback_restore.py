"""Standalone-era feedback on disposable SQLite snapshots and an in-process ASGI app."""
from base64 import urlsafe_b64encode
from contextlib import closing
from dataclasses import replace
from hashlib import sha256
import hmac
import json
import secrets
import sqlite3
from uuid import uuid4

from fastapi.testclient import TestClient
import pytest

from deploy.backup import copy_consistent
from deploy.compare_feedback import Counts, compare_feedback, main
from pangdu_portal.app import PREFIX, PUBLIC, Settings, create_app
from pangdu_portal.db import db_conn
from pangdu_portal.mail import Mailer


@pytest.fixture
def staged(tmp_path):
    settings = Settings(tmp_path / "candidate", secrets.token_hex(32), secrets.token_hex(32))
    source = tmp_path / "standalone.sqlite3"
    fixtures = []
    # Independent format from the archived single-file portal. No current hash
    # helpers or current migrations are used when preparing the old database.
    with closing(sqlite3.connect(source)) as db:
        db.execute("""
            CREATE TABLE feedback (
                id TEXT PRIMARY KEY, request_id TEXT UNIQUE NOT NULL,
                payload_hash TEXT NOT NULL, token_hash TEXT NOT NULL,
                kind TEXT NOT NULL, message TEXT NOT NULL, contact TEXT NOT NULL,
                platform TEXT NOT NULL, app_version TEXT NOT NULL, os_version TEXT NOT NULL,
                status TEXT NOT NULL, reply TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL, updated_at TEXT NOT NULL
            )""")
        for i in range(3):
            number = f"PD-20261101-{i:016X}"
            request = str(uuid4())
            payload = dict(kind="bug", platform="android", appVersion="0.012", osVersion="",
                           message=f"旧版反馈第 {i} 条，含中文与表情🌸", contact="", clientRequestId=request)
            canonical = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
            digest = hmac.new(settings.receipt_secret.encode(),
                              f"receipt-v1\0{number}\0{request}".encode(), sha256).digest()
            receipt = urlsafe_b64encode(digest).decode().rstrip("=")
            stamp = "2026-11-01T00:00:00Z"
            db.execute("INSERT INTO feedback VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                       (number, request, sha256(canonical.encode()).hexdigest(), sha256(receipt.encode()).hexdigest(),
                        "bug", payload["message"], "", "android", "0.012", "", "planned", "旧版回复", stamp, stamp))
            fixtures.append((payload, number, receipt))
        db.commit()
    copy_consistent(source, settings.data_dir / "feedback.sqlite3")
    return settings, source, fixtures


def app_client(settings):
    return TestClient(create_app(settings, Mailer(mock_mode=True)))


def headers(value):
    return {"Authorization": "Bearer " + value}


def test_standalone_retries_keep_original_number_and_receipt_after_migration(staged):
    settings, source, fixtures = staged
    payload, number, receipt = fixtures[0]
    before = sha256(source.read_bytes()).digest()
    # A retry remains possible even when the quota for new submissions is exhausted.
    with app_client(replace(settings, submit_limit=0)) as client:
        for prefix in (PUBLIC, PREFIX):
            # Omitting optional empty fields is equivalent after normalization.
            request = {k: v for k, v in payload.items() if v}
            response = client.post(prefix + "/feedback", json=request)
            assert response.status_code == 200
            assert response.json() == dict(id=number, lookupToken=receipt, status="planned",
                                           createdAt="2026-11-01T00:00:00Z")
            for modified in [dict(message="这个内容和原始工单完全不同。"), dict(userId="unverified")]:
                conflict = client.post(prefix + "/feedback", json=dict(payload, **modified))
                assert conflict.status_code == 409 and "lookupToken" not in conflict.json()
            public = client.get(prefix + "/feedback/" + number, headers=headers(receipt)).json()
            assert public["reply"] == "旧版回复" and "memo" not in public
        with db_conn(settings.data_dir) as db:
            assert db.execute("SELECT COUNT(*) FROM feedback WHERE user_id IS NULL AND memo=''").fetchone()[0] == 3
    assert compare_feedback(source, settings.data_dir / "feedback.sqlite3") == Counts(equal=3)
    assert sha256(source.read_bytes()).digest() == before


def test_mismatched_restore_never_replaces_original_receipt(staged):
    settings, source, fixtures = staged
    payload, number, receipt = fixtures[0]
    with app_client(replace(settings, receipt_secret=secrets.token_hex(32))) as client:
        response = client.post(PUBLIC + "/feedback", json=payload)
        assert response.status_code == 409 and "lookupToken" not in response.json()
        assert client.get(PREFIX + "/feedback/" + number, headers=headers(receipt)).status_code == 200
    assert compare_feedback(source, settings.data_dir / "feedback.sqlite3") == Counts(equal=3)


def test_stale_snapshot_reports_withdrawal_new_ticket_and_reply_even_with_equal_totals(staged, tmp_path, capsys):
    settings, source, fixtures = staged
    payload, number, receipt = fixtures[0]
    _, removed, original = fixtures[1]
    with app_client(settings) as client:
        changed = client.patch(PUBLIC + "/admin/feedback/" + number, headers=headers(settings.admin_token),
                               json=dict(status="done", reply="修复完成", memo="内部记录"))
        assert changed.status_code == 200
        assert client.delete(PREFIX + "/feedback/" + removed, headers=headers(original)).status_code == 200
        new = client.post(PUBLIC + "/feedback", json=dict(payload, clientRequestId=str(uuid4())))
        assert new.status_code == 201
        latest = copy_consistent(settings.data_dir / "feedback.sqlite3", tmp_path / "latest.sqlite3")
    assert main([str(latest), str(source)]) == 1
    assert json.loads(capsys.readouterr().out) == dict(equal=1, missing_in_candidate=1,
                                                       only_in_candidate=1, changed=1)
    recovered = replace(settings, data_dir=tmp_path / "recovered")
    candidate = copy_consistent(latest, recovered.data_dir / "feedback.sqlite3")
    with app_client(recovered) as client:
        for prefix in (PUBLIC, PREFIX):
            assert client.get(prefix + "/feedback/" + removed, headers=headers(original)).status_code == 404
            reply = client.get(prefix + "/feedback/" + number, headers=headers(receipt)).json()
            assert reply["reply"] == "修复完成" and "memo" not in reply
            current = new.json()
            assert client.get(prefix + "/feedback/" + current["id"],
                              headers=headers(current["lookupToken"])).status_code == 200
        assert client.post(PREFIX + "/feedback", json=payload).json()["lookupToken"] == receipt
    assert main([str(latest), str(candidate)]) == 0
    assert json.loads(capsys.readouterr().out) == dict(equal=3, missing_in_candidate=0,
                                                       only_in_candidate=0, changed=0)


def test_snapshot_check_rejects_same_missing_and_broken_files_without_echoing_paths(staged, tmp_path, capsys):
    _, source, _ = staged
    broken = tmp_path / "malformed.sqlite3"
    broken.write_bytes(b"not a valid database")
    missing = tmp_path / "missing.sqlite3"
    for other in [source, broken, missing]:
        assert main([str(source), str(other)]) == 2
        assert str(other) not in capsys.readouterr().out
    assert not missing.exists()
