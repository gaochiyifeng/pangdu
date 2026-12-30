from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import secrets
import threading
from urllib.parse import urlsplit
from typing import Optional

from fastapi import FastAPI, Request, APIRouter
from fastapi.exceptions import RequestValidationError
from fastapi.responses import FileResponse, RedirectResponse

from .admin import router as admin_router
from .auth import router as auth_router
from .beta import MAX_BETA_UPLOAD_BYTES, router as beta_router
from .db import db_conn, init_db
from .devices import router as devices_router
from .feedback import ApiError, MAX_BODY, error_response, router as feedback_router
from .mail import Mailer
from .relay_auth import router as relay_auth_router
from .windows import router as windows_router
from .releases import STABLE, LEGACY, archive_digest, release, bucket_number, canary_candidate

PREFIX = "/pangdu/api/v1"
PUBLIC = "/api/v1"
DEFAULT_ORIGIN = "https://portal.example.com"
_PLACEHOLDER_SECRET_MARKERS = (
    "replace-with",
    "changeme",
    "example",
    "default-jwt",
    "your-secret",
    "placeholder",
)


def _is_placeholder_secret(value: str) -> bool:
    low = (value or "").strip().lower()
    return any(marker in low for marker in _PLACEHOLDER_SECRET_MARKERS)
STATIC = Path(__file__).resolve().parent.parent / "static"
PUBLIC_SITE_FILES = frozenset("""
    index.html download.html help.html licenses.html privacy.html account.html login.html
    register.html reset.html accounts.css accounts.js
    icons.js guide.js guide.css shared.css site.css site-orbit.css site.js download.css
    release-client.js pet-player.js pet-display.css
    assets/pangdu-app.svg assets/pangdu-prism.svg assets/pangdu-pup.webp assets/pangdu-jump.webp
    assets/pangdu-blink.webp assets/pangdu-rest.webp assets/pangdu-turn.webp assets/pangdu-walk.webp
    assets/pangdu-sniff.webp assets/Lucide-LICENSE.txt assets/markdown-it-LICENSE.txt
""".split())
ADMIN_SITE_FILES = frozenset({"admin.html", "admin.css", "admin.js"})
SITE_FILES = PUBLIC_SITE_FILES | ADMIN_SITE_FILES


def valid_origin(url):
    parsed = urlsplit(url)
    return (parsed.scheme == "https" and parsed.hostname and not parsed.username and
            not parsed.password and not parsed.path and not parsed.query and not parsed.fragment
            and re.fullmatch(r"https://[A-Za-z0-9.-]+(?::[0-9]+)?", url))



