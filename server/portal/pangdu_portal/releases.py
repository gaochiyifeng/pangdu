"""Read-only release channels. The signing key is never present in the portal."""
from __future__ import annotations

from base64 import b64decode, b64encode
from functools import lru_cache
import hashlib
import json
from pathlib import Path
import re
import time

from cryptography.exceptions import InvalidSignature, UnsupportedAlgorithm
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey

from .feedback import ApiError
from .db import db_conn

STABLE = "/updates/stable"
LEGACY = "/pangdu-updates"
SIGNED_FIELDS = (
    "schemaVersion", "channel", "keyId", "issuedAt", "expiresAt", "packageName",
    "versionCode", "versionName", "minSdk", "apkUrl", "sha256", "sizeBytes", "notes",
)
MAX_APK = 400 * 1024 * 1024


def signed_bytes(data: dict) -> bytes:
    encoded = [str(data[name]).encode("utf-8") for name in SIGNED_FIELDS]
    return b"".join(len(value).to_bytes(4, "big") + value for value in encoded)


def _object(items):
    obj = dict(items)
    if len(items) != len(obj):
        raise ValueError("duplicate field")
    return obj


def _raw(value, size):
    result = b64decode(value, validate=True)
    if len(result) != size or b64encode(result).decode("ascii") != value:
        raise ValueError("bad key or signature")
    return result


