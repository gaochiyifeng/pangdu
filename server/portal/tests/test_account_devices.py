"""Tests for Plan-A same-account automatic PC discovery (/api/v1/devices)."""
from __future__ import annotations

import time
from pathlib import Path

from fastapi.testclient import TestClient

from pangdu_portal.app import PREFIX, PUBLIC, Settings, create_app
from pangdu_portal.db import db_conn
from pangdu_portal.mail import Mailer


def _make_client(tmp_path: Path) -> TestClient:
    settings = Settings(
        data_dir=tmp_path,
        receipt_secret="r" * 48,
        admin_token="a" * 48,
        jwt_secret="j" * 64,
        allow_no_smtp=True,
        relay_ticket_secret="s" * 64,
    )
    app = create_app(settings, mailer=Mailer(mock_mode=True))
    return TestClient(app)


def _register_and_token(client: TestClient, email: str, password: str = "Passw0rd123!") -> str:
    r = client.post(
        f"{PUBLIC}/auth/register",
        json={"email": email, "password": password, "nickname": email.split("@")[0]},
    )
    assert r.status_code == 200, r.text
    return r.json()["access"]


def test_devices_require_login(tmp_path: Path):
    client = _make_client(tmp_path)
    assert client.get(f"{PUBLIC}/devices").status_code == 401
    assert client.post(f"{PUBLIC}/devices/heartbeat", json={"device_code": "123456789"}).status_code == 401
    assert client.delete(f"{PUBLIC}/devices/123456789").status_code == 401


def test_heartbeat_list_isolation_ttl_and_unbind(tmp_path: Path):
    client = _make_client(tmp_path)
    tok_alice = _register_and_token(client, "alice@example.com")
    tok_bob = _register_and_token(client, "bob@example.com")
    hdr_a = {"Authorization": f"Bearer {tok_alice}"}
    hdr_b = {"Authorization": f"Bearer {tok_bob}"}

    # Password upload is explicitly forbidden (Plan A zero-password server guarantee)
    r_pw = client.post(
        f"{PUBLIC}/devices/heartbeat",
        headers=hdr_a,
        json={"device_code": "111222333", "host_name": "ALICE-PC", "password": "secret"},
    )
    assert r_pw.status_code == 400
    assert r_pw.json()["error"]["code"] == "password_forbidden"

    # Valid heartbeat under Alice (also works via /pangdu/api/v1 prefix)
    r_hb = client.post(
        f"{PREFIX}/devices/heartbeat",
        headers=hdr_a,
        json={
            "device_code": "111 222 333",
            "host_name": "ALICE-DESKTOP",
            "platform": "windows",
            "app_version": "0.014-b80",
            "lan_ips": ["192.168.1.55", "127.0.0.1", "bad-ip"],
            "lan_ipv6s": ["2409:8929:87d:cb23::1234", "fe80::1"],
            "mesh_ip": "100.64.0.12",
            "stream_port": 21128,
            "control_port": 21120,
            "host_id": "host_abc123",
        },
    )
    assert r_hb.status_code == 200, r_hb.text
    assert r_hb.json()["device_code"] == "111222333"

    # Alice sees her online PC with sanitized IPs (loopback & link-local stripped)
    r_list_a = client.get(f"{PUBLIC}/devices", headers=hdr_a)
    assert r_list_a.status_code == 200
    devs = r_list_a.json()["devices"]
    assert len(devs) == 1
    d = devs[0]
    assert d["device_code"] == "111222333"
    assert d["host_name"] == "ALICE-DESKTOP"
    assert d["online"] is True
    assert d["lan_ips"] == ["192.168.1.55"]
    assert d["lan_ipv6s"] == ["2409:8929:87d:cb23::1234"]
    assert d["mesh_ip"] == "100.64.0.12"
    assert "password" not in d

    # Bob sees ZERO of Alice's devices & cannot delete Alice's device
    assert client.get(f"{PUBLIC}/devices", headers=hdr_b).json()["devices"] == []
    r_del_b = client.delete(f"{PUBLIC}/devices/111222333", headers=hdr_b)
    assert r_del_b.status_code == 200
    assert r_del_b.json()["removed"] is False
    assert len(client.get(f"{PUBLIC}/devices", headers=hdr_a).json()["devices"]) == 1

    # Stale device (>180s ago) flips to online=False while fresh device sorts first
    r_hb2 = client.post(
        f"{PUBLIC}/devices/heartbeat",
        headers=hdr_a,
        json={"device_code": "444555666", "host_name": "ALICE-MAC", "platform": "macos"},
    )
    assert r_hb2.status_code == 200
    with db_conn(tmp_path) as db:
        db.execute(
            "UPDATE account_devices SET last_seen_at = ? WHERE device_code = ?",
            (int(time.time()) - 600, "111222333"),
        )
    devs_after = client.get(f"{PUBLIC}/devices", headers=hdr_a).json()["devices"]
    assert [x["device_code"] for x in devs_after] == ["444555666", "111222333"]
    assert devs_after[0]["online"] is True
    assert devs_after[1]["online"] is False

    # Alice unbinds her stale PC cleanly
    r_del_a = client.delete(f"{PUBLIC}/devices/111222333", headers=hdr_a)
    assert r_del_a.status_code == 200 and r_del_a.json()["removed"] is True
    devs_final = client.get(f"{PUBLIC}/devices", headers=hdr_a).json()["devices"]
    assert [x["device_code"] for x in devs_final] == ["444555666"]