@dataclass(frozen=True)
class Settings:
    data_dir: Path
    receipt_secret: str
    admin_token: str
    allowed_origin: str = DEFAULT_ORIGIN
    submit_limit: int = 10
    submit_window: int = 3600
    read_limit: int = 120
    read_window: int = 600
    jwt_secret: str = field(default_factory=lambda: secrets.token_urlsafe(48))
    access_ttl: int = 86400  # 24 hours
    refresh_ttl: int = 2592000  # 30 days
    refresh_grace_seconds: int = 30
    turnstile_site_key: Optional[str] = None
    turnstile_secret: Optional[str] = None
    portal_base_url: str = DEFAULT_ORIGIN
    legacy_origin: str = ""
    stable_release_dir: Path | None = None
    canary_release_dir: Path | None = None
    canary_buckets: int = 0
    legacy_release_dir: Path | None = None
    release_public_keys: dict[str, str] = field(default_factory=dict)
    windows_release_dir: Path | None = None
    windows_public_keys: dict[str, str] = field(default_factory=dict)
    windows_version_code: int = 0
    windows_approved_sha256: str = ""
    expose_admin_ui: bool = False
    allow_legacy_admin_token: bool = True
    allow_no_smtp: bool = False
    email_suffix_whitelist: tuple[str, ...] = ()
    relay_ticket_secret: str = ""
    relay_ticket_ttl: int = 900
    relay_control_url: str = ""
    relay_official_node_json: str = ""
    relay_beta_nodes_json: str = ""

    @classmethod
    def from_env(cls) -> "Settings":
        origin = os.environ.get("PANGDU_ALLOWED_ORIGIN", DEFAULT_ORIGIN)
        stable = os.environ.get("PANGDU_RELEASE_DIR")
        canary = os.environ.get("PANGDU_CANARY_RELEASE_DIR")
        canary_buckets = int(os.environ.get("PANGDU_CANARY_BUCKETS", "0"))
        legacy = os.environ.get("PANGDU_LEGACY_RELEASE_DIR")
        windows = os.environ.get("PANGDU_WINDOWS_RELEASE_DIR")
        expose_admin_ui = os.environ.get("PANGDU_EXPOSE_ADMIN_UI", "0").strip().lower() in {"1", "true", "yes"}
        allow_legacy_admin_token = os.environ.get("PANGDU_ALLOW_LEGACY_ADMIN_TOKEN", "0").strip().lower() in {"1", "true", "yes"}
        allow_no_smtp = os.environ.get("PANGDU_ALLOW_NO_SMTP", "0").strip().lower() in {"1", "true", "yes"}
        raw_wl = os.environ.get("PANGDU_EMAIL_SUFFIX_WHITELIST", "").strip()
        email_suffix_whitelist = tuple(s.strip().lower() for s in raw_wl.split(",") if s.strip())
        return cls(
            data_dir=Path(os.environ.get("PANGDU_DATA_DIR", "/var/lib/pangdu-portal")),
            receipt_secret=os.environ.get("PANGDU_RECEIPT_SECRET", ""),
            admin_token=os.environ.get("PANGDU_ADMIN_TOKEN", ""),
            allowed_origin=origin,
            jwt_secret=os.environ.get("PANGDU_JWT_SECRET", ""),
            access_ttl=int(os.environ.get("PANGDU_ACCESS_TTL", "86400")),
            refresh_ttl=int(os.environ.get("PANGDU_REFRESH_TTL", "2592000")),
            refresh_grace_seconds=int(os.environ.get("PANGDU_REFRESH_GRACE_SECONDS", "30")),
            turnstile_site_key=os.environ.get("PANGDU_TURNSTILE_SITE_KEY") or None,
            turnstile_secret=os.environ.get("PANGDU_TURNSTILE_SECRET") or None,
            portal_base_url=os.environ.get("PANGDU_PORTAL_BASE_URL", origin),
            legacy_origin=os.environ.get("PANGDU_LEGACY_ORIGIN", ""),
            stable_release_dir=Path(stable) if stable else None,
            canary_release_dir=Path(canary) if canary else None,
            canary_buckets=canary_buckets,
            legacy_release_dir=Path(legacy) if legacy else None,
            windows_release_dir=Path(windows) if windows else None,
            windows_public_keys=json.loads(os.environ.get("PANGDU_WINDOWS_PUBLIC_KEYS", "{}")),
            windows_version_code=int(os.environ.get("PANGDU_WINDOWS_VERSION_CODE", "0")),
            windows_approved_sha256=os.environ.get("PANGDU_WINDOWS_APPROVED_SHA256", ""),
            release_public_keys=json.loads(os.environ.get("PANGDU_RELEASE_PUBLIC_KEYS", "{}")),
            expose_admin_ui=expose_admin_ui,
            allow_legacy_admin_token=allow_legacy_admin_token,
            allow_no_smtp=allow_no_smtp,
            email_suffix_whitelist=email_suffix_whitelist,
            relay_ticket_secret=os.environ.get("PANGDU_RELAY_TICKET_SECRET", "").strip(),
            relay_ticket_ttl=int(os.environ.get("PANGDU_RELAY_TICKET_TTL", "900")),
            relay_control_url=os.environ.get("PANGDU_RELAY_CONTROL_URL", "").strip(),
            relay_official_node_json=os.environ.get("PANGDU_OFFICIAL_RELAY_NODE", "").strip(),
            relay_beta_nodes_json=os.environ.get("PANGDU_BETA_RELAY_NODES", "").strip(),
        )

