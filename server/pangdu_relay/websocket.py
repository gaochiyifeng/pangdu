# Copyright (c) 2026 KangWang42 (MIT License, from KangWang42/remote-ai @ 354cfaae)
# Modified by Pangdu: support RFC 6455 binary frames (opcode 2) and optional text frames
# without permessage-deflate for zero-knowledge E2EE blind relay forwarding.
"""Bounded RFC 6455 WebSocket framing over an HTTP socket for Pangdu blind relay."""
import base64
import hashlib
import json
import struct
import threading

MAX_MESSAGE = 131_200  # 128 KiB + framing overhead


class ProtocolError(ValueError):
    def __init__(self, code=1002):
        super().__init__(f"WebSocket protocol error {code}")
        self.code = code


def accept_key(headers):
    if (headers.get("Upgrade", "").lower() != "websocket"
            or "upgrade" not in [p.strip().lower() for p in headers.get("Connection", "").split(",")]
            or headers.get("Sec-WebSocket-Version") != "13"):
        raise ProtocolError()
    key = headers.get("Sec-WebSocket-Key", "").strip()
    try:
        if len(base64.b64decode(key, validate=True)) != 16:
            raise ProtocolError()
    except (ValueError, UnicodeError):
        raise ProtocolError() from None
    digest = hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


class Connection:
    def __init__(self, reader, sock):
        self.reader = reader
        self.socket = sock
        self.lock = threading.Lock()
        self.closed = threading.Event()

    def _send_locked(self, payload, opcode):
        if self.closed.is_set():
            raise ConnectionError("WebSocket closed")
        if opcode == 1 and not isinstance(payload, (bytes, bytearray)):
            if not isinstance(payload, str):
                payload = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
            payload = payload.encode("utf-8")
        first = 0x80 | opcode
        length = len(payload)
        if length < 126:
            head = bytes((first, length))
        elif length <= 65535:
            head = bytes((first, 126)) + struct.pack("!H", length)
        else:
            head = bytes((first, 127)) + struct.pack("!Q", length)
        self.socket.sendall(head + payload)

    def send_text(self, payload):
        with self.lock:
            self._send_locked(payload, opcode=1)

    def send_binary(self, payload: bytes):
        with self.lock:
            self._send_locked(payload, opcode=2)

    def send_ping(self, payload: bytes = b""):
        with self.lock:
            self._send_locked(payload[:125], opcode=9)

    def close(self, code=1000):
        if not self.closed.is_set():
            try:
                with self.lock:
                    if not self.closed.is_set():
                        self._send_locked(struct.pack("!H", code), opcode=8)
            except OSError:
                pass
        self.closed.set()
        try:
            self.socket.shutdown(2)
        except OSError:
            pass
        try:
            self.socket.close()
        except OSError:
            pass

    def _read_exact(self, size):
        if size == 0:
            return b""
        buf = bytearray()
        while len(buf) < size:
            chunk = self.reader.read(size - len(buf))
            if not chunk:
                raise ConnectionError("WebSocket closed")
            buf.extend(chunk)
        return bytes(buf)

    def receive(self):
        """Returns (opcode, bytes) where opcode is 1 (text) or 2 (binary)."""
        message = bytearray()
        active_opcode = None
        while True:
            first, second = self._read_exact(2)
            final = bool(first & 0x80)
            rsv = first & 0x70
            opcode = first & 0x0F
            masked = bool(second & 0x80)
            length = second & 0x7F
            if rsv or not masked:
                raise ProtocolError()
            if opcode >= 8 and (not final or length > 125):
                raise ProtocolError()
            if length == 126:
                length = struct.unpack("!H", self._read_exact(2))[0]
                if length < 126:
                    raise ProtocolError()
            elif length == 127:
                length = struct.unpack("!Q", self._read_exact(8))[0]
                if length < 65536 or (length >> 63):
                    raise ProtocolError()
            if length > MAX_MESSAGE or (opcode < 8 and len(message) + length > MAX_MESSAGE):
                raise ProtocolError(1009)
            mask = self._read_exact(4)
            raw = self._read_exact(length)
            if length:
                full_mask = (mask * ((length + 3) // 4))[:length]
                data = (int.from_bytes(raw, "big") ^ int.from_bytes(full_mask, "big")).to_bytes(length, "big")
            else:
                data = b""
            if opcode == 8:
                self.close()
                raise ConnectionError("WebSocket closed")
            if opcode == 9:
                with self.lock:
                    if not self.closed.is_set():
                        self._send_locked(data, opcode=10)
                continue
            if opcode == 10:
                continue
            if opcode not in (0, 1, 2):
                raise ProtocolError(1003)
            if opcode == 0:
                if active_opcode is None:
                    raise ProtocolError()
            else:
                if active_opcode is not None:
                    raise ProtocolError()
                active_opcode = opcode
            message.extend(data)
            if final:
                return active_opcode, bytes(message)
