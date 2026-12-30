"""Root-only consistent SQLite backup. No stdout secrets and no automatic deletion.

Run: /opt/pangdu-portal/venv/bin/python /opt/pangdu-portal/backup.py
Back up /etc/pangdu-portal.env separately using the operator's private backup system.
"""
from datetime import datetime, timezone
import os
from pathlib import Path
import sqlite3
from contextlib import closing


def copy_consistent(source: Path, target: Path) -> Path:
    """Copy the current SQLite snapshot to a fresh path, never replace a live file."""
    if not source.is_file() or source.is_symlink():
        raise FileNotFoundError("Expected a regular database file.")
    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    # Exclusive creation also refuses an existing destination and dangling links.
    os.close(os.open(target, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
    try:
        with closing(sqlite3.connect(source.resolve().as_uri() + "?mode=ro", uri=True)) as src:
            if not src.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='feedback'").fetchone():
                raise ValueError("Not a portal database.")
            with closing(sqlite3.connect(target)) as dst:
                src.backup(dst)
                if dst.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
                    raise RuntimeError("Backup integrity check failed.")
        target.chmod(0o600)
        return target
    except BaseException:
        target.unlink(missing_ok=True)
        raise


def main():
    if hasattr(os, "geteuid") and os.geteuid() != 0:
        raise SystemExit("Run the backup as root.")
    os.umask(0o077)
    source = Path("/var/lib/pangdu-portal/feedback.sqlite3")
    target_dir = Path("/var/backups/pangdu-portal")
    if not source.is_file():
        raise SystemExit("Feedback database does not exist.")
    target_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    target = target_dir / ("feedback-" + stamp + ".sqlite3")
    copy_consistent(source, target)
    print("Created consistent feedback backup:", target.name)


if __name__ == "__main__":
    main()
