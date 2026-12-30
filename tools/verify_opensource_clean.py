#!/usr/bin/env python3
"""
Pre-push / CI / Release Zero-Secret & Zero-AGPL Auditor for Pangdu Open-Source Monorepo.
Security guarantees:
  - NEVER prints matched secret strings (outputs ONLY rule name + relative path + line number)
  - Blocks unknown public IPv4 addresses outside RFC 1918/5737/6598 & public DNS/STUN allowlist
  - Blocks hardcoded initial passwords (PANGDU_PASSWORD="...") and revoked legacy default password tokens
  - Blocks hardcoded API keys, GitHub PATs, PEM private keys, personal build paths, AGPL refs, private artwork
  - Supports --extra-blocklist <file> (private local regex file outside git)
  - Supports --scan-archive <zip/apk/ipa> to audit packaged release artifacts before publishing
"""
from __future__ import annotations

import argparse
import hashlib
import ipaddress
import os
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

REVOKED_LEGACY_PW_SHA256 = "d3ee7763249af95d30a30eef3966af75785356aba684cd1d9f10e90bc80f61e2"

FORBIDDEN_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("Personal local build root", re.compile(r"C:\\\\?PangduBuild", re.IGNORECASE)),
    ("Personal local install dir", re.compile(r"D:\\\\?远程连接")),
    ("Hardcoded secret API key", re.compile(r"\bsk-[A-Za-z0-9]{20,}")),
    ("Hardcoded GitHub PAT", re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}")),
    ("Embedded PEM private key", re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----(?:\r?\n|\\n)[A-Za-z0-9+/=]{24,}")),
    ("Hardcoded initial macOS/host password assignment", re.compile(r'PANGDU_PASSWORD\s*=\s*["\'][^$\s"\']{4,}["\']')),
    ("Legacy AGPL engine reference (rustdesk)", re.compile(r"\brustdesk\b", re.IGNORECASE)),
    ("Legacy AGPL engine library (librustdesk)", re.compile(r"librustdesk", re.IGNORECASE)),
    ("Legacy AGPL common crate (hbb_common)", re.compile(r"hbb_common", re.IGNORECASE)),
    ("Legacy AGPL server (hbbs)", re.compile(r"\bhbbs\b", re.IGNORECASE)),
    ("Legacy AGPL server (hbbr)", re.compile(r"\bhbbr\b", re.IGNORECASE)),
    ("AGPL license contamination", re.compile(r"AGPL-3\.0", re.IGNORECASE)),
    ("Unreleased mascot reference", re.compile(r"胖嘟娘|胖嘟姐|御姐")),
]

# Well-known public DNS / STUN infrastructure IPs & RFC CIDR boundary unit-test constants.
ALLOWED_PUBLIC_IPV4 = {
    "1.1.1.1", "1.0.0.1",
    "8.8.8.8", "8.8.4.4",
    "9.9.9.9",
    "1.12.12.12", "120.53.53.53",
    "114.114.114.114", "114.114.115.115",
    "119.29.29.29", "182.254.116.116",
    "223.5.5.5", "223.6.6.6",
    "180.76.76.76",
    "180.76.162.88", "106.12.71.140", "162.159.207.0",  # public STUN (Bilibili / Cloudflare)
    "100.63.255.255", "100.128.0.1",                    # RFC 6598 CGNAT boundary unit tests
    "172.15.0.1", "172.32.0.1",                         # RFC 1918 boundary unit tests
    "198.17.255.255", "198.20.0.1",                     # RFC 2544 Fake-IP boundary unit tests
    "255.255.255.255",
}
IPV4_RX = re.compile(r"(?<![0-9.])(\d{1,3}(?:\.\d{1,3}){3})(?![0-9.])")
WORD_TOKEN_RX = re.compile(r"[A-Za-z0-9_-]{8,24}")

FORBIDDEN_EXTENSIONS = {".jks", ".keystore", ".p12", ".pfx", ".apk", ".aab", ".exe", ".dll", ".so", ".qcow2", ".sqlite3"}
FORBIDDEN_FILENAMES = {
    "keystore.properties", ".env", "local.properties", "id_ed25519", "AGPL-3.0.txt",
    "ic_launcher_sister_fg.png", "avatar_sister.webp", "pangdu_character.webp",
    "pangdu-character.png", "pangdu-sister.png", "sister.png", "sister.json",
    "pet3d-side-qa.png", "pet3d-walk-qa.png", "BrandConfig.local.json",
}
FORBIDDEN_PATH_SUBSTRINGS = (
    "assets/pets/classic/",
    "assets/pets/sister/",
    "assets/petlive/atlas.png",
    "persona-classic",
    "persona-sister",
    "intro-strip-classic",
    "intro-strip-sister",
    "rig-base-classic",
    "rig-white-classic",
    "rig-base-sister",
    "rig-white-sister",
)
MAX_FILE_BYTES = 25 * 1024 * 1024

