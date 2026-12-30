from __future__ import annotations

from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
import sqlite3
from typing import Iterator

def now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")

def run_migrations(db: sqlite3.Connection, migrations_dir: Path | None = None) -> None:
    db.execute("""
        CREATE TABLE IF NOT EXISTS schema_version (
            version INTEGER PRIMARY KEY
        );
    """)
    cur = db.execute("SELECT MAX(version) FROM schema_version")
    row = cur.fetchone()
    current_version = row[0] if (row and row[0] is not None) else 0

    if migrations_dir is None or not migrations_dir.exists():
        migrations_dir = Path(__file__).resolve().parent.parent / "migrations"

    if migrations_dir.exists():
        migration_files = sorted(migrations_dir.glob("*.sql"))
        for mfile in migration_files:
            try:
                v = int(mfile.name.split("_")[0])
            except ValueError:
                continue
            if v > current_version:
                sql = mfile.read_text(encoding="utf-8")
                db.executescript(sql)
                db.execute("INSERT OR REPLACE INTO schema_version(version) VALUES (?)", (v,))
                current_version = v
                db.commit()

def init_db(data_dir: Path, migrations_dir: Path | None = None) -> None:
    data_dir.mkdir(parents=True, exist_ok=True)
    db_path = data_dir / "feedback.sqlite3"
    with sqlite3.connect(db_path, timeout=10) as db:
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA journal_mode=WAL")
        db.executescript("""
            CREATE TABLE IF NOT EXISTS feedback (
                id TEXT PRIMARY KEY, request_id TEXT UNIQUE NOT NULL,
                payload_hash TEXT NOT NULL, token_hash TEXT NOT NULL,
                kind TEXT NOT NULL, message TEXT NOT NULL, contact TEXT NOT NULL,
                platform TEXT NOT NULL, app_version TEXT NOT NULL, os_version TEXT NOT NULL,
                status TEXT NOT NULL, reply TEXT NOT NULL DEFAULT '',
                memo TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL, updated_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS feedback_created ON feedback(created_at DESC);
            CREATE INDEX IF NOT EXISTS feedback_status ON feedback(status, created_at DESC);
            CREATE TABLE IF NOT EXISTS rate_limits (
                bucket TEXT NOT NULL, window_start INTEGER NOT NULL,
                hits INTEGER NOT NULL, PRIMARY KEY(bucket, window_start)
            );
            CREATE TABLE IF NOT EXISTS release_control (
                channel TEXT PRIMARY KEY CHECK(channel='stable'),
                paused INTEGER NOT NULL CHECK(paused IN (0, 1)),
                revision INTEGER NOT NULL,
                updated_at TEXT NOT NULL
            );
            INSERT OR IGNORE INTO release_control(channel, paused, revision, updated_at)
            VALUES ('stable', 0, 0, '');
            CREATE TABLE IF NOT EXISTS release_pending (
                channel TEXT PRIMARY KEY CHECK(channel='stable'),
                manifest TEXT NOT NULL, requester TEXT NOT NULL,
                requester_version INTEGER NOT NULL, expires_at INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS reviewed_releases (
                manifest TEXT PRIMARY KEY, requester TEXT NOT NULL, reviewer TEXT NOT NULL,
                reviewed_at TEXT NOT NULL, active INTEGER NOT NULL CHECK(active IN (0,1)),
                CHECK(requester <> reviewer)
            );
            CREATE UNIQUE INDEX IF NOT EXISTS one_active_release ON reviewed_releases(active) WHERE active=1;
        """)
        # Repair early databases even when schema_version already says 1.
        db.execute("BEGIN IMMEDIATE")
        columns = {row[1] for row in db.execute("PRAGMA table_info(feedback)")}
        if "memo" not in columns:
            db.execute("ALTER TABLE feedback ADD COLUMN memo TEXT NOT NULL DEFAULT ''")
        if "user_id" not in columns:
            db.execute("ALTER TABLE feedback ADD COLUMN user_id TEXT")
        db.commit()
        run_migrations(db, migrations_dir)
        if not db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='users'").fetchone():
            raise RuntimeError("Missing account migration. Include portal/migrations in the deployment.")
        db.execute("BEGIN IMMEDIATE")
        user_cols = {row[1] for row in db.execute("PRAGMA table_info(users)")}
        if "release_track" not in user_cols:
            db.execute("ALTER TABLE users ADD COLUMN release_track TEXT NOT NULL DEFAULT 'stable'")
        db.execute("""
            CREATE TABLE IF NOT EXISTS account_devices (
                user_id TEXT NOT NULL,
                device_code TEXT NOT NULL,
                host_name TEXT NOT NULL,
                platform TEXT NOT NULL DEFAULT 'windows',
                app_version TEXT NOT NULL DEFAULT '',
                lan_ips_json TEXT NOT NULL DEFAULT '[]',
                lan_ipv6s_json TEXT NOT NULL DEFAULT '[]',
                mesh_ip TEXT NOT NULL DEFAULT '',
                stream_port INTEGER NOT NULL DEFAULT 21128,
                control_port INTEGER NOT NULL DEFAULT 21120,
                host_id TEXT NOT NULL DEFAULT '',
                last_seen_at INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY (user_id, device_code)
            )
        """)
        db.execute("CREATE INDEX IF NOT EXISTS idx_account_devices_user_seen ON account_devices(user_id, last_seen_at DESC)")
        db.commit()

@contextmanager
def db_conn(data_dir: Path) -> Iterator[sqlite3.Connection]:
    db = sqlite3.connect(data_dir / "feedback.sqlite3", timeout=10)
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA busy_timeout=10000")
    try:
        with db:
            yield db
    finally:
        db.close()
