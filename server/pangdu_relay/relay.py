"""Pangdu E2EE blind WebSocket relay server.

Control-plane handshake and per-phone allowlist design inspired by stablyai/orca (MIT)
and zero-knowledge E2EE blind relay model inspired by happier-dev/happier (MIT).
WebSocket framing adapted from KangWang42/remote-ai (MIT).
"""
import argparse
import base64
import hashlib
import hmac
import http.server
import json
import os
import re
import secrets
import socket
import socketserver
import threading
import time
from typing import Callable, Dict, Optional, Set, Tuple

from .crypto import (
    host_id_from_pub,
    phone_id_from_modulus,
    verify_ecdsa_p256_p1363,
    verify_rsa3072_pkcs1_sha256,
)
from .websocket import Connection, ProtocolError, accept_key

_HEX64 = re.compile(r"[0-9a-f]{64}")
_HEX32 = re.compile(r"[0-9a-f]{32}")
_DIGITS9 = re.compile(r"[0-9]{9}")
_SKEW_MS = 30_000
_NONCE_TTL_MS = 65_000
_TICKET_TIMEOUT_S = 12.0
_IDLE_TIMEOUT_S = 180.0
_MAX_STREAM_DURATION_S = 7200.0
_MAX_STREAMS_PER_HOST = 8
_MAX_PHONES_PER_HOST = 100
_MAX_CONTROL_JSON = 16_384
_MAX_PHONE_JSON = 4_096
_MAX_UPGRADES_PER_IP_MIN = 60
_MAX_CONNS_PER_IP = 32
_MAX_HOSTS_PER_USER = 12


def _b64url_decode(encoded: str) -> bytes:
    pad = "=" * ((4 - len(encoded) % 4) % 4)
    return base64.urlsafe_b64decode(encoded + pad)


def verify_relay_ticket(secret: str, token: str, now_s: Optional[int] = None) -> Optional[dict]:
    """Verify pdt1.<payload_b64url>.<sig_b64url> HMAC-SHA256 relay ticket issued by pangdu-portal."""
    if not secret or not isinstance(token, str):
        return None
    parts = token.strip().split(".")
    if len(parts) != 3 or parts[0] != "pdt1":
        return None
    signing_input = f"{parts[0]}.{parts[1]}".encode("ascii")
    expected = hmac.new(secret.encode("utf-8"), signing_input, hashlib.sha256).digest()
    try:
        actual = _b64url_decode(parts[2])
        if len(actual) != 32 or not hmac.compare_digest(expected, actual):
            return None
        payload = json.loads(_b64url_decode(parts[1]).decode("utf-8"))
    except Exception:
        return None
    if not isinstance(payload, dict) or payload.get("v") != 1:
        return None
    uid = payload.get("uid")
    tier = payload.get("tier")
    iat = payload.get("iat")
    exp = payload.get("exp")
    if (
        not isinstance(uid, str) or not uid
        or tier not in ("official", "beta", "admin")
        or not isinstance(iat, int) or not isinstance(exp, int)
    ):
        return None
    now = int(time.time()) if now_s is None else int(now_s)
    if iat > now + 60 or exp < now - 30:
        return None
    return payload


def _now_ms() -> int:
    return time.time_ns() // 1_000_000


class _HostState:
    def __init__(self, host_id: str, pub_bytes: bytes, control: Connection, phones: Set[str], pair_hash: str,
                 device_code: str = "", access_hash: str = "", owner_uid: str = ""):
        self.host_id = host_id
        self.pub_bytes = pub_bytes
        self.control = control
        self.phones: Set[str] = set(phones)
        self.pair_hash = pair_hash
        self.device_code = device_code
        self.access_hash = access_hash
        self.owner_uid = owner_uid
        self.streams: Dict[str, "_ActiveStream"] = {}


