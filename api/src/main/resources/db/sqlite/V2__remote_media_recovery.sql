-- Recovery state for the optional remote (S3-compatible) media backend. Unused in local mode.
-- The catalogue row is the publication point; these rows only record durable intent.
CREATE TABLE remote_pending_uploads (
 id VARCHAR(64) PRIMARY KEY NOT NULL,
 filename VARCHAR(1024) NOT NULL,
 title VARCHAR(1024) NOT NULL,
 artist VARCHAR(1024),
 album VARCHAR(1024),
 duration_ms BIGINT NOT NULL,
 size_bytes BIGINT NOT NULL,
 created_at TEXT NOT NULL,
 staging_name VARCHAR(128) NOT NULL,
 state VARCHAR(16) NOT NULL CHECK (state IN ('PENDING', 'FAILED')),
 reason TEXT
);

CREATE TABLE remote_pending_deletions (
 id VARCHAR(64) PRIMARY KEY NOT NULL
);
