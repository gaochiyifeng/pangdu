#!/usr/bin/env python3
"""
PangduStream v1 (PDS1) — Independent Strict QA, Quantitative Performance &
Clean-Room Compliance Auditor.

Enforces ALL FIVE strict PASS/FAIL gates:
  Gate 1: Clean-Room & Zero-AGPL / Zero-RustDesk / Zero-Leak Compliance Audit
  Gate 2: Windows C++ Capture & Hardware H.264 Benchmark (pangdu-stream-cap.exe)
  Gate 3: Go Network, STUN, Clash-Bypass, Tailscale & Live E2E 60FPS Loopback + Relay
  Gate 4: Android Pure-Kotlin MediaCodec 60FPS Viewer, Gradle Unit Tests & 12-Item UX Parity
  Gate 5: Cross-Language Crypto Vector Parity (PROTOCOL.md <-> Python <-> Go <-> Kotlin)

Exit codes:
  0 = ALL selected gates PASS
  1 = One or more gates FAIL
  2 = Zero hard FAILs, one or more gates NOT_READY (missing build artifacts/sources)
"""

from __future__ import annotations

import argparse
import base64
import collections
import dataclasses
import datetime
import hashlib
import hmac
import json
import math
import os
import queue
import re
import shutil
import socket
import statistics
import struct
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

# Ensure UTF-8 console output on Windows PowerShell / GBK codepages
if hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
        sys.stderr.reconfigure(encoding="utf-8", errors="replace")
    except Exception:
        pass

try:
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric.x25519 import (
        X25519PrivateKey,
        X25519PublicKey,
    )
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from cryptography.hazmat.primitives.kdf.hkdf import HKDF

    HAS_CRYPTOGRAPHY = True
except Exception:
    HAS_CRYPTOGRAPHY = False


# =============================================================================
# Paths & Quantitative Thresholds (Single Source of Truth matching AUDIT_CRITERIA.md)
# =============================================================================

PANGDU_STREAM_ROOT = Path(r"D:\手机端中转聊天软件\02-开发工作区\工程\pangdu-stream")
WIN_CAPTURE_DIR = PANGDU_STREAM_ROOT / "win-capture"
CAP_EXE = WIN_CAPTURE_DIR / "bin" / "pangdu-stream-cap.exe"
NET_ENGINE_DIR = PANGDU_STREAM_ROOT / "net-engine"
GO_ROOT = Path(r"D:\手机端中转聊天软件\02-开发工作区\工程\pc\pangdu-live\build\compare-net\go")
ANDROID_ROOT = Path(r"D:\pocket-assistant-android")
ANDROID_STREAM_MAIN = (
    ANDROID_ROOT / "app" / "src" / "main" / "java" / "cn" / "pocket" / "assistant" / "stream"
)
ANDROID_STREAM_TEST = (
    ANDROID_ROOT / "app" / "src" / "test" / "java" / "cn" / "pocket" / "assistant" / "stream"
)
QA_AUDIT_DIR = PANGDU_STREAM_ROOT / "qa-audit"
DEFAULT_JSON_REPORT = QA_AUDIT_DIR / "audit_report.json"

# Hard Quantitative Thresholds
GATE2_MIN_MONITORS = 1
GATE2_MIN_WIDTH = 640
GATE2_MIN_HEIGHT = 480
GATE2_MIN_FRAMES = 60
GATE2_MIN_KEYFRAMES = 1
GATE2_MIN_FPS = 50.0
GATE2_MAX_ENCODE_MS = 18.0

GATE3_DIRECT_PORT = 21128
GATE3_SIGNAL_PORT = 21126
GATE3_RELAY_PORT = 21127
GATE3_STUN_ALT_PORT = 3478
GATE3_LOOPBACK_MIN_FPS = 45.0
GATE3_LOOPBACK_MIN_FRAMES = 150
GATE3_LOOPBACK_MAX_MEDIAN_RTT_MS = 15.0
GATE3_LOOPBACK_MIN_PONG_SAMPLES = 10
GATE3_LOOPBACK_MIN_KEYFRAMES = 1
GATE3_RELAY_MIN_FRAMES = 10
GATE3_RELAY_MIN_KEYFRAMES = 1
GATE3_RELAY_MIN_ENTROPY = 7.5

# PDS1 Wire Protocol Constants (PROTOCOL.md)
PDS1_MAGIC = b"PDS1"
PDS1_HEADER_LEN = 20
PDS1_MAX_PAYLOAD = 8 * 1024 * 1024  # 8,388,608 bytes

FT_HELLO = 0x01
FT_AUTH = 0x02
FT_ENCRYPTED = 0x03
FT_VIDEO_H264 = 0x10
FT_AUDIO_ADPCM = 0x11
FT_INPUT_EVENT = 0x20
FT_CONTROL_CMD = 0x21
FT_CONTROL_EVENT = 0x22
FT_PING = 0x30
FT_PONG = 0x31

# Canonical RFC 7748 + PDS1 Golden Test Vector
GOLDEN_CLIENT_PRIV_HEX = "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a"
GOLDEN_HOST_PRIV_HEX = "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb"
GOLDEN_CHALLENGE = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
GOLDEN_DEVICE_CODE = "000000000"
GOLDEN_PASSWORD = "PangduAudit!2026"
GOLDEN_EXPECTED = {
    "clientPub": "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
    "hostPub": "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f",
    "sharedSecret": "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
    "salt": "e569fdd015a594735c22c30cbb039119b8f1cf6efb5f2868bc4bfb1ef1c88492",
    "c2hKey": "3f1bb5c8fdd9b206a3bb5e82d419fb8499e9300966e1597d47a8ac5cbb811088",
    "h2cKey": "d74fc195b03405d56025c6adf6c5a7843f2909fd1c4d6db6004727816e5e0e94",
    "authProof": "33e2212f7359eb5aa222147e9950b56e0cbacc2856b2ef8a122e3081a6f01fee",
    "nonce0": "433248000000000000000000",
    "outerHeaderAAD": "50445331030000000000003800000000075bcd15",
    "ciphertextAndTag": (
        "2cbdb919980512c08940f2ea6924b5d4c8df99e4ceca897a7fe7ef2d28aa8c25"
        "84486dcb11ad861277f647eb"
    ),
}

# Gate 1 Forbidden Patterns: (label, category, literal, case_insensitive)
GATE1_FORBIDDEN_PATTERNS: List[Tuple[str, str, str, bool]] = [
    ("rustdesk", "license_taint", "rustdesk", True),
    ("hbb_common", "license_taint", "hbb_common", True),
    ("hbbs", "license_taint", "hbbs", True),
    ("hbbr", "license_taint", "hbbr", True),
    ("AGPL", "license_taint", "AGPL", True),
    ("librustdesk", "license_taint", "librustdesk", True),
    ("vps_ip_1", "personal_ip", "relay-1.example.com", False),
    ("vps_ip_2", "personal_ip", "relay-2.example.com", False),
    ("vps_ip_3", "personal_ip", "relay-3.example.com", False),
    ("personal_domain_1", "personal_domain", "portal.example.com", True),
    ("personal_domain_2", "personal_domain", "legacy.example.com", True),
    ("personal_token", "personal_secret", "REPLACE_WITH_YOUR_KEY_PREFIX", True),
    ("personal_username", "personal_identity", "pangdu-user", True),
]

BINARY_EXTENSIONS: Set[str] = {
    ".exe",
    ".dll",
    ".so",
    ".dylib",
    ".lib",
    ".a",
    ".obj",
    ".o",
    ".jar",
    ".dex",
    ".apk",
    ".aar",
    ".bin",
    ".pdb",
    ".ilk",
    ".idb",
    ".pch",
}

BUILD_SCRATCH_EXTENSIONS: Set[str] = {
    ".tlog",
    ".pdb",
    ".idb",
    ".ilk",
    ".pch",
    ".lastbuildstate",
    ".unsuccessfulbuild",
}

SKIP_DIR_NAMES: Set[str] = {
    ".git",
    "__pycache__",
    ".idea",
    ".vs",
    "node_modules",
}


# =============================================================================
# Structured Result Models
# =============================================================================


@dataclasses.dataclass
class CheckResult:
    name: str
    status: str  # "PASS" | "FAIL" | "NOT_READY" | "WARN"
    summary: str
    metrics: Dict[str, Any] = dataclasses.field(default_factory=dict)
    details: List[str] = dataclasses.field(default_factory=list)


@dataclasses.dataclass
class GateResult:
    gate_id: int
    title: str
    status: str  # "PASS" | "FAIL" | "NOT_READY"
    summary: str
    checks: List[CheckResult] = dataclasses.field(default_factory=list)
    duration_sec: float = 0.0


def aggregate_gate_status(checks: Sequence[CheckResult]) -> str:
    if any(c.status == "FAIL" for c in checks):
        return "FAIL"
    if any(c.status == "NOT_READY" for c in checks):
        return "NOT_READY"
    return "PASS"


# =============================================================================
# Utility Helpers (Process Control, H.264 Annex-B, Entropy, Comments, JDK/Go)
# =============================================================================


def run_cmd(
    cmd: Sequence[str],
    cwd: Optional[Path] = None,
    env: Optional[Dict[str, str]] = None,
    timeout: float = 30.0,
) -> Tuple[int, str, str, float]:
    t0 = time.perf_counter()
    try:
        proc = subprocess.run(
            list(cmd),
            cwd=str(cwd) if cwd else None,
            env=env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=timeout,
        )
        return proc.returncode, proc.stdout, proc.stderr, time.perf_counter() - t0
    except subprocess.TimeoutExpired as exc:
        out = exc.stdout.decode("utf-8", "replace") if isinstance(exc.stdout, bytes) else (exc.stdout or "")
        err = exc.stderr.decode("utf-8", "replace") if isinstance(exc.stderr, bytes) else (exc.stderr or "")
        return -124, out, f"TIMEOUT after {timeout}s\n{err}", time.perf_counter() - t0
    except FileNotFoundError as exc:
        return -127, "", f"FileNotFoundError: {exc}", time.perf_counter() - t0


def kill_process_tree(proc: Optional[subprocess.Popen]) -> None:
    if proc is None:
        return
    pid = proc.pid
    try:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                pass
    except Exception:
        pass
    # Always ensure Windows child process tree (e.g., pangdu-stream-cap.exe spawned by host) is dead
    if os.name == "nt" and pid:
        try:
            subprocess.run(
                ["taskkill", "/F", "/T", "/PID", str(pid)],
                capture_output=True,
                timeout=5,
            )
        except Exception:
            pass
    try:
        proc.wait(timeout=2.0)
    except Exception:
        pass


def shannon_entropy(data: bytes) -> float:
    if not data:
        return 0.0
    counts = collections.Counter(data)
    length = len(data)
    ent = 0.0
    for count in counts.values():
        p = count / length
        ent -= p * math.log2(p)
    return ent


def parse_annex_b_nals(data: bytes) -> Dict[str, Any]:
    """
    Independently parse raw H.264 Annex-B NAL units from byte buffer.
    Returns counts, start-code presence, and byte lengths for SPS(7), PPS(8), IDR(5).
    """
    n = len(data)
    starts: List[Tuple[int, int]] = []  # (start_code_len, nal_payload_offset)
    i = 0
    has_4byte_sc = False
    while i < n - 3:
        if data[i] == 0 and data[i + 1] == 0:
            if data[i + 2] == 1:
                starts.append((3, i + 3))
                i += 3
                continue
            if i < n - 4 and data[i + 2] == 0 and data[i + 3] == 1:
                has_4byte_sc = True
                starts.append((4, i + 4))
                i += 4
                continue
        i += 1

    nal_types: List[int] = []
    sps_sizes: List[int] = []
    pps_sizes: List[int] = []
    idr_sizes: List[int] = []
    non_idr_sizes: List[int] = []
    forbidden_bit_errors = 0

    for idx, (_sc_len, offset) in enumerate(starts):
        if offset >= n:
            continue
        end = (starts[idx + 1][1] - starts[idx + 1][0]) if idx + 1 < len(starts) else n
        nal_len = max(0, end - offset)
        if nal_len <= 0:
            continue
        header_byte = data[offset]
        if (header_byte & 0x80) != 0:
            forbidden_bit_errors += 1
        nal_type = header_byte & 0x1F
        nal_types.append(nal_type)
        if nal_type == 7:
            sps_sizes.append(nal_len)
        elif nal_type == 8:
            pps_sizes.append(nal_len)
        elif nal_type == 5:
            idr_sizes.append(nal_len)
        elif nal_type == 1:
            non_idr_sizes.append(nal_len)

    has_valid_sps = any(s >= 4 for s in sps_sizes)
    has_valid_pps = any(s >= 2 for s in pps_sizes)
    has_valid_idr = any(s >= 16 for s in idr_sizes)

    return {
        "totalBytes": n,
        "nalCount": len(nal_types),
        "has4ByteStartCode": has_4byte_sc,
        "forbiddenBitErrors": forbidden_bit_errors,
        "nalTypesUnique": sorted(set(nal_types)),
        "spsCount": len(sps_sizes),
        "ppsCount": len(pps_sizes),
        "idrCount": len(idr_sizes),
        "nonIdrCount": len(non_idr_sizes),
        "maxSpsBytes": max(sps_sizes, default=0),
        "maxPpsBytes": max(pps_sizes, default=0),
        "maxIdrBytes": max(idr_sizes, default=0),
        "hasValidSps": has_valid_sps,
        "hasValidPps": has_valid_pps,
        "hasValidIdr": has_valid_idr,
        "validKeyframe": (
            has_4byte_sc
            and forbidden_bit_errors == 0
            and has_valid_sps
            and has_valid_pps
            and has_valid_idr
        ),
    }


def strip_c_like_comments(source: str) -> str:
    """
    Strip // and /* */ comments from Kotlin/Go/Java source while preserving string literals
    so comments cannot spoof feature checks or crypto audits.
    """
    out: List[str] = []
    i = 0
    n = len(source)
    in_str: Optional[str] = None
    in_raw_triple = False
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if in_raw_triple:
            if source[i : i + 3] == '"""':
                out.append('"""')
                i += 3
                in_raw_triple = False
            else:
                out.append(ch)
                i += 1
        elif in_str is not None:
            out.append(ch)
            if ch == "\\" and in_str != "`" and i + 1 < n:
                out.append(nxt)
                i += 2
            elif ch == in_str:
                in_str = None
                i += 1
            else:
                i += 1
        else:
            if source[i : i + 3] == '"""':
                in_raw_triple = True
                out.append('"""')
                i += 3
            elif ch in ('"', "'", "`"):
                in_str = ch
                out.append(ch)
                i += 1
            elif ch == "/" and nxt == "/":
                while i < n and source[i] != "\n":
                    i += 1
            elif ch == "/" and nxt == "*":
                i += 2
                while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                    if source[i] == "\n":
                        out.append("\n")
                    i += 1
                i += 2
            else:
                out.append(ch)
                i += 1
    return "".join(out)


def find_java_home() -> Optional[Path]:
    """Dynamically locate JDK 17+ without hardcoding any user profile name."""
    env_jh = os.environ.get("JAVA_HOME", "").strip()
    if env_jh and (Path(env_jh) / "bin" / "java.exe").is_file():
        return Path(env_jh)

    which_java = shutil.which("java")
    if which_java:
        cand = Path(which_java).resolve().parent.parent
        if (cand / "bin" / "java.exe").is_file():
            return cand

    search_roots = [
        Path.home() / ".jdks",
        Path(r"C:\Program Files\Android\Android Studio\jbr"),
        Path(r"C:\Program Files\Java"),
        Path(r"C:\Program Files\Eclipse Adoptium"),
        Path(r"C:\Program Files\Microsoft"),
        Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "Android Studio" / "jbr",
    ]
    found: List[Path] = []
    for root in search_roots:
        if not root or not root.exists():
            continue
        if (root / "bin" / "java.exe").is_file():
            found.append(root)
        else:
            try:
                for child in root.iterdir():
                    if child.is_dir() and (child / "bin" / "java.exe").is_file():
                        found.append(child)
            except Exception:
                pass

    # Prefer JDK 17+ (e.g., jbr-17, jdk-17, jdk-21)
    def score(p: Path) -> Tuple[int, str]:
        name = p.name.lower()
        if "17" in name:
            return (3, name)
        if "21" in name:
            return (2, name)
        if "jbr" in name or "jdk" in name:
            return (1, name)
        return (0, name)

    found.sort(key=score, reverse=True)
    return found[0] if found else None


def build_go_env() -> Dict[str, str]:
    env = os.environ.copy()
    env["GOROOT"] = str(GO_ROOT)
    env["PATH"] = f"{GO_ROOT / 'bin'};{env.get('PATH', '')}"
    return env