class _PendingTicket:
    def __init__(self, host_id: str, phone_id: Optional[str], secret: str, phone_ws: Connection):
        self.host_id = host_id
        self.phone_id = phone_id  # None for pairing streams
        self.secret = secret
        self.phone_ws = phone_ws
        self.pc_ws: Optional[Connection] = None
        self.ready = threading.Event()
        self.failed = False


class _ActiveStream:
    def __init__(self, stream_id: str, host_id: str, phone_id: Optional[str], phone_ws: Connection, pc_ws: Connection):
        self.stream_id = stream_id
        self.host_id = host_id
        self.phone_id = phone_id
        self.phone_ws = phone_ws
        self.pc_ws = pc_ws

    def close(self):
        self.phone_ws.close()
        self.pc_ws.close()


class RelayHub:
    """In-memory blind relay state. Never logs or inspects binary payload bytes."""

    def __init__(
        self,
        clock: Callable[[], int] = _now_ms,
        idle_timeout: float = _IDLE_TIMEOUT_S,
        ticket_secret: str = "",
        require_auth: bool = False,
        max_upgrades_per_ip_min: int = _MAX_UPGRADES_PER_IP_MIN,
        max_conns_per_ip: int = _MAX_CONNS_PER_IP,
        max_hosts_per_user: int = _MAX_HOSTS_PER_USER,
    ):
        self.clock = clock
        self.idle_timeout = idle_timeout
        self.ticket_secret = (ticket_secret or "").strip()
        self.require_auth = bool(require_auth)
        self.max_upgrades_per_ip_min = max_upgrades_per_ip_min
        self.max_conns_per_ip = max_conns_per_ip
        self.max_hosts_per_user = max_hosts_per_user
        self.lock = threading.Lock()
        self.hosts: Dict[str, _HostState] = {}
        self.codes: Dict[str, str] = {}
        self.tickets: Dict[str, _PendingTicket] = {}
        self.nonces: Dict[Tuple[str, str], int] = {}
        self._ip_upgrades: Dict[str, list] = {}
        self._ip_conns: Dict[str, int] = {}
        # Optional test-only observer for asserting zero-plaintext forwarding in automated tests.
        self.frame_observer: Optional[Callable[[bytes], None]] = None

    def acquire_ip_slot(self, client_ip: str) -> bool:
        if not client_ip:
            client_ip = "unknown"
        now_s = self.clock() / 1000.0
        cutoff = now_s - 60.0
        with self.lock:
            hist = [t for t in self._ip_upgrades.get(client_ip, []) if t > cutoff]
            if len(hist) >= self.max_upgrades_per_ip_min:
                self._ip_upgrades[client_ip] = hist
                return False
            active = self._ip_conns.get(client_ip, 0)
            if active >= self.max_conns_per_ip:
                self._ip_upgrades[client_ip] = hist
                return False
            hist.append(now_s)
            self._ip_upgrades[client_ip] = hist
            self._ip_conns[client_ip] = active + 1
            if len(self._ip_upgrades) > 10_000:
                stale = [ip for ip, ts in self._ip_upgrades.items() if not ts or ts[-1] <= cutoff]
                for ip in stale:
                    del self._ip_upgrades[ip]
            return True

    def release_ip_slot(self, client_ip: str) -> None:
        if not client_ip:
            client_ip = "unknown"
        with self.lock:
            cur = self._ip_conns.get(client_ip, 0)
            if cur <= 1:
                self._ip_conns.pop(client_ip, None)
            else:
                self._ip_conns[client_ip] = cur - 1

    def _authenticate(self, msg: dict, header_ticket: str = "") -> Optional[dict]:
        token = msg.get("authToken") if isinstance(msg.get("authToken"), str) else ""
        if not token and header_ticket:
            token = header_ticket
        if not self.require_auth and not self.ticket_secret:
            return {"uid": "", "tier": "open"}
        if not token:
            return None
        return verify_relay_ticket(self.ticket_secret, token, now_s=self.clock() // 1000)

    def _check_fresh(self, scope: str, ts, nonce: str) -> bool:
        if type(ts) is not int or ts <= 0 or not isinstance(nonce, str) or not _HEX32.fullmatch(nonce):
            return False
        now = self.clock()
        if abs(now - ts) > _SKEW_MS:
            return False
        with self.lock:
            expired = [k for k, exp in self.nonces.items() if now > exp]
            for k in expired:
                del self.nonces[k]
            key = (scope, nonce)
            if key in self.nonces:
                return False
            if len(self.nonces) > 10_000:
                return False
            self.nonces[key] = now + _NONCE_TTL_MS
        return True

    def stats(self) -> dict:
        with self.lock:
            host_count = len(self.hosts)
            stream_count = sum(len(h.streams) for h in self.hosts.values())
        return {"ok": True, "service": "pangdu-relay", "hosts": host_count, "streams": stream_count}

    @staticmethod
    def _parse_phones(raw) -> Optional[list]:
        if type(raw) is not list or len(raw) > _MAX_PHONES_PER_HOST:
            return None
        seen = set()
        for item in raw:
            if not isinstance(item, str) or not _HEX64.fullmatch(item) or item in seen:
                return None
            seen.add(item)
        return raw

    @staticmethod
    def _valid_pair_hash(value) -> bool:
        return value == "" or (isinstance(value, str) and _HEX64.fullmatch(value) is not None)

    @staticmethod
    def _valid_device_code(value) -> bool:
        return value == "" or (isinstance(value, str) and _DIGITS9.fullmatch(value) is not None)

    def handle_pc_control(self, ws: Connection, header_ticket: str = ""):
        host_id = None
        state = None
        try:
            ws.socket.settimeout(15.0)
            opcode, raw = ws.receive()
            if opcode != 1 or len(raw) > _MAX_CONTROL_JSON:
                ws.close(1008)
                return
            msg = json.loads(raw.decode("utf-8"))
            if not isinstance(msg, dict) or msg.get("type") != "register":
                ws.close(1008)
                return
            claims = self._authenticate(msg, header_ticket)
            if claims is None:
                ws.send_text({"type": "error", "code": "AUTH_REQUIRED", "message": "请先登录胖嘟邮箱账号后再连接官方中转。"})
                ws.close(1008)
                return
            owner_uid = str(claims.get("uid", ""))
            host_id = msg.get("hostId")
            pub_b64 = msg.get("pub")
            sig_b64 = msg.get("sig")
            ts = msg.get("ts")
            nonce = msg.get("nonce")
            phones = self._parse_phones(msg.get("phones", []))
            pair_hash = msg.get("pairHash", "")
            device_code = msg.get("deviceCode", "")
            access_hash = msg.get("accessHash", "")
            has_v2 = ("deviceCode" in msg) or ("accessHash" in msg)
            if (not isinstance(host_id, str) or not _HEX64.fullmatch(host_id)
                    or not isinstance(pub_b64, str) or not isinstance(sig_b64, str)
                    or phones is None or not self._valid_pair_hash(pair_hash)
                    or not self._valid_device_code(device_code)
                    or not self._valid_pair_hash(access_hash)):
                ws.close(1008)
                return
            pub_bytes = base64.b64decode(pub_b64, validate=True)
            sig_bytes = base64.b64decode(sig_b64, validate=True)
            if host_id_from_pub(pub_bytes) != host_id:
                ws.close(1008)
                return
            if not self._check_fresh("pc:" + host_id, ts, nonce):
                ws.close(1008)
                return
            if has_v2:
                signed = "\n".join((
                    "pangdu-relay-pc-v2", host_id, str(ts), nonce, ",".join(phones), pair_hash, device_code, access_hash
                )).encode("utf-8")
            else:
                signed = "\n".join((
                    "pangdu-relay-pc-v1", host_id, str(ts), nonce, ",".join(phones), pair_hash
                )).encode("utf-8")
            if not verify_ecdsa_p256_p1363(pub_bytes, signed, sig_bytes):
                ws.close(1008)
                return

            old_control = None
            with self.lock:
                # Prevent hijacking another logged-in account's online deviceCode
                if device_code and owner_uid:
                    existing_hid = self.codes.get(device_code)
                    if existing_hid and existing_hid != host_id:
                        existing_host = self.hosts.get(existing_hid)
                        if existing_host and existing_host.owner_uid and existing_host.owner_uid != owner_uid:
                            ws.send_text({"type": "error", "code": "DEVICE_CODE_IN_USE", "message": "该设备码已被其他账号在线占用。"})
                            ws.close(1008)
                            return
                prev = self.hosts.get(host_id)
                if prev is None and owner_uid:
                    user_hosts = sum(1 for h in self.hosts.values() if h.owner_uid == owner_uid)
                    if user_hosts >= self.max_hosts_per_user:
                        ws.send_text({"type": "error", "code": "HOST_LIMIT_EXCEEDED", "message": "当前账号同时在线主机数已达上限。"})
                        ws.close(1008)
                        return
                if prev is not None:
                    old_control = prev.control
                    if prev.device_code and self.codes.get(prev.device_code) == host_id:
                        del self.codes[prev.device_code]
                state = _HostState(host_id, pub_bytes, ws, set(phones), pair_hash, device_code, access_hash, owner_uid=owner_uid)
                if prev is not None:
                    state.streams = prev.streams
                self.hosts[host_id] = state
                if device_code:
                    self.codes[device_code] = host_id
            if old_control is not None and old_control is not ws:
                old_control.close()

            ws.send_text({"type": "registered", "ttl": 90})
            ws.socket.settimeout(95.0)

            while True:
                opcode, raw = ws.receive()
                if opcode != 1 or len(raw) > _MAX_CONTROL_JSON:
                    break
                msg = json.loads(raw.decode("utf-8"))
                if not isinstance(msg, dict):
                    break
                kind = msg.get("type")
                if kind == "ping":
                    ws.send_text({"type": "pong"})
                    continue
                if kind != "update":
                    break
                u_ts = msg.get("ts")
                u_nonce = msg.get("nonce")
                u_sig_b64 = msg.get("sig")
                u_phones = self._parse_phones(msg.get("phones", []))
                u_pair = msg.get("pairHash", "")
                u_code = msg.get("deviceCode", "")
                u_access = msg.get("accessHash", "")
                u_v2 = ("deviceCode" in msg) or ("accessHash" in msg)
                if (u_phones is None or not self._valid_pair_hash(u_pair)
                        or not self._valid_device_code(u_code)
                        or not self._valid_pair_hash(u_access)
                        or not isinstance(u_sig_b64, str)):
                    break
                if not self._check_fresh("pc:" + host_id, u_ts, u_nonce):
                    break
                u_sig = base64.b64decode(u_sig_b64, validate=True)
                if u_v2:
                    u_signed = "\n".join((
                        "pangdu-relay-update-v2", host_id, str(u_ts), u_nonce, ",".join(u_phones), u_pair, u_code, u_access
                    )).encode("utf-8")
                else:
                    u_signed = "\n".join((
                        "pangdu-relay-update-v1", host_id, str(u_ts), u_nonce, ",".join(u_phones), u_pair
                    )).encode("utf-8")
                if not verify_ecdsa_p256_p1363(state.pub_bytes, u_signed, u_sig):
                    break
                new_set = set(u_phones)
                to_close = []
                with self.lock:
                    if self.hosts.get(host_id) is state:
                        removed = state.phones - new_set
                        state.phones = new_set
                        state.pair_hash = u_pair
                        if u_v2:
                            if state.device_code and self.codes.get(state.device_code) == host_id:
                                del self.codes[state.device_code]
                            state.device_code = u_code
                            state.access_hash = u_access
                            if u_code:
                                self.codes[u_code] = host_id
                        if removed:
                            for sid, st in list(state.streams.items()):
                                if st.phone_id in removed:
                                    to_close.append(st)
                                    del state.streams[sid]
                for st in to_close:
                    st.close()
                ws.send_text({"type": "updated"})
        except (ConnectionError, ProtocolError, OSError, ValueError, KeyError):
            pass
        finally:
            if host_id and state is not None:
                with self.lock:
                    if self.hosts.get(host_id) is state:
                        del self.hosts[host_id]
                        if state.device_code and self.codes.get(state.device_code) == host_id:
                            del self.codes[state.device_code]
            ws.close()

    def handle_phone(self, ws: Connection, header_ticket: str = ""):
        ticket_id = None
        stream_obj = None
        try:
            ws.socket.settimeout(15.0)
            opcode, raw = ws.receive()
            if opcode != 1 or len(raw) > _MAX_PHONE_JSON:
                ws.close(1008)
                return
            msg = json.loads(raw.decode("utf-8"))
            if not isinstance(msg, dict):
                ws.close(1008)
                return
            claims = self._authenticate(msg, header_ticket)
            if claims is None:
                ws.send_text({"type": "error", "code": "AUTH_REQUIRED", "message": "请先登录胖嘟邮箱账号后再使用官方中转。"})
                ws.close(1008)
                return
            kind = msg.get("type")
            host_id = msg.get("hostId", "")
            device_code = msg.get("deviceCode", "")
            ts = msg.get("ts")
            nonce = msg.get("nonce")
            if kind not in ("connect", "pair", "access"):
                ws.close(1008)
                return
            if kind == "access" and (not host_id) and isinstance(device_code, str) and _DIGITS9.fullmatch(device_code):
                with self.lock:
                    resolved = self.codes.get(device_code, "")
                if not resolved:
                    ws.send_text({"type": "error", "code": "HOST_OFFLINE"})
                    ws.close(1008)
                    return
                host_id = resolved
            if not isinstance(host_id, str) or not _HEX64.fullmatch(host_id):
                ws.close(1008)
                return
            if not self._check_fresh("ph:" + host_id, ts, nonce):
                ws.close(1008)
                return

            phone_id = None
            pair_hash = ""
            access_hash = ""
            if kind == "connect":
                mod_b64 = msg.get("modulus")
                sig_b64 = msg.get("signature")
                if not isinstance(mod_b64, str) or len(mod_b64) != 512 or not isinstance(sig_b64, str) or len(sig_b64) != 512:
                    ws.close(1008)
                    return
                mod_bytes = base64.b64decode(mod_b64, validate=True)
                sig_bytes = base64.b64decode(sig_b64, validate=True)
                signed = "\n".join(("pangdu-relay-phone-v1", host_id, str(ts), nonce)).encode("ascii")
                if not verify_rsa3072_pkcs1_sha256(mod_bytes, signed, sig_bytes):
                    ws.close(1008)
                    return
                phone_id = phone_id_from_modulus(mod_bytes)
            elif kind == "pair":
                pair_hash = msg.get("pairHash")
                if not isinstance(pair_hash, str) or not _HEX64.fullmatch(pair_hash):
                    ws.close(1008)
                    return
            else:
                access_hash = msg.get("accessHash")
                if not isinstance(access_hash, str) or not _HEX64.fullmatch(access_hash):
                    ws.close(1008)
                    return

            with self.lock:
                host = self.hosts.get(host_id)
                if host is None or len(host.streams) >= _MAX_STREAMS_PER_HOST:
                    ws.send_text({"type": "error", "code": "HOST_OFFLINE" if host is None else "BUSY"})
                    ws.close(1008)
                    return
                if kind == "connect":
                    if phone_id not in host.phones:
                        ws.send_text({"type": "error", "code": "UNAUTHORIZED"})
                        ws.close(1008)
                        return
                elif kind == "pair":
                    if not host.pair_hash or not hmac.compare_digest(host.pair_hash, pair_hash):
                        ws.send_text({"type": "error", "code": "PAIR_DENIED"})
                        ws.close(1008)
                        return
                else:
                    if not host.access_hash or not hmac.compare_digest(host.access_hash, access_hash):
                        ws.send_text({"type": "error", "code": "ACCESS_DENIED"})
                        ws.close(1008)
                        return
                ticket_id = secrets.token_hex(16)
                pc_secret = secrets.token_hex(16)
                pending = _PendingTicket(host_id, phone_id, pc_secret, ws)
                self.tickets[ticket_id] = pending
                control_ws = host.control

            try:
                control_ws.send_text({"type": "incoming", "ticket": ticket_id, "secret": pc_secret, "kind": kind})
            except OSError:
                with self.lock:
                    self.tickets.pop(ticket_id, None)
                ws.send_text({"type": "error", "code": "HOST_OFFLINE"})
                ws.close(1011)
                return

            if not pending.ready.wait(_TICKET_TIMEOUT_S) or pending.failed or pending.pc_ws is None:
                with self.lock:
                    self.tickets.pop(ticket_id, None)
                ws.send_text({"type": "error", "code": "TIMEOUT"})
                ws.close(1011)
                return

            stream_obj = _ActiveStream(ticket_id, host_id, phone_id, ws, pending.pc_ws)
            with self.lock:
                host = self.hosts.get(host_id)
                if host is None:
                    stream_obj.close()
                    return
                host.streams[ticket_id] = stream_obj

            ws.send_text({"type": "ready", "hostId": host_id})
            pending.pc_ws.send_text({"type": "ready"})
            self._pump_pair(stream_obj)
        except (ConnectionError, ProtocolError, OSError, ValueError, KeyError):
            pass
        finally:
            if ticket_id:
                with self.lock:
                    self.tickets.pop(ticket_id, None)
                    if stream_obj is not None:
                        host = self.hosts.get(stream_obj.host_id)
                        if host is not None:
                            host.streams.pop(ticket_id, None)
            if stream_obj is not None:
                stream_obj.close()
            else:
                ws.close()

    def handle_pc_accept(self, ws: Connection, ticket_id: str):
        try:
            if not _HEX32.fullmatch(ticket_id):
                ws.close(1008)
                return
            ws.socket.settimeout(10.0)
            opcode, raw = ws.receive()
            if opcode != 1 or len(raw) > 1024:
                ws.close(1008)
                return
            msg = json.loads(raw.decode("utf-8"))
            secret = msg.get("secret") if isinstance(msg, dict) and msg.get("type") == "accept" else None
            if not isinstance(secret, str) or not _HEX32.fullmatch(secret):
                ws.close(1008)
                return
            with self.lock:
                pending = self.tickets.get(ticket_id)
                if pending is None or not hmac.compare_digest(pending.secret, secret) or pending.pc_ws is not None:
                    ws.close(1008)
                    return
                pending.pc_ws = ws
                self.tickets.pop(ticket_id, None)
                pending.ready.set()
            # Keep this handler thread alive until the stream closes.
            ws.closed.wait(_MAX_STREAM_DURATION_S + 5.0)
        except (ConnectionError, ProtocolError, OSError, ValueError):
            ws.close()

    def _pump_pair(self, stream: _ActiveStream):
        deadline = time.monotonic() + _MAX_STREAM_DURATION_S
        stream.phone_ws.socket.settimeout(self.idle_timeout)
        stream.pc_ws.socket.settimeout(self.idle_timeout)

        def forward(src: Connection, dst: Connection):
            try:
                while not src.closed.is_set() and time.monotonic() < deadline:
                    opcode, data = src.receive()
                    if opcode != 2:
                        break
                    if self.frame_observer is not None:
                        self.frame_observer(data)
                    dst.send_binary(data)
            except (ConnectionError, ProtocolError, OSError, socket.timeout):
                pass
            finally:
                stream.close()

        t1 = threading.Thread(target=forward, args=(stream.phone_ws, stream.pc_ws), daemon=True)
        t2 = threading.Thread(target=forward, args=(stream.pc_ws, stream.phone_ws), daemon=True)
        t1.start()
        t2.start()
        t1.join()
        t2.join()


class _RelayHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, hub: RelayHub):
        self.hub = hub
        super().__init__(addr, _RelayRequestHandler)


