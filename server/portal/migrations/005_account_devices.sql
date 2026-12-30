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
    PRIMARY KEY (user_id, device_code),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_account_devices_user_seen ON account_devices(user_id, last_seen_at DESC);