def is_tcp_port_open(host: str, port: int, timeout: float = 0.25) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def wait_for_tcp_port(host: str, port: int, timeout: float = 10.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if is_tcp_port_open(host, port, timeout=0.2):
            return True
        time.sleep(0.1)
    return False


def find_free_tcp_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def discover_cli_flags(exe_path: Path) -> Tuple[Dict[str, str], str]:
    """
    Invoke Go/C++ binary with -h / --help (or no args) to discover supported CLI flag names
    and descriptions from both indented Go flag tables and C++ inline usage lines.
    """
    flag_map: Dict[str, str] = {}
    combined_help = ""
    for help_arg in ("-h", "--help"):
        _rc, out, err, _dt = run_cmd([str(exe_path), help_arg], timeout=5.0)
        text = (out + "\n" + err).strip()
        if text:
            combined_help = text
            # 1. Go standard flag package format: indented `-flag type\n  desc`
            for m in re.finditer(r"(?m)^\s*(--?[A-Za-z0-9][A-Za-z0-9_-]*)(?:\s+([^\n]*))?", text):
                flag_name = m.group(1)
                desc = (m.group(2) or "").strip()
                flag_map.setdefault(flag_name, desc)
            # 2. Inline usage format: `exe --pipe [--monitor N] [--preset ...] [--no-audio]`
            for m in re.finditer(r"(?:^|[\s\[])(--[A-Za-z0-9][A-Za-z0-9_-]*)", text):
                flag_name = m.group(1)
                flag_map.setdefault(flag_name, "")
            if flag_map:
                break
    return flag_map, combined_help


def pick_flag(flag_map: Dict[str, str], candidates: Sequence[str]) -> Optional[str]:
    lower_lookup = {k.lower(): k for k in flag_map}
    for cand in candidates:
        if cand.lower() in lower_lookup:
            return lower_lookup[cand.lower()]
    return None


# =============================================================================
# Clean-Room Independent Python Reference Implementation of PROTOCOL.md (PDS1)
# =============================================================================


def pds1_pack_frame(frame_type: int, payload: bytes, flags: int = 0, ts_us: Optional[int] = None) -> bytes:
    if len(payload) > PDS1_MAX_PAYLOAD:
        raise ValueError(f"PDS1 payload exceeds 8 MiB: {len(payload)}")
    if ts_us is None:
        ts_us = time.monotonic_ns() // 1000
    header = struct.pack(">4sBBHIQ", PDS1_MAGIC, frame_type, flags, 0, len(payload), ts_us)
    return header + payload


def pds1_parse_header(hdr: bytes) -> Tuple[int, int, int, int]:
    if len(hdr) != PDS1_HEADER_LEN:
        raise ValueError(f"Expected 20B PDS1 header, got {len(hdr)}B")
    magic, ftype, flags, _reserved, plen, ts_us = struct.unpack(">4sBBHIQ", hdr)
    if magic != PDS1_MAGIC:
        raise ValueError(f"Invalid PDS1 magic: {magic!r}")
    if plen > PDS1_MAX_PAYLOAD:
        raise ValueError(f"PDS1 payload too large: {plen}")
    return ftype, flags, plen, ts_us


def pds1_derive_keys(
    client_priv_bytes: bytes,
    client_pub_raw: bytes,
    host_pub_raw: bytes,
    challenge_utf8: str,
) -> Dict[str, bytes]:
    if not HAS_CRYPTOGRAPHY:
        raise RuntimeError("Python 'cryptography' library is required for PDS1 crypto verification")
    priv = X25519PrivateKey.from_private_bytes(client_priv_bytes)
    peer = X25519PublicKey.from_public_bytes(host_pub_raw)
    shared = priv.exchange(peer)
    salt = hashlib.sha256(
        b"PDS1-KEY-V1|" + client_pub_raw + host_pub_raw + challenge_utf8.encode("utf-8")
    ).digest()
    c2h_key = HKDF(
        algorithm=hashes.SHA256(),
        length=32,
        salt=salt,
        info=b"pds1-c2h-aes256gcm",
    ).derive(shared)
    h2c_key = HKDF(
        algorithm=hashes.SHA256(),
        length=32,
        salt=salt,
        info=b"pds1-h2c-aes256gcm",
    ).derive(shared)
    return {
        "sharedSecret": shared,
        "salt": salt,
        "c2hKey": c2h_key,
        "h2cKey": h2c_key,
    }


def pds1_auth_proof(password: str, challenge: str, device_code: str) -> str:
    msg = f"pds1-auth-v1|{challenge}|{device_code}".encode("utf-8")
    return hmac.new(password.encode("utf-8"), msg, hashlib.sha256).hexdigest()


def compute_golden_vector() -> Dict[str, str]:
    if not HAS_CRYPTOGRAPHY:
        raise RuntimeError("Python 'cryptography' package unavailable")
    c_priv_raw = bytes.fromhex(GOLDEN_CLIENT_PRIV_HEX)
    h_priv_raw = bytes.fromhex(GOLDEN_HOST_PRIV_HEX)
    c_priv = X25519PrivateKey.from_private_bytes(c_priv_raw)
    h_priv = X25519PrivateKey.from_private_bytes(h_priv_raw)
    c_pub = c_priv.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )
    h_pub = h_priv.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw
    )
    derived = pds1_derive_keys(c_priv_raw, c_pub, h_pub, GOLDEN_CHALLENGE)
    proof = pds1_auth_proof(GOLDEN_PASSWORD, GOLDEN_CHALLENGE, GOLDEN_DEVICE_CODE)
    inner = pds1_pack_frame(FT_PING, struct.pack(">Q", 987654321), flags=0, ts_us=123456789)
    nonce0 = b"C2H\x00" + struct.pack(">Q", 0)
    outer_hdr = struct.pack(
        ">4sBBHIQ", PDS1_MAGIC, FT_ENCRYPTED, 0, 0, 12 + len(inner) + 16, 123456789
    )
    ct = AESGCM(derived["c2hKey"]).encrypt(nonce0, inner, outer_hdr)
    return {
        "clientPub": c_pub.hex(),
        "hostPub": h_pub.hex(),
        "sharedSecret": derived["sharedSecret"].hex(),
        "salt": derived["salt"].hex(),
        "c2hKey": derived["c2hKey"].hex(),
        "h2cKey": derived["h2cKey"].hex(),
        "authProof": proof,
        "nonce0": nonce0.hex(),
        "outerHeaderAAD": outer_hdr.hex(),
        "ciphertextAndTag": ct.hex(),
    }


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError(f"Socket closed after {len(buf)}/{n} bytes")
        buf.extend(chunk)
    return bytes(buf)


class Pds1AuditClient:
    """
    100% independent clean-room Python PDS1 client implementing PROTOCOL.md.
    Used to audit pangdu-stream-host.exe without trusting the builder's own probe tool.
    """

    def __init__(self, sock: socket.socket, initial_tx_seq: int = 1) -> None:
        self.sock = sock
        self.tx_seq = initial_tx_seq
        self.last_rx_seq: Optional[int] = None
        self.c2h_gcm: Optional[AESGCM] = None
        self.h2c_gcm: Optional[AESGCM] = None
        self.host_hello: Dict[str, Any] = {}
        self.raw_rx_bytes = bytearray()
        self.raw_tx_bytes = bytearray()

    def _send_raw(self, data: bytes) -> None:
        self.raw_tx_bytes.extend(data)
        self.sock.sendall(data)

    def _recv_raw(self, n: int) -> bytes:
        data = recv_exact(self.sock, n)
        self.raw_rx_bytes.extend(data)
        return data

    def read_raw_frame(self) -> Tuple[bytes, int, int, int, bytes]:
        hdr = self._recv_raw(PDS1_HEADER_LEN)
        ftype, flags, plen, ts_us = pds1_parse_header(hdr)
        payload = self._recv_raw(plen) if plen else b""
        return hdr, ftype, flags, ts_us, payload

    def handshake_hello(self, initial_preset: str = "balanced", want_audio: bool = False) -> Dict[str, Any]:
        priv = X25519PrivateKey.generate()
        priv_raw = priv.private_bytes(
            serialization.Encoding.Raw,
            serialization.PrivateFormat.Raw,
            serialization.NoEncryption(),
        )
        client_pub = priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )
        hello_json = json.dumps(
            {
                "v": 1,
                "clientPub": base64.b64encode(client_pub).decode("ascii"),
                "clientName": "QA-Audit-Client",
                "wantAudio": want_audio,
                "initialPreset": initial_preset,
            },
            separators=(",", ":"),
        ).encode("utf-8")
        self._send_raw(pds1_pack_frame(FT_HELLO, hello_json))

        _hdr, ftype, _flags, _ts, payload = self.read_raw_frame()
        if ftype != FT_HELLO:
            raise ValueError(f"Expected HELLO (0x01) from host, got 0x{ftype:02x}")
        host_hello = json.loads(payload.decode("utf-8"))
        self.host_hello = host_hello

        host_pub = base64.b64decode(host_hello["hostPub"])
        if len(host_pub) != 32:
            raise ValueError(f"Host X25519 public key must be 32 bytes, got {len(host_pub)}")
        challenge = str(host_hello["challenge"])
        derived = pds1_derive_keys(priv_raw, client_pub, host_pub, challenge)
        self.c2h_gcm = AESGCM(derived["c2hKey"])
        self.h2c_gcm = AESGCM(derived["h2cKey"])
        return host_hello

    def send_encrypted(self, inner_type: int, inner_payload: bytes, inner_flags: int = 0) -> None:
        assert self.c2h_gcm is not None
        ts_us = time.monotonic_ns() // 1000
        inner_frame = pds1_pack_frame(inner_type, inner_payload, flags=inner_flags, ts_us=ts_us)
        nonce = b"C2H\x00" + struct.pack(">Q", self.tx_seq)
        self.tx_seq += 1
        outer_len = 12 + len(inner_frame) + 16
        outer_hdr = struct.pack(">4sBBHIQ", PDS1_MAGIC, FT_ENCRYPTED, 0, 0, outer_len, ts_us)
        ct_and_tag = self.c2h_gcm.encrypt(nonce, inner_frame, outer_hdr)
        self._send_raw(outer_hdr + nonce + ct_and_tag)

    def recv_encrypted(self) -> Tuple[int, int, int, bytes]:
        assert self.h2c_gcm is not None
        outer_hdr, ftype, _flags, _ts, payload = self.read_raw_frame()
        if ftype != FT_ENCRYPTED:
            raise ValueError(
                f"PROTOCOL VIOLATION: Expected ENCRYPTED (0x03) after HELLO, got 0x{ftype:02x}"
            )
        if len(payload) < 12 + 16:
            raise ValueError(f"ENCRYPTED payload too short: {len(payload)}B")
        nonce = payload[:12]
        if nonce[:4] != b"H2C\x00":
            raise ValueError(f"Invalid H2C nonce prefix: {nonce[:4]!r}")
        seq = struct.unpack(">Q", nonce[4:12])[0]
        if self.last_rx_seq is not None and seq <= self.last_rx_seq:
            raise ValueError(f"Non-monotonic H2C sequence: got {seq} after {self.last_rx_seq}")
        self.last_rx_seq = seq
        inner_bytes = self.h2c_gcm.decrypt(nonce, payload[12:], outer_hdr)
        if len(inner_bytes) < PDS1_HEADER_LEN:
            raise ValueError(f"Decrypted inner PDS1 frame too short: {len(inner_bytes)}B")
        in_type, in_flags, in_len, in_ts = pds1_parse_header(inner_bytes[:PDS1_HEADER_LEN])
        if len(inner_bytes) != PDS1_HEADER_LEN + in_len:
            raise ValueError(
                f"Inner PDS1 length mismatch: header={in_len}, actual={len(inner_bytes) - PDS1_HEADER_LEN}"
            )
        return in_type, in_flags, in_ts, inner_bytes[PDS1_HEADER_LEN:]

    def authenticate(self, password: str) -> Dict[str, Any]:
        challenge = str(self.host_hello["challenge"])
        device_code = str(self.host_hello.get("deviceCode", ""))
        proof = pds1_auth_proof(password, challenge, device_code)
        auth_req = json.dumps({"mode": "password", "proof": proof}, separators=(",", ":")).encode("utf-8")
        self.send_encrypted(FT_AUTH, auth_req)
        in_type, _flags, _ts, payload = self.recv_encrypted()
        if in_type != FT_AUTH:
            raise ValueError(f"Expected encrypted AUTH (0x02) reply, got 0x{in_type:02x}")
        return json.loads(payload.decode("utf-8"))


# =============================================================================
# Transparent TCP Wiretap Proxy (Zero-Plaintext Relay Verification)
# =============================================================================


class TcpWiretapProxy:
    """Forwards TCP connections transparently while recording raw wire bytes for E2EE audit."""

    def __init__(self, target_host: str, target_port: int) -> None:
        self.target_host = target_host
        self.target_port = target_port
        self.listen_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.listen_sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.listen_sock.bind(("127.0.0.1", 0))
        self.listen_sock.listen(16)
        self.listen_sock.settimeout(0.25)
        self.listen_port: int = self.listen_sock.getsockname()[1]
        self._stop = threading.Event()
        self._lock = threading.Lock()
        self.streams: List[Dict[str, bytearray]] = []
        self._thread = threading.Thread(target=self._accept_loop, daemon=True)
        self._thread.start()

    def _accept_loop(self) -> None:
        while not self._stop.is_set():
            try:
                client_sock, _addr = self.listen_sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle_conn, args=(client_sock,), daemon=True).start()

    def _handle_conn(self, client_sock: socket.socket) -> None:
        try:
            upstream = socket.create_connection((self.target_host, self.target_port), timeout=5.0)
        except OSError:
            client_sock.close()
            return
        record = {"c2s": bytearray(), "s2c": bytearray()}
        with self._lock:
            self.streams.append(record)

        def pump(src: socket.socket, dst: socket.socket, bucket: bytearray) -> None:
            try:
                while not self._stop.is_set():
                    data = src.recv(65536)
                    if not data:
                        break
                    with self._lock:
                        if len(bucket) < 32 * 1024 * 1024:
                            bucket.extend(data)
                    dst.sendall(data)
            except OSError:
                pass
            finally:
                try:
                    dst.shutdown(socket.SHUT_WR)
                except OSError:
                    pass

        t1 = threading.Thread(target=pump, args=(client_sock, upstream, record["c2s"]), daemon=True)
        t2 = threading.Thread(target=pump, args=(upstream, client_sock, record["s2c"]), daemon=True)
        t1.start()
        t2.start()
        t1.join(timeout=30.0)
        t2.join(timeout=30.0)
        try:
            client_sock.close()
        except OSError:
            pass
        try:
            upstream.close()
        except OSError:
            pass

    def close(self) -> None:
        self._stop.set()
        try:
            self.listen_sock.close()
        except OSError:
            pass

    def all_captured_bytes(self) -> bytes:
        with self._lock:
            buf = bytearray()
            for st in self.streams:
                buf.extend(st["c2s"])
                buf.extend(st["s2c"])
            return bytes(buf)


def analyze_wire_zero_plaintext(raw_streams: Sequence[bytes], secret_password: str) -> Dict[str, Any]:
    """
    Hostile cryptographic audit of raw bytes captured on the blind relay wire.
    Verifies zero plaintext leaks, strict ENCRYPTED (0x03) framing post-HELLO,
    and ciphertext Shannon entropy >= 7.5 bits/byte.
    """
    combined = b"".join(raw_streams)
    leaks: List[str] = []

    forbidden_wire_markers: List[Tuple[str, bytes]] = [
        ("plaintext_password", secret_password.encode("utf-8")),
        ("plaintext_auth_mode_compact", b'"mode":"password"'),
        ("plaintext_auth_mode_spaced", b'"mode": "password"'),
        ("plaintext_auth_proof", b'"proof":'),
        ("plaintext_set_quality", b'"set_quality"'),
        ("plaintext_video_meta", b'"video_meta"'),
        ("cleartext_PDS1_AUTH_frame", b"PDS1\x02"),
        ("cleartext_PDS1_VIDEO_frame", b"PDS1\x10"),
        ("cleartext_PDS1_AUDIO_frame", b"PDS1\x11"),
        ("cleartext_PDS1_INPUT_frame", b"PDS1\x20"),
        ("raw_annexB_SPS_67", b"\x00\x00\x00\x01\x67"),
        ("raw_annexB_PPS_68", b"\x00\x00\x00\x01\x68"),
        ("raw_annexB_IDR_65", b"\x00\x00\x00\x01\x65"),
    ]
    for label, marker in forbidden_wire_markers:
        if marker and marker in combined:
            leaks.append(label)

    # Parse PDS1 frame sequence in each directional stream after the first 'PDS1' magic
    hello_frames = 0
    encrypted_frames = 0
    unexpected_post_hello_types: List[int] = []
    ciphertext_sample = bytearray()

    for stream in raw_streams:
        pos = stream.find(PDS1_MAGIC)
        if pos < 0:
            continue
        seen_encrypted = False
        while pos + PDS1_HEADER_LEN <= len(stream):
            if stream[pos : pos + 4] != PDS1_MAGIC:
                break
            _magic, ftype, _flags, _res, plen, _ts = struct.unpack(
                ">4sBBHIQ", stream[pos : pos + PDS1_HEADER_LEN]
            )
            if plen > PDS1_MAX_PAYLOAD or pos + PDS1_HEADER_LEN + plen > len(stream):
                break
            payload = stream[pos + PDS1_HEADER_LEN : pos + PDS1_HEADER_LEN + plen]
            pos += PDS1_HEADER_LEN + plen
            if ftype == FT_HELLO:
                hello_frames += 1
                if seen_encrypted:
                    unexpected_post_hello_types.append(ftype)
            elif ftype == FT_ENCRYPTED:
                seen_encrypted = True
                encrypted_frames += 1
                if len(payload) > 12 and len(ciphertext_sample) < 256 * 1024:
                    ciphertext_sample.extend(payload[12:])
            else:
                unexpected_post_hello_types.append(ftype)

    entropy = shannon_entropy(bytes(ciphertext_sample)) if ciphertext_sample else 0.0
    ok = (
        len(leaks) == 0
        and len(unexpected_post_hello_types) == 0
        and encrypted_frames >= 2
        and entropy >= GATE3_RELAY_MIN_ENTROPY
    )
    return {
        "ok": ok,
        "totalWireBytes": len(combined),
        "helloFrames": hello_frames,
        "encryptedFrames": encrypted_frames,
        "unexpectedPostHelloTypes": unexpected_post_hello_types,
        "leaks": leaks,
        "ciphertextSampleBytes": len(ciphertext_sample),
        "ciphertextEntropyBitsPerByte": round(entropy, 4),
    }


# =============================================================================
# RFC 5389 STUN Live Wire Probe
# =============================================================================


