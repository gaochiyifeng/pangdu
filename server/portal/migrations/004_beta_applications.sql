CREATE TABLE IF NOT EXISTS beta_applications (
  id TEXT PRIMARY KEY,
  user_id TEXT NOT NULL,
  email TEXT NOT NULL,
  nickname TEXT NOT NULL DEFAULT '',
  platform TEXT NOT NULL CHECK(platform IN ('android', 'windows', 'macos', 'ios', 'all')),
  device_info TEXT NOT NULL DEFAULT '',
  reason TEXT NOT NULL DEFAULT '',
  status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending', 'approved', 'rejected')),
  admin_note TEXT NOT NULL DEFAULT '',
  assigned_release_id TEXT NOT NULL DEFAULT '',
  reviewed_by TEXT NOT NULL DEFAULT '',
  created_at TEXT NOT NULL,
  reviewed_at TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS beta_applications_user ON beta_applications(user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS beta_applications_status ON beta_applications(status, created_at DESC);

CREATE TABLE IF NOT EXISTS beta_grants (
  release_id TEXT NOT NULL,
  user_id TEXT NOT NULL,
  granted_by TEXT NOT NULL,
  note TEXT NOT NULL DEFAULT '',
  granted_at TEXT NOT NULL,
  PRIMARY KEY(release_id, user_id)
);
CREATE INDEX IF NOT EXISTS beta_grants_user ON beta_grants(user_id, granted_at DESC);
