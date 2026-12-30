"""Synthetic in-process tests only. No listeners, persisted secrets or outbound requests."""
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import hmac
import json
import secrets

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from fastapi.testclient import TestClient
import pytest
from uvicorn import Config

from pangdu_presence import create_app, create_from_config


PUBLISH = "/v1/presence/publish"
LOOKUP = "/v1/presence/lookup"
HOST = hashlib.sha256(b"SHA256:isolated-fingerprint").hexdigest()
KEY = secrets.token_hex(32)
NOW = 1_800_000_000_000
IPS = ["2606:4700:4700::1111", "1.1.1.1"]  # Literal data only.


def modulus(key):
    return key.public_key().public_numbers().n.to_bytes(384, "big")


@pytest.fixture(scope="module")
def phone():
    return rsa.generate_private_key(public_exponent=65537, key_size=3072)


@pytest.fixture
def state(phone):
    return [NOW], hashlib.sha256(modulus(phone)).hexdigest()


@pytest.fixture
def client(state):
    with TestClient(create_app({HOST: KEY}, lambda: state[0][0])) as local:
        yield local


def publish(state, **changes):
    clock, device = state
    data = dict(host=HOST, ts=clock[0], nonce=secrets.token_hex(16), phones=[device], addresses=IPS, port=2222)
    data.update(changes)
    text = (f"pangdu-presence-v1\n{data['host']}\n{data['ts']}\n{data['nonce']}\n{data['port']}\n"
            f"{','.join(data['phones'])}\n{','.join(data['addresses'])}")
    data["mac"] = hmac.new(bytes.fromhex(KEY), text.encode(), hashlib.sha256).hexdigest()
    return data


def lookup(state, key, **changes):
    data = dict(host=HOST, ts=state[0][0], nonce=secrets.token_hex(16))
    data.update(changes)
    text = f"pangdu-lookup-v1\n{data['host']}\n{data['ts']}\n{data['nonce']}"
    signed = key.sign(text.encode(), padding.PKCS1v15(), hashes.SHA256())
    data["modulus"] = base64.b64encode(modulus(key)).decode()
    data["signature"] = base64.b64encode(signed).decode()
    return data


def denied(response):
    assert response.status_code == 404
    assert response.content == b""
    assert response.headers["cache-control"] == "no-store"


def test_two_routes_only_and_no_config_in_response(client):
    assert sorted(route.path for route in client.app.routes) == sorted([PUBLISH, LOOKUP])
    for route in ["/", "/docs", "/openapi.json", "/v1/presence", "/api/v1/admin"]:
        assert client.get(route).status_code == 404


def test_success_expiry_and_logged_fields(client, state, phone, caplog):
    data = publish(state)
    response = client.post(PUBLISH, json=data)
    assert response.json() == {"ok": True}
    assert response.headers["cache-control"] == "no-store"
    state[0][0] += 89_999
    request = lookup(state, phone)
    result = client.post(LOOKUP, json=request)
    assert result.json() == dict(host=HOST, nonce=request["nonce"], seen=NOW, addresses=IPS, port=2222)
    assert result.headers["cache-control"] == "no-store"
    state[0][0] += 1
    denied(client.post(LOOKUP, json=lookup(state, phone)))
    assert not any(value in caplog.text for value in [KEY, HOST, state[1], *IPS, data["mac"], request["signature"]])


@pytest.mark.parametrize("addresses", [[], [IPS[0]], [IPS[1]], IPS[::-1]])
def test_empty_or_at_most_one_address_per_family(client, state, phone, addresses):
    assert client.post(PUBLISH, json=publish(state, addresses=addresses)).status_code == 200
    assert client.post(LOOKUP, json=lookup(state, phone)).json()["addresses"] == addresses


def test_full_list_then_remove_phone_and_withdraw(client, state, phone):
    peers = [secrets.token_hex(32) for _ in range(99)]
    data = publish(state, phones=peers + [state[1]])
    assert client.post(PUBLISH, json=data).status_code == 200
    assert client.post(LOOKUP, json=lookup(state, phone)).status_code == 200
    state[0][0] += 1
    assert client.post(PUBLISH, json=publish(state, phones=peers)).status_code == 200
    denied(client.post(LOOKUP, json=lookup(state, phone)))
    state[0][0] += 1
    assert client.post(PUBLISH, json=publish(state)).status_code == 200
    state[0][0] += 1
    assert client.post(PUBLISH, json=publish(state, phones=[])).status_code == 200
    denied(client.post(PUBLISH, json=data))
    denied(client.post(PUBLISH, json=publish(state, ts=NOW + 2)))
    denied(client.post(LOOKUP, json=lookup(state, phone)))


