CREATE TABLE IF NOT EXISTS beta_releases (
  id TEXT PRIMARY KEY,
  platform TEXT NOT NULL CHECK(platform IN ('android', 'windows', 'macos', 'ios')),
  version_name TEXT NOT NULL,
  version_code INTEGER NOT NULL,
  sha256 TEXT NOT NULL,
  size_bytes INTEGER NOT NULL DEFAULT 0,
  download_url TEXT NOT NULL DEFAULT '',
  stored_file TEXT NOT NULL DEFAULT '',
  file_name TEXT NOT NULL DEFAULT '',
  notes TEXT NOT NULL DEFAULT '',
  target_mode TEXT NOT NULL DEFAULT 'testers' CHECK(target_mode IN ('admin_only', 'testers', 'specific', 'all_logged_in')),
  target_users TEXT NOT NULL DEFAULT '[]',
  forced INTEGER NOT NULL DEFAULT 0 CHECK(forced IN (0, 1)),
  status TEXT NOT NULL DEFAULT 'active' CHECK(status IN ('draft', 'active', 'paused', 'revoked')),
  created_by TEXT NOT NULL,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS beta_releases_platform_status
  ON beta_releases(platform, status, version_code DESC);

CREATE TABLE IF NOT EXISTS beta_invites (
  code TEXT PRIMARY KEY,
  label TEXT NOT NULL DEFAULT '',
  max_uses INTEGER NOT NULL DEFAULT 10,
  used_count INTEGER NOT NULL DEFAULT 0,
  expires_at TEXT,
  revoked INTEGER NOT NULL DEFAULT 0 CHECK(revoked IN (0, 1)),
  created_by TEXT NOT NULL,
  created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS beta_receipts (
  release_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  action TEXT NOT NULL CHECK(action IN ('checked', 'downloaded', 'installed')),
  client_version_code INTEGER NOT NULL DEFAULT 0,
  at TEXT NOT NULL,
  PRIMARY KEY(release_id, user_id, action)
);
CREATE INDEX IF NOT EXISTS beta_receipts_release ON beta_receipts(release_id, action);
