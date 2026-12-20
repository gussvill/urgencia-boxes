-- Rotate ownership without changing run identifiers or losing previously acknowledged actions.
ALTER TABLE session_action DROP CONSTRAINT session_action_session_digest_run_ordinal_fkey,
    ADD FOREIGN KEY (session_digest, run_ordinal) REFERENCES run (session_digest, ordinal)
        ON UPDATE CASCADE ON DELETE CASCADE;
ALTER TABLE event_reply DROP CONSTRAINT event_reply_session_digest_action_key_fkey,
    ADD FOREIGN KEY (session_digest, action_key) REFERENCES session_action
        ON UPDATE CASCADE ON DELETE CASCADE;

ALTER TABLE case_run ADD COLUMN evidence text;
