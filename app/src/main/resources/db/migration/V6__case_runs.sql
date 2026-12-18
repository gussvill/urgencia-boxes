-- The runs that a person started from one of the explicit cases of the criteria. The run keeps which case it answers, so
-- that the evidence of the run is the check of that case. A run without a row here is a scenario or an import.
CREATE TABLE case_run (
    run_id text PRIMARY KEY REFERENCES run_state ON DELETE CASCADE,
    case_id text NOT NULL CHECK (case_id IN ('CA1', 'CA2', 'CA3', 'CA4', 'CA5', 'CA6', 'R7', 'jornada'))
);
