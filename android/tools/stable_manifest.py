"""Offline manifest preparation and detached Ed25519 verification. No signing material."""
import argparse
import base64
import hashlib
import json
import re
import struct
import time
from pathlib import Path

FIELDS = ("schemaVersion", "channel", "keyId", "issuedAt", "expiresAt", "packageName",
          "versionCode", "versionName", "minSdk", "apkUrl", "sha256", "sizeBytes", "notes")
LIMIT = 65536
POLICY = Path(__file__).with_name("release-policy.properties")


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def policy():
    p = dict(s.split("=", 1) for s in POLICY.read_text("ascii").splitlines() if s and not s.startswith("#"))
    require(re.fullmatch("[0-9a-f]{64}", p["approvedSha256"]) and p["approvedSha256"] != p["legacyDebugSha256"],
            "No approved APK release certificate")
    require(int(p["highestPublishedCode"]) >= 13, "Unconfirmed version baseline")
    require(re.fullmatch("[A-Za-z0-9_-]{1,64}", p["manifestKeyId"]), "Invalid key ID")
    raw(p["manifestPublicKeyBase64"], 32)
    return p


def raw(data, size):
    result = base64.b64decode(data, validate=True)
    require(len(result) == size and base64.b64encode(result).decode("ascii") == data, "Invalid Base64")
    return result


def read_json(path):
    def unique(items):
        require(len(items) == len(dict(items)), "Repeated field")
        return dict(items)
    require(path.stat().st_size <= LIMIT, "Manifest exceeds 64 KiB")
    return json.loads(path.read_text("utf-8"), object_pairs_hook=unique)


def encode(m):
    data = (json.dumps(m, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
    require(len(data) <= LIMIT, "Manifest exceeds 64 KiB")
    return data


def payload(m):
    out = bytearray()
    for field in FIELDS:
        data = str(m[field]).encode("utf-8")
        out.extend(struct.pack(">I", len(data)))
        out.extend(data)
    return bytes(out)


def validate(m, p, now):
    require(set(m) == set(FIELDS), "Unexpected fields")
    for k in ("schemaVersion", "issuedAt", "expiresAt", "versionCode", "minSdk", "sizeBytes"):
        require(type(m[k]) is int and m[k] > 0, "Integer required for " + k)
    require(m["schemaVersion"] == 2 and m["channel"] == "stable" and m["keyId"] == p["manifestKeyId"],
            "Wrong schema, channel or key")
    require(m["issuedAt"] <= now + 300 and now < m["expiresAt"]
            and 0 < m["expiresAt"] - m["issuedAt"] <= 31 * 86400, "Invalid signing window")
    require(m["packageName"] == "cn.pocket.assistant"
            and int(p["highestPublishedCode"]) < m["versionCode"] <= 2_100_000_000, "Invalid application version")
    require(m["minSdk"] <= 10000 and m["sizeBytes"] <= 400 * 1024 * 1024, "APK limits exceeded")
    require(re.fullmatch("[a-f0-9]{64}", m["sha256"]), "Invalid hash")
    for key, limit in (("versionName", 100), ("notes", 16000)):
        require(isinstance(m[key], str) and m[key].strip() and len(m[key].encode("utf-16-be")) <= limit * 2,
                "Invalid " + key)
    origin = p["stableFeed"].removesuffix("latest.json")
    require(re.fullmatch(re.escape(origin) + r"apks/pangdu-[A-Za-z0-9._-]+\.apk", m["apkUrl"]), "Wrong origin")
    encode(dict(m, signature="A" * 88))


def verify(key, message, signature):
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
    from cryptography.exceptions import InvalidSignature
    try:
        Ed25519PublicKey.from_public_bytes(raw(key, 32)).verify(raw(signature, 64), message)
    except InvalidSignature as error:
        raise ValueError("Invalid detached signature") from error


def check_apk(folder, m):
    apk = folder / "apks" / m["apkUrl"].rsplit("/", 1)[1]
    require(apk.resolve().parent == folder.resolve() / "apks", "Invalid APK path")
    require(apk.stat().st_size == m["sizeBytes"], "Size mismatch")
    digest = hashlib.sha256()
    with apk.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    require(digest.hexdigest() == m["sha256"], "APK hash mismatch")


def save(path, contents):
    with path.open("xb") as f:
        f.write(contents)


def prepare(path, p, now):
    m = read_json(path)
    require(set(m) == set(FIELDS[5:]), "Unexpected input fields")
    m.update(schemaVersion=2, channel="stable", issuedAt=now, expiresAt=now + 7 * 86400, keyId=p["manifestKeyId"])
    validate(m, p, now)
    check_apk(path.parent, m)
    save(path.with_name("request.json"), encode(m))
    save(path.with_name("request.bin"), payload(m))


def finalize(path, p, now, signature_path):
    m = read_json(path)
    validate(m, p, now)
    check_apk(path.parent, m)
    require(path.with_name("request.bin").read_bytes() == payload(m), "Request was changed")
    require(signature_path.stat().st_size <= 96, "Detached signature length")
    signature = signature_path.read_text("ascii").strip()
    verify(p["manifestPublicKeyBase64"], payload(m), signature)
    save(path.with_name("latest.json"), encode(dict(m, signature=signature)))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "finalize", "verify"])
    parser.add_argument("file", type=Path)
    parser.add_argument("--signature", type=Path)
    args = parser.parse_args()
    p, now = policy(), int(time.time())
    if args.action == "prepare":
        prepare(args.file, p, now)
    elif args.action == "finalize":
        if not args.signature:
            parser.error("--signature required")
        finalize(args.file, p, now, args.signature)
    else:
        m = read_json(args.file)
        signature = m.pop("signature")
        validate(m, p, now)
        verify(p["manifestPublicKeyBase64"], payload(m), signature)
        check_apk(args.file.parent, m)
    print("Offline manifest step succeeded. Nothing was published.")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, KeyError, TypeError, ImportError) as exc:
        raise SystemExit("Manifest step refused: " + str(exc))
