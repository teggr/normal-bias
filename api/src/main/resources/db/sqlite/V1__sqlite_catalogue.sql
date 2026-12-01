CREATE TABLE tracks (
 id VARCHAR(64) PRIMARY KEY NOT NULL,
 filename VARCHAR(1024) NOT NULL,
 title VARCHAR(1024) NOT NULL,
 artist VARCHAR(1024),
 album VARCHAR(1024),
 duration_ms BIGINT NOT NULL,
 size_bytes BIGINT NOT NULL,
 created_at TEXT NOT NULL
);

CREATE TABLE pending_uploads (
 id VARCHAR(64) PRIMARY KEY NOT NULL,
 filename VARCHAR(1024) NOT NULL,
 title VARCHAR(1024) NOT NULL,
 artist VARCHAR(1024),
 album VARCHAR(1024),
 duration_ms BIGINT NOT NULL,
 size_bytes BIGINT NOT NULL,
 created_at TEXT NOT NULL,
 staging_name VARCHAR(128) NOT NULL
);

CREATE TABLE pending_deletions (
 id VARCHAR(64) PRIMARY KEY NOT NULL
);

ALTER TABLE tracks ADD COLUMN metadata_revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tracks ADD COLUMN artwork_revision VARCHAR(64) NOT NULL DEFAULT 'embedded';
CREATE TABLE artwork_assets (
  hash VARCHAR(64) PRIMARY KEY NOT NULL,
  image BLOB NOT NULL
);
CREATE TABLE album_selections (
  id VARCHAR(36) PRIMARY KEY NOT NULL,
  provider VARCHAR(64) NOT NULL,
  release_id VARCHAR(36) NOT NULL,
  source_url VARCHAR(2048) NOT NULL,
  accepted_at TEXT NOT NULL,
  image_hash VARCHAR(64) NOT NULL REFERENCES artwork_assets(hash),
  evidence TEXT NOT NULL
);
CREATE TABLE album_members (
  track_id VARCHAR(64) PRIMARY KEY NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
  selection_id VARCHAR(36) NOT NULL REFERENCES album_selections(id)
);

CREATE TABLE artwork_checks (
  track_id VARCHAR(64) PRIMARY KEY NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
  metadata_revision BIGINT NOT NULL,
  state VARCHAR(32) NOT NULL,
  attempts INT NOT NULL,
  next_attempt TEXT
);
CREATE INDEX artwork_checks_due ON artwork_checks(next_attempt);
CREATE TABLE artwork_version (
  id INT PRIMARY KEY CHECK (id = 1),
  revision BIGINT NOT NULL
);
INSERT INTO artwork_version VALUES (1, 0);

CREATE TABLE auth_guard (id INT PRIMARY KEY CHECK (id = 1));
INSERT INTO auth_guard VALUES (1);

CREATE TABLE auth_accounts (
  id VARCHAR(36) PRIMARY KEY NOT NULL,
  username VARCHAR(64) NOT NULL UNIQUE,
  password_hash VARCHAR(512) NOT NULL,
  role VARCHAR(16) NOT NULL CHECK (role IN ('OWNER', 'LISTENER')),
  enabled BOOLEAN NOT NULL,
  created_at BIGINT NOT NULL
);
CREATE TABLE auth_credentials (
  id VARCHAR(36) NOT NULL UNIQUE,
  token_hash VARCHAR(64) PRIMARY KEY NOT NULL,
  account_id VARCHAR(36) NOT NULL REFERENCES auth_accounts(id),
  kind VARCHAR(16) NOT NULL CHECK (kind IN ('COOKIE', 'BEARER', 'UPLOAD')),
  created_at BIGINT NOT NULL,
  last_seen BIGINT NOT NULL,
  idle_expires BIGINT NOT NULL,
  absolute_expires BIGINT NOT NULL,
  revoked BOOLEAN NOT NULL
);
CREATE INDEX auth_credentials_account ON auth_credentials(account_id);
CREATE TABLE auth_playback_grants (
  token_hash VARCHAR(64) PRIMARY KEY NOT NULL,
  credential_id VARCHAR(36) NOT NULL REFERENCES auth_credentials(id) ON DELETE CASCADE,
  track_id VARCHAR(64) NOT NULL REFERENCES tracks(id) ON DELETE CASCADE,
  expires_at BIGINT NOT NULL
);
CREATE INDEX auth_playback_expiry ON auth_playback_grants(expires_at);
CREATE TABLE auth_one_time_tokens (
  id VARCHAR(36) NOT NULL UNIQUE,
  token_hash VARCHAR(64) PRIMARY KEY NOT NULL,
  kind VARCHAR(16) NOT NULL CHECK (kind IN ('INVITE', 'RESET')),
  account_id VARCHAR(36) REFERENCES auth_accounts(id),
  created_at BIGINT NOT NULL,
  expires_at BIGINT NOT NULL,
  consumed BOOLEAN NOT NULL
);
CREATE INDEX auth_one_time_account ON auth_one_time_tokens(account_id);
CREATE TABLE auth_login_limits (
  key_hash VARCHAR(64) PRIMARY KEY NOT NULL,
  window_start BIGINT NOT NULL,
  failures INT NOT NULL
);

ALTER TABLE tracks ADD title_sort TEXT GENERATED ALWAYS AS (NB_BROWSE_KEY(title)) VIRTUAL;
ALTER TABLE tracks ADD artist_sort TEXT GENERATED ALWAYS AS (NB_BROWSE_KEY(artist)) VIRTUAL;
ALTER TABLE tracks ADD album_sort TEXT GENERATED ALWAYS AS (NB_BROWSE_KEY(album)) VIRTUAL;
CREATE INDEX tracks_title_browse ON tracks(title_sort, title, id);
CREATE INDEX tracks_artist_browse ON tracks(artist_sort, artist, id);
CREATE INDEX tracks_album_browse ON tracks(album_sort, album, artist, id);
CREATE TABLE storage_contract (id INTEGER PRIMARY KEY CHECK(id=1), version INTEGER NOT NULL);
INSERT INTO storage_contract VALUES(1,1);

CREATE TABLE audio_versions (id VARCHAR(64) PRIMARY KEY NOT NULL, revision BIGINT NOT NULL);
