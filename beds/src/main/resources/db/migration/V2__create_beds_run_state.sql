-- One row per test turn: the whole simulated state of the turn, so that a restart loses no reservation.
CREATE TABLE beds.run_state (
    run_id text PRIMARY KEY CHECK (run_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    state text NOT NULL,
    revision bigint NOT NULL DEFAULT 1,
    updated_at timestamptz NOT NULL DEFAULT now()
);