class _RelayRequestHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        # Never log paths, headers, tickets or client identifiers.
        return

    def _strip_prefix(self) -> str:
        path = self.path.split("?", 1)[0]
        if path.startswith("/pangdu-relay/"):
            return path[len("/pangdu-relay"):]
        return path

    def do_GET(self):
        path = self._strip_prefix()
        if path == "/healthz":
            body = json.dumps(self.server.hub.stats(), separators=(",", ":")).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return

        if path == "/v1/relay/pc" or path == "/v1/relay/phone" or path.startswith("/v1/relay/accept/"):
            client_ip = (
                (self.headers.get("X-Real-IP") or "").strip()
                or (self.headers.get("X-Forwarded-For") or "").split(",")[0].strip()
                or (self.client_address[0] if self.client_address else "")
            )
            if not self.server.hub.acquire_ip_slot(client_ip):
                self.send_error(429, "Too Many Requests")
                return
            header_ticket = (self.headers.get("X-Pangdu-Relay-Ticket") or "").strip()
            try:
                try:
                    accept = accept_key(self.headers)
                except ProtocolError:
                    self.send_error(400)
                    return
                self.wfile.write((
                    "HTTP/1.1 101 Switching Protocols\r\n"
                    "Upgrade: websocket\r\n"
                    "Connection: Upgrade\r\n"
                    f"Sec-WebSocket-Accept: {accept}\r\n"
                    "Cache-Control: no-store\r\n\r\n"
                ).encode("ascii"))
                self.wfile.flush()
                self.close_connection = True
                ws = Connection(self.rfile, self.connection)
                if path == "/v1/relay/pc":
                    self.server.hub.handle_pc_control(ws, header_ticket=header_ticket)
                elif path == "/v1/relay/phone":
                    self.server.hub.handle_phone(ws, header_ticket=header_ticket)
                else:
                    ticket = path[len("/v1/relay/accept/"):]
                    self.server.hub.handle_pc_accept(ws, ticket)
            finally:
                self.server.hub.release_ip_slot(client_ip)
            return

        self.send_error(404)


