"""Unit and integration tests for Pangdu blind WebSocket relay."""
import base64
import hashlib
import json
import os
import secrets
import socket
import struct
import threading
import time
import unittest
import urllib.request

from pangdu_relay.crypto import (
    host_fingerprint_from_pub,
    host_id_from_pub,
    phone_id_from_modulus,
    sign_ecdsa_p256_p1363_for_tests,
    verify_ecdsa_p256_p1363,
    verify_rsa3072_pkcs1_sha256,
)
from pangdu_relay.relay import RelayHub, create_server


class _TestWsClient:
    """Minimal RFC 6455 masked client for testing the blind relay over loopback."""

    def __init__(self, host, port, path):
        self.sock = socket.create_connection((host, port), timeout=5.0)
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        req = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}:{port}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n\r\n"
        ).encode("ascii")
        self.sock.sendall(req)
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("Handshake EOF")
            buf += chunk
        header, rest = buf.split(b"\r\n\r\n", 1)
        if b"101 " not in header.split(b"\r\n", 1)[0]:
            raise ConnectionError("Handshake rejected: " + header.decode("latin1"))
        self.buf = bytearray(rest)

    def _read_exact(self, n):
        while len(self.buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise ConnectionError("EOF")
            self.buf.extend(chunk)
        out = bytes(self.buf[:n])
        del self.buf[:n]
        return out

    def send_frame(self, opcode, data: bytes):
        mask = os.urandom(4)
        length = len(data)
        head = bytearray([0x80 | opcode])
        if length < 126:
            head.append(0x80 | length)
        elif length <= 65535:
            head.append(0x80 | 126)
            head.extend(struct.pack("!H", length))
        else:
            head.append(0x80 | 127)
            head.extend(struct.pack("!Q", length))
        head.extend(mask)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(data))
        self.sock.sendall(bytes(head) + masked)

    def send_json(self, obj):
        self.send_frame(1, json.dumps(obj, separators=(",", ":")).encode("utf-8"))

    def send_binary(self, data: bytes):
        self.send_frame(2, data)

    def recv(self):
        while True:
            b0, b1 = self._read_exact(2)
            opcode = b0 & 0x0F
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack("!H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._read_exact(8))[0]
            payload = self._read_exact(length)
            if opcode == 8:
                raise ConnectionError("Closed by peer")
            if opcode == 9:
                self.send_frame(10, payload)
                continue
            return opcode, payload

    def recv_json(self):
        op, data = self.recv()
        assert op == 1, f"Expected text, got {op}"
        return json.loads(data.decode("utf-8"))

    def close(self):
        try:
            self.send_frame(8, struct.pack("!H", 1000))
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass


def _gen_rsa3072():
    from cryptography.hazmat.primitives.asymmetric import padding, rsa
    from cryptography.hazmat.primitives import hashes
    priv = rsa.generate_private_key(public_exponent=65537, key_size=3072)
    mod = priv.public_key().public_numbers().n.to_bytes(384, "big")
    def sign(msg: bytes) -> bytes:
        return priv.sign(msg, padding.PKCS1v15(), hashes.SHA256())
    return mod, phone_id_from_modulus(mod), sign


class RelayTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        mod1, pid1, sign1 = _gen_rsa3072()
        mod2, pid2, sign2 = _gen_rsa3072()
        cls.rsa_mod, cls.phone_id, cls.rsa_sign = mod1, pid1, staticmethod(sign1)
        cls.rsa_mod2, cls.phone_id2, cls.rsa_sign2 = mod2, pid2, staticmethod(sign2)

    def setUp(self):
        self.hub = RelayHub()
        self.server = create_server("127.0.0.1", 0, self.hub)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.priv = int.from_bytes(hashlib.sha256(b"pangdu-test-host-key").digest(), "big")

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()

    def _register_pc(self, phones, pair_hash="", path="/v1/relay/pc"):
        pub65, _ = sign_ecdsa_p256_p1363_for_tests(self.priv, b"probe")
        host_id = host_id_from_pub(pub65)
        ts = int(time.time() * 1000)
        nonce = secrets.token_hex(16)
        msg = "\n".join(("pangdu-relay-pc-v1", host_id, str(ts), nonce, ",".join(phones), pair_hash)).encode("utf-8")
        pub65, sig64 = sign_ecdsa_p256_p1363_for_tests(self.priv, msg)
        ws = _TestWsClient("127.0.0.1", self.port, path)
        ws.send_json({
            "type": "register",
            "hostId": host_id,
            "pub": base64.b64encode(pub65).decode("ascii"),
            "ts": ts,
            "nonce": nonce,
            "phones": phones,
            "pairHash": pair_hash,
            "sig": base64.b64encode(sig64).decode("ascii"),
        })
        reply = ws.recv_json()
        self.assertEqual(reply["type"], "registered")
        return ws, host_id, pub65

    def test_crypto_primitives(self):
        pub65, sig64 = sign_ecdsa_p256_p1363_for_tests(self.priv, b"hello pangdu")
        fp = host_fingerprint_from_pub(pub65)
        self.assertTrue(fp.startswith("SHA256:") and len(fp) == 50)
        self.assertTrue(verify_ecdsa_p256_p1363(pub65, b"hello pangdu", sig64))
        self.assertFalse(verify_ecdsa_p256_p1363(pub65, b"tampered", sig64))
        rsa_sig = self.rsa_sign(b"test-phone-msg")
        self.assertTrue(verify_rsa3072_pkcs1_sha256(self.rsa_mod, b"test-phone-msg", rsa_sig))
        self.assertFalse(verify_rsa3072_pkcs1_sha256(self.rsa_mod, b"other-msg", rsa_sig))

    def test_healthz_and_prefix(self):
        for path in ("/healthz", "/pangdu-relay/healthz"):
            with urllib.request.urlopen(f"http://127.0.0.1:{self.port}{path}") as resp:
                data = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(data["ok"])
                self.assertEqual(data["service"], "pangdu-relay")

    def test_blind_binary_pump_and_revoke(self):
        observed = []
        self.hub.frame_observer = observed.append
        pc_ws, host_id, _ = self._register_pc([self.phone_id], path="/pangdu-relay/v1/relay/pc")
        try:
            # Unauthorized phone is rejected
            bad_phone = _TestWsClient("127.0.0.1", self.port, "/pangdu-relay/v1/relay/phone")
            ts = int(time.time() * 1000)
            nonce = secrets.token_hex(16)
            msg = "\n".join(("pangdu-relay-phone-v1", host_id, str(ts), nonce)).encode("ascii")
            bad_phone.send_json({
                "type": "connect", "hostId": host_id, "ts": ts, "nonce": nonce,
                "modulus": base64.b64encode(self.rsa_mod2).decode("ascii"),
                "signature": base64.b64encode(self.rsa_sign2(msg)).decode("ascii"),
            })
            err = bad_phone.recv_json()
            self.assertEqual(err["code"], "UNAUTHORIZED")
            bad_phone.close()

            # Authorized phone connects and receives ticket via PC control WS
            phone_ws = _TestWsClient("127.0.0.1", self.port, "/pangdu-relay/v1/relay/phone")
            ts2 = int(time.time() * 1000)
            nonce2 = secrets.token_hex(16)
            msg2 = "\n".join(("pangdu-relay-phone-v1", host_id, str(ts2), nonce2)).encode("ascii")
            phone_ws.send_json({
                "type": "connect", "hostId": host_id, "ts": ts2, "nonce": nonce2,
                "modulus": base64.b64encode(self.rsa_mod).decode("ascii"),
                "signature": base64.b64encode(self.rsa_sign(msg2)).decode("ascii"),
            })
            incoming = pc_ws.recv_json()
            self.assertEqual(incoming["type"], "incoming")
            accept_ws = _TestWsClient("127.0.0.1", self.port, "/pangdu-relay/v1/relay/accept/" + incoming["ticket"])
            accept_ws.send_json({"type": "accept", "secret": incoming["secret"]})

            self.assertEqual(phone_ws.recv_json()["type"], "ready")
            self.assertEqual(accept_ws.recv_json()["type"], "ready")

            # Pump opaque ciphertext both ways
            cipher1 = b"\x03" + os.urandom(96)
            cipher2 = b"\x03" + os.urandom(128)
            phone_ws.send_binary(cipher1)
            op, got1 = accept_ws.recv()
            self.assertEqual((op, got1), (2, cipher1))
            accept_ws.send_binary(cipher2)
            op, got2 = phone_ws.recv()
            self.assertEqual((op, got2), (2, cipher2))
            self.assertEqual(observed, [cipher1, cipher2])

            # Revoke phone on PC control WS -> active stream is closed immediately
            ts3 = int(time.time() * 1000)
            nonce3 = secrets.token_hex(16)
            u_msg = "\n".join(("pangdu-relay-update-v1", host_id, str(ts3), nonce3, "", "")).encode("utf-8")
            _, u_sig = sign_ecdsa_p256_p1363_for_tests(self.priv, u_msg)
            pc_ws.send_json({
                "type": "update", "ts": ts3, "nonce": nonce3, "phones": [], "pairHash": "",
                "sig": base64.b64encode(u_sig).decode("ascii"),
            })
            self.assertEqual(pc_ws.recv_json()["type"], "updated")
            with self.assertRaises(ConnectionError):
                phone_ws.recv()
            phone_ws.close()
            accept_ws.close()
        finally:
            pc_ws.close()

    def test_pairing_ticket_mode(self):
        invite = secrets.token_hex(16)
        pair_hash = hashlib.sha256(("pangdu-relay-pair-v1|" + invite).encode("ascii")).hexdigest()
        pc_ws, host_id, _ = self._register_pc([], pair_hash=pair_hash)
        try:
            # Wrong pairHash rejected
            bad = _TestWsClient("127.0.0.1", self.port, "/v1/relay/phone")
            bad.send_json({
                "type": "pair", "hostId": host_id,
                "ts": int(time.time() * 1000), "nonce": secrets.token_hex(16),
                "pairHash": "0" * 64,
            })
            self.assertEqual(bad.recv_json()["code"], "PAIR_DENIED")
            bad.close()

            # Valid pairHash opens blind stream
            phone_ws = _TestWsClient("127.0.0.1", self.port, "/v1/relay/phone")
            phone_ws.send_json({
                "type": "pair", "hostId": host_id,
                "ts": int(time.time() * 1000), "nonce": secrets.token_hex(16),
                "pairHash": pair_hash,
            })
            inc = pc_ws.recv_json()
            self.assertEqual(inc["kind"], "pair")
            acc = _TestWsClient("127.0.0.1", self.port, "/v1/relay/accept/" + inc["ticket"])
            acc.send_json({"type": "accept", "secret": inc["secret"]})
            self.assertEqual(phone_ws.recv_json()["type"], "ready")
            self.assertEqual(acc.recv_json()["type"], "ready")
            phone_ws.send_binary(b"\x01hello")
            self.assertEqual(acc.recv(), (2, b"\x01hello"))
            phone_ws.close()
            acc.close()
        finally:
            pc_ws.close()

    def test_device_code_unattended_access_mode(self):
        pub65, _ = sign_ecdsa_p256_p1363_for_tests(self.priv, b"probe")
        host_id = host_id_from_pub(pub65)
        device_code = "123456789"
        access_hash = hashlib.sha256(("pangdu-relay-access-v1|" + host_id + "|mySecret88").encode("utf-8")).hexdigest()
        ts = int(time.time() * 1000)
        nonce = secrets.token_hex(16)
        msg = "\n".join(("pangdu-relay-pc-v2", host_id, str(ts), nonce, "", "", device_code, access_hash)).encode("utf-8")
        pub65, sig64 = sign_ecdsa_p256_p1363_for_tests(self.priv, msg)
        pc_ws = _TestWsClient("127.0.0.1", self.port, "/v1/relay/pc")
        pc_ws.send_json({
            "type": "register",
            "hostId": host_id,
            "pub": base64.b64encode(pub65).decode("ascii"),
            "ts": ts,
            "nonce": nonce,
            "phones": [],
            "pairHash": "",
            "deviceCode": device_code,
            "accessHash": access_hash,
            "sig": base64.b64encode(sig64).decode("ascii"),
        })
        self.assertEqual(pc_ws.recv_json()["type"], "registered")
        try:
            # Wrong password hash is rejected with ACCESS_DENIED
            bad = _TestWsClient("127.0.0.1", self.port, "/v1/relay/phone")
            bad.send_json({
                "type": "access", "deviceCode": device_code,
                "ts": int(time.time() * 1000), "nonce": secrets.token_hex(16),
                "accessHash": "f" * 64,
            })
            self.assertEqual(bad.recv_json()["code"], "ACCESS_DENIED")
            bad.close()

            # Correct deviceCode + accessHash opens blind stream with zero PC click
            cli = _TestWsClient("127.0.0.1", self.port, "/v1/relay/phone")
            cli.send_json({
                "type": "access", "deviceCode": device_code,
                "ts": int(time.time() * 1000), "nonce": secrets.token_hex(16),
                "accessHash": access_hash,
            })
            inc = pc_ws.recv_json()
            self.assertEqual(inc["kind"], "access")
            acc = _TestWsClient("127.0.0.1", self.port, "/v1/relay/accept/" + inc["ticket"])
            acc.send_json({"type": "accept", "secret": inc["secret"]})
            ready = cli.recv_json()
            self.assertEqual(ready["type"], "ready")
            self.assertEqual(ready["hostId"], host_id)
            self.assertEqual(acc.recv_json()["type"], "ready")
            cli.send_binary(b"\x02unattended-ok")
            self.assertEqual(acc.recv(), (2, b"\x02unattended-ok"))
            cli.close()
            acc.close()
        finally:
            pc_ws.close()


if __name__ == "__main__":
    unittest.main()
