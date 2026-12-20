ALTER TABLE bed_operation ADD COLUMN failed_reads integer NOT NULL DEFAULT 0 CHECK (failed_reads BETWEEN 0 AND 2);
