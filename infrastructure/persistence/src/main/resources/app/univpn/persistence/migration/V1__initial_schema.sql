-- No column in this schema may hold a password, private key or token.
-- profile_secret records only WHICH secrets exist; their values live in the system keyring.

CREATE TABLE profile_group (
    id   TEXT PRIMARY KEY,
    name TEXT NOT NULL CHECK (length(trim(name)) > 0)
) STRICT;

CREATE TABLE vpn_profile (
    id                TEXT PRIMARY KEY,
    name              TEXT    NOT NULL CHECK (length(trim(name)) > 0),
    protocol          TEXT    NOT NULL,
    server_host       TEXT,
    server_port       INTEGER CHECK (server_port BETWEEN 1 AND 65535),
    username          TEXT,
    group_id          TEXT REFERENCES profile_group (id) ON DELETE SET NULL,
    is_favorite       INTEGER NOT NULL DEFAULT 0 CHECK (is_favorite IN (0, 1)),
    is_default        INTEGER NOT NULL DEFAULT 0 CHECK (is_default IN (0, 1)),
    config            TEXT CHECK (config IS NULL OR config NOT LIKE '%PRIVATE KEY-----%'),
    created_at        INTEGER NOT NULL,
    updated_at        INTEGER NOT NULL,
    last_connected_at INTEGER
) STRICT;

CREATE UNIQUE INDEX ux_vpn_profile_default ON vpn_profile (is_default) WHERE is_default = 1;
CREATE INDEX ix_vpn_profile_group ON vpn_profile (group_id);

CREATE TABLE profile_option (
    profile_id TEXT NOT NULL REFERENCES vpn_profile (id) ON DELETE CASCADE,
    name       TEXT NOT NULL,
    value      TEXT NOT NULL,
    PRIMARY KEY (profile_id, name)
) STRICT, WITHOUT ROWID;

CREATE TABLE profile_secret (
    profile_id TEXT NOT NULL REFERENCES vpn_profile (id) ON DELETE CASCADE,
    name       TEXT NOT NULL,
    PRIMARY KEY (profile_id, name)
) STRICT, WITHOUT ROWID;

CREATE TABLE connection_history (
    id             TEXT PRIMARY KEY,
    profile_id     TEXT REFERENCES vpn_profile (id) ON DELETE SET NULL,
    profile_name   TEXT    NOT NULL,
    protocol       TEXT    NOT NULL,
    server         TEXT,
    started_at     INTEGER NOT NULL,
    ended_at       INTEGER,
    outcome        TEXT    NOT NULL,
    detail         TEXT,
    received_bytes INTEGER NOT NULL DEFAULT 0,
    sent_bytes     INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX ix_connection_history_started ON connection_history (started_at DESC);
CREATE INDEX ix_connection_history_profile ON connection_history (profile_id);

CREATE TABLE connection_event (
    id         INTEGER PRIMARY KEY,
    history_id TEXT    NOT NULL REFERENCES connection_history (id) ON DELETE CASCADE,
    at         INTEGER NOT NULL,
    phase      TEXT    NOT NULL,
    message    TEXT    NOT NULL
) STRICT;

CREATE INDEX ix_connection_event_history ON connection_event (history_id, at);

CREATE TABLE app_setting (
    name  TEXT PRIMARY KEY,
    value TEXT NOT NULL
) STRICT, WITHOUT ROWID;
