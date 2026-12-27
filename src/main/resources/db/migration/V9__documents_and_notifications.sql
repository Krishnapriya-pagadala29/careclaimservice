CREATE TABLE documents (
    id uuid PRIMARY KEY,
    claim_id uuid REFERENCES claims(id),
    authorization_id uuid REFERENCES prior_authorizations(id),
    appeal_id uuid REFERENCES appeals(id),
    uploaded_by uuid NOT NULL REFERENCES users(id),
    category varchar(24) NOT NULL CHECK (category IN ('CLINICAL','BILLING','CORRESPONDENCE','OTHER')),
    file_name varchar(180) NOT NULL,
    media_type varchar(30) NOT NULL CHECK (media_type IN ('application/pdf','image/png','image/jpeg')),
    size_bytes integer NOT NULL CHECK (size_bytes BETWEEN 1 AND 5242880),
    uploaded_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (num_nonnulls(claim_id, authorization_id, appeal_id) = 1)
);
CREATE INDEX document_claim_idx ON documents(claim_id, uploaded_at) WHERE claim_id IS NOT NULL;
CREATE INDEX document_auth_idx ON documents(authorization_id, uploaded_at) WHERE authorization_id IS NOT NULL;
CREATE INDEX document_appeal_idx ON documents(appeal_id, uploaded_at) WHERE appeal_id IS NOT NULL;

CREATE TABLE document_blobs (
    document_id uuid PRIMARY KEY REFERENCES documents(id) ON DELETE CASCADE,
    bytes bytea NOT NULL CHECK (octet_length(bytes) BETWEEN 1 AND 5242880)
);

CREATE TABLE notification_preferences (
    user_id uuid REFERENCES users(id) ON DELETE CASCADE,
    category varchar(20) NOT NULL,
    enabled boolean NOT NULL,
    PRIMARY KEY (user_id, category)
);

CREATE TABLE notifications (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    category varchar(20) NOT NULL,
    resource_id uuid NOT NULL,
    message varchar(140) NOT NULL,
    dedupe_key varchar(150) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    read_at timestamptz,
    UNIQUE (user_id, dedupe_key)
);
CREATE INDEX notifications_inbox_idx ON notifications(user_id, created_at DESC, id);
CREATE INDEX notifications_unread_idx ON notifications(user_id) WHERE read_at IS NULL;
