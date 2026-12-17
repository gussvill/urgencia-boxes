-- Refuse a misplaced service before allowing it to change another schema.
DO $$
BEGIN
    IF current_database() <> 'urgency' OR current_user <> 'beds_app'
       OR current_schema() IS DISTINCT FROM 'beds' THEN
        RAISE EXCEPTION 'Unexpected migration context for beds';
    END IF;
END;
$$;

REVOKE ALL ON SCHEMA beds FROM PUBLIC;
REVOKE ALL ON ALL TABLES IN SCHEMA beds FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA beds REVOKE ALL ON TABLES FROM PUBLIC;
