-- Refuse a misplaced service before allowing it to change another schema.
DO $$
BEGIN
    IF current_database() <> 'urgency' OR current_user <> 'assignments_app'
       OR current_schema() IS DISTINCT FROM 'assignments' THEN
        RAISE EXCEPTION 'Unexpected migration context for assignments';
    END IF;
END;
$$;

REVOKE ALL ON SCHEMA assignments FROM PUBLIC;
REVOKE ALL ON ALL TABLES IN SCHEMA assignments FROM PUBLIC;
ALTER DEFAULT PRIVILEGES IN SCHEMA assignments REVOKE ALL ON TABLES FROM PUBLIC;