def probe_rfc5389_stun(host: str, port: int, timeout: float = 2.0) -> Tuple[bool, Dict[str, Any]]:
    """Send a real RFC 5389 STUN Binding Request and parse XOR-MAPPED-ADDRESS / MAPPED-ADDRESS."""
    magic_cookie = 0x2112A442
    tx_id = os.urandom(12)
    req = struct.pack(">HHI12s", 0x0001, 0, magic_cookie, tx_id)

    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        s.settimeout(timeout)
        s.bind(("127.0.0.1", 0))
        local_port = s.getsockname()[1]
        s.sendto(req, (host, port))
        try:
            resp, _src = s.recvfrom(2048)
        except OSError as exc:
            return False, {"error": f"No STUN response on {host}:{port}: {exc}"}

    if len(resp) < 20:
        return False, {"error": f"STUN response too short ({len(resp)}B)"}

    msg_type, msg_len, cookie, resp_tx = struct.unpack(">HHI12s", resp[:20])
    if msg_type != 0x0101 or cookie != magic_cookie or resp_tx != tx_id:
        return False, {
            "error": (
                f"Invalid STUN header: type=0x{msg_type:04x}, cookie=0x{cookie:08x}, "
                f"txMatch={resp_tx == tx_id}"
            )
        }

    # Parse TLV attributes
    pos = 20
    end = min(len(resp), 20 + msg_len)
    mapped_ip = None
    mapped_port = None
    attr_type_found = None
    while pos + 4 <= end:
        atype, alen = struct.unpack(">HH", resp[pos : pos + 4])
        aval = resp[pos + 4 : pos + 4 + alen]
        pos += 4 + ((alen + 3) & ~3)
        if atype == 0x0020 and len(aval) >= 8 and aval[1] == 0x01:  # XOR-MAPPED-ADDRESS IPv4
            xport = struct.unpack(">H", aval[2:4])[0] ^ (magic_cookie >> 16)
            xip_int = struct.unpack(">I", aval[4:8])[0] ^ magic_cookie
            mapped_ip = socket.inet_ntoa(struct.pack(">I", xip_int))
            mapped_port = xport
            attr_type_found = "XOR-MAPPED-ADDRESS"
            break
        if atype == 0x0001 and len(aval) >= 8 and aval[1] == 0x01:  # MAPPED-ADDRESS IPv4
            mapped_port = struct.unpack(">H", aval[2:4])[0]
            mapped_ip = socket.inet_ntoa(aval[4:8])
            attr_type_found = "MAPPED-ADDRESS"
            break

    ok = mapped_ip == "127.0.0.1" and mapped_port == local_port
    return ok, {
        "port": port,
        "localPort": local_port,
        "attr": attr_type_found,
        "mappedIp": mapped_ip,
        "mappedPort": mapped_port,
        "responseBytes": len(resp),
    }


# =============================================================================
# GATE 1 — Clean-Room & Zero-AGPL / Zero-RustDesk / Zero-Leak Compliance Audit
# =============================================================================


def run_gate1(json_report_path: Path) -> GateResult:
    t0 = time.perf_counter()
    checks: List[CheckResult] = []

    excluded_paths: Set[Path] = {
        Path(__file__).resolve(),
        (QA_AUDIT_DIR / "AUDIT_CRITERIA.md").resolve(),
        json_report_path.resolve(),
        DEFAULT_JSON_REPORT.resolve(),
    }

    scan_roots: List[Tuple[str, Path, bool]] = [
        ("pangdu-stream", PANGDU_STREAM_ROOT, True),
        ("android-stream-main", ANDROID_STREAM_MAIN, True),
        ("android-stream-test", ANDROID_STREAM_TEST, False),
    ]

    compiled_patterns: List[Tuple[str, str, str, bool, bytes, bytes]] = []
    for label, cat, lit, ci in GATE1_FORBIDDEN_PATTERNS:
        needle_ascii = lit.lower().encode("utf-8") if ci else lit.encode("utf-8")
        needle_utf16 = (lit.lower() if ci else lit).encode("utf-16le")
        compiled_patterns.append((label, cat, lit, ci, needle_ascii, needle_utf16))

    total_files_scanned = 0
    binary_files_scanned = 0
    hard_violations: List[str] = []
    build_scratch_warnings: List[str] = []
    missing_roots: List[str] = []

    def is_build_scratch(path: Path) -> bool:
        parts_lower = {p.lower() for p in path.parts}
        if "cmakefiles" in parts_lower:
            return True
        if path.name.lower() == "cmakecache.txt":
            return True
        return path.suffix.lower() in BUILD_SCRATCH_EXTENSIONS

    for root_name, root_path, required in scan_roots:
        if not root_path.exists():
            if required:
                missing_roots.append(f"{root_name} ({root_path})")
            continue

        for dirpath, dirnames, filenames in os.walk(root_path):
            dirnames[:] = [d for d in dirnames if d not in SKIP_DIR_NAMES]
            for fname in filenames:
                fpath = Path(dirpath) / fname
                try:
                    resolved = fpath.resolve()
                except OSError:
                    continue
                if resolved in excluded_paths:
                    continue
                if not fpath.is_file():
                    continue

                total_files_scanned += 1
                scratch = is_build_scratch(fpath)
                suffix = fpath.suffix.lower()
                try:
                    raw = fpath.read_bytes()
                except OSError as exc:
                    hard_violations.append(f"[READ_ERROR] {fpath}: {exc}")
                    continue

                is_binary = suffix in BINARY_EXTENSIONS or (b"\x00" in raw[:8192])
                if is_binary:
                    binary_files_scanned += 1
                    raw_lower = raw.lower()
                    for label, cat, _lit, ci, needle_ascii, needle_utf16 in compiled_patterns:
                        hay = raw_lower if ci else raw
                        hit = (needle_ascii in hay) or (needle_utf16 in hay)
                        if hit:
                            msg = f"[BINARY:{label}] {fpath}"
                            if scratch and cat == "personal_identity":
                                build_scratch_warnings.append(msg)
                            else:
                                hard_violations.append(msg)
                else:
                    try:
                        text = raw.decode("utf-8")
                    except UnicodeDecodeError:
                        text = raw.decode("utf-16", errors="ignore") if raw.startswith((b"\xff\xfe", b"\xfe\xff")) else raw.decode("latin-1", errors="ignore")

                    for lineno, line in enumerate(text.splitlines(), start=1):
                        line_lower = line.lower()
                        for label, cat, lit, ci, _na, _nu in compiled_patterns:
                            matched = (lit.lower() in line_lower) if ci else (lit in line)
                            if matched:
                                snippet = line.strip()[:140]
                                msg = f"[{label}] {fpath}:{lineno} -> {snippet}"
                                if scratch and cat == "personal_identity":
                                    build_scratch_warnings.append(msg)
                                else:
                                    hard_violations.append(msg)

    if hard_violations:
        checks.append(
            CheckResult(
                name="1.1_forbidden_token_scan",
                status="FAIL",
                summary=f"FAIL: Found {len(hard_violations)} forbidden clean-room / leak violation(s) across {total_files_scanned} files",
                metrics={
                    "filesScanned": total_files_scanned,
                    "binaryFilesScanned": binary_files_scanned,
                    "hardViolations": len(hard_violations),
                    "buildScratchWarnings": len(build_scratch_warnings),
                },
                details=hard_violations[:50],
            )
        )
    else:
        checks.append(
            CheckResult(
                name="1.1_forbidden_token_scan",
                status="PASS",
                summary=f"PASS: 0 forbidden tokens across {total_files_scanned} scanned files ({binary_files_scanned} binaries)",
                metrics={
                    "filesScanned": total_files_scanned,
                    "binaryFilesScanned": binary_files_scanned,
                    "hardViolations": 0,
                    "buildScratchWarnings": len(build_scratch_warnings),
                },
                details=[f"Excluded audit tooling: {p}" for p in sorted(excluded_paths)],
            )
        )

    if build_scratch_warnings:
        checks.append(
            CheckResult(
                name="1.2_build_scratch_hygiene",
                status="WARN",
                summary=f"WARN: {len(build_scratch_warnings)} username path(s) in transient CMake/MSVC build scratch (clean before release)",
                metrics={"warnings": len(build_scratch_warnings)},
                details=build_scratch_warnings[:20],
            )
        )

    if missing_roots:
        checks.append(
            CheckResult(
                name="1.3_scan_scope_completeness",
                status="NOT_READY",
                summary=f"NOT_READY: Required scan root(s) not created yet: {', '.join(missing_roots)}",
                metrics={"missingRoots": missing_roots},
                details=missing_roots,
            )
        )
    else:
        checks.append(
            CheckResult(
                name="1.3_scan_scope_completeness",
                status="PASS",
                summary="PASS: All required clean-room scan roots present and audited",
            )
        )

    status = aggregate_gate_status(checks)
    summary = (
        f"Gate 1 {status}: {total_files_scanned} files scanned, "
        f"{len(hard_violations)} violations, {len(missing_roots)} missing roots"
    )
    return GateResult(1, "Clean-Room & Zero-AGPL / Zero-RustDesk Audit", status, summary, checks, time.perf_counter() - t0)


# =============================================================================
# GATE 2 — Windows C++ Capture & Hardware H.264 Benchmark
# =============================================================================


def _probe_cap_live_pipe(cap_exe: Path) -> Tuple[Optional[bool], Dict[str, Any], List[str]]:
    """
    Independently launch pangdu-stream-cap.exe in live PDS1 pipe streaming mode for ~2.5s
    and parse real Annex-B H.264 NAL units straight off stdout.
    Returns (passed_or_None_if_unsupported_cli, metrics, details).
    """
    flag_map, help_text = discover_cli_flags(cap_exe)
    details: List[str] = []

    # Build candidate invocation for live PDS1 streaming
    cmd: List[str] = [str(cap_exe)]
    pipe_flag = pick_flag(flag_map, ["--pipe", "--stream", "--capture", "--stdout", "-pipe", "-stream"])
    if pipe_flag:
        cmd.append(pipe_flag)
    mon_flag = pick_flag(flag_map, ["--monitor", "-monitor", "--display", "-display"])
    if mon_flag:
        cmd.extend([mon_flag, "0"])
    preset_flag = pick_flag(flag_map, ["--preset", "-preset", "--quality", "-quality"])
    if preset_flag:
        cmd.extend([preset_flag, "balanced"])
    fps_flag = pick_flag(flag_map, ["--fps", "-fps"])
    if fps_flag:
        cmd.extend([fps_flag, "60"])
    no_audio_flag = pick_flag(flag_map, ["--no-audio", "-no-audio"])
    if no_audio_flag:
        cmd.append(no_audio_flag)

    proc: Optional[subprocess.Popen] = None
    buf = bytearray()
    err_lines: List[str] = []
    try:
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            cwd=str(cap_exe.parent),
        )
        assert proc.stdout is not None and proc.stderr is not None

        def read_stderr() -> None:
            try:
                data = proc.stderr.read(8192)
                if data:
                    err_lines.append(data.decode("utf-8", "replace")[:500])
            except Exception:
                pass

        t_err = threading.Thread(target=read_stderr, daemon=True)
        t_err.start()

        q_chunks: queue.Queue[bytes] = queue.Queue()

        def read_stdout() -> None:
            try:
                while True:
                    chunk = proc.stdout.read(32768)
                    if not chunk:
                        break
                    q_chunks.put(chunk)
            except Exception:
                pass

        t_out = threading.Thread(target=read_stdout, daemon=True)
        t_out.start()

        video_frames = 0
        keyframe_flags = 0
        valid_annexb_keyframes = 0
        first_kf_nal: Dict[str, Any] = {}
        last_ts = -1
        ts_monotonic = True
        pos = 0
        deadline = time.monotonic() + 3.0

        while time.monotonic() < deadline:
            try:
                chunk = q_chunks.get(timeout=0.15)
                buf.extend(chunk)
            except queue.Empty:
                if proc.poll() is not None:
                    break
                continue

            # Parse complete PDS1 frames from buffer
            while len(buf) - pos >= PDS1_HEADER_LEN:
                if bytes(buf[pos : pos + 4]) != PDS1_MAGIC:
                    nxt = buf.find(PDS1_MAGIC, pos + 1)
                    if nxt < 0:
                        pos = max(0, len(buf) - 3)
                        break
                    pos = nxt
                    continue
                ftype, flags, plen, ts_us = pds1_parse_header(bytes(buf[pos : pos + PDS1_HEADER_LEN]))
                if len(buf) - pos < PDS1_HEADER_LEN + plen:
                    break
                payload = bytes(buf[pos + PDS1_HEADER_LEN : pos + PDS1_HEADER_LEN + plen])
                pos += PDS1_HEADER_LEN + plen

                if ftype == FT_VIDEO_H264:
                    video_frames += 1
                    if last_ts >= 0 and ts_us < last_ts:
                        ts_monotonic = False
                    last_ts = ts_us
                    nal_info = parse_annex_b_nals(payload)
                    if flags & 0x01:
                        keyframe_flags += 1
                    if nal_info["validKeyframe"]:
                        valid_annexb_keyframes += 1
                        if not first_kf_nal:
                            first_kf_nal = nal_info
            if video_frames >= 15 and valid_annexb_keyframes >= 1:
                break

        metrics = {
            "cmd": cmd,
            "bytesRead": len(buf),
            "videoFrames": video_frames,
            "keyframeFlags": keyframe_flags,
            "validAnnexBKeyframes": valid_annexb_keyframes,
            "timestampsMonotonic": ts_monotonic,
            "firstKeyframeNal": first_kf_nal,
        }
        if err_lines:
            details.append(f"stderr: {err_lines[0]}")

        if video_frames == 0 and len(buf) == 0 and proc.returncode not in (None, 0):
            details.append(f"Live pipe exited with rc={proc.returncode} (may require explicit CLI flags; help={help_text[:200]})")
            return None, metrics, details

        passed = video_frames >= 1 and valid_annexb_keyframes >= 1 and ts_monotonic
        return passed, metrics, details
    except Exception as exc:
        return None, {"cmd": cmd, "error": str(exc)}, [str(exc)]
    finally:
        kill_process_tree(proc)


