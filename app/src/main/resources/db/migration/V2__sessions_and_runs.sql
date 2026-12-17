-- Anonymous sessions and their runs. Only the digest of a session identifier is stored.
CREATE TABLE web_session (
    digest text PRIMARY KEY CHECK (length(digest) = 64),
    opened_at timestamptz NOT NULL,
    last_seen_at timestamptz NOT NULL,
    writes_started_at timestamptz NOT NULL,
    writes_used integer NOT NULL CHECK (writes_used >= 0)
);

-- The run with the highest ordinal is the active one, so inserting a run is the atomic switch.
CREATE TABLE run (
    run_id text PRIMARY KEY,
    session_digest text NOT NULL REFERENCES web_session ON DELETE CASCADE,
    ordinal integer NOT NULL CHECK (ordinal > 0),
    revision integer NOT NULL CHECK (revision >= 0),
    UNIQUE (session_digest, ordinal)
);

-- Transport retries of one action return its first result. The composite key keeps it inside the session.
CREATE TABLE session_action (
    session_digest text NOT NULL,
    action_key text NOT NULL,
    request_digest text NOT NULL CHECK (length(request_digest) = 64),
    run_ordinal integer NOT NULL,
    revision integer NOT NULL CHECK (revision >= 0),
    PRIMARY KEY (session_digest, action_key),
    FOREIGN KEY (session_digest, run_ordinal) REFERENCES run (session_digest, ordinal) ON DELETE CASCADE
);

CREATE TABLE consumed_opening (
    nonce text PRIMARY KEY,
    expires_at timestamptz NOT NULL
);

-- One row: the key that signs opening tokens and the shared budget of new sessions.
CREATE TABLE opening_gate (
    id boolean PRIMARY KEY DEFAULT true CHECK (id),
    signing_key bytea NOT NULL CHECK (octet_length(signing_key) = 32),
    window_started_at timestamptz NOT NULL,
    window_used integer NOT NULL CHECK (window_used >= 0)
);

-- Every database creates its own key. gen_random_uuid reads the strong random source of the server.
INSERT INTO opening_gate (signing_key, window_started_at, window_used)
VALUES (sha256(uuid_send(gen_random_uuid()) || uuid_send(gen_random_uuid())), 'epoch', 0);
