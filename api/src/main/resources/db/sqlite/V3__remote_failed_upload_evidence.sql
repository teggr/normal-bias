-- Evidence kept when a failed remote upload is superseded by a retry. Rows and quarantined bytes are never deleted automatically.
CREATE TABLE remote_failed_uploads (
 seq INTEGER PRIMARY KEY AUTOINCREMENT,
 id VARCHAR(64) NOT NULL,
 reason TEXT,
 quarantined_name VARCHAR(256),
 recorded_at TEXT NOT NULL
);
