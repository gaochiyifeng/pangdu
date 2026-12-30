"""Zero-dependency signature verification for Pangdu blind relay (ECDSA P-256 & RSA-3072)."""
import base64
import hashlib
import struct

# NIST P-256 (secp256r1) curve parameters
_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_A = _P - 3
_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
_G = (
    0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296,
    0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5,
)

# ASN.1 DigestInfo prefix for SHA-256 in PKCS#1 v1.5 RSA signatures
_SHA256_DIGEST_INFO = bytes.fromhex("3031300d060960864801650304020105000420")


def _on_curve(point):
    if point is None:
        return False
    x, y = point
    return 0 <= x < _P and 0 <= y < _P and (y * y - (x * x * x + _A * x + _B)) % _P == 0


def _point_add(p1, p2):
    if p1 is None:
        return p2
    if p2 is None:
        return p1
    x1, y1 = p1
    x2, y2 = p2
    if x1 == x2:
        if (y1 + y2) % _P == 0:
            return None
        lam = (3 * x1 * x1 + _A) * pow(2 * y1, -1, _P) % _P
    else:
        lam = (y2 - y1) * pow(x2 - x1, -1, _P) % _P
    x3 = (lam * lam - x1 - x2) % _P
    y3 = (lam * (x1 - x3) - y1) % _P
    return (x3, y3)


def _scalar_mult(k, point):
    result = None
    addend = point
    while k > 0:
        if k & 1:
            result = _point_add(result, addend)
        addend = _point_add(addend, addend)
        k >>= 1
    return result


def host_fingerprint_from_pub(pub_bytes: bytes) -> str:
    """Compute SHA256:<base64> fingerprint from 65-byte uncompressed P-256 public point."""
    if len(pub_bytes) != 65 or pub_bytes[0] != 0x04:
        raise ValueError("Invalid P-256 public point")
    x = int.from_bytes(pub_bytes[1:33], "big")
    y = int.from_bytes(pub_bytes[33:65], "big")
    if not _on_curve((x, y)):
        raise ValueError("Point not on P-256 curve")
    ssh_blob = (
        struct.pack("!I", 19) + b"ecdsa-sha2-nistp256"
        + struct.pack("!I", 8) + b"nistp256"
        + struct.pack("!I", 65) + pub_bytes
    )
    digest = hashlib.sha256(ssh_blob).digest()
    return "SHA256:" + base64.b64encode(digest).decode("ascii").rstrip("=")


def host_id_from_pub(pub_bytes: bytes) -> str:
    fp = host_fingerprint_from_pub(pub_bytes)
    return hashlib.sha256(fp.encode("ascii")).hexdigest()


def verify_ecdsa_p256_p1363(pub_bytes: bytes, message: bytes, sig_bytes: bytes) -> bool:
    """Verify 64-byte IEEE-P1363 (R||S) ECDSA-SHA256 signature against 65-byte P-256 point."""
    if len(pub_bytes) != 65 or pub_bytes[0] != 0x04 or len(sig_bytes) != 64:
        return False
    x = int.from_bytes(pub_bytes[1:33], "big")
    y = int.from_bytes(pub_bytes[33:65], "big")
    q = (x, y)
    if not _on_curve(q):
        return False
    r = int.from_bytes(sig_bytes[:32], "big")
    s = int.from_bytes(sig_bytes[32:], "big")
    if not (1 <= r < _N and 1 <= s < _N):
        return False
    z = int.from_bytes(hashlib.sha256(message).digest(), "big")
    w = pow(s, -1, _N)
    u1 = (z * w) % _N
    u2 = (r * w) % _N
    pt = _point_add(_scalar_mult(u1, _G), _scalar_mult(u2, q))
    return pt is not None and (pt[0] % _N) == r


def verify_rsa3072_pkcs1_sha256(modulus_bytes: bytes, message: bytes, sig_bytes: bytes) -> bool:
    """Verify RSA-3072 (e=65537) PKCS#1 v1.5 SHA-256 signature with exact padding check."""
    if len(modulus_bytes) != 384 or len(sig_bytes) != 384:
        return False
    n = int.from_bytes(modulus_bytes, "big")
    if n.bit_length() != 3072 or (n & 1) == 0:
        return False
    s = int.from_bytes(sig_bytes, "big")
    if s >= n:
        return False
    em = pow(s, 65537, n).to_bytes(384, "big")
    digest = hashlib.sha256(message).digest()
    t = _SHA256_DIGEST_INFO + digest
    ps_len = 384 - len(t) - 3
    if ps_len < 8:
        return False
    expected = b"\x00\x01" + (b"\xff" * ps_len) + b"\x00" + t
    # Constant-time byte compare
    diff = 0
    for a, b in zip(em, expected):
        diff |= a ^ b
    return diff == 0


def phone_id_from_modulus(modulus_bytes: bytes) -> str:
    if len(modulus_bytes) != 384:
        raise ValueError("Invalid RSA-3072 modulus")
    return hashlib.sha256(modulus_bytes).hexdigest()


def sign_ecdsa_p256_p1363_for_tests(priv_int: int, message: bytes) -> tuple:
    """Helper for unit tests: returns (pub65, sig64) using deterministic RFC-6979-like nonce."""
    import hmac
    pub = _scalar_mult(priv_int, _G)
    pub65 = b"\x04" + pub[0].to_bytes(32, "big") + pub[1].to_bytes(32, "big")
    z = int.from_bytes(hashlib.sha256(message).digest(), "big")
    k_bytes = hmac.digest(priv_int.to_bytes(32, "big"), message, "sha256")
    k = (int.from_bytes(k_bytes, "big") % (_N - 1)) + 1
    r_pt = _scalar_mult(k, _G)
    r = r_pt[0] % _N
    s = (pow(k, -1, _N) * (z + r * priv_int)) % _N
    return pub65, r.to_bytes(32, "big") + s.to_bytes(32, "big")