def create_server(host: str = "127.0.0.1", port: int = 18766, hub: Optional[RelayHub] = None) -> _RelayHTTPServer:
    return _RelayHTTPServer((host, port), hub or RelayHub())


def main():
    parser = argparse.ArgumentParser(description="Pangdu E2EE blind WebSocket relay")
    parser.add_argument("--host", default=os.environ.get("PANGDU_RELAY_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("PANGDU_RELAY_PORT", "18766")))
    parser.add_argument("--require-auth", action="store_true", default=os.environ.get("PANGDU_RELAY_REQUIRE_AUTH", "0").strip().lower() in ("1", "true", "yes"))
    parser.add_argument("--ticket-secret-file", default=os.environ.get("PANGDU_RELAY_TICKET_SECRET_FILE", ""))
    args = parser.parse_args()
    ticket_secret = os.environ.get("PANGDU_RELAY_TICKET_SECRET", "").strip()
    if not ticket_secret and args.ticket_secret_file and os.path.isfile(args.ticket_secret_file):
        with open(args.ticket_secret_file, "r", encoding="utf-8") as fh:
            ticket_secret = fh.read().strip()
    if args.require_auth and len(ticket_secret) < 16:
        raise SystemExit("PANGDU_RELAY_TICKET_SECRET (or --ticket-secret-file) is required when --require-auth is enabled.")
    hub = RelayHub(ticket_secret=ticket_secret, require_auth=args.require_auth)
    server = create_server(args.host, args.port, hub=hub)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
