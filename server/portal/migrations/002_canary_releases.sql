CREATE TABLE IF NOT EXISTS release_canary_control (
  channel TEXT PRIMARY KEY CHECK(channel='canary'),
  paused INTEGER NOT NULL CHECK(paused IN (0, 1)),
  revision INTEGER NOT NULL,
  updated_at TEXT NOT NULL
);
INSERT OR IGNORE INTO release_canary_control(channel, paused, revision, updated_at)
VALUES ('canary', 1, 0, '');

CREATE TABLE IF NOT EXISTS release_canary_pending (
  channel TEXT PRIMARY KEY CHECK(channel='canary'),
  manifest TEXT NOT NULL,
  requester TEXT NOT NULL,
  requester_version INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS reviewed_canary_releases (
  manifest TEXT PRIMARY KEY,
  requester TEXT NOT NULL,
  reviewer TEXT NOT NULL,
  reviewed_at TEXT NOT NULL,
  active INTEGER NOT NULL CHECK(active IN (0, 1)),
  CHECK(requester <> reviewer)
);
CREATE UNIQUE INDEX IF NOT EXISTS one_active_canary_release
  ON reviewed_canary_releases(active) WHERE active=1;
