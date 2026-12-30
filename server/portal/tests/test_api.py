import json
import sqlite3
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
from portal_api import PREFIX, Settings, create_app


@pytest.fixture
def setup(tmp_path):
    config = Settings(tmp_path, "receipt-test-" + "r" * 40, "admin-test-" + "a" * 40)
    return config, TestClient(create_app(config))


def payload(**extra):
    data = dict(kind="feature", message="希望可以更方便地查看建议的处理进度。", contact="", platform="android", appVersion="0.012", osVersion="", clientRequestId=str(uuid4()))
    data.update(extra)
    return data


def auth(token):
    return {"Authorization": "Bearer " + token}


def test_complete_feedback_lifecycle(setup):
    config, client = setup
    response = client.post(PREFIX + "/feedback", json=payload(contact="reader@example.invalid"))
    assert response.status_code == 201
    ticket = response.json()
    url = PREFIX + "/feedback/" + ticket["id"]
    assert client.get(url).status_code == 404
    assert client.get(url, headers=auth("wrong-token")).status_code == 404
    public = client.get(url, headers=auth(ticket["lookupToken"])).json()
    assert public["status"] == "received"
    assert not {"message", "contact", "lookupToken", "appVersion"} & public.keys()
    assert client.get(PREFIX + "/admin/feedback").status_code == 401
    admin = auth(config.admin_token)
    listing = client.get(PREFIX + "/admin/feedback", headers=admin).json()
    assert listing["total"] == 1
    assert listing["items"][0]["contact"] == "reader@example.invalid"
    assert "token_hash" not in json.dumps(listing)
    updated = client.patch(PREFIX + "/admin/feedback/" + ticket["id"], headers=admin, json={"status": "planned", "reply": "已加入计划。"})
    assert updated.status_code == 200
    # Restarting the application must preserve receipts and administrator replies.
    restarted = TestClient(create_app(config))
    public = restarted.get(url, headers=auth(ticket["lookupToken"])).json()
    assert public["status"] == "planned" and public["reply"] == "已加入计划。"
    assert restarted.delete(url, headers=auth(ticket["lookupToken"])).status_code == 200
    assert restarted.get(url, headers=auth(ticket["lookupToken"])).status_code == 404
    assert restarted.get(PREFIX + "/admin/feedback", headers=admin).json()["total"] == 0


def test_retry_and_changed_payload(setup):
    config, client = setup
    data = payload()
    first = client.post(PREFIX + "/feedback", json=data)
    retry = client.post(PREFIX + "/feedback", json=data)
    assert first.status_code == 201 and retry.status_code == 200
    assert first.json() == retry.json()
    data["message"] += "新增不同内容。"
    assert client.post(PREFIX + "/feedback", json=data).status_code == 409
    with sqlite3.connect(config.data_dir / "feedback.sqlite3") as db:
        saved = db.execute("SELECT token_hash FROM feedback").fetchone()[0]
        assert saved != first.json()["lookupToken"]
        assert db.execute("SELECT COUNT(*) FROM feedback").fetchone()[0] == 1


@pytest.mark.parametrize("changes", [
    {"message": "短"}, {"message": "x" * 4001}, {"message": 12}, {"contact": "x" * 201},
    {"kind": []}, {"platform": {}}, {"appVersion": ""}, {"osVersion": "x" * 81},
    {"clientRequestId": "bad"}, {"unknown": "field"}, {"message": "hello\x00world!"},
])
def test_validation(setup, changes):
    _, client = setup
    result = client.post(PREFIX + "/feedback", json=payload(**changes))
    assert result.status_code == 400 and "error" in result.json()


def test_transport_and_admin_validation(setup):
    config, client = setup
    assert client.post(PREFIX + "/feedback", content="not json").status_code == 415
    assert client.post(PREFIX + "/feedback", content="{", headers={"Content-Type": "application/json"}).status_code == 400
    assert client.post(PREFIX + "/feedback", json=payload(), headers={"Origin": "https://evil.invalid"}).status_code == 403
    assert client.post(PREFIX + "/feedback", content="x" * 33000, headers={"Content-Type": "application/json"}).status_code == 413
    assert client.get(PREFIX + "/admin/feedback?page=no", headers=auth(config.admin_token)).status_code == 400
    assert client.patch(PREFIX + "/admin/feedback/none", headers=auth(config.admin_token), json={"status": [], "reply": ""}).status_code == 400
    assert client.get(PREFIX + "/health").headers["cache-control"] == "no-store"
    assert client.get(PREFIX + "/admin/feedback", headers=[(b"authorization", b"Bearer \xe9")]).status_code == 401


def test_rate_limit_and_safe_search(tmp_path):
    config = Settings(tmp_path, "r" * 40, "a" * 40, submit_limit=2)
    client = TestClient(create_app(config))
    a = payload(message="<script>alert('x')</script> 100% _ test")
    assert client.post(PREFIX + "/feedback", json=a).status_code == 201
    assert client.post(PREFIX + "/feedback", json=a).status_code == 200
    assert client.post(PREFIX + "/feedback", json=payload()).status_code == 201
    assert client.post(PREFIX + "/feedback", json=payload()).status_code == 429
    listing = client.get(PREFIX + "/admin/feedback", params={"q": "%"}, headers=auth(config.admin_token)).json()
    assert listing["total"] == 1 and listing["items"][0]["message"] == a["message"]
    malicious = client.get(PREFIX + "/admin/feedback", params={"q": "' OR 1=1--"}, headers=auth(config.admin_token)).json()
    assert malicious["total"] == 0


def test_secrets_required(tmp_path):
    with pytest.raises(RuntimeError):
        create_app(Settings(tmp_path, "", ""))
    with pytest.raises(RuntimeError):
        create_app(Settings(tmp_path, "same" * 10, "same" * 10))
    # Reject .env.example placeholder secrets even when >= 32 chars
    with pytest.raises(RuntimeError):
        create_app(Settings(
            tmp_path,
            "replace-with-32-plus-byte-random-hex-receipt",
            "a" * 40,
            jwt_secret="j" * 40,
        ))
    with pytest.raises(RuntimeError):
        create_app(Settings(
            tmp_path,
            "r" * 40,
            "a" * 40,
            jwt_secret="j" * 40,
            relay_ticket_secret="replace-with-32-plus-byte-relay-ticket-secret",
        ))