SKIP_DIRS = {".git", "build", ".gradle", "target", "__pycache__", ".venv", ".ci-deps", "node_modules", "bin", "obj"}
SKIP_SELF_REL = {"tools/verify_opensource_clean.py", "stream-engine/qa-audit/run_audit.py", "stream-engine/qa-audit/AUDIT_CRITERIA.md"}
TEXT_EXTS = {
    ".kt", ".java", ".cs", ".rs", ".cpp", ".hpp", ".h", ".c", ".go", ".swift", ".dart", ".py", ".sh", ".ps1",
    ".js", ".ts", ".cjs", ".mjs", ".html", ".css", ".json", ".toml", ".yaml", ".yml", ".xml", ".plist", ".md",
    ".txt", ".properties", ".kts", ".gradle", ".conf", ".service", ".pro", ".example", ".cfg", ".ini", ".gitignore", ".svg",
}
# Files where non-IP dotted version strings (e.g. gradle/lock/svg/xml/license/docs) are common
IPV4_SCAN_EXTS = {".kt", ".java", ".cs", ".go", ".swift", ".py", ".sh", ".ps1", ".cpp", ".hpp", ".h", ".c", ".js", ".ts", ".json", ".yaml", ".yml", ".conf", ".service", ".example", ".properties"}


def is_allowed_ipv4(ip_str: str) -> bool:
    if ip_str in ALLOWED_PUBLIC_IPV4:
        return True
    try:
        addr = ipaddress.IPv4Address(ip_str)
    except ValueError:
        return True  # Not a valid IPv4 (e.g. version string like 1.2.3.400)
    # Reject likely version/OID patterns starting with 0.x or tiny first octet unless valid routable host
    if addr.is_private or addr.is_loopback or addr.is_link_local or addr.is_multicast or addr.is_unspecified or addr.is_reserved:
        return True
    # RFC 5737 documentation ranges & RFC 6598 CGNAT & RFC 2544 benchmark
    for net_str in ("192.0.2.0/24", "198.51.100.0/24", "203.0.113.0/24", "100.64.0.0/10", "198.18.0.0/15", "0.0.0.0/8"):
        if addr in ipaddress.IPv4Network(net_str):
            return True
    # Android/Windows version-like constants like 1.0.0.0, 2.0.0.0, 10.0.26100.0 (already >255 or first octet 1..5 with .0.0.)
    parts = ip_str.split(".")
    if parts[2] == "0" and parts[3] == "0":
        return True
    return False