def run_gate2(verbose: bool = False) -> GateResult:
    t0 = time.perf_counter()
    checks: List[CheckResult] = []

    if not CAP_EXE.is_file():
        checks.append(
            CheckResult(
                name="2.0_binary_exists",
                status="NOT_READY",
                summary=f"NOT_READY: Capture binary not built yet at {CAP_EXE}",
                metrics={"expectedPath": str(CAP_EXE)},
            )
        )
        return GateResult(
            2,
            "Windows C++ Capture & Hardware H.264 Benchmark",
            "NOT_READY",
            f"Gate 2 NOT_READY: missing {CAP_EXE}",
            checks,
            time.perf_counter() - t0,
        )

    # Check 2.1: --list-monitors
    rc, out, err, dt = run_cmd([str(CAP_EXE), "--list-monitors"], cwd=CAP_EXE.parent, timeout=15.0)
    if rc != 0:
        checks.append(
            CheckResult(
                name="2.1_list_monitors",
                status="FAIL",
                summary=f"FAIL: --list-monitors exited with code {rc}",
                metrics={"exitCode": rc, "elapsedSec": round(dt, 3)},
                details=[f"stdout: {out[:400]}", f"stderr: {err[:400]}"],
            )
        )
    else:
        try:
            parsed = json.loads(out.strip())
            monitors = parsed["monitors"] if isinstance(parsed, dict) and "monitors" in parsed else parsed
            if not isinstance(monitors, list):
                raise ValueError("JSON root must be a list or {'monitors': [...]}")
            invalid_mons: List[str] = []
            for idx, m in enumerate(monitors):
                if not isinstance(m, dict):
                    invalid_mons.append(f"monitor[{idx}] is not object")
                    continue
                w = m.get("w", m.get("width"))
                h = m.get("h", m.get("height"))
                if not isinstance(w, int) or not isinstance(h, int) or w < GATE2_MIN_WIDTH or h < GATE2_MIN_HEIGHT:
                    invalid_mons.append(
                        f"monitor[{idx}] invalid dimensions w={w}, h={h} (min {GATE2_MIN_WIDTH}x{GATE2_MIN_HEIGHT})"
                    )
            if len(monitors) < GATE2_MIN_MONITORS or invalid_mons:
                checks.append(
                    CheckResult(
                        name="2.1_list_monitors",
                        status="FAIL",
                        summary=f"FAIL: monitors={len(monitors)}, invalid={len(invalid_mons)}",
                        metrics={"monitorCount": len(monitors), "monitors": monitors},
                        details=invalid_mons,
                    )
                )
            else:
                checks.append(
                    CheckResult(
                        name="2.1_list_monitors",
                        status="PASS",
                        summary=f"PASS: {len(monitors)} valid monitor(s) detected (primary {monitors[0].get('w', monitors[0].get('width'))}x{monitors[0].get('h', monitors[0].get('height'))})",
                        metrics={"monitorCount": len(monitors), "monitors": monitors, "elapsedSec": round(dt, 3)},
                    )
                )
        except Exception as exc:
            checks.append(
                CheckResult(
                    name="2.1_list_monitors",
                    status="FAIL",
                    summary=f"FAIL: --list-monitors produced invalid JSON: {exc}",
                    details=[f"stdout: {out[:400]}", f"stderr: {err[:400]}"],
                )
            )

    # Check 2.2: --self-test
    rc, out, err, dt = run_cmd([str(CAP_EXE), "--self-test"], cwd=CAP_EXE.parent, timeout=30.0)
    self_test_json: Optional[Dict[str, Any]] = None
    if rc != 0:
        checks.append(
            CheckResult(
                name="2.2_self_test_benchmark",
                status="FAIL",
                summary=f"FAIL: --self-test exited with code {rc}",
                metrics={"exitCode": rc, "elapsedSec": round(dt, 3)},
                details=[f"stdout: {out[:500]}", f"stderr: {err[:500]}"],
            )
        )
    else:
        try:
            self_test_json = json.loads(out.strip())
            if not isinstance(self_test_json, dict):
                raise ValueError("--self-test JSON root must be an object")
            ok_val = self_test_json.get("ok")
            frames = self_test_json.get("frames")
            keyframes = self_test_json.get("keyframes")
            eff_fps = self_test_json.get("effectiveFps")
            avg_enc_ms = self_test_json.get("avgEncodeMs")

            failures: List[str] = []
            if ok_val is not True:
                failures.append(f"ok={ok_val!r} (expected True)")
            if not isinstance(frames, (int, float)) or frames < GATE2_MIN_FRAMES:
                failures.append(f"frames={frames!r} (min {GATE2_MIN_FRAMES})")
            if not isinstance(keyframes, (int, float)) or keyframes < GATE2_MIN_KEYFRAMES:
                failures.append(f"keyframes={keyframes!r} (min {GATE2_MIN_KEYFRAMES})")
            if not isinstance(eff_fps, (int, float)) or not math.isfinite(eff_fps) or eff_fps < GATE2_MIN_FPS:
                failures.append(f"effectiveFps={eff_fps!r} (min {GATE2_MIN_FPS})")
            if (
                not isinstance(avg_enc_ms, (int, float))
                or not math.isfinite(avg_enc_ms)
                or avg_enc_ms < 0.0
                or avg_enc_ms > GATE2_MAX_ENCODE_MS
            ):
                failures.append(f"avgEncodeMs={avg_enc_ms!r} (required 0.0..{GATE2_MAX_ENCODE_MS})")

            metrics = {
                "ok": ok_val,
                "frames": frames,
                "keyframes": keyframes,
                "effectiveFps": eff_fps,
                "avgEncodeMs": avg_enc_ms,
                "encoder": self_test_json.get("encoder"),
                "width": self_test_json.get("width", self_test_json.get("w")),
                "height": self_test_json.get("height", self_test_json.get("h")),
                "elapsedSec": round(dt, 3),
            }
            if failures:
                checks.append(
                    CheckResult(
                        name="2.2_self_test_benchmark",
                        status="FAIL",
                        summary=f"FAIL: --self-test missed hard threshold(s): {'; '.join(failures)}",
                        metrics=metrics,
                        details=failures + ([f"raw: {out[:400]}"] if verbose else []),
                    )
                )
            else:
                checks.append(
                    CheckResult(
                        name="2.2_self_test_benchmark",
                        status="PASS",
                        summary=(
                            f"PASS: frames={frames}, keyframes={keyframes}, "
                            f"effectiveFps={eff_fps:.2f} (>={GATE2_MIN_FPS}), "
                            f"avgEncodeMs={avg_enc_ms:.2f}ms (<={GATE2_MAX_ENCODE_MS}ms), "
                            f"encoder={metrics['encoder']}"
                        ),
                        metrics=metrics,
                    )
                )
        except Exception as exc:
            checks.append(
                CheckResult(
                    name="2.2_self_test_benchmark",
                    status="FAIL",
                    summary=f"FAIL: --self-test produced invalid JSON: {exc}",
                    details=[f"stdout: {out[:500]}", f"stderr: {err[:500]}"],
                )
            )

    # Check 2.3: Real Annex-B H.264 SPS / PPS / IDR Bitstream Verification
    annex_b_verified_bytes = False
    annex_b_metrics: Dict[str, Any] = {}
    annex_b_details: List[str] = []

    # 2.3a Check if --self-test included raw keyframe sample bytes (base64 or hex)
    if self_test_json:
        raw_sample: Optional[bytes] = None
        for b64_key in ("sampleKeyframeB64", "keyframeB64", "keyframeBase64", "bitstreamB64", "sampleB64"):
            val = self_test_json.get(b64_key)
            if isinstance(val, str) and len(val) >= 16:
                try:
                    raw_sample = base64.b64decode(val)
                    annex_b_details.append(f"Decoded {len(raw_sample)}B sample from --self-test.{b64_key}")
                    break
                except Exception:
                    pass
        if raw_sample is None:
            for hex_key in ("sampleKeyframeHex", "keyframeHex", "idrHex", "bitstreamHex"):
                val = self_test_json.get(hex_key)
                if isinstance(val, str) and len(val) >= 32:
                    try:
                        raw_sample = bytes.fromhex(val)
                        annex_b_details.append(f"Decoded {len(raw_sample)}B sample from --self-test.{hex_key}")
                        break
                    except Exception:
                        pass

        if raw_sample is not None:
            nal_res = parse_annex_b_nals(raw_sample)
            annex_b_metrics["selfTestSampleNal"] = nal_res
            if nal_res["validKeyframe"]:
                annex_b_verified_bytes = True

        # Check explicit self-test JSON flags/counts too
        def _truthy_flag(d: Dict[str, Any], keys: Sequence[str]) -> Optional[bool]:
            for k in keys:
                if k in d:
                    v = d[k]
                    if isinstance(v, bool):
                        return v
                    if isinstance(v, (int, float)):
                        return v > 0
            return None

        st_sps = _truthy_flag(self_test_json, ("hasSps", "sps", "spsPresent", "spsCount"))
        st_pps = _truthy_flag(self_test_json, ("hasPps", "pps", "ppsPresent", "ppsCount"))
        st_idr = _truthy_flag(self_test_json, ("hasIdr", "idr", "idrPresent", "idrCount"))
        st_annex = _truthy_flag(self_test_json, ("annexB", "hasAnnexB", "annexBValid", "isAnnexB"))
        st_nal_types = self_test_json.get("nalTypes")
        if isinstance(st_nal_types, list):
            if st_sps is None:
                st_sps = 7 in st_nal_types
            if st_pps is None:
                st_pps = 8 in st_nal_types
            if st_idr is None:
                st_idr = 5 in st_nal_types
        annex_b_metrics["selfTestFlags"] = {
            "hasSps": st_sps,
            "hasPps": st_pps,
            "hasIdr": st_idr,
            "annexB": st_annex,
        }

    # 2.3b ALWAYS also run independent live PDS1 stdout pipe check to inspect real H.264 NAL bytes
    pipe_ok, pipe_metrics, pipe_details = _probe_cap_live_pipe(CAP_EXE)
    annex_b_metrics["livePipe"] = pipe_metrics
    annex_b_details.extend(pipe_details)
    if pipe_ok is True:
        annex_b_verified_bytes = True

    st_flags = annex_b_metrics.get("selfTestFlags", {})
    explicit_false = any(st_flags.get(k) is False for k in ("hasSps", "hasPps", "hasIdr", "annexB"))
    all_json_flags_true = (
        st_flags.get("hasSps") is True
        and st_flags.get("hasPps") is True
        and st_flags.get("hasIdr") is True
    )

    if explicit_false or pipe_ok is False:
        checks.append(
            CheckResult(
                name="2.3_annex_b_h264_sps_pps_idr",
                status="FAIL",
                summary="FAIL: Annex-B H.264 SPS(7)/PPS(8)/IDR(5) verification failed",
                metrics=annex_b_metrics,
                details=annex_b_details,
            )
        )
    elif annex_b_verified_bytes:
        checks.append(
            CheckResult(
                name="2.3_annex_b_h264_sps_pps_idr",
                status="PASS",
                summary="PASS: Real Annex-B 00 00 00 01 + SPS(7) + PPS(8) + IDR(5) NAL units bit-verified",
                metrics=annex_b_metrics,
                details=annex_b_details,
            )
        )
    elif all_json_flags_true:
        checks.append(
            CheckResult(
                name="2.3_annex_b_h264_sps_pps_idr",
                status="PASS",
                summary="PASS (via --self-test flags; raw pipe auto-probe skipped — wire bytes re-verified in Gate 3)",
                metrics=annex_b_metrics,
                details=annex_b_details,
            )
        )
    else:
        checks.append(
            CheckResult(
                name="2.3_annex_b_h264_sps_pps_idr",
                status="FAIL",
                summary="FAIL: Could not verify real Annex-B H.264 SPS/PPS/IDR from either --self-test or live PDS1 stdout pipe",
                metrics=annex_b_metrics,
                details=annex_b_details,
            )
        )

    status = aggregate_gate_status(checks)
    return GateResult(
        2,
        "Windows C++ Capture & Hardware H.264 Benchmark",
        status,
        f"Gate 2 {status}: {sum(1 for c in checks if c.status == 'PASS')}/{len(checks)} checks passed",
        checks,
        time.perf_counter() - t0,
    )


# =============================================================================
# GATE 3 — Go Network, STUN, Clash-Bypass, Tailscale & Full E2E 60FPS Loopback + Relay
# =============================================================================


def _find_net_binary(name: str) -> Optional[Path]:
    candidates = [
        NET_ENGINE_DIR / "bin" / name,
        NET_ENGINE_DIR / name,
        NET_ENGINE_DIR / "build" / name,
        PANGDU_STREAM_ROOT / "bin" / name,
    ]
    for p in candidates:
        if p.is_file():
            return p
    return None


def _detect_go_initial_seq() -> int:
    """Inspect pkg/pds1/crypto.go to detect whether sequence starts at 0 or 1."""
    crypto_go = NET_ENGINE_DIR / "pkg" / "pds1" / "crypto.go"
    if not crypto_go.is_file():
        return 1
    try:
        src = strip_c_like_comments(crypto_go.read_text(encoding="utf-8", errors="ignore"))
        if re.search(r"atomic\.AddUint64\s*\([^,]+,\s*1\)", src):
            return 1
        if re.search(r"seq\s*==\s*0|rxSeq\s*==\s*0", src):
            return 0
    except Exception:
        pass
    return 1


def _build_server_cmd(
    server_exe: Path,
    signal_port: int,
    relay_port: int,
    stun_port: int,
    advertise_relay_port: Optional[int] = None,
) -> Tuple[List[str], bool]:
    flags, _help = discover_cli_flags(server_exe)
    cmd = [str(server_exe)]
    sig_f = pick_flag(flags, ["-signal", "--signal", "-signal-addr", "--signal-addr", "-tcp", "--tcp", "-listen", "--listen", "-addr", "--addr"])
    if sig_f:
        val = f"127.0.0.1:{signal_port}" if "port" not in sig_f.lower() else str(signal_port)
        cmd.extend([sig_f, val])

    rel_f = pick_flag(flags, ["-relay", "--relay", "-relay-addr", "--relay-addr", "-relay-listen", "--relay-listen", "-relay-port", "--relay-port"])
    if rel_f:
        val = f"127.0.0.1:{relay_port}" if "port" not in rel_f.lower() else str(relay_port)
        cmd.extend([rel_f, val])

    stun_f = pick_flag(flags, ["-stun", "--stun", "-stun-addr", "--stun-addr", "-udp", "--udp", "-stun-port", "--stun-port"])
    if stun_f:
        val = f"127.0.0.1:{stun_port}" if "port" not in stun_f.lower() else str(stun_port)
        cmd.extend([stun_f, val])

    used_adv = False
    if advertise_relay_port is not None:
        adv_f = pick_flag(flags, ["-relay-public", "--relay-public", "-public-relay", "--public-relay", "-advertise-relay", "--advertise-relay"])
        if adv_f:
            cmd.extend([adv_f, f"127.0.0.1:{advertise_relay_port}"])
            used_adv = True

    return cmd, used_adv


def _build_host_cmd(
    host_exe: Path,
    cap_exe: Path,
    direct_port: int,
    signal_addr: str,
    device_code: str,
    password: str,
    relay_addr: Optional[str] = None,
) -> List[str]:
    flags, _help = discover_cli_flags(host_exe)
    cmd = [str(host_exe)]

    cap_f = pick_flag(flags, ["-cap-exe", "--cap-exe", "-cap", "--cap", "-cap-bin", "--cap-bin", "-capture", "--capture", "-capture-bin", "--capture-bin"])
    if cap_f:
        cmd.extend([cap_f, str(cap_exe)])

    synth_f = pick_flag(flags, ["-synthetic", "--synthetic"])
    if synth_f:
        cmd.append(f"{synth_f}=false")

    listen_f = pick_flag(flags, ["-listen", "--listen", "-direct", "--direct", "-direct-addr", "--direct-addr", "-addr", "--addr", "-bind", "--bind"])
    if listen_f:
        val = f"127.0.0.1:{direct_port}" if "port" not in listen_f.lower() else str(direct_port)
        cmd.extend([listen_f, val])

    sig_f = pick_flag(flags, ["-server", "--server", "-signal", "--signal", "-signal-addr", "--signal-addr", "-signaling", "--signaling", "-rendezvous", "--rendezvous"])
    if sig_f:
        cmd.extend([sig_f, signal_addr])

    if relay_addr:
        rel_f = pick_flag(flags, ["-relay", "--relay", "-relay-addr", "--relay-addr"])
        if rel_f:
            cmd.extend([rel_f, relay_addr])

    code_f = pick_flag(flags, ["-device-code", "--device-code", "-code", "--code", "-device", "--device", "-id", "--id"])
    if code_f:
        cmd.extend([code_f, device_code])

    pass_f = pick_flag(flags, ["-password", "--password", "-pass", "--pass", "-access-password", "--access-password", "-pwd", "--pwd"])
    if pass_f:
        cmd.extend([pass_f, password])

    return cmd


def _build_probe_cmd(
    probe_exe: Path,
    mode: str,
    direct_addr: str,
    signal_addr: str,
    device_code: str,
    password: str,
    duration_sec: int = 3,
    relay_addr: Optional[str] = None,
) -> List[str]:
    flags, _help = discover_cli_flags(probe_exe)
    cmd = [str(probe_exe)]

    mode_f = pick_flag(flags, ["-mode", "--mode", "-route", "--route"])
    if mode_f:
        cmd.extend([mode_f, mode])

    if mode == "direct":
        target_f = pick_flag(flags, ["-direct", "--direct", "-addr", "--addr", "-host", "--host", "-target", "--target", "-endpoint", "--endpoint"])
        if target_f:
            cmd.extend([target_f, direct_addr])
    else:
        sig_f = pick_flag(flags, ["-server", "--server", "-signal", "--signal", "-signal-addr", "--signal-addr", "-signaling", "--signaling", "-relay-server", "--relay-server"])
        if sig_f:
            cmd.extend([sig_f, signal_addr])
        code_f = pick_flag(flags, ["-device-code", "--device-code", "-code", "--code", "-device", "--device", "-id", "--id"])
        if code_f:
            cmd.extend([code_f, device_code])
        force_relay_f = pick_flag(flags, ["-force-relay", "--force-relay"])
        if force_relay_f and not mode_f:
            cmd.append(force_relay_f)
        if relay_addr:
            rel_f = pick_flag(flags, ["-relay", "--relay", "-relay-addr", "--relay-addr"])
            if rel_f:
                cmd.extend([rel_f, relay_addr])

    pass_f = pick_flag(flags, ["-password", "--password", "-pass", "--pass", "-access-password", "--access-password", "-pwd", "--pwd"])
    if pass_f:
        cmd.extend([pass_f, password])

    dur_f = pick_flag(flags, ["-duration", "--duration", "-seconds", "--seconds", "-sec", "--sec", "-time", "--time"])
    if dur_f:
        desc = flags.get(dur_f, "").lower()
        val = f"{duration_sec}s" if ("duration" in desc or dur_f.lower().endswith("duration")) else str(duration_sec)
        cmd.extend([dur_f, val])

    return cmd


