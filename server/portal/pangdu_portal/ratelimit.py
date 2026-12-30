from __future__ import annotations

import sqlite3
import time

def check_rate_limit(db: sqlite3.Connection, key: str, limit: int, window: int) -> bool:
    start = int(time.time()) // window * window
    db.execute("DELETE FROM rate_limits WHERE window_start < ?", (int(time.time()) - 86400,))
    row = db.execute("SELECT hits FROM rate_limits WHERE bucket = ? AND window_start = ?", (key, start)).fetchone()
    if row and row["hits"] >= limit:
        return False
    db.execute(
        "INSERT INTO rate_limits (bucket, window_start, hits) VALUES (?, ?, 1) ON CONFLICT(bucket, window_start) DO UPDATE SET hits = hits + 1",
        (key, start),
    )
    return True
