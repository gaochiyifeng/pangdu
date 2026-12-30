"""Windows portable channel. The service owns public verification material only."""
from base64 import b64decode, b64encode
from hashlib import sha256
from io import BytesIO
import json
import re
import time
from zipfile import BadZipFile, ZipFile

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from fastapi import APIRouter, Request, Response

from .feedback import ApiError
from .releases import _object

WINDOWS = "/updates/windows"
MAX_BYTES = 100 * 1024 * 1024
FIELDS = ("schemaVersion", "channel", "keyId", "issuedAt", "expiresAt", "product",
          "versionCode", "versionName", "url", "sha256", "sizeBytes", "notes")
router = APIRouter(prefix=WINDOWS)


def _decode(value):
    raw = b64decode(value, validate=True)
    if b64encode(raw).decode("ascii") != value:
        raise ValueError("base64")
    return raw


def _verify(data, settings):
    now = int(time.time())
    if not isinstance(data, dict) or set(data) != set(FIELDS) | {"signature"}:
        raise ValueError("keys")
    for key in ("schemaVersion", "versionCode", "issuedAt", "expiresAt", "sizeBytes"):
        if type(data[key]) is not int:
            raise ValueError("integer")
    if not (data["schemaVersion"] == 1 and data["channel"] == "windows" and data["product"] == "pangdu-link"
            and 14 <= data["versionCode"] == settings.windows_version_code <= 2_100_000_000
            and 0 < data["issuedAt"] <= now + 300 and now < data["expiresAt"]
            and 0 < data["expiresAt"] - data["issuedAt"] <= 31 * 86400
            and re.fullmatch("[A-Za-z0-9_-]{1,64}", data["keyId"])
            and re.fullmatch(r"[0-9]+\.[0-9]+", data["versionName"]) and len(data["versionName"]) <= 32
            and re.fullmatch("[a-f0-9]{64}", data["sha256"]) and data["sha256"] == settings.windows_approved_sha256
            and 1 <= data["sizeBytes"] <= MAX_BYTES
            and isinstance(data["notes"], str) and data["notes"].strip() and len(data["notes"].encode("utf-16-le")) <= 8000):
        raise ValueError("metadata")
    name = f"pangdu-link-{data['versionName']}-{data['sha256'][:12]}.zip"
    if data["url"] != f"{settings.allowed_origin}{WINDOWS}/files/{name}":
        raise ValueError("origin")
    key_bytes = _decode(settings.windows_public_keys[data["keyId"]])
    key = serialization.load_der_public_key(key_bytes)
    if not isinstance(key, rsa.RSAPublicKey) or key.key_size < 3072:
        raise ValueError("public key")
    payload = bytearray()
    for key_name in FIELDS:
        raw = str(data[key_name]).encode("utf-8")
        payload.extend(len(raw).to_bytes(4, "big") + raw)
    key.verify(_decode(data["signature"]), bytes(payload), padding.PKCS1v15(), hashes.SHA256())
    return name


def windows_release(settings, requested=None):
    try:
        folder = settings.windows_release_dir
        if not folder or not isinstance(settings.windows_public_keys, dict) or not settings.windows_public_keys:
            raise ValueError("disabled")
        manifest = folder / "latest.json"
        if manifest.is_symlink() or not manifest.is_file():
            raise ValueError("manifest")
        with manifest.open("rb") as f:
            bounded = f.read(65537)
        if len(bounded) > 65536:
            raise ValueError("oversize")
        data = json.loads(bounded.decode("utf-8"), object_pairs_hook=_object)
        name = _verify(data, settings)
        if requested is not None and name != requested:
            raise ValueError("archive name")
        archive = folder / "files" / name
        if archive.is_symlink() or archive.parent.is_symlink() or not archive.is_file():
            raise ValueError("path")
        with archive.open("rb") as f:
            content = f.read(data["sizeBytes"] + 1)
        if len(content) != data["sizeBytes"] or sha256(content).hexdigest() != data["sha256"]:
            raise ValueError("artifact changed")
        with ZipFile(BytesIO(content)) as zip_file:
            entries = zip_file.infolist()
            if len(entries) != 5 or set(zip_file.namelist()) != {
                "pangdu-link.exe", "INSTALL.txt", "THIRD_PARTY_NOTICES.txt", "LICENSE", "NOTICE"
            } or any(x.file_size <= 0 or x.flag_bits & 1 or x.external_attr >> 28 == 10 for x in entries):
                raise ValueError("unexpected archive structure")
        return data, content
    except (OSError, BadZipFile, ValueError, KeyError, TypeError, RecursionError,
            OverflowError, InvalidSignature, UnsupportedAlgorithm):
        raise ApiError(503 if requested is None else 404, "windows_unavailable",
                       "Windows 连接助手暂时没有可验证的公开版本。") from None


@router.get("/latest.json")
def manifest(request: Request):
    data, _ = windows_release(request.app.state.settings)
    return data


@router.api_route("/files/{name}", methods=["GET", "HEAD"])
def archive(request: Request, name: str):
    if not re.fullmatch(r"pangdu-link-[0-9]+\.[0-9]+-[a-f0-9]{12}\.zip", name) or len(name) > 72:
        raise ApiError(404, "not_found", "找不到这个文件。")
    # Serve the very bytes verified above. Do not hand a mutable path to FileResponse.
    _, content = windows_release(request.app.state.settings, name)
    return Response(content=content, media_type="application/zip", headers={
        "Content-Disposition": f'attachment; filename="{name}"'
    })