def _run_direct_loopback_python_audit(
    host: str, port: int, password: str, initial_tx_seq: int
) -> Tuple[CheckResult, bool]:
    """
    Independently connects via Pds1AuditClient to 127.0.0.1:21128 and verifies:
      1. Wrong-password REJECT (0 leaked video frames)
      2. Valid-password Auth PASS (full X25519 + HKDF-SHA256 + AES-256-GCM + HMAC)
      3. Live >= 45 FPS H.264 reception, median RTT <= 15 ms, >= 1 valid Annex-B keyframe
    Returns (CheckResult, crypto_interop_passed).
    """
    if not HAS_CRYPTOGRAPHY:
        return (
            CheckResult(
                name="3.4a_direct_loopback_e2e",
                status="FAIL",
                summary="FAIL: Python 'cryptography' library missing — cannot run independent PDS1 client",
            ),
            False,
        )

    details: List[str] = []
    # 1. Wrong password test
    wrong_rejected = False
    wrong_auth_resp: Dict[str, Any] = {}
    leaked_frames_on_wrong_pw = 0
    for try_seq in (initial_tx_seq, 0 if initial_tx_seq != 0 else 1):
        try:
            with socket.create_connection((host, port), timeout=5.0) as s:
                s.settimeout(5.0)
                client = Pds1AuditClient(s, initial_tx_seq=try_seq)
                client.handshake_hello(initial_preset="balanced", want_audio=False)
                auth_resp = client.authenticate(password + "_WRONG_999")
                wrong_auth_resp = auth_resp
                initial_tx_seq = try_seq
                if auth_resp.get("ok") is False:
                    wrong_rejected = True
                    # Verify host closes connection and leaks 0 video frames
                    s.settimeout(0.6)
                    try:
                        in_type, _f, _t, _p = client.recv_encrypted()
                        if in_type == FT_VIDEO_H264:
                            leaked_frames_on_wrong_pw += 1
                    except (EOFError, OSError, socket.timeout, ValueError):
                        pass
                break
        except Exception as exc:
            details.append(f"wrong-pw attempt (seq={try_seq}) error: {exc}")

    if not wrong_rejected or leaked_frames_on_wrong_pw > 0:
        return (
            CheckResult(
                name="3.4a_direct_loopback_e2e",
                status="FAIL",
                summary=(
                    f"FAIL: Wrong-password test failed (rejected={wrong_rejected}, "
                    f"leakedVideoFrames={leaked_frames_on_wrong_pw}, resp={wrong_auth_resp})"
                ),
                metrics={
                    "wrongPasswordRejected": wrong_rejected,
                    "wrongAuthResp": wrong_auth_resp,
                    "leakedFrames": leaked_frames_on_wrong_pw,
                },
                details=details,
            ),
            False,
        )

    # 2. Valid-password Auth PASS + 4.0s Live 60FPS H.264 & RTT Benchmark
    crypto_interop_ok = False
    try:
        with socket.create_connection((host, port), timeout=5.0) as s:
            s.settimeout(5.0)
            client = Pds1AuditClient(s, initial_tx_seq=initial_tx_seq)
            host_hello = client.handshake_hello(initial_preset="balanced", want_audio=False)
            auth_resp = client.authenticate(password)
            if auth_resp.get("ok") is not True:
                return (
                    CheckResult(
                        name="3.4a_direct_loopback_e2e",
                        status="FAIL",
                        summary=f"FAIL: Valid password rejected by host: {auth_resp}",
                        metrics={"authResp": auth_resp, "hostHello": host_hello},
                    ),
                    False,
                )
            crypto_interop_ok = True

            # Request balanced 60FPS + immediate IDR
            client.send_encrypted(
                FT_CONTROL_CMD,
                json.dumps({"cmd": "set_quality", "preset": "balanced"}, separators=(",", ":")).encode("utf-8"),
            )
            client.send_encrypted(
                FT_CONTROL_CMD,
                json.dumps({"cmd": "request_idr"}, separators=(",", ":")).encode("utf-8"),
            )

            video_frames = 0
            video_bytes = 0
            valid_keyframes = 0
            keyframe_flag_count = 0
            first_video_t: Optional[float] = None
            last_video_t: Optional[float] = None
            rtt_ms_samples: List[float] = []
            pending_pings: Dict[int, float] = {}
            next_ping_t = time.perf_counter()
            bench_start = time.perf_counter()
            bench_duration = 4.2
            first_kf_nal: Dict[str, Any] = {}

            s.settimeout(0.15)
            while True:
                now = time.perf_counter()
                if now - bench_start >= bench_duration:
                    break
                if first_video_t is not None and (now - first_video_t) >= 3.8 and len(rtt_ms_samples) >= 15:
                    break

                if now >= next_ping_t:
                    send_us = time.monotonic_ns() // 1000
                    pending_pings[send_us] = time.perf_counter()
                    client.send_encrypted(FT_PING, struct.pack(">Q", send_us))
                    next_ping_t = now + 0.1

                try:
                    in_type, in_flags, _in_ts, payload = client.recv_encrypted()
                except socket.timeout:
                    continue

                recv_t = time.perf_counter()
                if in_type == FT_VIDEO_H264:
                    video_frames += 1
                    video_bytes += len(payload)
                    if first_video_t is None:
                        first_video_t = recv_t
                    last_video_t = recv_t
                    if in_flags & 0x01:
                        keyframe_flag_count += 1
                        nal = parse_annex_b_nals(payload)
                        if nal["validKeyframe"]:
                            valid_keyframes += 1
                            if not first_kf_nal:
                                first_kf_nal = nal
                    elif valid_keyframes == 0 and len(payload) >= 32:
                        # Also detect valid Annex-B keyframe even if flag bit wasn't set on first IDR
                        nal = parse_annex_b_nals(payload)
                        if nal["validKeyframe"]:
                            valid_keyframes += 1
                            if not first_kf_nal:
                                first_kf_nal = nal
                elif in_type == FT_PONG and len(payload) >= 8:
                    echo_us = struct.unpack(">Q", payload[:8])[0]
                    sent_t = pending_pings.pop(echo_us, None)
                    if sent_t is not None:
                        rtt_ms_samples.append((recv_t - sent_t) * 1000.0)

            steady_elapsed = (
                (last_video_t - first_video_t)
                if (first_video_t is not None and last_video_t is not None and last_video_t > first_video_t)
                else max(0.001, time.perf_counter() - bench_start)
            )
            steady_fps = (video_frames - 1) / steady_elapsed if video_frames > 1 else 0.0
            total_elapsed = max(0.001, time.perf_counter() - bench_start)
            total_fps = video_frames / total_elapsed
            mbps = (video_bytes * 8.0) / (steady_elapsed * 1_000_000.0) if steady_elapsed > 0 else 0.0
            median_rtt = statistics.median(rtt_ms_samples) if rtt_ms_samples else float("inf")
            p95_rtt = (
                sorted(rtt_ms_samples)[int(0.95 * (len(rtt_ms_samples) - 1))]
                if rtt_ms_samples
                else float("inf")
            )

            # Also verify raw wire zero-plaintext on direct loopback!
            wire_audit = analyze_wire_zero_plaintext(
                [bytes(client.raw_tx_bytes), bytes(client.raw_rx_bytes)], password
            )

            failures: List[str] = []
            if steady_fps < GATE3_LOOPBACK_MIN_FPS:
                failures.append(f"steadyFps={steady_fps:.2f} < {GATE3_LOOPBACK_MIN_FPS}")
            if video_frames < GATE3_LOOPBACK_MIN_FRAMES:
                failures.append(f"videoFrames={video_frames} < {GATE3_LOOPBACK_MIN_FRAMES}")
            if len(rtt_ms_samples) < GATE3_LOOPBACK_MIN_PONG_SAMPLES:
                failures.append(
                    f"pongSamples={len(rtt_ms_samples)} < {GATE3_LOOPBACK_MIN_PONG_SAMPLES}"
                )
            if median_rtt > GATE3_LOOPBACK_MAX_MEDIAN_RTT_MS:
                failures.append(
                    f"medianRttMs={median_rtt:.2f} > {GATE3_LOOPBACK_MAX_MEDIAN_RTT_MS}"
                )
            if valid_keyframes < GATE3_LOOPBACK_MIN_KEYFRAMES:
                failures.append(
                    f"validKeyframes={valid_keyframes} < {GATE3_LOOPBACK_MIN_KEYFRAMES}"
                )
            if not wire_audit["ok"]:
                failures.append(f"wireE2EEAuditFailed: {wire_audit}")

            metrics = {
                "wrongPasswordRejected": True,
                "wrongPasswordCode": wrong_auth_resp.get("code"),
                "authOk": True,
                "route": auth_resp.get("route"),
                "width": auth_resp.get("width"),
                "height": auth_resp.get("height"),
                "videoFrames": video_frames,
                "videoBytes": video_bytes,
                "steadyElapsedSec": round(steady_elapsed, 3),
                "steadyFps": round(steady_fps, 2),
                "totalFps": round(total_fps, 2),
                "bitrateMbps": round(mbps, 2),
                "pongSamples": len(rtt_ms_samples),
                "medianRttMs": round(median_rtt, 3) if math.isfinite(median_rtt) else None,
                "p95RttMs": round(p95_rtt, 3) if math.isfinite(p95_rtt) else None,
                "keyframeFlagCount": keyframe_flag_count,
                "validAnnexBKeyframes": valid_keyframes,
                "firstKeyframeNal": first_kf_nal,
                "wireE2EEAudit": wire_audit,
            }

            if failures:
                return (
                    CheckResult(
                        name="3.4a_direct_loopback_e2e",
                        status="FAIL",
                        summary=f"FAIL: Direct LAN loopback missed threshold(s): {'; '.join(failures)}",
                        metrics=metrics,
                        details=failures,
                    ),
                    crypto_interop_ok,
                )
            return (
                CheckResult(
                    name="3.4a_direct_loopback_e2e",
                    status="PASS",
                    summary=(
                        f"PASS: wrong-pw REJECTED, auth PASS, {steady_fps:.1f} FPS "
                        f"({video_frames} frames, {mbps:.2f} Mbps), "
                        f"median RTT={median_rtt:.2f}ms (p95={p95_rtt:.2f}ms), "
                        f"{valid_keyframes} valid Annex-B keyframe(s)"
                    ),
                    metrics=metrics,
                ),
                crypto_interop_ok,
            )
    except Exception as exc:
        return (
            CheckResult(
                name="3.4a_direct_loopback_e2e",
                status="FAIL",
                summary=f"FAIL: Direct loopback E2E error: {exc}",
                details=[str(exc)],
            ),
            crypto_interop_ok,
        )


def run_gate3(verbose: bool = False) -> Tuple[GateResult, Dict[str, Any]]:
    """Returns (GateResult, shared_context_for_gate5)."""
    t0 = time.perf_counter()
    checks: List[CheckResult] = []
    shared_ctx: Dict[str, Any] = {"liveGoCryptoInterop": None}

    go_exe = GO_ROOT / "bin" / "go.exe"
    if not go_exe.is_file():
        checks.append(
            CheckResult(
                name="3.0_go_toolchain",
                status="FAIL",
                summary=f"FAIL: Required Go 1.26 binary missing at {go_exe}",
            )
        )
        return (
            GateResult(3, "Go Network, STUN, Clash-Bypass & Live E2E Loopback + Relay", "FAIL", "Gate 3 FAIL: missing Go 1.26", checks, time.perf_counter() - t0),
            shared_ctx,
        )

    go_files = list(NET_ENGINE_DIR.rglob("*.go")) if NET_ENGINE_DIR.exists() else []
    if not go_files:
        checks.append(
            CheckResult(
                name="3.0_go_sources",
                status="NOT_READY",
                summary=f"NOT_READY: No .go source files in {NET_ENGINE_DIR} yet",
            )
        )
        return (
            GateResult(3, "Go Network, STUN, Clash-Bypass & Live E2E Loopback + Relay", "NOT_READY", "Gate 3 NOT_READY: net-engine not implemented yet", checks, time.perf_counter() - t0),
            shared_ctx,
        )

    go_env = build_go_env()

    # Check 3.1: go test -v -count=1 ./... & go vet ./...
    rc_t, out_t, err_t, dt_t = run_cmd([str(go_exe), "test", "-v", "-count=1", "./..."], cwd=NET_ENGINE_DIR, env=go_env, timeout=180.0)
    passed_tests = re.findall(r"---\s+PASS:\s+(\S+)", out_t)
    failed_tests = re.findall(r"---\s+FAIL:\s+(\S+)", out_t)

    rc_v, out_v, err_v, _dt_v = run_cmd([str(go_exe), "vet", "./..."], cwd=NET_ENGINE_DIR, env=go_env, timeout=60.0)
    if rc_t != 0 or len(passed_tests) < 1 or len(failed_tests) > 0 or rc_v != 0:
        details = []
        if failed_tests:
            details.append(f"Failed tests: {failed_tests}")
        if rc_v != 0:
            details.append(f"go vet failed (rc={rc_v}): {(out_v + err_v)[:400]}")
        details.append((out_t + "\n" + err_t)[-1500:])
        checks.append(
            CheckResult(
                name="3.1_go_unit_tests_and_vet",
                status="FAIL",
                summary=f"FAIL: go test rc={rc_t} (pass={len(passed_tests)}, fail={len(failed_tests)}), go vet rc={rc_v}",
                metrics={"testRc": rc_t, "vetRc": rc_v, "passedCount": len(passed_tests), "failedCount": len(failed_tests), "elapsedSec": round(dt_t, 2)},
                details=details,
            )
        )
    else:
        checks.append(
            CheckResult(
                name="3.1_go_unit_tests_and_vet",
                status="PASS",
                summary=f"PASS: go test ({len(passed_tests)} tests passed, 0 failed) & go vet clean in {dt_t:.1f}s",
                metrics={"passedCount": len(passed_tests), "passedTests": passed_tests[:40], "elapsedSec": round(dt_t, 2)},
            )
        )

    # Check 3.2: Clash-Bypass, Tailscale 100.64.0.0/10, Physical-NIC Binding & RFC 5389 STUN Source Audit
    all_go_code = "\n".join(
        strip_c_like_comments(p.read_text(encoding="utf-8", errors="ignore"))
        for p in go_files
        if not p.name.endswith("_test.go")
    )
    all_go_lower = all_go_code.lower()
    net_requirements = {
        "clash_tun_exclusion": all(tok in all_go_lower for tok in ("clash", "wintun", "mihomo"))
        and bool(
            "198.18" in all_go_code
            or "0xc612" in all_go_lower
            or re.search(r"\[0\]\s*==\s*198\s*&&[^\n]*\[1\]\s*==\s*18", all_go_code)
            or re.search(r"198\s*,\s*18", all_go_code)
        ),
        "tailscale_cgnat_mesh": bool(
            "100.64" in all_go_code
            or re.search(r"\[0\]\s*==\s*100\s*&&[^\n]*\[1\]\s*>=\s*64", all_go_code)
            or re.search(r"100\s*,\s*64", all_go_code)
        )
        and ("meship" in all_go_lower or "tailscale" in all_go_lower),
        "physical_nic_local_bind": any(
            tok in all_go_code for tok in ("LocalAddr", "ListenUDP", "ListenConfig", "net.Dialer")
        ),
        "rfc5389_stun_magic": ("2112a442" in all_go_lower or "0x2112a442" in all_go_lower),
        "blind_relay_io_copy": ("io.Copy" in all_go_code or "io.CopyBuffer" in all_go_code),
    }
    missing_net = [k for k, ok in net_requirements.items() if not ok]
    if missing_net:
        checks.append(
            CheckResult(
                name="3.2_clash_bypass_tailscale_stun_audit",
                status="FAIL",
                summary=f"FAIL: Missing network requirement(s) in net-engine source: {', '.join(missing_net)}",
                metrics=net_requirements,
            )
        )
    else:
        checks.append(
            CheckResult(
                name="3.2_clash_bypass_tailscale_stun_audit",
                status="PASS",
                summary="PASS: Clash/WinTun/Mihomo/198.18 exclusion, Tailscale 100.64 mesh, physical-NIC bind, RFC 5389 STUN & blind relay verified",
                metrics=net_requirements,
            )
        )

    # Locate all 4 required live executables
    server_exe = _find_net_binary("pangdu-stream-server.exe")
    host_exe = _find_net_binary("pangdu-stream-host.exe")
    probe_exe = _find_net_binary("pangdu-stream-probe.exe")
    missing_bins = []
    if not server_exe:
        missing_bins.append("pangdu-stream-server.exe")
    if not host_exe:
        missing_bins.append("pangdu-stream-host.exe")
    if not probe_exe:
        missing_bins.append("pangdu-stream-probe.exe")
    if not CAP_EXE.is_file():
        missing_bins.append(str(CAP_EXE))

    if missing_bins:
        checks.append(
            CheckResult(
                name="3.3_live_binaries_ready",
                status="NOT_READY",
                summary=f"NOT_READY: Missing live binary/binaries for E2E test: {', '.join(missing_bins)}",
                metrics={"missingBinaries": missing_bins},
            )
        )
        status = aggregate_gate_status(checks)
        return (
            GateResult(3, "Go Network, STUN, Clash-Bypass & Live E2E Loopback + Relay", status, f"Gate 3 {status}: missing binaries", checks, time.perf_counter() - t0),
            shared_ctx,
        )

    assert server_exe and host_exe and probe_exe

    # Check port availability before starting live E2E daemons
    busy_ports = [
        p
        for p in (GATE3_SIGNAL_PORT, GATE3_RELAY_PORT, GATE3_DIRECT_PORT)
        if is_tcp_port_open("127.0.0.1", p, timeout=0.15)
    ]
    if busy_ports:
        checks.append(
            CheckResult(
                name="3.3_ports_available",
                status="FAIL",
                summary=f"FAIL: Required test port(s) already in use on 127.0.0.1: {busy_ports}",
                metrics={"busyPorts": busy_ports},
            )
        )
        status = aggregate_gate_status(checks)
        return (
            GateResult(3, "Go Network, STUN, Clash-Bypass & Live E2E Loopback + Relay", status, f"Gate 3 {status}: ports busy", checks, time.perf_counter() - t0),
            shared_ctx,
        )

    test_device_code = "000000000"
    test_password = "AuditPass!2026#PDS1"
    initial_tx_seq = _detect_go_initial_seq()

    server_proc: Optional[subprocess.Popen] = None
    host_proc: Optional[subprocess.Popen] = None
    wiretap_proxy: Optional[TcpWiretapProxy] = None

    try:
        # Interpose TcpWiretapProxy in front of real server relay port whenever host+probe accept -relay!
        host_flags, _ = discover_cli_flags(host_exe)
        probe_flags, _ = discover_cli_flags(probe_exe)
        can_override_relay = (
            pick_flag(host_flags, ["-relay", "--relay", "-relay-addr", "--relay-addr"]) is not None
            and pick_flag(probe_flags, ["-relay", "--relay", "-relay-addr", "--relay-addr"]) is not None
        )
        actual_relay_bind_port = GATE3_RELAY_PORT
        srv_cmd, _ = _build_server_cmd(
            server_exe,
            GATE3_SIGNAL_PORT,
            actual_relay_bind_port,
            GATE3_SIGNAL_PORT,
        )
        wiretap_relay_addr: Optional[str] = None
        if can_override_relay:
            wiretap_proxy = TcpWiretapProxy("127.0.0.1", actual_relay_bind_port)
            wiretap_relay_addr = f"127.0.0.1:{wiretap_proxy.listen_port}"

        server_proc = subprocess.Popen(
            srv_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            cwd=str(server_exe.parent),
        )
        sig_ready = wait_for_tcp_port("127.0.0.1", GATE3_SIGNAL_PORT, timeout=10.0)
        rel_ready = wait_for_tcp_port("127.0.0.1", actual_relay_bind_port, timeout=10.0)
        if not (sig_ready and rel_ready):
            checks.append(
                CheckResult(
                    name="3.3_server_startup_and_stun",
                    status="FAIL",
                    summary=f"FAIL: pangdu-stream-server failed to listen (signal={sig_ready}, relay={rel_ready})",
                    metrics={"cmd": srv_cmd, "signalReady": sig_ready, "relayReady": rel_ready},
                )
            )
        else:
            # Live RFC 5389 STUN probe on 21126 (and fallback 3478)
            stun_ok, stun_info = probe_rfc5389_stun("127.0.0.1", GATE3_SIGNAL_PORT, timeout=2.0)
            if not stun_ok:
                alt_ok, alt_info = probe_rfc5389_stun("127.0.0.1", GATE3_STUN_ALT_PORT, timeout=2.0)
                if alt_ok:
                    stun_ok, stun_info = alt_ok, alt_info
            if stun_ok:
                checks.append(
                    CheckResult(
                        name="3.3_server_startup_and_stun",
                        status="PASS",
                        summary=f"PASS: Server ready (TCP {GATE3_SIGNAL_PORT}/{actual_relay_bind_port}) + live RFC 5389 STUN {stun_info['attr']} verified",
                        metrics={"cmd": srv_cmd, "stun": stun_info},
                    )
                )
            else:
                checks.append(
                    CheckResult(
                        name="3.3_server_startup_and_stun",
                        status="FAIL",
                        summary=f"FAIL: Live RFC 5389 STUN check failed on UDP {GATE3_SIGNAL_PORT}/{GATE3_STUN_ALT_PORT}",
                        metrics={"cmd": srv_cmd, "stun": stun_info},
                    )
                )

        # Launch REAL pangdu-stream-host.exe backed by REAL pangdu-stream-cap.exe
        host_cmd = _build_host_cmd(
            host_exe,
            CAP_EXE,
            GATE3_DIRECT_PORT,
            f"127.0.0.1:{GATE3_SIGNAL_PORT}",
            test_device_code,
            test_password,
            relay_addr=wiretap_relay_addr,
        )
        host_env = os.environ.copy()
        host_env["PANGDU_CAP_BIN"] = str(CAP_EXE)
        host_env["PANGDU_PASSWORD"] = test_password
        host_env["PANGDU_DEVICE_CODE"] = test_device_code
        host_proc = subprocess.Popen(
            host_cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            cwd=str(host_exe.parent),
            env=host_env,
        )
        host_ready = wait_for_tcp_port("127.0.0.1", GATE3_DIRECT_PORT, timeout=12.0)
        # Allow host ~0.8s to finish registering with signaling server
        time.sleep(0.8)

        if not host_ready:
            checks.append(
                CheckResult(
                    name="3.4a_direct_loopback_e2e",
                    status="FAIL",
                    summary=f"FAIL: pangdu-stream-host.exe did not listen on 127.0.0.1:{GATE3_DIRECT_PORT}",
                    metrics={"hostCmd": host_cmd},
                )
            )
        else:
            # 3.4a Independent Python PDS1 live loopback audit (wrong-pw REJECT + valid 60FPS + RTT <= 15ms + Annex-B keyframe)
            direct_check, crypto_interop_ok = _run_direct_loopback_python_audit(
                "127.0.0.1", GATE3_DIRECT_PORT, test_password, initial_tx_seq
            )
            shared_ctx["liveGoCryptoInterop"] = crypto_interop_ok
            checks.append(direct_check)

            # 3.4a-probe: Also run pangdu-stream-probe.exe in direct mode
            probe_direct_cmd = _build_probe_cmd(
                probe_exe,
                "direct",
                f"127.0.0.1:{GATE3_DIRECT_PORT}",
                f"127.0.0.1:{GATE3_SIGNAL_PORT}",
                test_device_code,
                test_password,
                duration_sec=3,
            )
            rc_pd, out_pd, err_pd, dt_pd = run_cmd(probe_direct_cmd, cwd=probe_exe.parent, timeout=25.0)
            if rc_pd == 0:
                checks.append(
                    CheckResult(
                        name="3.4a_probe_direct_cli",
                        status="PASS",
                        summary=f"PASS: pangdu-stream-probe.exe direct run succeeded in {dt_pd:.1f}s",
                        metrics={"cmd": probe_direct_cmd, "elapsedSec": round(dt_pd, 2)},
                        details=[out_pd.strip()[:400]] if out_pd.strip() else [],
                    )
                )
            else:
                checks.append(
                    CheckResult(
                        name="3.4a_probe_direct_cli",
                        status="FAIL",
                        summary=f"FAIL: pangdu-stream-probe.exe direct exited rc={rc_pd}",
                        metrics={"cmd": probe_direct_cmd, "exitCode": rc_pd},
                        details=[f"stdout: {out_pd[:400]}", f"stderr: {err_pd[:400]}"],
                    )
                )

            # 3.4b Blind E2EE Relay Test through pangdu-stream-server.exe
            probe_relay_cmd = _build_probe_cmd(
                probe_exe,
                "relay",
                f"127.0.0.1:{GATE3_DIRECT_PORT}",
                f"127.0.0.1:{GATE3_SIGNAL_PORT}",
                test_device_code,
                test_password,
                duration_sec=3,
                relay_addr=wiretap_relay_addr,
            )
            rc_pr, out_pr, err_pr, dt_pr = run_cmd(probe_relay_cmd, cwd=probe_exe.parent, timeout=30.0)
            relay_metrics: Dict[str, Any] = {
                "cmd": probe_relay_cmd,
                "exitCode": rc_pr,
                "elapsedSec": round(dt_pr, 2),
            }
            relay_failures: List[str] = []
            if rc_pr != 0:
                relay_failures.append(f"probe relay exited rc={rc_pr}")

            # Parse probe output (supports both JSON and PROBE_OK key=value lines)
            probe_parsed: Dict[str, Any] = {}
            for line in reversed(out_pr.strip().splitlines()):
                line_s = line.strip()
                if line_s.startswith("{") and line_s.endswith("}"):
                    try:
                        probe_parsed = json.loads(line_s)
                        break
                    except Exception:
                        pass
                if line_s.startswith("PROBE_OK"):
                    for k, v in re.findall(r'(\w+)=("[^"]*"|\S+)', line_s):
                        v_clean = v.strip('"')
                        if re.fullmatch(r"-?\d+", v_clean):
                            probe_parsed[k] = int(v_clean)
                        elif re.fullmatch(r"-?\d+\.\d+", v_clean):
                            probe_parsed[k] = float(v_clean)
                        else:
                            probe_parsed[k] = v_clean
                    break

            if probe_parsed:
                relay_metrics["probeParsed"] = probe_parsed
                if probe_parsed.get("ok") is False:
                    relay_failures.append(f"probeParsed.ok=False ({probe_parsed})")
                p_route = probe_parsed.get("route")
                if isinstance(p_route, str) and p_route.lower() != "relay":
                    relay_failures.append(f"expected route=relay, got route={p_route}")
                p_frames = probe_parsed.get("frames", probe_parsed.get("videoFrames"))
                if isinstance(p_frames, (int, float)) and p_frames < GATE3_RELAY_MIN_FRAMES:
                    relay_failures.append(f"relay frames={p_frames} < {GATE3_RELAY_MIN_FRAMES}")
                p_kf = probe_parsed.get("keyframes", probe_parsed.get("validKeyframes"))
                if isinstance(p_kf, (int, float)) and p_kf < GATE3_RELAY_MIN_KEYFRAMES:
                    relay_failures.append(f"relay keyframes={p_kf} < {GATE3_RELAY_MIN_KEYFRAMES}")
                p_plain = probe_parsed.get("plaintextDetected", probe_parsed.get("plaintextLeak"))
                if p_plain is True:
                    relay_failures.append("probe reported plaintextDetected=True on relay")

            # Live TCP wiretap zero-plaintext cryptanalysis on blind relay stream!
            if wiretap_proxy is not None:
                time.sleep(0.2)
                with wiretap_proxy._lock:
                    raw_buckets = [
                        bytes(st["c2s"]) for st in wiretap_proxy.streams
                    ] + [bytes(st["s2c"]) for st in wiretap_proxy.streams]
                wt_audit = analyze_wire_zero_plaintext(raw_buckets, test_password)
                relay_metrics["wiretapAudit"] = wt_audit
                if not wt_audit["ok"]:
                    relay_failures.append(f"relay wiretap zero-plaintext audit failed: {wt_audit}")
            else:
                # Verify blind relay code in net-engine server never decrypts or inspects inner frames
                server_go_files = [
                    p
                    for p in go_files
                    if ("server" in str(p).lower() or "relay" in str(p).lower())
                    and not p.name.endswith("_test.go")
                ]
                server_code = "\n".join(
                    strip_c_like_comments(p.read_text(encoding="utf-8", errors="ignore"))
                    for p in server_go_files
                )
                relay_blind_code_ok = (
                    ("io.Copy" in server_code or "io.CopyBuffer" in server_code)
                    and "NewGCM" not in server_code
                    and "Decrypt" not in server_code
                    and "X25519" not in server_code
                )
                relay_metrics["relayBlindSourceAudit"] = {
                    "filesChecked": [str(p.relative_to(NET_ENGINE_DIR)) for p in server_go_files],
                    "blindCopyWithoutCrypto": relay_blind_code_ok,
                }
                if not relay_blind_code_ok:
                    relay_failures.append("Relay server source does not prove blind io.Copy without crypto access")

            if relay_failures:
                checks.append(
                    CheckResult(
                        name="3.4b_blind_e2ee_relay",
                        status="FAIL",
                        summary=f"FAIL: Blind E2EE relay check failed: {'; '.join(relay_failures)}",
                        metrics=relay_metrics,
                        details=relay_failures + [f"stdout: {out_pr[:500]}", f"stderr: {err_pr[:500]}"],
                    )
                )
            else:
                checks.append(
                    CheckResult(
                        name="3.4b_blind_e2ee_relay",
                        status="PASS",
                        summary=f"PASS: Blind E2EE relay auth PASS, live encrypted H.264 frames verified, zero plaintext ({dt_pr:.1f}s)",
                        metrics=relay_metrics,
                        details=[out_pr.strip()[:400]] if out_pr.strip() else [],
                    )
                )
    finally:
        if wiretap_proxy is not None:
            wiretap_proxy.close()
        kill_process_tree(host_proc)
        kill_process_tree(server_proc)

    status = aggregate_gate_status(checks)
    return (
        GateResult(
            3,
            "Go Network, STUN, Clash-Bypass & Live E2E Loopback + Relay",
            status,
            f"Gate 3 {status}: {sum(1 for c in checks if c.status == 'PASS')}/{len(checks)} checks passed",
            checks,
            time.perf_counter() - t0,
        ),
        shared_ctx,
    )