def _verify_signature(data, public_keys):
    if set(data) != set(SIGNED_FIELDS) | {"signature"}:
        raise ValueError("unexpected fields")
    issued, expires, now = data["issuedAt"], data["expiresAt"], int(time.time())
    if not (type(data["schemaVersion"]) is int and data["schemaVersion"] == 2
            and data["channel"] == "stable" and data["versionCode"] >= 14
            and type(issued) is int and type(expires) is int
            and 0 < issued <= now + 300 and issued < expires <= issued + 31 * 86400
            and now < expires and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", data["keyId"])):
        raise ValueError("invalid signed channel")
    key = Ed25519PublicKey.from_public_bytes(_raw(public_keys[data["keyId"]], 32))
    key.verify(_raw(data["signature"], 64), signed_bytes(data))


@lru_cache(maxsize=16)
def _digest(path: Path, file_id: tuple) -> str:
    # Updates are installed read-only under a new, immutable file name.
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def archive_digest(apk: Path) -> str:
    if apk.is_symlink() or apk.parent.is_symlink() or not apk.is_file():
        raise ValueError("unexpected download")
    stat = apk.stat()
    if not 0 < stat.st_size <= MAX_APK:
        raise ValueError("invalid size")
    return _digest(apk, (stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns))


def control_state(db) -> dict:
    row = db.execute("SELECT paused, revision, updated_at FROM release_control WHERE channel='stable'").fetchone()
    if row is None:
        raise ApiError(503, "release_unavailable", "无法确认当前发布状态。")
    return {"paused": bool(row["paused"]), "revision": row["revision"], "updatedAt": row["updated_at"]}


def canary_control_state(db) -> dict:
    row = db.execute("SELECT paused, revision, updated_at FROM release_canary_control WHERE channel='canary'").fetchone()
    if row is None:
        raise ApiError(503, "release_unavailable", "无法确认灰度发布状态。")
    return {"paused": bool(row["paused"]), "revision": row["revision"], "updatedAt": row["updated_at"]}


def manifest_id(candidate: dict) -> str:
    return hashlib.sha256(signed_bytes(candidate) + candidate["signature"].encode("ascii")).hexdigest()


def reviewed(db, candidate: dict, *, history=False) -> bool:
    row = db.execute("SELECT active FROM reviewed_releases WHERE manifest=?", (manifest_id(candidate),)).fetchone()
    return bool(row and (history or row["active"]))


def canary_reviewed(db, candidate: dict) -> bool:
    row = db.execute("SELECT active FROM reviewed_canary_releases WHERE manifest=?",
                     (manifest_id(candidate),)).fetchone()
    return bool(row and row["active"])


def bucket_number(headers) -> int | None:
    """Accept exactly one anonymous client bucket header; malformed input is stable."""
    values = headers.getlist("x-pangdu-bucket")
    if len(values) != 1 or not re.fullmatch(r"(?:0|[1-9][0-9]?)", values[0]):
        return None
    value = int(values[0])
    return value if value < 100 else None


def canary_candidate(settings, bucket: int | None) -> dict | None:
    if (bucket is None or settings.canary_buckets <= 0 or bucket >= settings.canary_buckets
            or settings.canary_release_dir is None):
        return None
    try:
        candidate = verified_manifest(settings, canary=True)
    except ApiError:
        return None
    with db_conn(settings.data_dir) as db:
        state = db.execute("SELECT paused FROM release_canary_control WHERE channel='canary'").fetchone()
        if state is None or state["paused"] or not canary_reviewed(db, candidate):
            return None
    return candidate


def release(settings, legacy=False, *, history_name: str | None = None, bucket: int | None = None) -> dict:
    if legacy:
        return verified_manifest(settings, legacy=True)
    with db_conn(settings.data_dir) as db:
        if control_state(db)["paused"]:
            raise ApiError(503, "release_paused", "Android 正式版已暂停下载，请稍后再试。")
    if history_name is None:
        candidate = canary_candidate(settings, bucket)
        if candidate:
            return candidate
    candidate = verified_manifest(settings, history_name=history_name)
    with db_conn(settings.data_dir) as db:
        db.execute("BEGIN")
        if control_state(db)["paused"] or not reviewed(db, candidate, history=history_name is not None):
            raise ApiError(503, "release_unavailable", "暂无已复核的正式版安装包。")
    return candidate


def verified_manifest(settings, legacy=False, *, history_name: str | None = None, canary: bool = False) -> dict:
    """Verify release bytes independently of availability, for operator inspection."""
    if legacy and canary:
        raise ApiError(503, "release_unavailable", "暂时没有可验证的安装包，请稍后重试。")
    folder = settings.legacy_release_dir if legacy else settings.canary_release_dir if canary else settings.stable_release_dir
    base = settings.legacy_origin + LEGACY if legacy else settings.allowed_origin + STABLE
    try:
        if not folder or (legacy and not settings.legacy_origin):
            raise ValueError("missing release")
        manifest = folder / "latest.json"
        if history_name is not None:
            if legacy or not re.fullmatch(r"pangdu-[A-Za-z0-9._-]+-[0-9]+-[a-f0-9]{12}\.apk", history_name):
                raise ValueError("invalid history filename")
            manifest = folder / "history" / (history_name + ".json")
        if manifest.is_symlink() or manifest.parent.is_symlink() or not manifest.is_file():
            raise ValueError("missing manifest")
        with manifest.open("rb") as stream:
            raw = stream.read(65537)
        if len(raw) > 65536:
            raise ValueError("manifest too large")
        data = json.loads(raw.decode("utf-8"), object_pairs_hook=_object)
        version, code, size, sha = (data[k] for k in ("versionName", "versionCode", "sizeBytes", "sha256"))
        if not (data["packageName"] == "cn.pocket.assistant"
                and re.fullmatch(r"[0-9][A-Za-z0-9._+-]{0,99}", version)
                and type(code) is int and 1 <= code <= 2_100_000_000
                and type(data["minSdk"]) is int and 1 <= data["minSdk"] <= 10_000
                and type(size) is int and 1 <= size <= MAX_APK
                and re.fullmatch("[0-9a-f]{64}", sha)
                and isinstance(data["notes"], str) and data["notes"].strip() and 0 < len(data["notes"].encode("utf-16-le")) <= 32000):
            raise ValueError("invalid metadata")
        if not legacy:
            _verify_signature(data, settings.release_public_keys)
        elif set(data) != set(SIGNED_FIELDS[5:]):
            raise ValueError("invalid legacy manifest")
        name = f"pangdu-{version.replace('+', '_')}-{code}-{sha[:12]}.apk"
        if history_name is not None and name != history_name:
            raise ValueError("wrong history manifest")
        apk = folder / "apks" / name
        if data["apkUrl"] != f"{base}/apks/{name}":
            raise ValueError("unexpected download")
        if apk.stat().st_size != size or archive_digest(apk) != sha:
            raise ValueError("release content mismatch")
        return data
    except (OSError, ValueError, KeyError, TypeError, RecursionError, InvalidSignature, UnsupportedAlgorithm):
        raise ApiError(503, "release_unavailable", "暂时没有可验证的安装包，请稍后重试。") from None