def test_publish_nonce_and_timestamp_order(client, state):
    data = publish(state)
    assert client.post(PUBLISH, json=data).status_code == 200
    denied(client.post(PUBLISH, json=data))
    denied(client.post(PUBLISH, json=publish(state)))
    denied(client.post(PUBLISH, json=publish(state, ts=NOW + 1, nonce=data["nonce"])))
    assert client.post(PUBLISH, json=publish(state, ts=NOW + 1)).status_code == 200


@pytest.mark.parametrize("delta, lifetime", [(-30_000, 60_000), (30_000, 90_000)])
def test_skew_never_extends_expiry(client, state, phone, delta, lifetime):
    assert client.post(PUBLISH, json=publish(state, ts=NOW + delta)).status_code == 200
    state[0][0] += lifetime - 1
    assert client.post(LOOKUP, json=lookup(state, phone)).status_code == 200
    state[0][0] += 1
    denied(client.post(LOOKUP, json=lookup(state, phone)))


def test_recreated_directory_requires_republication(state, phone):
    original = publish(state)
    with TestClient(create_app({HOST: KEY}, lambda: state[0][0])) as first:
        assert first.post(PUBLISH, json=original).status_code == 200
        assert first.post(LOOKUP, json=lookup(state, phone)).status_code == 200
    state[0][0] += 60_001
    with TestClient(create_app({HOST: KEY}, lambda: state[0][0])) as second:
        denied(second.post(LOOKUP, json=lookup(state, phone)))
        denied(second.post(PUBLISH, json=original))
        assert second.post(PUBLISH, json=publish(state)).status_code == 200
        assert second.post(LOOKUP, json=lookup(state, phone)).status_code == 200


@pytest.mark.parametrize("delta, allowed", [(-30_001, False), (-30_000, True), (30_000, True), (30_001, False)])
def test_clock_window(client, state, phone, delta, allowed):
    publication = client.post(PUBLISH, json=publish(state, ts=NOW + delta))
    if allowed:
        assert publication.status_code == 200
    else:
        denied(publication)
        assert client.post(PUBLISH, json=publish(state)).status_code == 200
    response = client.post(LOOKUP, json=lookup(state, phone, ts=NOW + delta))
    if allowed:
        assert response.status_code == 200
    else:
        denied(response)


def test_only_one_use_under_concurrent_requests(client, state, phone):
    publication = publish(state)
    query = lookup(state, phone)
    with ThreadPoolExecutor(max_workers=4) as pool:
        for endpoint, payload in [(PUBLISH, publication), (LOOKUP, query)]:
            statuses = list(pool.map(lambda _: client.post(endpoint, json=payload).status_code, range(4)))
            assert sorted(statuses) == [200, 404, 404, 404]
    denied(client.post(LOOKUP, json=lookup(state, phone, ts=NOW + 1, nonce=query["nonce"])))


@pytest.mark.parametrize("entry", [
    {"addresses": ["10.0.0.7"]}, {"addresses": ["::1"]}, {"addresses": ["::ffff:1.1.1.1"]},
    {"addresses": ["100.64.0.1"]}, {"addresses": ["2606:4700:4700::1111%1"]},
    {"addresses": ["ff02::1"]}, {"addresses": ["239.255.255.2"]}, {"addresses": ["computer.local"]},
    {"addresses": ["192.0.2.1"]}, {"addresses": [IPS[1], "8.8.8.8"]}, {"addresses": IPS * 2},
    {"phones": ["a" * 64] * 2}, {"phones": [f"{i:064x}" for i in range(101)]}, {"phones": ["F" * 64]},
    {"port": 0}, {"port": False}, {"port": 65536}, {"port": 1.0}, {"ts": True},
    {"nonce": "F" * 32}, {"host": "0" * 64}, {"other": "extra"}
])
def test_bad_signed_publications(client, state, entry):
    denied(client.post(PUBLISH, json=publish(state, **entry)))


def test_tampering_does_not_replace_current_data(client, state, phone):
    assert client.post(PUBLISH, json=publish(state)).status_code == 200
    altered = publish(state, ts=NOW + 1)
    for change in ({"port": 22}, {"phones": []}, {"addresses": IPS[::-1]}, {"mac": "0" * 64}):
        denied(client.post(PUBLISH, json=altered | change))
    assert client.post(LOOKUP, json=lookup(state, phone)).json()["port"] == 2222