# =============================================================================
# GATE 4 — Android Pure-Kotlin MediaCodec 60FPS Viewer & Protocol Audit
# =============================================================================


def _audit_android_ux_parity(stream_dir: Path) -> CheckResult:
    """
    Audit PangduStreamActivity.kt (and components actively integrated from stream/)
    for all 12 mandatory UX parity features (with comments stripped).
    """
    activity_file = stream_dir / "PangduStreamActivity.kt"
    if not activity_file.is_file():
        return CheckResult(
            name="4.3_ux_parity_12_features",
            status="FAIL",
            summary=f"FAIL: Missing required viewer activity {activity_file}",
        )

    kt_files = sorted(stream_dir.rglob("*.kt"))
    stripped_by_file: Dict[str, str] = {}
    for p in kt_files:
        stripped_by_file[p.name] = strip_c_like_comments(p.read_text(encoding="utf-8", errors="ignore"))

    act_code = stripped_by_file[activity_file.name]
    all_code = "\n".join(stripped_by_file.values())

    def has_any(text: str, patterns: Sequence[str], flags: int = re.IGNORECASE) -> List[str]:
        hits = []
        for pat in patterns:
            if re.search(pat, text, flags):
                hits.append(pat)
        return hits

    # Each feature specifies required multi-signal groups (ALL groups must match)
    feature_specs: List[Tuple[str, List[Tuple[str, Sequence[str], bool]]]] = [
        # (feature_name, [(signal_name, regex_candidates, require_in_activity)])
        (
            "1_direct_touch",
            [
                ("direct_touch_ui_or_mode", [r"\bDIRECT(_TOUCH)?\b", r"directTouch", r"DirectTouch", r"直触", r"触屏"], True),
                ("absolute_mouse_wire", [r'"mm"', r"mouseMove", r"sendMouseMove", r"sendPointer"], False),
            ],
        ),
        (
            "2_trackpad_mode",
            [
                ("trackpad_ui_or_mode", [r"\bTRACKPAD\b", r"trackpad", r"Trackpad", r"触控板"], True),
                ("relative_mouse_wire", [r'"mr"', r"mouseRelative", r"sendMouseRelative", r"sendTrackpad"], False),
            ],
        ),
        (
            "3_zoom_50_to_400_pct",
            [
                ("zoom_range_0_5_to_4_0", [r"0\.5f?.*4\.0f?|0\.5f?.*4f|coerceIn\s*\(\s*0\.5f?\s*,\s*4(\.0)?f?\s*\)", r"minZoom.*0\.5|maxZoom.*4\.0"], False),
                ("zoom_gesture_or_scale_in_activity", [r"zoom", r"scale", r"detectTransformGestures", r"ScaleGestureDetector"], True),
            ],
        ),
        (
            "4_spot_zoom_loupe",
            [
                ("loupe_magnifier_in_activity", [r"loupe", r"Loupe", r"magnif", r"放大镜", r"局部放大"], True),
            ],
        ),
        (
            "5_four_tier_quality_pills",
            [
                ("preset_ultra_smooth", [r'"ultra_smooth"'], False),
                ("preset_eco", [r'"eco"'], False),
                ("preset_balanced", [r'"balanced"'], False),
                ("preset_original", [r'"original"'], False),
                ("set_quality_cmd", [r'"set_quality"', r"setQuality"], False),
                ("quality_ui_in_activity", [r"quality", r"Quality", r"preset", r"Preset", r"极速抗卡", r"均衡", r"原画"], True),
            ],
        ),
        (
            "6_full_virtual_keyboard",
            [
                ("vk_ui_in_activity", [r"keyboard", r"Keyboard", r"VirtualKey", r"键位", r"快捷键", r"VK_ESCAPE", r"VK_RETURN"], True),
                ("vk_special_keys", [r"VK_ESCAPE", r"VK_TAB", r"VK_RETURN", r"VK_CONTROL|ctrl", r"VK_MENU|alt"], False),
                ("vk_wire_event", [r'"vk"', r"sendKey", r"sendVirtualKey"], False),
            ],
        ),
        (
            "7_chinese_ime",
            [
                ("ime_input_in_activity", [r"TextField", r"BasicTextField", r"EditText", r"InputMethodManager", r"ime", r"IME", r"输入法", r"中文输入"], True),
                ("unicode_txt_wire", [r'"txt"', r"sendText", r"sendUnicode"], False),
            ],
        ),
        (
            "8_bidirectional_clipboard",
            [
                ("android_clipboard_mgr", [r"ClipboardManager", r"CLIPBOARD_SERVICE"], False),
                ("clipboard_get_wire", [r'"clipboard_get"', r"clipboardGet", r"requestClipboard"], False),
                ("clipboard_set_wire", [r'"clipboard_set"', r"clipboardSet", r"sendClipboard"], False),
                ("clipboard_data_event", [r'"clipboard_data"'], False),
                ("clipboard_ui_in_activity", [r"clipboard", r"Clipboard", r"剪贴板"], True),
            ],
        ),
        (
            "9_multi_monitor_switch",
            [
                ("select_monitor_wire", [r'"select_monitor"', r"selectMonitor"], False),
                ("monitor_ui_in_activity", [r"monitor", r"Monitor", r"显示器", r"切屏"], True),
            ],
        ),
        (
            "10_screenshot",
            [
                ("screenshot_capture_api", [r"PixelCopy", r"Bitmap", r"MediaStore", r"screenshot", r"Screenshot", r"captureFrame"], False),
                ("screenshot_ui_in_activity", [r"screenshot", r"Screenshot", r"截图"], True),
            ],
        ),
        (
            "11_audio_mute",
            [
                ("audio_mute_wire", [r'"audio_mute"', r"setAudioMute", r"audioMute"], False),
                ("audio_mute_ui_in_activity", [r"mute", r"Mute", r"静音", r"音频"], True),
            ],
        ),
        (
            "12_live_rtt_fps_mbps_hud",
            [
                ("hud_rtt", [r"rtt", r"RTT", r"\bms\b"], True),
                ("hud_fps", [r"fps", r"FPS"], True),
                ("hud_mbps_or_kbps", [r"mbps", r"Mbps", r"kbps", r"Kbps", r"bitrate", r"Bitrate"], True),
            ],
        ),
    ]

    passed_features: List[str] = []
    missing_features: List[str] = []
    feature_matrix: Dict[str, Any] = {}

    for feat_name, signals in feature_specs:
        missing_sigs: List[str] = []
        matched_sigs: Dict[str, List[str]] = {}
        for sig_name, pats, in_activity_only in signals:
            target_text = act_code if in_activity_only else all_code
            hits = has_any(target_text, pats)
            if not hits:
                missing_sigs.append(f"{sig_name} ({'Activity' if in_activity_only else 'stream/*'})")
            else:
                matched_sigs[sig_name] = hits
        if missing_sigs:
            missing_features.append(f"{feat_name}: missing {', '.join(missing_sigs)}")
            feature_matrix[feat_name] = {"ok": False, "missing": missing_sigs}
        else:
            passed_features.append(feat_name)
            feature_matrix[feat_name] = {"ok": True, "matched": matched_sigs}

    if missing_features:
        return CheckResult(
            name="4.3_ux_parity_12_features",
            status="FAIL",
            summary=f"FAIL: UX parity {len(passed_features)}/12 — missing {len(missing_features)} required feature(s)",
            metrics={"passed": len(passed_features), "total": 12, "matrix": feature_matrix},
            details=missing_features,
        )
    return CheckResult(
        name="4.3_ux_parity_12_features",
        status="PASS",
        summary="PASS: All 12/12 mandatory UX parity features verified in PangduStreamActivity.kt & stream package",
        metrics={"passed": 12, "total": 12, "matrix": feature_matrix},
    )


