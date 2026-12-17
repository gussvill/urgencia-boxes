-- What a person decided about the orders of a run and the protection of the bed system as it was last reported.
CREATE TABLE run_control (
    run_id text PRIMARY KEY REFERENCES run_state ON DELETE CASCADE,
    paused boolean NOT NULL,
    mode text NOT NULL CHECK (mode IN ('success', 'fail_twice', 'offline', 'lost_reply', 'normal', 'no_capacity')),
    before_outage text CHECK (before_outage IN ('success', 'fail_twice', 'offline', 'lost_reply', 'normal', 'no_capacity')),
    circuit_open boolean NOT NULL,
    circuit_revision integer NOT NULL CHECK (circuit_revision >= 0),
    CHECK (NOT circuit_open OR circuit_revision > 0)
);

-- One order of a box. Its identifier is the key of the reservation, so it is unique in every run and never changes.
CREATE TABLE bed_order (
    order_no bigint GENERATED ALWAYS AS IDENTITY,
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    operation_id text PRIMARY KEY CHECK (operation_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    visit_id text NOT NULL CHECK (visit_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    patient_id text NOT NULL CHECK (patient_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    status text NOT NULL,
    resolution text NOT NULL,
    attempts smallint NOT NULL CHECK (attempts BETWEEN 0 AND 3),
    box text CHECK (char_length(box) BETWEEN 1 AND 256),
    error_code text CHECK (error_code ~ '^[A-Za-z0-9_-]{1,128}$'),
    hold text CHECK (hold IN ('circuit_open', 'manual_pause')),
    version integer NOT NULL CHECK (version >= 0),
    granted boolean NOT NULL,
    checks integer NOT NULL CHECK (checks >= 0),
    alerted_at timestamptz,
    alert_closed boolean NOT NULL,
    conflict boolean NOT NULL,
    release text NOT NULL CHECK (release IN ('none', 'wanted', 'done')),
    -- Asignaciones refused the step the order waits for, for good: the order leaves the delivery until it changes.
    refusal text CHECK (refusal ~ '^[A-Za-z0-9_-]{1,128}$'),
    -- The states an order can have, so a wrong decision cannot be stored. A closure is not one: nobody can prove it.
    CHECK (
        (status = 'transport_pending' AND resolution = 'processing')
        OR (status = 'processing' AND resolution IN ('processing', 'uncertain'))
        OR (status = 'reserved' AND resolution = 'confirmed')
        OR (status = 'pending' AND resolution IN ('uncertain', 'no_capacity', 'permanent_error'))
        OR (status = 'cancelled' AND resolution = 'cancelled')
    ),
    CHECK ((status = 'transport_pending') = (version = 0)),
    CHECK (version > 0 OR attempts = 0),
    CHECK ((status = 'reserved') = (box IS NOT NULL)),
    CHECK ((resolution = 'permanent_error') = (error_code IS NOT NULL)),
    CHECK (hold IS NULL OR (status = 'processing' AND attempts < 3)),
    CHECK (status = 'reserved' OR (release = 'none' AND NOT conflict)),
    CHECK (NOT alert_closed OR alerted_at IS NOT NULL)
);
CREATE INDEX bed_order_run ON bed_order (run_id, order_no);
-- A visit has one order that may still get a box. Only the lack of capacity and a cancellation let it ask again.
CREATE UNIQUE INDEX bed_order_visit ON bed_order (run_id, visit_id)
    WHERE status <> 'cancelled' AND resolution <> 'no_capacity';
-- One live reservation per box.
CREATE UNIQUE INDEX bed_order_holder ON bed_order (run_id, box) WHERE status = 'reserved' AND release = 'none';
CREATE INDEX bed_order_untold ON bed_order (order_no) WHERE refusal IS NULL AND (status = 'transport_pending' OR release = 'wanted');

-- The changes of state of the orders. Their sequence is taken from the counter of the run, like that of the visits.
CREATE TABLE order_transition (
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    sequence bigint NOT NULL CHECK (sequence > 0),
    occurred_at timestamptz NOT NULL,
    operation_id text NOT NULL REFERENCES bed_order ON DELETE CASCADE,
    visit_id text NOT NULL,
    from_state text NOT NULL,
    to_state text NOT NULL,
    reason text NOT NULL,
    correlation_id text NOT NULL,
    PRIMARY KEY (run_id, sequence),
    CHECK (from_state <> to_state)
);
-- An order is acknowledged once.
CREATE UNIQUE INDEX order_transition_first ON order_transition (operation_id) WHERE from_state = 'none';

-- What happened to the orders, for the history: one row per unit of budget, and one opening and one closing per alert.
CREATE TABLE order_activity (
    activity_no bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('reservation_attempt', 'pending_box_opened', 'pending_box_closed', 'manual_care_start')),
    occurred_at timestamptz NOT NULL,
    at_receipt bigint NOT NULL CHECK (at_receipt >= 0),
    phase smallint NOT NULL CHECK (phase BETWEEN 0 AND 3),
    operation_id text NOT NULL REFERENCES bed_order ON DELETE CASCADE,
    visit_id text NOT NULL,
    patient_id text NOT NULL,
    attempt smallint CHECK (attempt BETWEEN 1 AND 3),
    box text,
    reason text,
    event_id text,
    CHECK ((kind = 'reservation_attempt') = (attempt IS NOT NULL))
);
CREATE UNIQUE INDEX order_activity_once ON order_activity (operation_id, kind, attempt) NULLS NOT DISTINCT;
CREATE INDEX order_activity_run ON order_activity (run_id, activity_no);

-- A visit that started care in a box reserved for another one. The reservation keeps its holder.
CREATE TABLE box_conflict (
    conflict_no bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id text NOT NULL REFERENCES run_state ON DELETE CASCADE,
    occurred_at timestamptz NOT NULL,
    box text NOT NULL,
    visit_id text NOT NULL,
    holder_id text NOT NULL,
    CHECK (visit_id <> holder_id)
);
CREATE INDEX box_conflict_run ON box_conflict (run_id, conflict_no);
