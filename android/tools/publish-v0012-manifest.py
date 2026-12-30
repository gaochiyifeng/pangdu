"""Validate a staged v0.012 ARM64 release; only --publish replaces latest.json.

Local files only: no networking, upload, nginx changes, builds, signing or key access.
Requires live 0.011/code11 -> staged 0.012/code12. Python 3.10+, stdlib only.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import sys
import zipfile
from pathlib import Path, PurePosixPath
from urllib.parse import urlsplit

MIKA_COMMIT = "5d3c7f9c0ce521812632674776b780a1b4bbf58a"
MIKA_LICENSE_SHA256 = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"
STAGED_NAME = ".latest-v0012.json"
BACKUP_NAME = "latest-v0011-before-v0012.json"
SOURCE_NAME = "pangdu-0.012-source.zip"
SOURCE_INVENTORY = "SOURCE-PACKAGE-MANIFEST.json"
HELP_PATH = "android/app/src/main/assets/help/execution.html"
LICENSE_PREFIX = "android/app/src/main/assets/licenses/"
REQUIRED_SOURCE = {
    "android/app/build.gradle.kts", "android/app/proguard-rules.pro", "android/app/test-proguard-rules.pro", "android/build-compact.ps1",
    "android/app/release-smoke-abi.pro",
    "android/tools/apk-size-report.py", "android/tools/publish-v0012-manifest.py",
    "android/tools/package-source-v0010.py", "android/tools/test-v0012-release-tools.py",
    "android/mika-control-core/build.gradle.kts", "android/mika-control-android/build.gradle.kts",
    "android/mika-control-android/consumer-rules.pro", "android/app/src/main/assets/licenses/MIKA_CONTROL_SOURCE.json",
    "android/app/src/main/assets/licenses/MIKA_CONTROL_LICENSE.txt", "android/app/src/main/assets/licenses/MIKA_CONTROL_NOTICE.txt",
    LICENSE_PREFIX + "SPAKE2-RELINK.md", LICENSE_PREFIX + "SPAKE2-LGPL-3.0.txt",
    LICENSE_PREFIX + "GPL-3.0.txt", LICENSE_PREFIX + "ENHANCED-SOURCE-MANIFEST.json",
    LICENSE_PREFIX + "sources/spake2-java-2.2.1-7615ddd.zip",
    LICENSE_PREFIX + "sources/spake2-c-0d15933.zip", HELP_PATH, SOURCE_INVENTORY,
}


def stream_digest(stream) -> str:
    value = hashlib.sha256()
    for block in iter(lambda: stream.read(1024 * 1024), b""):
        value.update(block)
    return value.hexdigest()


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return stream_digest(stream)


def is_link(path: Path) -> bool:
    info = path.lstat()
    return path.is_symlink() or bool(getattr(info, "st_file_attributes", 0) &
                                     getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0))


def regular(path: Path, root: Path) -> Path:
    if not path.is_file() or is_link(path) or not path.resolve().is_relative_to(root):
        raise ValueError(f"Expected a regular release file: {path.name}")
    cursor = path.parent
    while cursor != root:
        if is_link(cursor):
            raise ValueError("Release paths cannot use link/reparse directories")
        cursor = cursor.parent
    return path


def load_manifest(path: Path, root: Path) -> tuple[dict, bytes]:
    regular(path, root)
    raw = path.read_bytes()
    if len(raw) > 65536:
        raise ValueError("Manifest exceeds the Android updater's 64 KiB limit")
    manifest = json.loads(raw.decode("utf-8-sig"))
    if not isinstance(manifest, dict):
        raise ValueError("Manifest must be an object")
    return manifest, raw


def safe_member(name: str) -> bool:
    path = PurePosixPath(name)
    return bool(name) and not path.is_absolute() and ".." not in path.parts and \
        "\\" not in name and ":" not in name and "\x00" not in name and path.as_posix() == name


def zip_members(archive: zipfile.ZipFile) -> dict:
    entries = archive.infolist()
    if len(entries) > 30_000 or sum(e.file_size for e in entries) > 2 * 1024 ** 3:
        raise ValueError("Archive exceeds the release validation limits")
    if len(entries) != len({e.filename for e in entries}) or any(
        not safe_member(e.filename.rstrip("/") if e.is_dir() else e.filename) or
        stat.S_ISLNK(e.external_attr >> 16) for e in entries
    ):
        raise ValueError("Archive has duplicate, linked or unsafe paths")
    if archive.testzip() is not None:
        raise ValueError("Archive CRC check failed")
    return {e.filename: e for e in entries}


def source_inventory(archive: zipfile.ZipFile, names: dict) -> dict:
    if names[SOURCE_INVENTORY].file_size > 10 * 1024 * 1024:
        raise ValueError("Source inventory is too large")
    inventory = json.loads(archive.read(SOURCE_INVENTORY))
    if not isinstance(inventory, dict) or type(inventory.get("format")) is not int or inventory.get("format") != 1 or inventory.get("versionName") != "0.012" or \
            inventory.get("mikaCommit") != MIKA_COMMIT or inventory.get("mikaLicense") != "Apache-2.0":
        raise ValueError("Source inventory version/Mika/license mismatch")
    files = inventory.get("files")
    if not isinstance(files, list) or type(inventory.get("fileCount")) is not int or inventory["fileCount"] != len(files):
        raise ValueError("Source inventory file count mismatch")
    indexed = {}
    for entry in files:
        if not isinstance(entry, dict):
            raise ValueError("Invalid source inventory entry")
        path = entry.get("path")
        if not isinstance(path, str) or not safe_member(path) or not path.startswith("android/") or path in indexed:
            raise ValueError("Source inventory has duplicate or unsafe paths")
        size, checksum = entry.get("sizeBytes"), entry.get("sha256")
        if type(size) is not int or size < 0 or not isinstance(checksum, str) or not re.fullmatch(r"[a-f0-9]{64}", checksum):
            raise ValueError("Invalid source inventory size/hash")
        if path not in names or names[path].is_dir() or names[path].file_size != size:
            raise ValueError(f"Source inventory size/path mismatch: {path}")
        with archive.open(path) as stream:
            if stream_digest(stream) != checksum:
                raise ValueError(f"Source inventory checksum mismatch: {path}")
        indexed[path] = entry
    if set(indexed) != set(names) - {SOURCE_INVENTORY}:
        raise ValueError("Source ZIP contains missing or untracked inventory files")
    if type(inventory.get("sourceBytes")) is not int or inventory["sourceBytes"] != sum(e["sizeBytes"] for e in files):
        raise ValueError("Source inventory total byte count mismatch")
    return inventory


def validate(root: Path, source_sha256: str) -> tuple[dict, bytes, Path, dict]:
    if not root.is_dir() or is_link(root):
        raise ValueError("Update root must be a real existing directory")
    root = root.resolve(strict=True)
    if not re.fullmatch(r"[a-f0-9]{64}", source_sha256):
        raise ValueError("Invalid source SHA-256")
    previous, previous_raw = load_manifest(root / "latest.json", root)
    manifest, _ = load_manifest(root / STAGED_NAME, root)
    for value, code, version, label in ((previous, 11, "0.011", "Live"), (manifest, 12, "0.012", "Staged")):
        if value.get("packageName") != "cn.pocket.assistant" or type(value.get("versionCode")) is not int or \
                value.get("versionCode") != code or value.get("versionName") != version:
            raise ValueError(f"{label} release must be cn.pocket.assistant v{version}/code{code}")
    if type(manifest.get("minSdk")) is not int or manifest.get("minSdk") != 34:
        raise ValueError("This release requires Android 14+ (minSdk 34)")
    if not isinstance(manifest.get("notes"), str) or not manifest["notes"].strip():
        raise ValueError("A reviewed release note is required")
    if not isinstance(manifest.get("apkUrl"), str):
        raise ValueError("Missing APK URL")
    url = urlsplit(manifest["apkUrl"])
    if url.scheme != "https" or url.netloc != "legacy.example.com" or url.query or url.fragment or url.username:
        raise ValueError("APK URL must be the direct fixed HTTPS update host")
    name = PurePosixPath(url.path).name
    if not re.fullmatch(r"pangdu-0\.012-12-[a-f0-9]{12}\.apk", name) or url.path != "/pangdu-updates/apks/" + name:
        raise ValueError("Unexpected immutable APK path")
    apk = regular(root / "apks" / name, root)
    checksum = manifest.get("sha256")
    if not isinstance(checksum, str) or not re.fullmatch(r"[a-f0-9]{64}", checksum) or name[-16:-4] != checksum[:12]:
        raise ValueError("Manifest checksum/name mismatch")
    if type(manifest.get("sizeBytes")) is not int or not 1 <= manifest["sizeBytes"] <= 400 * 1024 * 1024:
        raise ValueError("APK size is outside the client limit")
    if apk.stat().st_size != manifest["sizeBytes"] or digest(apk) != checksum:
        raise ValueError("Uploaded APK size/hash mismatch")
    with zipfile.ZipFile(apk) as archive:
        names = zip_members(archive)
        abis = {n.split("/")[1] for n in names if n.startswith("lib/") and n.endswith(".so") and len(n.split("/")) == 3}
        if abis != {"arm64-v8a"} or not {"AndroidManifest.xml", "classes.dex"}.issubset(names):
            raise ValueError("Published APK must be ARM64 only; do not publish the x86_64 QA APK")
    source = regular(root / "sources" / SOURCE_NAME, root)
    if digest(source) != source_sha256:
        raise ValueError("Uploaded corresponding source ZIP hash mismatch")
    help_page = regular(root / "help/execution.html", root)
    help_hash = digest(help_page)
    with zipfile.ZipFile(source) as archive:
        names = zip_members(archive)
        if REQUIRED_SOURCE - set(names):
            raise ValueError("Corresponding source/build tools or license replacement materials are missing")
        inventory = source_inventory(archive, names)
        gradle = archive.read("android/app/build.gradle.kts").decode("utf-8-sig")
        if re.findall(r"(?m)^\s*versionCode\s*=\s*(\d+)\s*$", gradle) != ["12"] or \
                re.findall(r'(?m)^\s*versionName\s*=\s*"([^"]+)"\s*$', gradle) != ["0.012"]:
            raise ValueError("Source Gradle version must be 0.012/code12")
        pin = json.loads(archive.read("android/app/src/main/assets/licenses/MIKA_CONTROL_SOURCE.json"))
        if pin.get("commit") != MIKA_COMMIT or not str(pin.get("license", "")).startswith("Apache-2.0"):
            raise ValueError("SOURCE.json fixed Mika pin/license mismatch")
        if hashlib.sha256(archive.read("android/app/src/main/assets/licenses/MIKA_CONTROL_LICENSE.txt")).hexdigest() != MIKA_LICENSE_SHA256:
            raise ValueError("The preserved upstream Mika Apache-2.0 license changed")
        if any(names[p].file_size == 0 for p in REQUIRED_SOURCE):
            raise ValueError("Required source/license materials cannot be empty")
        enhanced = json.loads(archive.read(LICENSE_PREFIX + "ENHANCED-SOURCE-MANIFEST.json"))
        license_entries = enhanced.get("files") if isinstance(enhanced, dict) else None
        if not isinstance(license_entries, list) or not license_entries:
            raise ValueError("Missing third-party source/license inventory")
        seen = set()
        for entry in license_entries:
            if not isinstance(entry, dict) or not isinstance(entry.get("file"), str) or not safe_member(entry["file"]) or entry["file"] in seen:
                raise ValueError("Invalid third-party source/license inventory entry")
            seen.add(entry["file"])
            path = LICENSE_PREFIX + entry["file"]
            if path not in names or names[path].file_size != entry.get("bytes"):
                raise ValueError("Third-party source/license size mismatch")
            with archive.open(path) as stream:
                if stream_digest(stream) != entry.get("sha256"):
                    raise ValueError("Third-party source/license checksum mismatch")
        if hashlib.sha256(archive.read(HELP_PATH)).hexdigest() != help_hash:
            raise ValueError("Published help must match this version's bundled help")
    summary = {"validated": True, "published": False, "previousVersionCode": 11, "versionCode": 12,
               "apk": name, "abi": "arm64-v8a", "sizeBytes": apk.stat().st_size, "sha256": checksum,
               "source": source.name, "sourceSha256": source_sha256, "sourceFileCount": inventory["fileCount"],
               "mikaCommit": MIKA_COMMIT, "helpSha256": help_hash}
    return manifest, previous_raw, root / STAGED_NAME, summary


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("/var/www/pangdu-updates"))
    parser.add_argument("--source-sha256", required=True, help="Trusted checksum from the local source packager")
    parser.add_argument("--publish", action="store_true", help="Atomically replace latest.json after validation")
    args = parser.parse_args()
    root = args.root.absolute()
    manifest, previous, staged, summary = validate(root, args.source_sha256.lower())
    root = root.resolve()
    if args.publish:
        current = root / "latest.json"
        if load_manifest(current, root)[1] != previous:
            raise ValueError("Live manifest changed during validation")
        if load_manifest(staged, root)[0] != manifest:
            raise ValueError("Staged manifest changed during validation")
        backup = root / BACKUP_NAME
        with backup.open("xb") as output:
            output.write(previous)
            output.flush()
            os.fsync(output.fileno())
        os.chmod(staged, 0o644)
        os.replace(staged, current)
        if os.name == "posix":
            fd = os.open(root, os.O_RDONLY)
            try:
                os.fsync(fd)
            finally:
                os.close(fd)
        summary["published"] = True
    print(json.dumps(summary))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, OSError, zipfile.BadZipFile, KeyError, TypeError, AttributeError) as error:
        print(f"Release refused: {error}", file=sys.stderr)
        raise SystemExit(1)
