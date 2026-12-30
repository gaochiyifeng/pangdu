"""End-to-end tests for email suffix whitelist, relay auth tickets, dynamic official/beta nodes,
and mandatory authentication + device-code anti-hijacking on pangdu-relay."""
from __future__ import annotations

import base64
import hashlib
import json
import secrets
import socket
import threading
import time
from pathlib import Path

from argon2 import PasswordHasher
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.asymmetric.utils import decode_dss_signature
from cryptography.hazmat.primitives import hashes, serialization
from fastapi.testclient import TestClient

from pangdu_portal.app import PREFIX, Settings, create_app
from pangdu_portal.db import db_conn
from pangdu_portal.mail import Mailer
from pangdu_portal.relay_auth import sign_relay_ticket, verify_relay_ticket
from pangdu_relay.crypto import host_id_from_pub
from pangdu_relay.relay import RelayHub, create_server, verify_relay_ticket as relay_verify_ticket
from pangdu_relay.test_relay import _TestWsClient


def _seed_user(tmp_path: Path, uid: str, email: str, password: str, role: str = "user") -> None:
    with db_conn(tmp_path) as db:
        db.execute(
            "INSERT INTO users(id,email,password_hash,nickname,role,status,release_track,token_version,totp_secret,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
            (uid, email, PasswordHasher().hash(password), uid, role, "active", "beta" if role == "admin" else "stable", 0, None, "2026-12-01T00:00:00Z"),
        )


def test_email_whitelist_and_relay_ticket_tier_isolation(tmp_path: Path):
    ticket_secret = "s" * 48
    official_node = json.dumps({
        "id": "sg3",
        "name": "不应该泄露的真实机房名",
        "region": "SG",
        "signalAddr": "sg.example.com:21126",
        "relayAddr": "sg.example.com:21127",
        "udpRelayPort": 21129,
    })
    beta_nodes = json.dumps([
        {"id": "sg3", "name": "新加坡内测节点", "region": "SG", "signalAddr": "sg.example.com:21126", "relayAddr": "sg.example.com:21127", "isPrimary": True},
        {"id": "my1", "name": "大马内测节点", "region": "MY", "signalAddr": "my.example.com:21126", "relayAddr": "my.example.com:21127"},
    ])
    settings = Settings(
        data_dir=tmp_path,
        receipt_secret="r" * 48,
        admin_token="a" * 48,
        jwt_secret="j" * 48,
        email_suffix_whitelist=("@qq.com", "@gmail.com", "*.edu.cn", "@163.com", "@outlook.com"),
        relay_ticket_secret=ticket_secret,
        relay_official_node_json=official_node,
        relay_beta_nodes_json=beta_nodes,
        expose_admin_ui=True,
    )
    mailer = Mailer(mock_mode=True)
    client = TestClient(create_app(settings, mailer=mailer))

    # Site config exposes ccapis-style email suffix whitelist & relay_auth_required
    cfg = client.get(PREFIX + "/site-config").json()
    assert cfg["email_verification_required"] is True
    assert cfg["relay_auth_required"] is True
    assert "@qq.com" in cfg["email_suffix_whitelist"] and "*.edu.cn" in cfg["email_suffix_whitelist"]

    # Blocked disposable email domain rejected before sending code
    bad_code = client.post(PREFIX + "/auth/code", json={"email": "spam@tempmail.xyz", "purpose": "register"})
    assert bad_code.status_code == 400 and bad_code.json()["code"] == "email_domain_not_allowed"

    # Wildcard *.edu.cn email allowed!
    ok_code = client.post(PREFIX + "/auth/code", json={"email": "student@fudan.edu.cn", "purpose": "register"})
    assert ok_code.status_code == 200 and ok_code.json()["sent"] is True
    import re
    sent_code = re.search(r"(\d{6})", mailer.sent_messages[-1]["text"]).group(1)
    reg = client.post(PREFIX + "/auth/register", json={
        "email": "student@fudan.edu.cn",
        "code": sent_code,
        "password": "StudentPass123",
        "nickname": "学生用户",
    })
    assert reg.status_code == 200
    user_hdr = {"Authorization": f"Bearer {reg.json()['access']}"}

    # Unauthenticated relay ticket request MUST fail (401)
    assert client.post(PREFIX + "/relay/ticket", json={}).status_code == 401

    # Regular logged-in user gets ONLY 1 abstracted node named "官方中转" (hides real SG name & MY node!)
    t_user = client.post(PREFIX + "/relay/ticket", headers=user_hdr, json={})
    assert t_user.status_code == 200
    data_u = t_user.json()
    assert data_u["tier"] == "official"
    assert len(data_u["nodes"]) == 1
    assert data_u["nodes"][0]["id"] == "official"
    assert data_u["nodes"][0]["name"] == "官方中转"
    assert data_u["nodes"][0]["region"] == "OFFICIAL"
    assert data_u["nodes"][0]["signalAddr"] == "sg.example.com:21126"

    # Ticket verifies identically in both portal and pangdu_relay!
    claims = verify_relay_ticket(ticket_secret, data_u["ticket"])
    assert claims is not None and claims["tier"] == "official"
    assert relay_verify_ticket(ticket_secret, data_u["ticket"]) == claims
    assert relay_verify_ticket(ticket_secret, data_u["ticket"] + "x") is None

    # Admin dynamically receives the full private multi-node pool!
    _seed_user(tmp_path, "adm_01", "admin@gmail.com", "AdminPass123", role="admin")
    adm_login = client.post(PREFIX + "/auth/login", json={"email": "admin@gmail.com", "password": "AdminPass123"})
    assert adm_login.status_code == 200
    adm_hdr = {"Authorization": f"Bearer {adm_login.json()['access']}"}
    t_adm = client.post(PREFIX + "/relay/ticket", headers=adm_hdr, json={})
    assert t_adm.status_code == 200
    data_a = t_adm.json()
    assert data_a["tier"] == "admin"
    assert len(data_a["nodes"]) == 2
    assert {n["region"] for n in data_a["nodes"]} == {"SG", "MY"}


