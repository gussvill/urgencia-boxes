-- Which session took the work of an expired one, for the few minutes in which its browser may ask again.
CREATE TABLE session_recovery (
    previous_digest text PRIMARY KEY CHECK (length(previous_digest) = 64),
    replacement_digest text NOT NULL REFERENCES web_session ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);
CREATE INDEX session_recovery_replacement ON session_recovery (replacement_digest);
