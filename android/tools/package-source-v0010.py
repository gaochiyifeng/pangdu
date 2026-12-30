"""Build a source-only delivery ZIP. No build, signing, deployment or credential access.

Uses an explicit source allowlist, retains the Mika pin, license and LGPL source materials,
and refuses symlinks/reparse points and known private files. Run --dry-run first.
Python 3.10+, standard library only; usable on Windows, Linux and macOS.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import stat
import sys
import tempfile
import zipfile
from pathlib import Path

MIKA_COMMIT = "5d3c7f9c0ce521812632674776b780a1b4bbf58a"
SOURCE_DIRS = (
    "app/src", "mika-control-core/src", "mika-control-android/src", "gradle",
    "background-helper/src", "background-helper/tests", "deploy/updates",
)
SOURCE_FILES = (
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat",
    "build-debug.ps1", "build-compact.ps1", ".gitignore",
    "app/build.gradle.kts", "app/proguard-rules.pro", "app/test-proguard-rules.pro", "app/release-smoke-abi.pro",
    "mika-control-core/build.gradle.kts",
    "mika-control-android/build.gradle.kts", "mika-control-android/consumer-rules.pro",
    "background-helper/LICENSE", "background-helper/NOTICE",
    "tools/build-background-helper.ps1", "tools/activate-background-helper.ps1",
    "tools/probe-background-helper.ps1", "tools/run-emulator-tests.ps1", "tools/prepare-ir-bundle.py",
    "tools/prepare-update-release.ps1", "tools/package-source-v0010.py",
    "tools/publish-v0012-manifest.py", "tools/test-v0012-release-tools.py", "tools/apk-size-report.py",
)
REQUIRED = (
    "app/src/main/AndroidManifest.xml", "app/build.gradle.kts", "app/release-smoke-abi.pro", "build.gradle.kts", "settings.gradle.kts",
    "gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties",
    "mika-control-core/build.gradle.kts", "mika-control-android/build.gradle.kts",
    "mika-control-android/src/main/AndroidManifest.xml", "app/src/main/assets/licenses/MIKA_CONTROL_SOURCE.json",
    "app/src/main/assets/licenses/MIKA_CONTROL_LICENSE.txt", "app/src/main/assets/licenses/MIKA_CONTROL_NOTICE.txt",
    "app/src/main/assets/licenses/SPAKE2-RELINK.md", "app/src/main/assets/licenses/SPAKE2-LGPL-3.0.txt",
    "app/src/main/assets/licenses/GPL-3.0.txt", "app/src/main/assets/licenses/ENHANCED-SOURCE-MANIFEST.json",
    "app/src/main/assets/licenses/sources/spake2-java-2.2.1-7615ddd.zip",
    "app/src/main/assets/licenses/sources/spake2-c-0d15933.zip",
)
EXCLUDED_DIRS = {".git", ".gradle", ".kotlin", ".idea", ".ssh", "build", "node_modules", "__pycache__",
                 "sdk", "sdk-extract", "gradle-cache", "avd", "cache", "caches", "artifacts", "user-data", "userdata"}
EXCLUDED_FILES = {"local.properties", "key.properties", "keystore.properties", "secrets.properties",
                  "credentials.json", "credentials.xml", "id_rsa", "id_ed25519", "id_dsa", ".ds_store", "thumbs.db"}
EXCLUDED_SUFFIXES = {".log", ".apk", ".aab", ".hprof", ".tmp", ".bak", ".jks", ".keystore", ".pem", ".key", ".p12", ".pfx", ".db", ".sqlite", ".sqlite3"}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def is_link(path: Path) -> bool:
    info = path.lstat()
    return path.is_symlink() or bool(getattr(info, "st_file_attributes", 0) & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0))


def excluded(relative: Path) -> bool:
    parts = [part.lower() for part in relative.parts]
    return (any(part in EXCLUDED_DIRS or part.startswith(".release-") for part in parts)
            or relative.name.lower() in EXCLUDED_FILES
            or (relative.name.lower().startswith(".env") and relative.name.lower() not in {".env.example", ".env.sample", ".env.template"})
            or relative.suffix.lower() in EXCLUDED_SUFFIXES)


def collect(root: Path) -> list[Path]:
    selected: set[Path] = set()
    for directory in SOURCE_DIRS:
        base = root / directory
        if not base.is_dir():
            raise ValueError(f"Required source directory missing: {directory}")
        if is_link(base):
            raise ValueError(f"Source directory is a link/reparse point: {directory}")
        for folder, dirs, files in os.walk(base, followlinks=False):
            folder = Path(folder)
            dirs[:] = sorted(d for d in dirs if not excluded((folder / d).relative_to(root)))
            for name in dirs:
                if is_link(folder / name):
                    raise ValueError(f"Source directory is a link/reparse point: {(folder / name).relative_to(root)}")
            for name in sorted(files):
                path = folder / name
                if not excluded(path.relative_to(root)):
                    selected.add(path)
    selected.update(root / name for name in SOURCE_FILES if (root / name).is_file())
    for path in selected:
        if is_link(path):
            raise ValueError(f"Source file is a link/reparse point: {path.relative_to(root)}")
        if not path.resolve().is_relative_to(root):
            raise ValueError("Source file escaped the project root")
        if path.stat().st_size < 2 * 1024 * 1024:
            # Never print the matched data. Fixed vendor test vectors are public source, not host secrets.
            if path.suffix.lower() in {".properties", ".json", ".toml", ".yaml", ".yml", ".txt", ".md"}:
                data = path.read_bytes()
                if re.search(rb"(?m)^-----BEGIN (?:OPENSSH |RSA |EC |DSA |ENCRYPTED )?PRIVATE KEY-----", data):
                    raise ValueError(f"Private key material found in selected source: {path.relative_to(root)}")
    names = {p.relative_to(root).as_posix() for p in selected}
    missing = sorted(set(REQUIRED) - names)
    if missing:
        raise ValueError("Missing delivery materials: " + ", ".join(missing))
    source = json.loads((root / "app/src/main/assets/licenses/MIKA_CONTROL_SOURCE.json").read_text(encoding="utf-8-sig"))
    if source.get("commit") != MIKA_COMMIT:
        raise ValueError("Mika pin changed; update and review this release's packaging policy")
    return sorted(selected, key=lambda p: p.relative_to(root).as_posix())


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project-root", type=Path, default=Path(__file__).resolve().parent.parent)
    parser.add_argument("--version", default="0.010")
    parser.add_argument("--output", type=Path, help="New output ZIP; no existing file is overwritten")
    parser.add_argument("--inventory", type=Path, help="Optional new JSON inventory with per-file sizes and SHA-256")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()
    root = args.project_root.resolve(strict=True)
    if not re.fullmatch(r"[0-9]+(?:\.[0-9]+)+", args.version):
        parser.error("Invalid version")
    if not args.dry_run and args.output is None:
        parser.error("--output is required unless --dry-run")
    for destination in (args.output, args.inventory):
        if destination is not None and destination.exists():
            raise ValueError(f"Output already exists: {destination.name}")
    if args.output is not None and Path(str(args.output) + ".sha256").exists():
        raise ValueError("Source ZIP checksum file already exists")
    files = collect(root)
    entries = [{"path": "android/" + p.relative_to(root).as_posix(), "sizeBytes": p.stat().st_size,
                "sha256": sha256(p)} for p in files]
    inventory = {"format": 1, "versionName": args.version, "mikaCommit": MIKA_COMMIT,
                 "mikaLicense": "Apache-2.0", "fileCount": len(entries),
                 "sourceBytes": sum(x["sizeBytes"] for x in entries), "files": entries,
                 "excluded": ["SDK/cache/build outputs", "local.properties and keys", "runtime user data",
                              "research checkouts and .git", "old delivery reports/APKs"]}
    encoded = (json.dumps(inventory, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    if args.inventory is not None:
        args.inventory.parent.mkdir(parents=True, exist_ok=True)
        with args.inventory.open("xb") as output:
            output.write(encoded)
    summary = {k: inventory[k] for k in ("versionName", "mikaCommit", "fileCount", "sourceBytes")}
    if args.dry_run:
        summary["dryRun"] = True
        print(json.dumps(summary))
        return 0
    destination = args.output.absolute()
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(prefix=".pangdu-source-", suffix=".zip.tmp", dir=destination.parent, delete=False) as temp:
        staging = Path(temp.name)
    try:
        with zipfile.ZipFile(staging, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6, allowZip64=True) as archive:
            for path, entry in zip(files, entries):
                data = path.read_bytes()
                if len(data) != entry["sizeBytes"] or hashlib.sha256(data).hexdigest() != entry["sha256"]:
                    raise ValueError(f"Source changed during packaging: {entry['path']}; retry after edits finish")
                info = zipfile.ZipInfo(entry["path"], date_time=(2026, 11, 7, 0, 0, 0))
                info.compress_type = zipfile.ZIP_DEFLATED
                info.external_attr = (0o100755 if path.name in {"gradlew"} or path.suffix == ".sh" else 0o100644) << 16
                archive.writestr(info, data)
            info = zipfile.ZipInfo("SOURCE-PACKAGE-MANIFEST.json", date_time=(2026, 11, 7, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o100644 << 16
            archive.writestr(info, encoded)
        with zipfile.ZipFile(staging) as archive:
            if archive.testzip() is not None:
                raise ValueError("ZIP integrity check failed")
        # Exclusive destination creation also prevents a concurrent packager overwriting a release.
        with destination.open("xb") as output, staging.open("rb") as source:
            for block in iter(lambda: source.read(1024 * 1024), b""):
                output.write(block)
        digest = sha256(destination)
        with Path(str(destination) + ".sha256").open("x", encoding="utf-8", newline="\n") as output:
            output.write(f"{digest}  {destination.name}\n")
        summary.update(zip=str(destination), sizeBytes=destination.stat().st_size, sha256=digest, published=False)
        print(json.dumps(summary))
        return 0
    finally:
        staging.unlink(missing_ok=True)


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (ValueError, OSError, zipfile.BadZipFile) as error:
        print(f"Source package refused: {error}", file=sys.stderr)
        raise SystemExit(1)