def test_invalid_missing_or_unpaired_lookups(client, state, phone):
    denied(client.post(LOOKUP, json=lookup(state, phone)))
    assert client.post(PUBLISH, json=publish(state)).status_code == 200
    other = rsa.generate_private_key(public_exponent=65537, key_size=3072)
    denied(client.post(LOOKUP, json=lookup(state, other)))
    denied(client.post(LOOKUP, json=lookup(state, phone, host="0" * 64)))
    query = lookup(state, phone)
    for change in ({"port": 22}, {"nonce": "0" * 32}, {"ts": NOW - 1}, {"modulus": "!" * 512},
                   {"signature": "A" * 512}, {"signature": ""}, {"modulus": "A" * 512}):
        denied(client.post(LOOKUP, json=query | change))
    assert client.post(LOOKUP, json=query).status_code == 200


def test_strict_bounded_json(client, state):
    value = json.dumps(publish(state))
    headers = {"Content-Type": "application/json"}
    for data in [b"\xff", b"[]", b"{", b"[" * 20_000, ('{"host":"' + HOST + '",' + value[1:]).encode()]:
        denied(client.post(PUBLISH, content=data, headers=headers))
    denied(client.post(PUBLISH, content=iter([b" " * 9000, b" " * 9000, value.encode()]), headers=headers))
    denied(client.post(PUBLISH, content=value))
    denied(client.post(PUBLISH + "?ignored=1", content=value, headers=headers))
    assert client.post(PUBLISH, content=value, headers=headers).status_code == 200


def test_isolation_and_empty_or_invalid_config(state):
    for config in ({HOST: ""}, {"missing": KEY}, {HOST: "A" * 64}):
        with pytest.raises(ValueError):
            create_app(config)
    with TestClient(create_app({}, lambda: NOW)) as empty:
        denied(empty.post(PUBLISH, json=publish(state)))


@pytest.fixture
def external_config(monkeypatch, tmp_path):
    path = tmp_path / "test-keys.json"
    path.write_text(json.dumps({HOST: KEY}), encoding="utf-8-sig")
    monkeypatch.setenv("PANGDU_PRESENCE_KEY_FILE", str(path))
    return path


def test_uvicorn_factory_loads_without_binding(external_config, state):
    config = Config("pangdu_presence:create_from_config", factory=True, workers=1, access_log=False,
                    log_config=None, ws="none")
    config.load()
    assert config.loaded
    with TestClient(config.loaded_app) as client:
        denied(client.post(PUBLISH, json=publish(state)))


def test_production_restart_blocks_fast_clock_replay(external_config, state, phone):
    clock = state[0]
    with TestClient(create_from_config(clock=lambda: clock[0])) as first:
        denied(first.post(PUBLISH, json=publish(state)))
        clock[0] += 61_000
        previous_publish = publish(state, ts=clock[0] + 30_000)
        previous_lookup = lookup(state, phone, ts=clock[0] + 30_000)
        assert first.post(PUBLISH, json=previous_publish).status_code == 200
        assert first.post(LOOKUP, json=previous_lookup).status_code == 200

    started = clock[0]
    with TestClient(create_from_config(clock=lambda: clock[0])) as second:
        for delay in (0, 30_000, 59_999, 60_000, 60_999):
            clock[0] = started + delay
            denied(second.post(PUBLISH, json=previous_publish))
            denied(second.post(LOOKUP, json=previous_lookup))
            denied(second.post(PUBLISH, json=publish(state)))
        clock[0] = started + 61_000
        denied(second.post(PUBLISH, json=previous_publish))
        assert second.post(PUBLISH, json=publish(state)).status_code == 200
        denied(second.post(LOOKUP, json=previous_lookup))
        assert second.post(LOOKUP, json=lookup(state, phone)).status_code == 200


def test_config_load_fails_closed(monkeypatch, external_config):
    for data in (b"{}", b"", b"[]", b"{", b"\xff", b" " * 1_048_577,
                 json.dumps({HOST: KEY + "."}).encode(),
                 ('{"%s":"%s","%s":"%s"}' % (HOST, KEY, HOST, KEY)).encode()):
        external_config.write_bytes(data)
        with pytest.raises(RuntimeError) as error:
            create_from_config()
        assert str(error.value) == "Invalid PANGDU_PRESENCE_KEY_FILE configuration"
        assert error.value.__suppress_context__
    for path in (external_config.parent, external_config.parent / "missing", "relative.json"):
        monkeypatch.setenv("PANGDU_PRESENCE_KEY_FILE", str(path))
        with pytest.raises(RuntimeError):
            create_from_config()
    monkeypatch.delenv("PANGDU_PRESENCE_KEY_FILE")
    with pytest.raises(RuntimeError):
        create_from_config()
