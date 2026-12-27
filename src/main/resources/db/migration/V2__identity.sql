CREATE TABLE users (
    id uuid PRIMARY KEY,
    email varchar(254) NOT NULL UNIQUE CHECK (email = lower(email)),
    display_name varchar(120) NOT NULL,
    password_hash varchar(100) NOT NULL,
    active boolean NOT NULL DEFAULT true,
    token_version integer NOT NULL DEFAULT 0
);

CREATE TABLE roles (name varchar(32) PRIMARY KEY);
INSERT INTO roles (name) VALUES ('ADMIN'), ('MEMBER'), ('PROVIDER'), ('CLAIMS_ANALYST'),
    ('MEDICAL_REVIEWER'), ('PAYMENT_ANALYST'), ('AUDITOR');

CREATE TABLE user_roles (
    user_id uuid REFERENCES users(id) ON DELETE CASCADE,
    role_name varchar(32) REFERENCES roles(name),
    PRIMARY KEY (user_id, role_name)
);

CREATE TABLE refresh_sessions (
    token_hash char(64) PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz
);

CREATE INDEX refresh_sessions_user_idx ON refresh_sessions (user_id);
CREATE INDEX refresh_sessions_expiry_idx ON refresh_sessions (expires_at);

CREATE TABLE login_throttles (
    account_key char(64) PRIMARY KEY,
    window_start timestamptz NOT NULL,
    attempts integer NOT NULL CHECK (attempts > 0)
);