def create_app(settings: Settings | None = None, mailer: Optional[Mailer] = None) -> FastAPI:
    production = settings is None
    settings = settings or Settings.from_env()
    keys = (settings.receipt_secret, settings.admin_token, settings.jwt_secret)
    if (len(set(keys)) != 3 or any(len(key.strip()) < 32 or key != key.strip() or _is_placeholder_secret(key) for key in keys)
            or settings.jwt_secret == "default-jwt-secret-for-dev-32-bytes-long"):
        raise RuntimeError("Use three distinct persistent non-placeholder secrets (32+ characters) for admin, receipts and JWT.")
    if settings.relay_ticket_secret and (
            len(settings.relay_ticket_secret) < 32 or _is_placeholder_secret(settings.relay_ticket_secret)):
        raise RuntimeError("PANGDU_RELAY_TICKET_SECRET must be a non-placeholder secret of at least 32 characters.")
    if not valid_origin(settings.allowed_origin) or (settings.legacy_origin and not valid_origin(settings.legacy_origin)):
        raise RuntimeError("Configure HTTPS origins without paths.")
    if settings.portal_base_url not in {settings.allowed_origin, settings.allowed_origin + "/pangdu"}:
        raise RuntimeError("Reset links must use the configured site origin.")
    if settings.legacy_origin == settings.allowed_origin or settings.refresh_ttl <= settings.access_ttl or settings.access_ttl <= 0:
        raise RuntimeError("Check legacy origin and session lifetimes.")
    if bool(settings.turnstile_site_key) != bool(settings.turnstile_secret):
        raise RuntimeError("Turnstile requires both site and secret keys.")
    if not isinstance(settings.release_public_keys, dict) or (settings.stable_release_dir and not settings.release_public_keys):
        raise RuntimeError("A stable channel requires trusted public keys.")
    if type(settings.canary_buckets) is not int or not 0 <= settings.canary_buckets <= 100:
        raise RuntimeError("PANGDU_CANARY_BUCKETS must be an integer from 0 to 100.")
    if settings.canary_buckets and not settings.canary_release_dir:
        raise RuntimeError("PANGDU_CANARY_RELEASE_DIR is required when canary buckets are enabled.")
    delivery = mailer or Mailer.from_env()
    if production and delivery.mock_mode and not settings.allow_no_smtp:
        raise RuntimeError("Configure SMTP before starting the production portal.")
    init_db(settings.data_dir)

    app = FastAPI(title="Pangdu Portal API", docs_url=None, redoc_url=None, openapi_url=None)
    app.state.settings = settings
    app.state.mailer = delivery
    app.state.refresh_grace_cache = {}
    app.state.refresh_grace_lock = threading.Lock()
    api = APIRouter()

    @app.exception_handler(ApiError)
    async def api_error_handler(_request: Request, exc: ApiError):
        return error_response(exc.status, exc.code, exc.message)

    @app.exception_handler(RequestValidationError)
    async def validation_error_handler(_request: Request, _exc: RequestValidationError):
        return error_response(400, "invalid_request", "请求参数格式不正确。")

    @app.middleware("http")
    async def protection(request: Request, call_next):
        origin = request.headers.get("origin")
        if origin and origin not in (settings.allowed_origin, settings.legacy_origin):
            return error_response(403, "origin_denied", "请从胖嘟官网或 App 提交。")
        if request.method in {"POST", "PATCH", "PUT"}:
            ct = request.headers.get("content-type", "").split(";")[0].strip().lower()
            is_beta_upload = request.method == "POST" and request.url.path in {
                PUBLIC + "/admin/beta/upload",
                PREFIX + "/admin/beta/upload",
            }
            if is_beta_upload:
                if ct != "application/octet-stream":
                    return error_response(415, "octet_stream_required", "上传内测包请使用 application/octet-stream。")
                length = request.headers.get("content-length", "")
                if length and (not length.isdigit() or len(length) > 10 or int(length) > MAX_BETA_UPLOAD_BYTES):
                    return error_response(413, "body_too_large", "内测安装包超过 200 MB 上限。")
            else:
                if ct != "application/json":
                    return error_response(415, "json_required", "请使用 JSON 提交。")
                length = request.headers.get("content-length", "")
                if length and (not length.isdigit() or len(length) > 8 or int(length) > MAX_BODY):
                    return error_response(413, "body_too_large", "反馈内容过大，请精简后再提交。")
        response = await call_next(request)
        response.headers["Cache-Control"] = "no-store"
        if (request.url.path == STABLE + "/latest.json" or request.url.path.startswith(STABLE + "/apks/")
                or request.url.path in (PUBLIC + "/download/latest", PREFIX + "/download/latest")):
            response.headers["Vary"] = "X-Pangdu-Bucket"
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["Referrer-Policy"] = "no-referrer"
        response.headers["X-Frame-Options"] = "DENY"
        if response.headers.get("content-type", "").startswith("text/html"):
            challenge = " https://challenges.cloudflare.com" if settings.turnstile_site_key else ""
            response.headers["Content-Security-Policy"] = (
                f"default-src 'self'; script-src 'self'{challenge}; frame-src 'self'{challenge}; "
                "style-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'"
            )
        return response

    @api.get("/health")
    async def health():
        with db_conn(settings.data_dir) as db:
            db.execute("SELECT 1").fetchone()
        return {"ok": True}

    @api.get("/site-config")
    async def site_config():
        return {
            "turnstile_site_key": settings.turnstile_site_key,
            "registration_open": True,
            "email_verification_required": not (settings.allow_no_smtp and delivery.mock_mode),
            "email_suffix_whitelist": list(settings.email_suffix_whitelist),
            "relay_auth_required": True,
            "beta_apply_enabled": True,
        }

    @app.get(STABLE + "/latest.json")
    def stable_manifest(request: Request):
        return release(settings, bucket=bucket_number(request.headers))

    @app.get(LEGACY + "/latest.json")
    def legacy_manifest():
        return release(settings, legacy=True)

    @app.api_route(STABLE + "/apks/{name}", methods=["GET","HEAD"])
    @app.api_route(LEGACY + "/apks/{name}", methods=["GET","HEAD"])
    def archive(request: Request, name: str):
        legacy = request.url.path.startswith(LEGACY + "/")
        folder = settings.legacy_release_dir if legacy else settings.stable_release_dir
        if (not folder or (legacy and not settings.legacy_origin)
                or not re.fullmatch(r"pangdu-[A-Za-z0-9._-]+-[0-9]+-[a-f0-9]{12}\.apk", name)):
            raise ApiError(404, "not_found", "未找到安装包。")
        try:
            if legacy:
                # The original channel retains its separate immutable URL contract.
                apk = folder / "apks" / name
                if not archive_digest(apk).startswith(apk.stem.rsplit("-", 1)[1]):
                    raise ValueError("content changed")
            else:
                # A digest prefix alone is not authorization to distribute a file.
                # Direct, HEAD and Range requests must respect the same pause state.
                bucket = bucket_number(request.headers)
                current = release(settings, bucket=bucket)
                apk = folder / "apks" / name
                if current["apkUrl"].rsplit("/", 1)[1] == name and settings.canary_release_dir:
                    selected_canary = canary_candidate(settings, bucket)
                    if selected_canary and selected_canary["apkUrl"] == current["apkUrl"]:
                        apk = settings.canary_release_dir / "apks" / name
                if current["apkUrl"].rsplit("/", 1)[1] != name:
                    previous = release(settings, history_name=name)
                    if previous["versionCode"] >= current["versionCode"]:
                        raise ValueError("not an older release")
        except (ValueError, OSError, ApiError):
            raise ApiError(404, "not_found", "未找到安装包。") from None
        return FileResponse(apk, filename=name, media_type="application/vnd.android.package-archive")

    @api.get("/download/latest")
    def download_latest(request: Request, sha256: str | None = None):
        legacy = request.url.path.startswith(PREFIX + "/")
        selected = release(settings, legacy, bucket=None if legacy else bucket_number(request.headers))
        if sha256 is not None and sha256 != selected["sha256"]:
            raise ApiError(409, "release_changed", "版本已更新，请刷新下载页。")
        today = datetime.now(timezone.utc).strftime("%Y-%m-%d")
        with db_conn(settings.data_dir) as db:
            db.execute("""
                INSERT INTO downloads (version, day, count) VALUES (?, ?, 1)
                ON CONFLICT(version, day) DO UPDATE SET count = count + 1
            """, (selected["versionName"], today))
        return RedirectResponse(url=selected["apkUrl"], status_code=302)

    for router in (feedback_router, auth_router, admin_router, beta_router, relay_auth_router, devices_router):
        api.include_router(router)
    app.include_router(windows_router)
    app.include_router(api, prefix=PUBLIC)
    app.include_router(api, prefix=PREFIX)

    # Serve only approved pages and assets, including from the old subdirectory.
    # Admin UI assets (admin.html / admin.js / admin.css) are isolated and hidden by default.
    allowed_site_files = SITE_FILES if settings.expose_admin_ui else PUBLIC_SITE_FILES

    @app.api_route("/{path:path}", methods=["GET", "HEAD"])
    async def site(path: str):
        name = path.removeprefix("/").removeprefix("pangdu/") or "index.html"
        if name not in allowed_site_files or not (STATIC / name).is_file():
            raise ApiError(404, "not_found", "找不到这个页面。")
        return FileResponse(STATIC / name)

    return app
