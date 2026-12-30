"""Sign a Pangdu schemaVersion=2 update manifest (latest.json) with Ed25519.

Wire format matches android/app/src/main/java/cn/pocket/assistant/updates/UpdateTrust.kt.
"""
import argparse
import base64
import json
import pathlib
import struct
import time
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat


def build_payload(manifest: dict) -> bytes:
    fields = [
        2,
        manifest["channel"],
        manifest["keyId"],
        manifest["issuedAt"],
        manifest["expiresAt"],
        manifest["packageName"],
        manifest["versionCode"],
        manifest["versionName"],
        manifest["minSdk"],
        manifest["apkUrl"],
        manifest["sha256"],
        manifest["sizeBytes"],
        manifest["notes"],
    ]
    out = bytearray()
    for field in fields:
        part = str(field).encode("utf-8")
        out.extend(struct.pack("!I", len(part)))
        out.extend(part)
    return bytes(out)


def sign_manifest(
    key_path: pathlib.Path,
    key_id: str,
    version_code: int,
    version_name: str,
    min_sdk: int,
    apk_url: str,
    sha256_hex: str,
    size_bytes: int,
    notes: str,
    channel: str = "stable",
    valid_days: int = 30,
) -> dict:
    priv = Ed25519PrivateKey.from_private_bytes(key_path.read_bytes())
    now = int(time.time())
    manifest = {
        "schemaVersion": 2,
        "channel": channel,
        "keyId": key_id,
        "issuedAt": now,
        "expiresAt": now + valid_days * 86400,
        "packageName": "cn.pocket.assistant",
        "versionName": version_name,
        "versionCode": version_code,
        "minSdk": min_sdk,
        "sizeBytes": size_bytes,
        "sha256": sha256_hex.lower(),
        "apkUrl": apk_url,
        "notes": notes,
    }
    payload = build_payload(manifest)
    sig = priv.sign(payload)
    manifest["signature"] = base64.b64encode(sig).decode("ascii")
    # Self-verify immediately
    priv.public_key().verify(sig, payload)
    assert len(manifest) == 14, f"Expected 14 manifest fields, got {len(manifest)}"
    return manifest


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--key", required=True)
    p.add_argument("--key-id", default="pangdu-opensource")
    p.add_argument("--version-code", type=int, required=True)
    p.add_argument("--version-name", required=True)
    p.add_argument("--min-sdk", type=int, default=31)
    p.add_argument("--apk-url", required=True)
    p.add_argument("--sha256", required=True)
    p.add_argument("--size-bytes", type=int, required=True)
    p.add_argument("--notes", required=True)
    p.add_argument("--out", required=True)
    args = p.parse_args()
    manifest = sign_manifest(
        pathlib.Path(args.key),
        args.key_id,
        args.version_code,
        args.version_name,
        args.min_sdk,
        args.apk_url,
        args.sha256,
        args.size_bytes,
        args.notes,
    )
    pathlib.Path(args.out).write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    pub_b64 = base64.b64encode(
        Ed25519PrivateKey.from_private_bytes(pathlib.Path(args.key).read_bytes())
        .public_key()
        .public_bytes(Encoding.Raw, PublicFormat.Raw)
    ).decode("ascii")
    print(f"SIGNED_OK keyId={args.key_id} versionCode={args.version_code} pub={pub_b64}")


if __name__ == "__main__":
    main()
