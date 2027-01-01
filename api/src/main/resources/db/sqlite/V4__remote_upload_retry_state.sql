-- Bounded, backed-off recovery of pending remote uploads (no indefinite full re-uploads).
ALTER TABLE remote_pending_uploads ADD COLUMN attempts INTEGER NOT NULL DEFAULT 0;
ALTER TABLE remote_pending_uploads ADD COLUMN next_attempt_ms INTEGER NOT NULL DEFAULT 0;