def _ws_connect(port: int, path: str) -> _TestWsClient:
    return _TestWsClient("127.0.0.1", port, path)


def _pc_register_msg(priv, device_code: str, auth_token: str = "") -> dict:
    pub_bytes = priv.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    hid = host_id_from_pub(pub_bytes)
    ts = int(time.time() * 1000)
    nonce = secrets.token_hex(16)
    access_hash = hashlib.sha256(b"test-pw").hexdigest()
    signed = "\n".join(("pangdu-relay-pc-v2", hid, str(ts), nonce, "", "", device_code, access_hash)).encode("utf-8")
    der = priv.sign(signed, ec.ECDSA(hashes.SHA256()))
    r, s = decode_dss_signature(der)
    sig_raw = r.to_bytes(32, "big") + s.to_bytes(32, "big")
    msg = {
        "type": "register",
        "hostId": hid,
        "pub": base64.b64encode(pub_bytes).decode("ascii"),
        "sig": base64.b64encode(sig_raw).decode("ascii"),
        "ts": ts,
        "nonce": nonce,
        "phones": [],
        "pairHash": "",
        "deviceCode": device_code,
        "accessHash": access_hash,
    }
    if auth_token:
        msg["authToken"] = auth_token
    return msg


def test_pangdu_relay_enforces_auth_and_blocks_device_hijack():
    secret = "k" * 48
    hub = RelayHub(ticket_secret=secret, require_auth=True)
    srv = create_server("127.0.0.1", 0, hub=hub)
    port = srv.server_address[1]
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    try:
        priv1 = ec.generate_private_key(ec.SECP256R1())
        priv2 = ec.generate_private_key(ec.SECP256R1())

        # 1. Unauthenticated PC register is rejected with AUTH_REQUIRED
        ws_unauth = _ws_connect(port, "/v1/relay/pc")
        ws_unauth.send_json(_pc_register_msg(priv1, "123456789", auth_token=""))
        _, raw = ws_unauth.recv()
        assert json.loads(raw.decode("utf-8"))["code"] == "AUTH_REQUIRED"
        ws_unauth.close()

        # 2. Unauthenticated Phone connect is rejected with AUTH_REQUIRED
        ws_ph = _ws_connect(port, "/v1/relay/phone")
        ws_ph.send_json({"type": "access", "deviceCode": "123456789", "accessHash": "a" * 64, "ts": int(time.time() * 1000), "nonce": secrets.token_hex(16)})
        _, raw_ph = ws_ph.recv()
        assert json.loads(raw_ph.decode("utf-8"))["code"] == "AUTH_REQUIRED"
        ws_ph.close()

        # 3. Authenticated user A registers deviceCode 123456789 -> succeeds!
        tok_a, _ = sign_relay_ticket(secret, user_id="usr_alice", tier="official")
        ws_a = _ws_connect(port, "/v1/relay/pc")
        ws_a.send_json(_pc_register_msg(priv1, "123456789", auth_token=tok_a))
        _, raw_a = ws_a.recv()
        assert json.loads(raw_a.decode("utf-8"))["type"] == "registered"

        # 4. Authenticated user B tries to hijack Alice's online deviceCode 123456789 -> BLOCKED!
        tok_b, _ = sign_relay_ticket(secret, user_id="usr_bob", tier="official")
        ws_b = _ws_connect(port, "/v1/relay/pc")
        ws_b.send_json(_pc_register_msg(priv2, "123456789", auth_token=tok_b))
        _, raw_b = ws_b.recv()
        assert json.loads(raw_b.decode("utf-8"))["code"] == "DEVICE_CODE_IN_USE"
        ws_b.close()
        ws_a.close()
    finally:
        srv.shutdown()
        srv.server_close()
