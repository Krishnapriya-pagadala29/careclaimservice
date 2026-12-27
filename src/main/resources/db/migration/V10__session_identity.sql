ALTER TABLE refresh_sessions ADD COLUMN session_id uuid NOT NULL DEFAULT gen_random_uuid();
ALTER TABLE refresh_sessions ADD CONSTRAINT refresh_sessions_session_id_key UNIQUE (session_id);
