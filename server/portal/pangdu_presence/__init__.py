"""Optional, single-process presence directory. There is no global app or portal hook."""
import asyncio
import base64
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass
import hashlib
import hmac
import ipaddress
import json
import os
from pathlib import Path
import re
from threading import Lock
import time
from typing import Callable

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from fastapi import FastAPI, Request
from starlette.requests import ClientDisconnect
from starlette.responses import JSONResponse, Response

__all__ = ["create_app", "create_from_config"]
_SKEW = 30_000
_COLD_START = 2 * _SKEW + 1_000
_CONFIG_LIMIT = 1_048_576
_TTL = 90_000
_LIMIT = 16_384
_NO_STORE = {"Cache-Control": "no-store"}
_HEX = re.compile(r"[0-9a-f]{64}")
_NONCE = re.compile(r"[0-9a-f]{32}")
_COMMON = {"host", "ts", "nonce"}
_PUBLISH = _COMMON | {"phones", "addresses", "port", "mac"}
_LOOKUP = _COMMON | {"modulus", "signature"}


def _now() -> int:
    return time.time_ns() // 1_000_000


def _require(condition) -> None:
    if not condition:
        raise ValueError("Invalid presence input")


def _hex(value) -> bool:
    return isinstance(value, str) and _HEX.fullmatch(value) is not None


def _unique(pairs):
    data = dict(pairs)
    _require(len(data) == len(pairs))
    return data


async def _body(request: Request, fields: set[str]) -> dict:
    _require(not request.scope["query_string"])
    _require(request.headers.get("content-type", "").split(";", 1)[0].strip().lower() == "application/json")
    _require("content-encoding" not in request.headers)
    lengths = request.headers.getlist("content-length")
    if lengths:
        _require(len(lengths) == 1 and re.fullmatch(r"[0-9]{1,5}", lengths[0]) and int(lengths[0]) <= _LIMIT)
    raw = bytearray()
    async for chunk in request.stream():
        _require(len(raw) + len(chunk) <= _LIMIT)
        raw.extend(chunk)
    if lengths:
        _require(len(raw) == int(lengths[0]))
    data = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
    _require(type(data) is dict and data.keys() == fields)
    _require(_hex(data["host"]) and type(data["ts"]) is int and data["ts"] > 0)
    _require(isinstance(data["nonce"], str) and _NONCE.fullmatch(data["nonce"]))
    return data


def _public_addresses(values) -> None:
    _require(type(values) is list and len(values) <= 2)
    families = set()
    for value in values:
        _require(isinstance(value, str) and "%" not in value)
        address = ipaddress.ip_address(value)
        _require(address.version not in families and address.is_global and not address.is_multicast
                 and not address.is_reserved and not address.is_loopback and not address.is_link_local)
        if address.version == 6:
            _require(address.ipv4_mapped is None and not address.is_site_local)
        families.add(address.version)


def _authenticate_publication(data, key):
    phones, addresses, port = data["phones"], data["addresses"], data["port"]
    _require(type(phones) is list and len(phones) <= 100 and all(_hex(phone) for phone in phones))
    _require(len(phones) == len(set(phones)) and type(port) is int and 1 <= port <= 65535)
    _require(_hex(data["mac"]))
    _public_addresses(addresses)
    message = "\n".join(("pangdu-presence-v1", data["host"], str(data["ts"]), data["nonce"],
                         str(port), ",".join(phones), ",".join(addresses))).encode("ascii")
    expected = hmac.digest(key if key is not None else bytes(32), message, "sha256")
    _require(hmac.compare_digest(expected, bytes.fromhex(data["mac"])) and key is not None)


def _decode(value) -> bytes:
    _require(isinstance(value, str) and len(value) == 512)
    raw = base64.b64decode(value, validate=True)
    _require(len(raw) == 384)
    return raw


def _authenticate_phone(data) -> str:
    raw = _decode(data["modulus"])
    signature = _decode(data["signature"])
    modulus = int.from_bytes(raw, "big")
    _require(modulus.bit_length() == 3072 and modulus % 2 == 1)
    key = rsa.RSAPublicNumbers(65537, modulus).public_key()
    message = "\n".join(("pangdu-lookup-v1", data["host"], str(data["ts"]), data["nonce"])).encode("ascii")
    key.verify(signature, message, padding.PKCS1v15(), hashes.SHA256())
    return hashlib.sha256(raw).hexdigest()


@dataclass(frozen=True, repr=False)
class _Record:
    phones: frozenset[str]
    addresses: tuple[str, ...]
    port: int
    seen: int
    expires: int