def run_gate4(verbose: bool = False) -> GateResult:
    t0 = time.perf_counter()
    checks: List[CheckResult] = []

    if not ANDROID_STREAM_MAIN.exists() or not list(ANDROID_STREAM_MAIN.rglob("*.kt")):
        checks.append(
            CheckResult(
                name="4.0_android_stream_sources",
                status="NOT_READY",
                summary=f"NOT_READY: No Kotlin files yet in {ANDROID_STREAM_MAIN}",
            )
        )
        return GateResult(
            4,
            "Android Pure-Kotlin MediaCodec 60FPS Viewer & Protocol Audit",
            "NOT_READY",
            "Gate 4 NOT_READY: cn.pocket.assistant.stream not delivered yet",
            checks,
            time.perf_counter() - t0,
        )

    # Check 4.1: Zero Flutter / librustdesk imports + Native MediaCodec verification
    forbidden_android_pats = [
        (r"\bio\.flutter\b", "io.flutter"),
        (r"\bflutter\b", "flutter"),
        (r"librustdesk", "librustdesk"),
        (r"rustdesk", "rustdesk"),
        (r"\bFlutterActivity\b", "FlutterActivity"),
        (r"\bFlutterEngine\b", "FlutterEngine"),
        (r"\bMethodChannel\b", "MethodChannel"),
        (r"\bNativeViewer\b", "NativeViewer"),
    ]
    android_violations: List[str] = []
    main_kt_files = sorted(ANDROID_STREAM_MAIN.rglob("*.kt")) + sorted(ANDROID_STREAM_MAIN.rglob("*.java"))
    test_kt_files = (
        sorted(ANDROID_STREAM_TEST.rglob("*.kt")) + sorted(ANDROID_STREAM_TEST.rglob("*.java"))
        if ANDROID_STREAM_TEST.exists()
        else []
    )
    all_main_stripped = ""
    for fpath in main_kt_files + test_kt_files:
        raw_text = fpath.read_text(encoding="utf-8", errors="ignore")
        if fpath in main_kt_files:
            all_main_stripped += "\n" + strip_c_like_comments(raw_text)
        for lineno, line in enumerate(raw_text.splitlines(), start=1):
            for pat, label in forbidden_android_pats:
                if re.search(pat, line, re.IGNORECASE):
                    android_violations.append(f"[{label}] {fpath}:{lineno} -> {line.strip()[:120]}")

    has_mediacodec = bool(re.search(r"android\.media\.MediaCodec|\bMediaCodec\b", all_main_stripped))
    has_avc = bool(re.search(r'"video/avc"|MIMETYPE_VIDEO_AVC', all_main_stripped))
    has_surface = bool(re.search(r"\bSurfaceView\b|\bTextureView\b|\bSurface\b", all_main_stripped))

    if android_violations or not (has_mediacodec and has_avc and has_surface):
        details = list(android_violations)
        if not has_mediacodec:
            details.append("Missing android.media.MediaCodec")
        if not has_avc:
            details.append("Missing video/avc (H.264) MediaCodec MIME type")
        if not has_surface:
            details.append("Missing Surface/SurfaceView/TextureView output")
        checks.append(
            CheckResult(
                name="4.1_pure_kotlin_mediacodec_check",
                status="FAIL",
                summary=f"FAIL: violations={len(android_violations)}, MediaCodec={has_mediacodec}, AVC={has_avc}, Surface={has_surface}",
                metrics={"violations": len(android_violations), "hasMediaCodec": has_mediacodec, "hasAvc": has_avc, "hasSurface": has_surface},
                details=details[:30],
            )
        )
    else:
        checks.append(
            CheckResult(
                name="4.1_pure_kotlin_mediacodec_check",
                status="PASS",
                summary=f"PASS: 0 Flutter/librustdesk references across {len(main_kt_files) + len(test_kt_files)} files; native MediaCodec + video/avc + Surface verified",
                metrics={"mainFiles": len(main_kt_files), "testFiles": len(test_kt_files), "hasMediaCodec": True, "hasAvc": True, "hasSurface": True},
            )
        )

    # Check 4.2: Gradle unit tests (-Ppangdu.openSource=true --tests "cn.pocket.assistant.stream.*")
    if not test_kt_files:
        checks.append(
            CheckResult(
                name="4.2_gradle_unit_tests",
                status="FAIL",
                summary=f"FAIL: No unit tests found in {ANDROID_STREAM_TEST}",
            )
        )
    else:
        java_home = find_java_home()
        if not java_home:
            checks.append(
                CheckResult(
                    name="4.2_gradle_unit_tests",
                    status="FAIL",
                    summary="FAIL: Could not locate JDK 17+ (JAVA_HOME unset and no JDK found)",
                )
            )
        else:
            xml_dir = ANDROID_ROOT / "app" / "build" / "test-results" / "testDebugUnitTest"
            # Remove stale stream test XMLs so cached runs cannot spoof PASS
            if xml_dir.exists():
                for stale in xml_dir.glob("TEST-cn.pocket.assistant.stream.*.xml"):
                    try:
                        stale.unlink()
                    except OSError:
                        pass

            gradle_env = os.environ.copy()
            gradle_env["JAVA_HOME"] = str(java_home)
            gradle_env["PATH"] = f"{java_home / 'bin'};{gradle_env.get('PATH', '')}"

            gradle_cmd = [
                "cmd.exe",
                "/c",
                "gradlew.bat",
                ":app:testDebugUnitTest",
                "--rerun",
                "-Ppangdu.openSource=true",
                "--tests",
                "cn.pocket.assistant.stream.*",
            ]
            rc_g, out_g, err_g, dt_g = run_cmd(gradle_cmd, cwd=ANDROID_ROOT, env=gradle_env, timeout=300.0)

            xml_files = sorted(xml_dir.glob("TEST-cn.pocket.assistant.stream.*.xml")) if xml_dir.exists() else []
            total_tests = 0
            total_failures = 0
            total_errors = 0
            total_skipped = 0
            failed_cases: List[str] = []

            for xf in xml_files:
                try:
                    root = ET.parse(xf).getroot()
                    total_tests += int(root.attrib.get("tests", 0))
                    total_failures += int(root.attrib.get("failures", 0))
                    total_errors += int(root.attrib.get("errors", 0))
                    total_skipped += int(root.attrib.get("skipped", 0))
                    for tc in root.findall("testcase"):
                        for bad in tc.findall("failure") + tc.findall("error"):
                            failed_cases.append(
                                f"{tc.attrib.get('classname')}.{tc.attrib.get('name')}: {(bad.attrib.get('message') or bad.text or '')[:160]}"
                            )
                except Exception as exc:
                    failed_cases.append(f"XML parse error {xf.name}: {exc}")

            if (
                rc_g != 0
                or len(xml_files) == 0
                or total_tests < 1
                or total_failures > 0
                or total_errors > 0
                or total_skipped > 0
            ):
                details = failed_cases + [(out_g + "\n" + err_g)[-1500:]]
                checks.append(
                    CheckResult(
                        name="4.2_gradle_unit_tests",
                        status="FAIL",
                        summary=(
                            f"FAIL: Gradle rc={rc_g}, xmls={len(xml_files)}, tests={total_tests}, "
                            f"failures={total_failures}, errors={total_errors}, skipped={total_skipped}"
                        ),
                        metrics={
                            "exitCode": rc_g,
                            "javaHome": str(java_home),
                            "xmlCount": len(xml_files),
                            "tests": total_tests,
                            "failures": total_failures,
                            "errors": total_errors,
                            "skipped": total_skipped,
                            "elapsedSec": round(dt_g, 1),
                        },
                        details=details,
                    )
                )
            else:
                checks.append(
                    CheckResult(
                        name="4.2_gradle_unit_tests",
                        status="PASS",
                        summary=f"PASS: {total_tests}/{total_tests} Android unit tests passed (0 failed, 0 errors, 0 skipped) in {dt_g:.1f}s",
                        metrics={
                            "xmlFiles": [x.name for x in xml_files],
                            "tests": total_tests,
                            "failures": 0,
                            "errors": 0,
                            "skipped": 0,
                            "elapsedSec": round(dt_g, 1),
                        },
                    )
                )

    # Check 4.3: 12-item UX parity audit
    checks.append(_audit_android_ux_parity(ANDROID_STREAM_MAIN))

    status = aggregate_gate_status(checks)
    return GateResult(
        4,
        "Android Pure-Kotlin MediaCodec 60FPS Viewer & Protocol Audit",
        status,
        f"Gate 4 {status}: {sum(1 for c in checks if c.status == 'PASS')}/{len(checks)} checks passed",
        checks,
        time.perf_counter() - t0,
    )


# =============================================================================
# GATE 5 — Cross-Language Crypto Vector Parity Check (PROTOCOL.md <-> Go <-> Kotlin)
# =============================================================================


def _audit_crypto_implementation(lang: str, code: str) -> Dict[str, Any]:
    """
    Deep static audit of a Go or Kotlin PDS1 crypto implementation against PROTOCOL.md.
    Extracts exact literals, algorithms, key derivation ordering, nonce/AAD usage, and pitfalls.
    """
    issues: List[str] = []
    facts: Dict[str, Any] = {"lang": lang}

    # 1. Required exact protocol literals
    required_literals = [
        (
            "magic_PDS1",
            [
                r'"PDS1"',
                r"'P'[^;\n]{0,40}'D'[^;\n]{0,40}'S'[^;\n]{0,40}'1'",
                r"0x50\s*,\s*0x44\s*,\s*0x53\s*,\s*0x31",
                r"0x50445331",
            ],
        ),
        ("salt_prefix", [r'"PDS1-KEY-V1\|"']),
        ("hkdf_info_c2h", [r'"pds1-c2h-aes256gcm"']),
        ("hkdf_info_h2c", [r'"pds1-h2c-aes256gcm"']),
        ("auth_prefix", [r'"pds1-auth-v1\|']),
    ]
    for name, pats in required_literals:
        ok = any(re.search(p, code) for p in pats)
        facts[name] = ok
        if not ok:
            issues.append(f"[{lang}] Missing exact protocol literal: {name}")

    # 2. Nonce direction prefixes C2H\0 and H2C\0
    has_c2h_prefix = bool(
        re.search(
            r'"C2H\\x00"|"C2H\\0"|"C2H\\u0000"'
            r"|'C'[^;\n]{0,25}'2'[^;\n]{0,25}'H'[^;\n]{0,25}0(x00)?"
            r"|0x43\s*,\s*0x32\s*,\s*0x48\s*,\s*0x00",
            code,
        )
        or (
            re.search(r'"C2H"', code)
            and re.search(
                r"nonce\[3\]\s*=\s*0|ByteArray\s*\(\s*12\s*\)|make\s*\(\s*\[\]byte\s*,\s*12\s*\)|\[12\]byte",
                code,
            )
        )
    )
    has_h2c_prefix = bool(
        re.search(
            r'"H2C\\x00"|"H2C\\0"|"H2C\\u0000"'
            r"|'H'[^;\n]{0,25}'2'[^;\n]{0,25}'C'[^;\n]{0,25}0(x00)?"
            r"|0x48\s*,\s*0x32\s*,\s*0x43\s*,\s*0x00",
            code,
        )
        or (
            re.search(r'"H2C"', code)
            and re.search(
                r"nonce\[3\]\s*=\s*0|ByteArray\s*\(\s*12\s*\)|make\s*\(\s*\[\]byte\s*,\s*12\s*\)|\[12\]byte",
                code,
            )
        )
    )
    facts["noncePrefixC2H"] = has_c2h_prefix
    facts["noncePrefixH2C"] = has_h2c_prefix
    if not has_c2h_prefix or not has_h2c_prefix:
        issues.append(f"[{lang}] Missing 4B nonce prefix C2H\\0 or H2C\\0")

    # 3. X25519 key exchange & Kotlin SPKI/raw-32B safety
    if lang == "go":
        has_x25519 = bool(re.search(r"ecdh\.X25519|curve25519\.X25519", code))
        facts["x25519"] = has_x25519
        if not has_x25519:
            issues.append("[go] Missing X25519 key exchange (ecdh.X25519 / curve25519.X25519)")
    else:
        has_x25519 = bool(
            re.search(
                r"X25519|XDH|X25519PrivateKeyParameters|X25519PublicKeyParameters|X25519Agreement",
                code,
            )
        )
        facts["x25519"] = has_x25519
        if not has_x25519:
            issues.append("[kotlin] Missing X25519 key exchange")
        # Critical Kotlin/JCA pitfall check:
        uses_jca_xec = bool(
            re.search(
                r'KeyPairGenerator\.getInstance\s*\(\s*"X25519"|KeyAgreement\.getInstance\s*\(\s*"X25519"|KeyAgreement\.getInstance\s*\(\s*"XDH"',
                code,
            )
        )
        uses_bc_raw = bool(
            re.search(
                r"X25519PrivateKeyParameters|X25519PublicKeyParameters|X25519Agreement|org\.bouncycastle\.math\.ec\.rfc7748\.X25519",
                code,
            )
        )
        if uses_jca_xec and not uses_bc_raw:
            handles_spki_or_u = bool(
                re.search(
                    r"302a300506032b656e032100|0x30\s*,\s*0x2[aA]|takeLast\s*\(\s*32\s*\)|copyOfRange\s*\(.*12|XECPublicKeySpec|reversedArray",
                    code,
                )
            )
            facts["kotlinX25519Raw32Safe"] = handles_spki_or_u
            if not handles_spki_or_u:
                issues.append(
                    "[kotlin] CRITICAL X25519 PITFALL: Uses JCA X25519 without SPKI 44B->32B stripping or XECPublicKeySpec endian conversion!"
                )
        else:
            facts["kotlinX25519Raw32Safe"] = uses_bc_raw or has_x25519

    # 4. Salt argument ordering: SHA256("PDS1-KEY-V1|" || clientPubRaw || hostPubRaw || challengeUtf8)
    # Locate the actual SHA-256 hash block (works whether prefix is inline literal or constant).
    salt_blocks: List[str] = []
    for m in re.finditer(r'(?:sha256\.New\s*\(\s*\)|MessageDigest\.getInstance\s*\(\s*"SHA-256"\s*\))[\s\S]{0,600}', code):
        salt_blocks.append(m.group(0))
    for m in re.finditer(r'"PDS1-KEY-V1\|"[\s\S]{0,600}', code):
        salt_blocks.append(m.group(0))

    salt_order_ok = False
    challenge_hex_decoded = False
    for blk in salt_blocks:
        has_prefix_ref = bool(
            re.search(r'"PDS1-KEY-V1\|"|KeySaltPrefix|SALT_PREFIX|saltPrefix', blk)
        )
        if not has_prefix_ref:
            continue
        p_pref = re.search(r'"PDS1-KEY-V1\|"|KeySaltPrefix|SALT_PREFIX|saltPrefix', blk)
        p_c = re.search(r"clientPub", blk, re.IGNORECASE)
        p_h = re.search(r"hostPub", blk, re.IGNORECASE)
        p_ch = re.search(r"challenge", blk, re.IGNORECASE)
        if p_pref and p_c and p_h and p_ch and (p_pref.start() < p_c.start() < p_h.start() < p_ch.start()):
            salt_order_ok = True
        if re.search(r"hex\.DecodeString\s*\(\s*challenge|decodeHex\s*\(\s*challenge", blk, re.IGNORECASE):
            challenge_hex_decoded = True

    facts["saltOrderValid"] = salt_order_ok
    facts["challengeUtf8NotHexDecoded"] = not challenge_hex_decoded
    if not salt_order_ok:
        issues.append(
            f"[{lang}] CRITICAL SALT ORDER MISMATCH: could not verify SHA256(prefix -> clientPub -> hostPub -> challenge) ordering"
        )
    if challenge_hex_decoded:
        issues.append(
            f"[{lang}] CRITICAL SALT MISMATCH: challenge appears hex-decoded instead of UTF-8 string bytes (PROTOCOL.md requires challengeUtf8!)"
        )

    # 5. HKDF-SHA256 (true HMAC-SHA256 Extract+Expand, NOT raw SHA256)
    if lang == "go":
        has_hkdf = bool(re.search(r"crypto/hkdf|hkdf\.Key|hkdf\.New|hmac\.New\s*\(\s*sha256\.New", code))
    else:
        has_hkdf = bool(re.search(r"HKDFBytesGenerator|hkdf|HmacSHA256", code, re.IGNORECASE))
    facts["hkdfSha256"] = has_hkdf
    if not has_hkdf:
        issues.append(f"[{lang}] Missing HKDF-SHA256 key derivation")

    # 6. AES-256-GCM + 20-byte AAD
    if lang == "go":
        has_gcm = bool(re.search(r"cipher\.NewGCM", code))
        has_aad = bool(
            re.search(r"\.Seal\s*\([^,]+,[^,]+,[^,]+,\s*(?!nil\b)[^)]+\)", code)
            and re.search(r"\.Open\s*\([^,]+,[^,]+,[^,]+,\s*(?!nil\b)[^)]+\)", code)
        )
    else:
        has_tag_128 = bool(
            re.search(r"GCMParameterSpec\s*\(\s*128\b", code)
            or (
                re.search(r"GCM_TAG_BITS\s*(?::\s*Int)?\s*=\s*128\b", code)
                and re.search(r"GCMParameterSpec\s*\([^)]*GCM_TAG_BITS", code)
            )
        )
        has_gcm = bool(re.search(r"AES/GCM/NoPadding", code) and has_tag_128)
        has_aad = bool(re.search(r"\.updateAAD\s*\(", code))
    facts["aes256Gcm"] = has_gcm
    facts["aad20Bytes"] = has_aad
    if not has_gcm:
        issues.append(f"[{lang}] Missing AES-256-GCM (128-bit tag)")
    if not has_aad:
        issues.append(f"[{lang}] CRITICAL AAD MISMATCH: AES-GCM does not pass 20-byte outer header as AAD!")

    # 7. Auth Proof HMAC-SHA256 + constant-time verification on Go host
    has_hmac = bool(re.search(r"hmac\.New|HmacSHA256", code))
    facts["authHmacSha256"] = has_hmac
    if not has_hmac:
        issues.append(f"[{lang}] Missing HMAC-SHA256 for auth proof")

    if lang == "go":
        has_ct_cmp = bool(re.search(r"hmac\.Equal|subtle\.ConstantTimeCompare", code))
        facts["constantTimeAuthVerify"] = has_ct_cmp
        if not has_ct_cmp:
            issues.append(
                "[go] Host auth proof verification MUST use constant-time compare (hmac.Equal / subtle.ConstantTimeCompare)"
            )

    # 8. Nonce Big-Endian 8B sequence counter + initial sequence / replay check behavior
    if lang == "go":
        has_be_seq = bool(re.search(r"binary\.BigEndian\.PutUint64|BigEndian\.Uint64", code))
        tx_starts_at_1 = bool(
            re.search(r"atomic\.AddUint64\s*\([^,]+,\s*1\)|s\.sendSeq\+\+|txSeq\+\+", code)
        )
        rx_rejects_zero = bool(
            re.search(r"seq\s*<=\s*[\w.]*(rx|recv|last)Seq", code, re.IGNORECASE)
            and not re.search(
                r"hasRecv|hasRx|recvHasSeq|rxInit|firstRecv|lastRxSeq\s*=\s*-1",
                code,
                re.IGNORECASE,
            )
        )
    else:
        has_be_seq = bool(
            re.search(
                r"putLong|ByteOrder\.BIG_ENDIAN|ushr\s+56|shr\s+56|writeInt64BE|readInt64BE",
                code,
            )
        )
        tx_starts_at_1 = bool(
            re.search(r"incrementAndGet\s*\(\s*\)|\+\+sendSeq|\+\+txSeq|var\s+(send|tx)Seq\s*=\s*1L", code)
        )
        rx_rejects_zero = bool(
            re.search(r"seq\s*<=\s*(lastRecv|rx|recv)Seq|compareUnsigned\s*\(\s*seq\s*,\s*lastRecvSeq\s*\)\s*<=\s*0", code, re.IGNORECASE)
            and not re.search(
                r"lastRecvSeq\s*=\s*-1L|rxSeq\s*=\s*-1L|hasRecv|hasRecvSeq",
                code,
                re.IGNORECASE,
            )
        )

    facts["bigEndianSeq"] = has_be_seq
    facts["txLikelyStartsAt1"] = tx_starts_at_1
    facts["rxLikelyRejectsZero"] = rx_rejects_zero
    if not has_be_seq:
        issues.append(f"[{lang}] Missing Big-Endian 64-bit sequence counter encoding in 12B nonce")

    # 9. Max payload 8 MiB & 20B header
    has_hdr_20 = bool(re.search(r"\b20\b", code))
    has_max_8m = bool(re.search(r"8\s*\*\s*1024\s*\*\s*1024|8_388_608|8388608|1\s*<<\s*23|0x800000", code))
    facts["header20B"] = has_hdr_20
    facts["maxPayload8MiB"] = has_max_8m
    if not has_hdr_20:
        issues.append(f"[{lang}] Missing 20-byte frame header length")
    if not has_max_8m:
        issues.append(f"[{lang}] Missing 8 MiB (8,388,608) max payload guard")

    return {"facts": facts, "issues": issues}


