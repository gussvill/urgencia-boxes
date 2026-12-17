-- Events of a run in reception order. Every business key is scoped by run_id. The revision of the run is the one in
-- the run table, which the bootstrap and the evidence report too, so there is a single source for it. The state
-- hangs from the run, so deleting a session removes its runs, their events and their replies in cascade.

-- When the run was created. A run without events is confirmed at that instant, whenever and however often it is read.
ALTER TABLE run ADD COLUMN created_at timestamptz NOT NULL DEFAULT now();

CREATE TABLE run_state (
    run_id text PRIMARY KEY REFERENCES run ON DELETE CASCADE CHECK (run_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    clock timestamptz NOT NULL,
    confirmed_at timestamptz NOT NULL,
    receipts bigint NOT NULL CHECK (receipts >= 0),
    sequence bigint NOT NULL CHECK (sequence >= 0)
);

-- One row per received event, whatever became of it. An accepted row is also the transition it caused.
CREATE TABLE received_event (
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    receipt bigint NOT NULL CHECK (receipt > 0),
    event_id text NOT NULL CHECK (event_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    original boolean NOT NULL,
    patient_id text NOT NULL CHECK (patient_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    kind text NOT NULL CHECK (kind IN ('llegada', 'triage', 'inicio_atencion', 'alta', 'hospitalizacion')),
    occurred_at timestamptz NOT NULL,
    category smallint CHECK (category BETWEEN 1 AND 5),
    box text CHECK (char_length(box) BETWEEN 1 AND 256),
    outcome text NOT NULL CHECK (outcome IN ('accepted', 'rejected', 'duplicate')),
    reason text CHECK (char_length(reason) BETWEEN 1 AND 256),
    visit_id text,
    sequence bigint CHECK (sequence > 0),
    from_state text,
    to_state text,
    holder boolean,
    released_by bigint,
    PRIMARY KEY (run_id, receipt),
    CHECK ((kind = 'triage') = (category IS NOT NULL)),
    CHECK ((kind = 'inicio_atencion') = (box IS NOT NULL)),
    CHECK ((outcome = 'accepted') = (sequence IS NOT NULL)),
    CHECK ((outcome = 'accepted') = (visit_id IS NOT NULL AND from_state IS NOT NULL AND to_state IS NOT NULL)),
    CHECK ((outcome = 'rejected') = (reason IS NOT NULL)),
    CHECK ((outcome = 'accepted' AND kind = 'inicio_atencion') = (holder IS NOT NULL)),
    CHECK (released_by IS NULL OR holder IS NOT NULL)
);

-- One event per run and identifier. Repeats and collisions are further rows that never claim the identifier.
CREATE UNIQUE INDEX received_event_original ON received_event (run_id, event_id) WHERE original;
CREATE UNIQUE INDEX received_event_sequence ON received_event (run_id, sequence) WHERE sequence IS NOT NULL;
-- A visit reaches each state once, so a repeated or invalid event cannot add a transition.
CREATE UNIQUE INDEX received_event_step ON received_event (run_id, visit_id, to_state) WHERE outcome = 'accepted';
-- One holder per box. A start that finds the box in use is observed, not a holder, and a close frees only its own box.
CREATE UNIQUE INDEX received_event_holder ON received_event (run_id, box) WHERE holder AND released_by IS NULL;
CREATE INDEX received_event_patient ON received_event (run_id, patient_id, receipt DESC) WHERE outcome = 'accepted';

-- The reply to each events request, so a retry returns it again. The key itself is the action that the session
-- records in session_action, shared with the other actions of the session, and the reply goes with it.
CREATE TABLE event_reply (
    session_digest text NOT NULL,
    action_key text NOT NULL,
    status smallint NOT NULL,
    body text NOT NULL,
    PRIMARY KEY (session_digest, action_key),
    FOREIGN KEY (session_digest, action_key) REFERENCES session_action ON DELETE CASCADE
);