class _Directory:
    def __init__(self, clock):
        self.clock = clock
        self.lock = Lock()
        self.records = {}
        self.last_publish = {}
        self.nonces = {}

    def _expire(self, now):
        for host in [k for k, row in self.records.items() if now >= row.expires]:
            del self.records[host]
        for token in [k for k, expires in self.nonces.items() if now > expires]:
            del self.nonces[token]

    def sweep(self):
        with self.lock:
            self._expire(self.clock())

    def _reserve(self, data, phone, now):
        host, ts = data["host"], data["ts"]
        _require(abs(ts - now) <= _SKEW)
        token = (host, phone, data["nonce"])
        _require(token not in self.nonces)
        # Only authenticated devices can fill this cache. Do not evict unexpired nonces.
        _require(sum(1 for h, p, _ in self.nonces if h == host and p == phone) < 256)
        self.nonces[token] = ts + _SKEW

    def publish(self, data):
        host, ts = data["host"], data["ts"]
        with self.lock:
            now = self.clock()
            self._expire(now)
            _require(ts > self.last_publish.get(host, 0))
            self._reserve(data, None, now)
            # Retain the high-water timestamp after withdrawal to prevent rollback.
            self.last_publish[host] = ts
            if not data["phones"]:
                self.records.pop(host, None)
                return
            self.records[host] = _Record(frozenset(data["phones"]), tuple(data["addresses"]),
                                         data["port"], ts, min(now, ts) + _TTL)

    def lookup(self, data, phone):
        with self.lock:
            now = self.clock()
            self._expire(now)
            row = self.records.get(data["host"])
            _require(row is not None and phone in row.phones)
            self._reserve(data, phone, now)
            return {"host": data["host"], "nonce": data["nonce"], "seen": row.seen,
                    "addresses": list(row.addresses), "port": row.port}


def create_from_config(*, clock: Callable[[], int] = _now) -> FastAPI:
    """Uvicorn factory. Read the external key map once and protect each process restart."""
    try:
        path = Path(os.environ["PANGDU_PRESENCE_KEY_FILE"])
        _require(path.is_absolute() and path.is_file())
        with path.open("rb") as stream:
            raw = stream.read(_CONFIG_LIMIT + 1)
        _require(0 < len(raw) <= _CONFIG_LIMIT)
        keys = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=_unique)
        _require(keys)
        return _application(keys, clock, clock() + _COLD_START)
    except (KeyError, OSError, ValueError, RecursionError):
        # A configuration failure must not put a path, key or JSON text in the error.
        raise RuntimeError("Invalid PANGDU_PRESENCE_KEY_FILE configuration") from None


def create_app(keys: dict[str, str], clock: Callable[[], int] = _now) -> FastAPI:
    """In-memory protocol tests only. Use create_from_config for the restart guard."""
    return _application(keys, clock, None)


def _application(keys: dict[str, str], clock: Callable[[], int], accept_after: int | None) -> FastAPI:
    _require(type(keys) is dict and all(_hex(host) and _hex(key) for host, key in keys.items()))
    secrets = {host: bytes.fromhex(key) for host, key in keys.items()}
    directory = _Directory(clock)

    async def sweep():
        while True:
            await asyncio.sleep(5)
            directory.sweep()

    @asynccontextmanager
    async def lifespan(_app):
        task = asyncio.create_task(sweep())
        try:
            yield
        finally:
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task

    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None, redirect_slashes=False, lifespan=lifespan)

    def require_ready():
        # An old instance could accept a request up to 30 s ahead of its clock.
        # Until both skew windows have elapsed, neither endpoint may accept data.
        if accept_after is not None:
            _require(clock() >= accept_after)

    @app.post("/v1/presence/publish")
    async def publish(request: Request):
        try:
            require_ready()
            data = await _body(request, _PUBLISH)
            _authenticate_publication(data, secrets.get(data["host"]))
            directory.publish(data)
            return JSONResponse({"ok": True}, headers=_NO_STORE)
        except (ValueError, RecursionError, ClientDisconnect):
            return Response(status_code=404, headers=_NO_STORE)

    @app.post("/v1/presence/lookup")
    async def lookup(request: Request):
        try:
            require_ready()
            data = await _body(request, _LOOKUP)
            _require(abs(data["ts"] - clock()) <= _SKEW)
            phone = _authenticate_phone(data)
            return JSONResponse(directory.lookup(data, phone), headers=_NO_STORE)
        except (ValueError, InvalidSignature, RecursionError, ClientDisconnect):
            return Response(status_code=404, headers=_NO_STORE)

    return app