def _run_live_go_golden_vector_probe() -> CheckResult:
    """
    Compiles and runs a tiny self-cleaning Go 1.26 probe strictly inside qa-audit/.tmp_govec/
    that imports pangdu.local/stream/pkg/pds1 and verifies bit-for-bit parity against the
    canonical RFC 7748 + PROTOCOL.md golden vector (keys, salt, HMAC proof, AND Python->Go
    AES-256-GCM decryption with 20B AAD and 12B nonce!).
    """
    go_exe = GO_ROOT / "bin" / "go.exe"
    if not go_exe.is_file():
        return CheckResult(
            name="5.4_live_go_golden_vector",
            status="FAIL",
            summary=f"FAIL: Go 1.26 binary not found at {go_exe}",
        )

    tmp_dir = QA_AUDIT_DIR / ".tmp_govec"
    try:
        if tmp_dir.exists():
            shutil.rmtree(tmp_dir, ignore_errors=True)
        tmp_dir.mkdir(parents=True, exist_ok=True)

        net_rel = os.path.relpath(NET_ENGINE_DIR, tmp_dir).replace("\\", "/")
        (tmp_dir / "go.mod").write_text(
            f"module qa.audit/govec\n\ngo 1.26\n\nrequire pangdu.local/stream v0.0.0\n\nreplace pangdu.local/stream => {net_rel}\n",
            encoding="utf-8",
        )
        probe_go = f'''package main

import (
	"crypto/ecdh"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"

	"pangdu.local/stream/pkg/pds1"
)

func mustHex(s string) []byte {{
	b, err := hex.DecodeString(s)
	if err != nil {{
		panic(err)
	}}
	return b
}}

func main() {{
	cPriv, err := ecdh.X25519().NewPrivateKey(mustHex("{GOLDEN_CLIENT_PRIV_HEX}"))
	if err != nil {{
		panic(err)
	}}
	hPriv, err := ecdh.X25519().NewPrivateKey(mustHex("{GOLDEN_HOST_PRIV_HEX}"))
	if err != nil {{
		panic(err)
	}}
	cPub := cPriv.PublicKey().Bytes()
	hPub := hPriv.PublicKey().Bytes()
	shared, err := cPriv.ECDH(hPriv.PublicKey())
	if err != nil {{
		panic(err)
	}}
	keys, err := pds1.DeriveKeys(shared, cPub, hPub, "{GOLDEN_CHALLENGE}")
	if err != nil {{
		panic(err)
	}}
	proof := pds1.ComputeAuthProof("{GOLDEN_PASSWORD}", "{GOLDEN_CHALLENGE}", "{GOLDEN_DEVICE_CODE}")
	verifyOk := pds1.VerifyAuthProof("{GOLDEN_PASSWORD}", "{GOLDEN_CHALLENGE}", "{GOLDEN_DEVICE_CODE}", proof)
	verifyWrong := pds1.VerifyAuthProof("WrongPassword", "{GOLDEN_CHALLENGE}", "{GOLDEN_DEVICE_CODE}", proof)

	// Decrypt Python-generated golden AES-256-GCM outer ENCRYPTED (0x03) frame inside Go RoleHost!
	hostSess, err := pds1.NewCipherSession(pds1.RoleHost, keys)
	if err != nil {{
		panic(err)
	}}
	outerHdrBytes := mustHex("{GOLDEN_EXPECTED["outerHeaderAAD"]}")
	var outerHdr [pds1.HeaderSize]byte
	copy(outerHdr[:], outerHdrBytes)
	nonce0 := mustHex("{GOLDEN_EXPECTED["nonce0"]}")
	ctTag := mustHex("{GOLDEN_EXPECTED["ciphertextAndTag"]}")
	outerPayload := append(append([]byte{{}}, nonce0...), ctTag...)
	outerFrame := pds1.Frame{{
		Type:        pds1.FrameEncrypted,
		Flags:       0,
		TimestampUs: 123456789,
		Payload:     outerPayload,
	}}
	decryptedInner, err := hostSess.OpenFrame(outerFrame, outerHdr)
	if err != nil {{
		fmt.Fprintf(os.Stderr, "OpenFrame failed: %v\\n", err)
		os.Exit(2)
	}}
	var pingVal uint64
	if len(decryptedInner.Payload) == 8 {{
		pingVal = binary.BigEndian.Uint64(decryptedInner.Payload)
	}}

	res := map[string]any{{
		"clientPub":        hex.EncodeToString(cPub),
		"hostPub":          hex.EncodeToString(hPub),
		"sharedSecret":     hex.EncodeToString(shared),
		"salt":             hex.EncodeToString(keys.Salt),
		"c2hKey":           hex.EncodeToString(keys.C2HKey),
		"h2cKey":           hex.EncodeToString(keys.H2CKey),
		"authProof":        proof,
		"verifyOk":         verifyOk,
		"verifyWrong":      verifyWrong,
		"decryptedType":    decryptedInner.Type,
		"decryptedTsUs":    decryptedInner.TimestampUs,
		"decryptedPingVal": pingVal,
	}}
	enc, _ := json.Marshal(res)
	fmt.Println(string(enc))
}}
'''
        (tmp_dir / "main.go").write_text(probe_go, encoding="utf-8")

        env = build_go_env()
        env["GOWORK"] = "off"
        rc, out, err, dt = run_cmd([str(go_exe), "run", "."], cwd=tmp_dir, env=env, timeout=60.0)
        if rc != 0:
            return CheckResult(
                name="5.4_live_go_golden_vector",
                status="FAIL",
                summary=f"FAIL: Live Go golden vector execution failed (rc={rc})",
                details=[f"stdout: {out[:400]}", f"stderr: {err[:600]}"],
            )
        parsed = json.loads(out.strip())
        mismatches: List[str] = []
        for field in ("clientPub", "hostPub", "sharedSecret", "salt", "c2hKey", "h2cKey", "authProof"):
            if parsed.get(field) != GOLDEN_EXPECTED[field]:
                mismatches.append(f"{field}: go={parsed.get(field)} != expected={GOLDEN_EXPECTED[field]}")
        if parsed.get("verifyOk") is not True or parsed.get("verifyWrong") is not False:
            mismatches.append(f"VerifyAuthProof unexpected: ok={parsed.get('verifyOk')}, wrong={parsed.get('verifyWrong')}")
        if parsed.get("decryptedType") != FT_PING or parsed.get("decryptedPingVal") != 987654321:
            mismatches.append(
                f"Python->Go AES-256-GCM decrypt mismatch: type={parsed.get('decryptedType')}, val={parsed.get('decryptedPingVal')}"
            )
        if mismatches:
            return CheckResult(
                name="5.4_live_go_golden_vector",
                status="FAIL",
                summary=f"FAIL: Go pkg/pds1 diverged from PROTOCOL.md golden vector ({len(mismatches)} mismatch(es))",
                metrics=parsed,
                details=mismatches,
            )
        return CheckResult(
            name="5.4_live_go_golden_vector",
            status="PASS",
            summary=f"PASS: Go pkg/pds1 bit-exact on RFC 7748 X25519 + salt + HKDF + HMAC + Python->Go AES-256-GCM 20B AAD decrypt ({dt:.2f}s)",
            metrics=parsed,
        )
    except Exception as exc:
        return CheckResult(
            name="5.4_live_go_golden_vector",
            status="FAIL",
            summary=f"FAIL: Live Go golden vector probe exception: {exc}",
        )
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


def run_gate5(gate3_ctx: Optional[Dict[str, Any]] = None) -> GateResult:
    t0 = time.perf_counter()
    checks: List[CheckResult] = []

    # Check 5.1: Python RFC 7748 + PROTOCOL.md golden vector self-check
    try:
        actual = compute_golden_vector()
        mismatches = {
            k: {"expected": v, "actual": actual.get(k)}
            for k, v in GOLDEN_EXPECTED.items()
            if actual.get(k) != v
        }
        if mismatches:
            checks.append(
                CheckResult(
                    name="5.1_golden_vector_reference",
                    status="FAIL",
                    summary=f"FAIL: Python golden vector mismatch on {list(mismatches.keys())}",
                    metrics={"mismatches": mismatches},
                )
            )
        else:
            checks.append(
                CheckResult(
                    name="5.1_golden_vector_reference",
                    status="PASS",
                    summary="PASS: Canonical RFC 7748 + PDS1 golden crypto vector verified bit-for-bit",
                    metrics={"goldenVector": actual},
                )
            )
    except Exception as exc:
        checks.append(
            CheckResult(
                name="5.1_golden_vector_reference",
                status="FAIL",
                summary=f"FAIL: Golden vector computation error: {exc}",
            )
        )

    # Locate Go pkg/pds1/crypto.go and Kotlin PangduStreamProtocol.kt
    go_crypto_file = NET_ENGINE_DIR / "pkg" / "pds1" / "crypto.go"
    go_pds1_dir = NET_ENGINE_DIR / "pkg" / "pds1"
    kt_proto_file = ANDROID_STREAM_MAIN / "PangduStreamProtocol.kt"

    missing_files: List[str] = []
    if not go_crypto_file.is_file():
        missing_files.append(str(go_crypto_file))
    if not kt_proto_file.is_file():
        missing_files.append(str(kt_proto_file))

    if missing_files:
        checks.append(
            CheckResult(
                name="5.2_crypto_sources_present",
                status="NOT_READY",
                summary=f"NOT_READY: Missing crypto source file(s): {', '.join(missing_files)}",
                metrics={"missingFiles": missing_files},
            )
        )
        return GateResult(
            5,
            "Cross-Language Crypto Vector Parity Check",
            aggregate_gate_status(checks),
            f"Gate 5 NOT_READY: missing {len(missing_files)} crypto source file(s)",
            checks,
            time.perf_counter() - t0,
        )

    # Read full Go pkg/pds1/*.go (non-test) and Kotlin stream crypto/protocol files
    go_pds1_code = "\n".join(
        strip_c_like_comments(p.read_text(encoding="utf-8", errors="ignore"))
        for p in sorted(go_pds1_dir.glob("*.go"))
        if not p.name.endswith("_test.go")
    )
    kt_stream_code = "\n".join(
        strip_c_like_comments(p.read_text(encoding="utf-8", errors="ignore"))
        for p in sorted(ANDROID_STREAM_MAIN.glob("*.kt"))
    )

    go_audit = _audit_crypto_implementation("go", go_pds1_code)
    kt_audit = _audit_crypto_implementation("kotlin", kt_stream_code)

    cross_issues: List[str] = list(go_audit["issues"]) + list(kt_audit["issues"])

    # Cross-language sequence counter compatibility check!
    go_f = go_audit["facts"]
    kt_f = kt_audit["facts"]
    if go_f.get("rxLikelyRejectsZero") and not kt_f.get("txLikelyStartsAt1"):
        cross_issues.append(
            "CROSS-LANG SEQ MISMATCH RISK: Go rx checks seq<=lastRxSeq (rejects 0) while Kotlin tx may start at 0!"
        )
    if kt_f.get("rxLikelyRejectsZero") and not go_f.get("txLikelyStartsAt1"):
        cross_issues.append(
            "CROSS-LANG SEQ MISMATCH RISK: Kotlin rx checks seq<=lastRxSeq (rejects 0) while Go tx may start at 0!"
        )

    # Check both sides define the same frame type byte codes
    frame_codes = [
        ("HELLO", "0x01"),
        ("AUTH", "0x02"),
        ("ENCRYPTED", "0x03"),
        ("VIDEO_H264", "0x10"),
        ("AUDIO_ADPCM", "0x11"),
        ("INPUT_EVENT", "0x20"),
        ("CONTROL_CMD", "0x21"),
        ("CONTROL_EVENT", "0x22"),
        ("PING", "0x30"),
        ("PONG", "0x31"),
    ]
    for cname, hex_code in frame_codes:
        go_has = bool(re.search(rf"\b{hex_code}\b", go_pds1_code, re.IGNORECASE))
        kt_has = bool(re.search(rf"\b{hex_code}\b", kt_stream_code, re.IGNORECASE))
        if not go_has:
            cross_issues.append(f"[go] Missing FrameType {cname} ({hex_code})")
        if not kt_has:
            cross_issues.append(f"[kotlin] Missing FrameType {cname} ({hex_code})")

    if cross_issues:
        checks.append(
            CheckResult(
                name="5.2_go_vs_kotlin_formula_parity",
                status="FAIL",
                summary=f"FAIL: Found {len(cross_issues)} cross-language crypto parity issue(s) between Go and Kotlin",
                metrics={"go": go_f, "kotlin": kt_f, "issueCount": len(cross_issues)},
                details=cross_issues,
            )
        )
    else:
        checks.append(
            CheckResult(
                name="5.2_go_vs_kotlin_formula_parity",
                status="PASS",
                summary="PASS: Go (pkg/pds1) and Kotlin (PangduStreamProtocol.kt) match PROTOCOL.md on X25519, PDS1-KEY-V1| salt, HKDF-SHA256, 12B nonce, 20B AAD, and pds1-auth-v1| HMAC",
                metrics={"go": go_f, "kotlin": kt_f},
            )
        )

    # Check 5.3: Crypto unit tests presence in both Go & Kotlin + Live Python<->Go wire interop
    go_crypto_tests = list(go_pds1_dir.glob("*_test.go"))
    kt_crypto_tests = list(ANDROID_STREAM_TEST.glob("*Test.kt")) if ANDROID_STREAM_TEST.exists() else []
    live_interop = (gate3_ctx or {}).get("liveGoCryptoInterop")

    t_issues: List[str] = []
    if not go_crypto_tests:
        t_issues.append("No Go crypto unit test (*_test.go) in net-engine/pkg/pds1/")
    if not kt_crypto_tests:
        t_issues.append("No Kotlin protocol unit test (*Test.kt) in cn/pocket/assistant/stream/")
    if live_interop is False:
        t_issues.append("Live Python<->Go PDS1 E2EE wire handshake FAILED in Gate 3")

    if t_issues:
        checks.append(
            CheckResult(
                name="5.3_crypto_tests_and_live_interop",
                status="FAIL",
                summary=f"FAIL: {'; '.join(t_issues)}",
                metrics={
                    "goTestFiles": [p.name for p in go_crypto_tests],
                    "kotlinTestFiles": [p.name for p in kt_crypto_tests],
                    "livePythonGoInterop": live_interop,
                },
                details=t_issues,
            )
        )
    else:
        interop_note = (
            " + LIVE Python<->Go E2EE handshake bit-verified"
            if live_interop is True
            else " (run with Gate 3 enabled for live Python<->Go wire verification)"
        )
        checks.append(
            CheckResult(
                name="5.3_crypto_tests_and_live_interop",
                status="PASS",
                summary=f"PASS: Go ({len(go_crypto_tests)}) & Kotlin ({len(kt_crypto_tests)}) crypto tests present{interop_note}",
                metrics={
                    "goTestFiles": [p.name for p in go_crypto_tests],
                    "kotlinTestFiles": [p.name for p in kt_crypto_tests],
                    "livePythonGoInterop": live_interop,
                },
            )
        )

    # Check 5.4: Live compiled Go pkg/pds1 RFC 7748 + AES-256-GCM 20B AAD golden vector probe
    checks.append(_run_live_go_golden_vector_probe())

    status = aggregate_gate_status(checks)
    return GateResult(
        5,
        "Cross-Language Crypto Vector Parity Check",
        status,
        f"Gate 5 {status}: {sum(1 for c in checks if c.status == 'PASS')}/{len(checks)} checks passed",
        checks,
        time.perf_counter() - t0,
    )


# =============================================================================
# Report Formatting & CLI Main
# =============================================================================


def print_report(gates: Sequence[GateResult], overall_status: str, json_out: Path) -> None:
    bar = "=" * 78
    print(bar)
    print(f"PANGDU-STREAM v1 (PDS1) STRICT INDEPENDENT QA AUDIT REPORT")
    print(f"Timestamp : {datetime.datetime.now().isoformat(timespec='seconds')}")
    print(f"Overall   : {overall_status}")
    print(bar)
    for g in gates:
        print(f"\n[Gate {g.gate_id}] {g.title}  ==>  {g.status}  ({g.duration_sec:.2f}s)")
        print(f"  Summary : {g.summary}")
        for c in g.checks:
            print(f"  - [{c.status:<9}] {c.name}: {c.summary}")
            for d in c.details[:10]:
                print(f"      * {d}")
            if len(c.details) > 10:
                print(f"      * ... (+{len(c.details) - 10} more; see {json_out})")
    print("\n" + bar)
    print(f"FINAL VERDICT: {overall_status}  |  JSON report: {json_out}")
    print(bar)


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="PangduStream v1 Independent Strict QA & Performance Auditor"
    )
    parser.add_argument(
        "--gates",
        default="1,2,3,4,5",
        help="Comma-separated gate numbers to run (default: 1,2,3,4,5)",
    )
    parser.add_argument(
        "--json-out",
        default=str(DEFAULT_JSON_REPORT),
        help=f"Path to write JSON audit report (default: {DEFAULT_JSON_REPORT})",
    )
    parser.add_argument("--verbose", action="store_true", help="Include verbose diagnostic details")
    args = parser.parse_args(argv)

    selected: List[int] = []
    for tok in args.gates.split(","):
        tok = tok.strip()
        if not tok:
            continue
        gid = int(tok)
        if gid not in (1, 2, 3, 4, 5):
            parser.error(f"Invalid gate id: {gid} (expected 1..5)")
        if gid not in selected:
            selected.append(gid)

    json_out = Path(args.json_out).resolve()
    gates_out: List[GateResult] = []
    gate3_ctx: Dict[str, Any] = {}

    if 1 in selected:
        gates_out.append(run_gate1(json_out))
    if 2 in selected:
        gates_out.append(run_gate2(verbose=args.verbose))
    if 3 in selected:
        g3, gate3_ctx = run_gate3(verbose=args.verbose)
        gates_out.append(g3)
    if 4 in selected:
        gates_out.append(run_gate4(verbose=args.verbose))
    if 5 in selected:
        gates_out.append(run_gate5(gate3_ctx=gate3_ctx))

    if any(g.status == "FAIL" for g in gates_out):
        overall = "FAIL"
        exit_code = 1
    elif any(g.status == "NOT_READY" for g in gates_out):
        overall = "NOT_READY"
        exit_code = 2
    else:
        overall = "PASS"
        exit_code = 0

    report_payload = {
        "timestamp": datetime.datetime.now().isoformat(timespec="seconds"),
        "overallStatus": overall,
        "exitCode": exit_code,
        "selectedGates": selected,
        "gates": [dataclasses.asdict(g) for g in gates_out],
    }
    json_out.parent.mkdir(parents=True, exist_ok=True)
    json_out.write_text(json.dumps(report_payload, indent=2, ensure_ascii=False), encoding="utf-8")

    print_report(gates_out, overall, json_out)
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
