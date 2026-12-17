-- Refuse a misplaced service before allowing it to change another schema.
DO $$
BEGIN
    IF current_database() <> 'urgency' OR current_user <> 'urgency_app'
       OR current_schema() IS DISTINCT FROM 'urgency' THEN
        RAISE EXCEPTION 'Unexpected migration context for urgency';
    END IF;
END;
$$;

REVOKE ALL ON SCHEMA urgency FROM PUBLIC;
REVOKE ALL ON ALL TABLES IN SCHEMA urgency FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA urgency REVOKE ALL ON TABLES FROM PUBLIC;
