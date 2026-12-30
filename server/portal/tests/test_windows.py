"""Offline signed-archive tests using temporary RSA keys and inert byte fixtures."""
from base64 import b64encode
from dataclasses import replace
from hashlib import sha256
from io import BytesIO
import json
import time
from urllib.parse import urlsplit
from zipfile import ZipFile

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from fastapi.testclient import TestClient
import pytest

from pangdu_portal.app import create_app, Settings
from pangdu_portal.mail import Mailer
from pangdu_portal.windows import WINDOWS


@pytest.fixture(scope="module")
def signer():
    return rsa.generate_private_key(public_exponent=65537, key_size=3072)


def prepare(tmp_path, signer, changes=None, extra=False):
    settings = Settings(tmp_path / "db", "r"*40, "a"*40)
    folder = tmp_path / "windows"
    (folder / "files").mkdir(parents=True, exist_ok=True)
    contents = BytesIO()
    with ZipFile(contents, "w") as z:
        for item in ["pangdu-link.exe", "INSTALL.txt", "THIRD_PARTY_NOTICES.txt", "LICENSE", "NOTICE"]:
            z.writestr(item, b"inert fixture only")
        if extra:
            z.writestr("unexpected", b"unexpected")
    digest = sha256(contents.getvalue()).hexdigest()
    filename = f"pangdu-link-0.014-{digest[:12]}.zip"
    artifact = folder / "files" / filename
    artifact.write_bytes(contents.getvalue())
    now = int(time.time())
    data = dict(schemaVersion=1, channel="windows", keyId="test",
                issuedAt=now, expiresAt=now + 3600, product="pangdu-link", versionCode=14,
                versionName="0.014", url=settings.allowed_origin + WINDOWS + "/files/" + filename,
                sha256=digest, sizeBytes=len(contents.getvalue()), notes="离线测试\n不可发布")
    data.update(changes or {})
    values = [str(v).encode("utf-8") for v in data.values()]
    payload = b"".join(len(v).to_bytes(4, "big") + v for v in values)
    sig = signer.sign(payload, padding.PKCS1v15(), hashes.SHA256())
    data["signature"] = b64encode(sig).decode()
    (folder / "latest.json").write_text(json.dumps(data, sort_keys=True), encoding="utf-8")
    public = signer.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    return replace(settings, windows_release_dir=folder, windows_public_keys={"test": b64encode(public).decode()},
                   windows_approved_sha256=digest, windows_version_code=14), data, artifact


def client(settings):
    return TestClient(create_app(settings, Mailer(mock_mode=True)))


def test_windows_off_by_default(tmp_path):
    with client(Settings(tmp_path, "r"*40, "a"*40)) as c:
        assert c.get(WINDOWS + "/latest.json").status_code == 503
        assert c.get(WINDOWS + "/files/pangdu-link-0.014-0123456789ab.zip").status_code == 404
        assert c.get("/pangdu/updates/windows/latest.json").status_code == 404
        assert c.get("/download.html").status_code == 200


def test_windows_verified_and_withdrawn(tmp_path, signer):
    settings, data, file = prepare(tmp_path, signer)
    path = urlsplit(data["url"]).path
    with client(settings) as c:
        assert c.get(WINDOWS + "/latest.json").json() == data
        assert c.get(path).content == file.read_bytes()
        assert c.head(path).headers["content-length"] == str(data["sizeBytes"])
        assert c.get(path.replace("0.014","0.013")).status_code == 404
        (settings.windows_release_dir / "latest.json").unlink()
        assert c.get(WINDOWS + "/latest.json").status_code == 503
        assert c.get(path).status_code == 404


@pytest.mark.parametrize("kind", ["extra", "hash", "public-key", "version", "stale", "tamper", "notes",
                                  "cross-origin", "duplicate", "wrong-channel", "bad-size", "bad-key-id"])
def test_windows_block_unsigned_or_unapproved_artifact(tmp_path, signer, kind):
    changes = {"stale": {"issuedAt": int(time.time())-500, "expiresAt": int(time.time())-10},
               "wrong-channel": {"channel":"beta"}, "cross-origin": {"url": "https://example.invalid/package.zip"},
               "bad-size": {"sizeBytes":0}, "bad-key-id": {"keyId":"unknown"}}
    settings, data, file = prepare(tmp_path, signer, changes.get(kind), extra=kind == "extra")
    original = WINDOWS + "/files/" + file.name
    manifest = settings.windows_release_dir / "latest.json"
    if kind == "hash":
        settings = replace(settings, windows_approved_sha256="a" * 64)
    elif kind == "version":
        settings = replace(settings, windows_version_code=15)
    elif kind == "public-key":
        settings = replace(settings, windows_public_keys={})
    elif kind == "tamper":
        file.write_bytes(b"z" * data["sizeBytes"])
    elif kind == "notes":
        data["notes"] += "!"
        manifest.write_text(json.dumps(data), encoding="utf-8")
    elif kind == "duplicate":
        manifest.write_text('{"versionCode":14,' + json.dumps(data)[1:], encoding="utf-8")
    with client(settings) as c:
        assert c.get(WINDOWS + "/latest.json").status_code == 503
        assert c.get(original).status_code == 404
        assert c.get("/api/v1/health").json()["ok"]
