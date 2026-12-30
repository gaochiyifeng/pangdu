"""Offline ASGI bridge for release_ui.cjs. Only stdin/stdout, never opens a port."""
from base64 import b64encode, b64decode
from hashlib import sha256
import json
from pathlib import Path
import secrets
import sys
from tempfile import TemporaryDirectory
from uuid import uuid4

from argon2 import PasswordHasher
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from pangdu_portal.admin_cli import make_totp_secret
from pangdu_portal.app import Settings, create_app
from pangdu_portal.db import db_conn
from pangdu_portal.mail import Mailer
from test_accounts import generate_totp
from test_ccapis import stage


def send(value):
    print(json.dumps(value, ensure_ascii=True), flush=True)


def run(root):
    key = Ed25519PrivateKey.generate()
    origin = "https://portal.example.invalid"
    settings = Settings(root / "db", secrets.token_hex(40), secrets.token_hex(40),
                        allowed_origin=origin, portal_base_url=origin,
                        stable_release_dir=root / "stable",
                        release_public_keys={"test": b64encode(key.public_key().public_bytes_raw()).decode()})
    accounts = []
    seeds = []
    app = create_app(settings, Mailer(mock_mode=True))
    with db_conn(settings.data_dir) as db:
        for role in ("maker", "reviewer", "support"):
            password, seed = secrets.token_hex(24), make_totp_secret()
            email = role + "@example.invalid"
            db.execute("""INSERT INTO users(id,email,password_hash,nickname,role,status,totp_secret,created_at)
                          VALUES (?,?,?,?,?,'active',?,'2026-12-01')""",
                       (str(uuid4()), email, PasswordHasher().hash(password), role,
                        "support" if role == "support" else "admin", seed))
            seeds.append(seed)
            accounts.append(dict(email=email, password=password))
    release, apk = stage((settings, key, None), reviewed=False)
    with TestClient(app, base_url=origin, follow_redirects=False) as client:
        payload = dict(kind="feature", platform="web", appVersion="test", message="这是一条用于浏览器演练的合成反馈。",
                       clientRequestId=str(uuid4()))
        submitted = client.post("/api/v1/feedback", json=payload)
        assert submitted.status_code == 201
        ticket_id = submitted.json()["id"]
        reviewed = client.patch("/api/v1/admin/feedback/" + ticket_id,
                                headers={"Authorization": "Bearer " + settings.admin_token},
                                json={"status": "in_progress", "reply": "浏览器演练公开回复。", "memo": "客服不可见内部备注。"})
        assert reviewed.status_code == 200
        send(dict(origin=origin, accounts=accounts, version=release["versionName"],
                  digest=sha256(apk.read_bytes()).hexdigest()))
        for line in sys.stdin:
            req = json.loads(line)
            if "code" in req:
                send(generate_totp(seeds[req["code"]]))
                continue
            if "finish" in req:
                break
            path = req["path"]
            assert path.startswith("/") and not path.startswith("//")
            response = client.request(req["method"], path, headers=req["headers"], content=b64decode(req["body"]))
            send(dict(status=response.status_code, body=b64encode(response.content).decode(),
                      headers={k: v for k, v in response.headers.items()
                               if k not in {"content-length", "transfer-encoding", "content-encoding"}}))


if __name__ == "__main__":
    with TemporaryDirectory(prefix="portal-browser-") as folder:
        run(Path(folder))
