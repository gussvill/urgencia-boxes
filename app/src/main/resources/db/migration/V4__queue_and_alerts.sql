-- What a run is. A run without a row is a live shift; an imported day is a replay and keeps where it came from.
CREATE TABLE run_profile (
    run_id text PRIMARY KEY REFERENCES run_state ON DELETE CASCADE,
    mode text NOT NULL CHECK (mode IN ('live', 'replay')),
    source text CHECK (char_length(source) BETWEEN 1 AND 64),
    input_sha256 text CHECK (input_sha256 ~ '^[0-9a-f]{64}$'),
    lines integer CHECK (lines >= 0),
    CHECK ((mode = 'replay') = (source IS NOT NULL))
);

-- Alerts in the order they were emitted. A visit is overdue once, whatever is retried or replayed.
CREATE TABLE queue_alert (
    alert_no bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('overdue', 'saturation')),
    occurred_at timestamptz NOT NULL,
    visit_id text CHECK (visit_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    patient_id text CHECK (patient_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    at_receipt bigint NOT NULL CHECK (at_receipt >= 0),
    phase smallint NOT NULL CHECK (phase BETWEEN 0 AND 3),
    CHECK ((kind = 'overdue') = (visit_id IS NOT NULL)),
    CHECK ((kind = 'overdue') = (patient_id IS NOT NULL))
);
CREATE UNIQUE INDEX queue_alert_visit ON queue_alert (run_id, visit_id) WHERE kind = 'overdue';
CREATE INDEX queue_alert_run ON queue_alert (run_id, alert_no);

-- The rise of a visit to the next category: one per visit. Its sequence is taken from the counter of the run.
CREATE TABLE queue_escalation (
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    visit_id text NOT NULL CHECK (visit_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    patient_id text NOT NULL CHECK (patient_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    from_category smallint NOT NULL CHECK (from_category BETWEEN 3 AND 5),
    to_category smallint NOT NULL,
    detected_at timestamptz NOT NULL,
    wait_seconds bigint NOT NULL CHECK (wait_seconds > 0),
    sequence bigint NOT NULL CHECK (sequence > 0),
    at_receipt bigint NOT NULL CHECK (at_receipt >= 0),
    phase smallint NOT NULL CHECK (phase BETWEEN 0 AND 3),
    PRIMARY KEY (run_id, visit_id),
    CHECK (to_category = from_category - 1)
);
CREATE UNIQUE INDEX queue_escalation_sequence ON queue_escalation (run_id, sequence);

-- A care start that corrected the wait of a visit already alerted or raised: one per visit, apart from the detection.
CREATE TABLE queue_correction (
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    visit_id text NOT NULL CHECK (visit_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    patient_id text NOT NULL CHECK (patient_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    event_id text NOT NULL CHECK (event_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    noted_at timestamptz NOT NULL,
    at_receipt bigint NOT NULL CHECK (at_receipt >= 0),
    phase smallint NOT NULL CHECK (phase BETWEEN 0 AND 3),
    PRIMARY KEY (run_id, visit_id)
);

-- The two cuts of an imported day, kept as the documents they were when the file was read.
CREATE TABLE replay_snapshot (
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    name text NOT NULL CHECK (name IN ('noon', 'final')),
    document text NOT NULL,
    PRIMARY KEY (run_id, name)
);