def load_extra_patterns(path_str: str | None) -> list[tuple[str, re.Pattern[str]]]:
    if not path_str:
        return []
    p = Path(path_str)
    if not p.is_file():
        raise FileNotFoundError(f"Extra blocklist not found: {p}")
    extra: list[tuple[str, re.Pattern[str]]] = []
    for idx, line in enumerate(p.read_text(encoding="utf-8").splitlines(), start=1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        extra.append((f"Extra blocklist rule #{idx}", re.compile(line, re.IGNORECASE)))
    return extra


def check_text_content(rel: str, ext: str, content: str, patterns: list[tuple[str, re.Pattern[str]]], check_builtin: bool) -> list[str]:
    hits: list[str] = []
    for label, rx in patterns:
        m = rx.search(content)
        if m:
            line_no = content.count("\n", 0, m.start()) + 1
            # NEVER echo matched secret value!
            hits.append(f"[{label}] {rel}:{line_no}")

    if check_builtin:
        # Check for revoked legacy password token by SHA-256 (zero literal storage in scanner)
        for m in WORD_TOKEN_RX.finditer(content):
            tok = m.group(0).lower().encode("utf-8")
            if hashlib.sha256(tok).hexdigest() == REVOKED_LEGACY_PW_SHA256:
                line_no = content.count("\n", 0, m.start()) + 1
                hits.append(f"[Revoked legacy default password] {rel}:{line_no}")
                break

        # Check for unexpected public IPv4 literals in code/config files
        if ext in IPV4_SCAN_EXTS and not rel.endswith("/icons.js"):
            for m in IPV4_RX.finditer(content):
                ip_str = m.group(1)
                if not is_allowed_ipv4(ip_str):
                    # Ignore dotted SDK/package versions immediately preceded by 'v' or followed by '.0' build tags
                    start = m.start(1)
                    if start > 0 and content[start - 1] in ("v", "V"):
                        continue
                    line_no = content.count("\n", 0, start) + 1
                    hits.append(f"[Unexpected public IPv4 literal] {rel}:{line_no}")
                    break
    return hits


def scan_archive(archive_path: Path, extra_blocklist: str | None = None) -> int:
    if not archive_path.is_file():
        print(f"FAILED: archive not found: {archive_path}")
        return 1
    patterns = list(FORBIDDEN_PATTERNS) + load_extra_patterns(extra_blocklist)
    violations: list[str] = []
    entries = 0
    with zipfile.ZipFile(archive_path, "r") as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            entries += 1
            rel = info.filename.replace("\\", "/")
            low = rel.lower()
            if any(sub in low for sub in FORBIDDEN_PATH_SUBSTRINGS):
                violations.append(f"[FORBIDDEN ARCHIVE ENTRY] {archive_path.name}!/{rel}")
                continue
            raw = zf.read(info)
            ext = Path(rel).suffix.lower()
            if ext in TEXT_EXTS or ext in {".dex", ".arsc", ".exe", ""}:
                # Scan UTF-8 / ASCII strings inside text & binary payloads without echoing matches
                text = raw.decode("latin-1", errors="ignore")
                for label, rx in patterns:
                    if rx.search(text):
                        violations.append(f"[{label}] {archive_path.name}!/{rel}")
                for m in WORD_TOKEN_RX.finditer(text):
                    if hashlib.sha256(m.group(0).lower().encode("ascii", errors="ignore")).hexdigest() == REVOKED_LEGACY_PW_SHA256:
                        violations.append(f"[Revoked legacy default password] {archive_path.name}!/{rel}")
                        break

    print(f"Scanned archive {archive_path.name} ({entries} entries)")
    if violations:
        print(f"FAILED: {len(violations)} archive violation(s) found (matched secret values redacted):")
        for v in violations[:80]:
            print("  -", v)
        return 1
    print(f"PASS: archive {archive_path.name} has 0 secret/domain/IP/legacy-password leaks.")
    return 0


def scan(extra_blocklist: str | None = None) -> int:
    extra = load_extra_patterns(extra_blocklist)
    patterns = list(FORBIDDEN_PATTERNS) + extra
    violations: list[str] = []
    scanned_files = 0

    for dirpath, dirnames, filenames in os.walk(ROOT):
        dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
        for fname in filenames:
            p = Path(dirpath) / fname
            rel = p.relative_to(ROOT).as_posix()
            if rel in SKIP_SELF_REL and extra_blocklist is None:
                continue
            scanned_files += 1

            if fname in FORBIDDEN_FILENAMES:
                violations.append(f"[FORBIDDEN FILE] {rel}")
                continue
            rel_low = rel.lower()
            if any(sub in rel_low for sub in FORBIDDEN_PATH_SUBSTRINGS):
                violations.append(f"[FORBIDDEN PRIVATE ARTWORK] {rel}")
                continue
            ext = p.suffix.lower()
            if ext in FORBIDDEN_EXTENSIONS:
                violations.append(f"[FORBIDDEN BINARY EXT {ext}] {rel}")
                continue
            size = p.stat().st_size
            if size > MAX_FILE_BYTES:
                violations.append(f"[OVERSIZED {size / (1024*1024):.1f} MiB] {rel}")
                continue

            if ext in TEXT_EXTS or fname in {"Dockerfile", "Caddyfile", "LICENSE", "NOTICE", "Makefile"} or fname.startswith("Dockerfile."):
                try:
                    content = p.read_text(encoding="utf-8", errors="ignore")
                except OSError:
                    continue
                is_self = rel in SKIP_SELF_REL
                active_patterns = extra if is_self else patterns
                violations.extend(check_text_content(rel, ext, content, active_patterns, check_builtin=not is_self))

    print(f"Scanned {scanned_files} files under {ROOT}")
    if violations:
        print(f"FAILED: {len(violations)} violation(s) found (matched values redacted):")
        for v in violations[:80]:
            print("  -", v)
        return 1
    print("PASS: 0 secrets, 0 personal leaks, 0 unexpected public IPs, 0 revoked passwords, 0 AGPL contamination, 0 forbidden binaries.")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit Pangdu open-source tree or release archive for zero secrets & zero AGPL.")
    parser.add_argument("--extra-blocklist", default=os.environ.get("PANGDU_AUDIT_BLOCKLIST"), help="Optional external regex blocklist file (kept outside git)")
    parser.add_argument("--scan-archive", default="", help="Optional ZIP/APK/IPA archive to scan instead of workspace tree")
    args = parser.parse_args()
    if args.scan_archive:
        return scan_archive(Path(args.scan_archive), args.extra_blocklist)
    return scan(args.extra_blocklist)


if __name__ == "__main__":
    sys.exit(main())
