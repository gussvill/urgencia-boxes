-- The protection of each run. Its row is also the lock that makes every decision of the run exclusive.
CREATE TABLE bed_circuit (
    run_id text PRIMARY KEY CHECK (run_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    mode text NOT NULL CHECK (mode IN ('success', 'fail_twice', 'offline', 'lost_reply', 'normal', 'no_capacity')),
    is_open boolean NOT NULL,
    revision integer NOT NULL CHECK (revision >= 0),
    streak integer NOT NULL CHECK (streak >= 0),
    open_until timestamptz,
    probe text,
    probe_until timestamptz,
    CHECK (is_open = (open_until IS NOT NULL)),
    CHECK ((probe IS NULL) = (probe_until IS NULL)),
    CHECK (is_open OR probe IS NULL)
);

-- One order. The four identifiers never change, and the budget only grows.
CREATE TABLE bed_operation (
    run_id text NOT NULL REFERENCES bed_circuit,
    operation_id text NOT NULL CHECK (operation_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    visit_id text NOT NULL CHECK (visit_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    patient_id text NOT NULL CHECK (patient_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    status text NOT NULL CHECK (status IN ('processing', 'reserved', 'pending', 'cancelled')),
    resolution text NOT NULL,
    attempts smallint NOT NULL CHECK (attempts BETWEEN 0 AND 3),
    box text CHECK (char_length(box) BETWEEN 1 AND 256),
    closure_id text CHECK (closure_id ~ '^[A-Za-z0-9_-]{1,128}$'),
    error_code text CHECK (error_code ~ '^[A-Za-z0-9_-]{1,128}$'),
    hold text CHECK (hold IN ('circuit_open', 'manual_pause')),
    version integer NOT NULL CHECK (version > 0),
    in_flight boolean NOT NULL,
    doubt boolean NOT NULL,
    verify boolean NOT NULL,
    waits integer NOT NULL CHECK (waits >= 0),
    next_at timestamptz NOT NULL,
    epoch bigint NOT NULL CHECK (epoch >= 0),
    lease_until timestamptz,
    released_at timestamptz,
    PRIMARY KEY (run_id, operation_id),
    -- The states the contract allows, so a wrong decision cannot be stored.
    CHECK (
        (status = 'processing' AND resolution IN ('processing', 'uncertain'))
        OR (status = 'reserved' AND resolution = 'confirmed')
        OR (status = 'pending' AND resolution IN ('uncertain', 'no_capacity', 'sealed_absent', 'permanent_error'))
        OR (status = 'cancelled' AND resolution = 'cancelled')
    ),
    CHECK ((status = 'reserved') = (box IS NOT NULL)),
    CHECK ((resolution = 'sealed_absent') = (closure_id IS NOT NULL)),
    CHECK ((resolution = 'permanent_error') = (error_code IS NOT NULL)),
    CHECK (status NOT IN ('reserved', 'pending') OR attempts > 0),
    CHECK (hold IS NULL OR (status = 'processing' AND attempts < 3 AND NOT in_flight)),
    CHECK (NOT in_flight OR (status = 'processing' AND attempts > 0)),
    CHECK (doubt = (resolution = 'uncertain')),
    CHECK (released_at IS NULL OR status = 'reserved')
);
-- One holder per box and run.
CREATE UNIQUE INDEX bed_operation_holder ON bed_operation (run_id, box) WHERE status = 'reserved' AND released_at IS NULL;
CREATE INDEX bed_operation_due ON bed_operation (next_at);

-- The budget, one row per unit and stored before the send. The key makes a fourth or a repeated unit impossible.
CREATE TABLE bed_attempt (
    run_id text NOT NULL,
    operation_id text NOT NULL,
    ordinal smallint NOT NULL CHECK (ordinal BETWEEN 1 AND 3),
    consumed_at timestamptz NOT NULL,
    ending text CHECK (ending IN ('assigned', 'no_capacity', 'rejected', 'failed', 'expired', 'interrupted')),
    ended_at timestamptz,
    PRIMARY KEY (run_id, operation_id, ordinal),
    FOREIGN KEY (run_id, operation_id) REFERENCES bed_operation,
    CHECK ((ending IS NULL) = (ended_at IS NULL))
);

-- The results for Urgencia, stored with the decision that caused them and delivered in order. The body never changes.
CREATE TABLE bed_notice (
    run_id text NOT NULL,
    operation_id text NOT NULL,
    version integer NOT NULL CHECK (version > 0),
    body text NOT NULL,
    delivered_at timestamptz,
    PRIMARY KEY (run_id, operation_id, version),
    FOREIGN KEY (run_id, operation_id) REFERENCES bed_operation
);
CREATE INDEX bed_notice_waiting ON bed_notice (run_id, operation_id, version) WHERE delivered_at IS NULL;
