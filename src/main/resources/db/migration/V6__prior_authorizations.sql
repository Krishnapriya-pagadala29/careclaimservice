CREATE TABLE prior_authorizations (
    id uuid PRIMARY KEY,
    member_id uuid NOT NULL REFERENCES members(id),
    provider_id uuid NOT NULL REFERENCES providers(id),
    procedure_code varchar(16) NOT NULL REFERENCES procedure_codes(code),
    diagnosis_code varchar(16) NOT NULL REFERENCES diagnosis_codes(code),
    justification varchar(4000) NOT NULL,
    starts_on date NOT NULL,
    ends_on date NOT NULL CHECK (ends_on >= starts_on),
    requested_units integer NOT NULL CHECK (requested_units > 0),
    approved_units integer NOT NULL DEFAULT 0 CHECK (approved_units BETWEEN 0 AND requested_units),
    consumed_units integer NOT NULL DEFAULT 0 CHECK (consumed_units BETWEEN 0 AND approved_units),
    priority varchar(10) NOT NULL CHECK (priority IN ('ROUTINE', 'URGENT')),
    status varchar(40) NOT NULL CHECK (status IN ('DRAFT', 'SUBMITTED', 'UNDER_REVIEW', 'APPROVED',
        'PARTIALLY_APPROVED', 'DENIED', 'ADDITIONAL_INFORMATION_REQUIRED', 'CANCELLED', 'EXPIRED')),
    reviewer_id uuid REFERENCES users(id),
    submitted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE UNIQUE INDEX active_authorization_duplicate_idx
    ON prior_authorizations(member_id, provider_id, procedure_code, starts_on, ends_on)
    WHERE status IN ('SUBMITTED', 'UNDER_REVIEW', 'ADDITIONAL_INFORMATION_REQUIRED', 'APPROVED', 'PARTIALLY_APPROVED');
CREATE INDEX authorizations_provider_history_idx ON prior_authorizations(provider_id, created_at DESC);
CREATE INDEX authorizations_member_history_idx ON prior_authorizations(member_id, created_at DESC);
CREATE INDEX authorizations_queue_idx ON prior_authorizations(status, priority, submitted_at);

CREATE TABLE authorization_status_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    authorization_id uuid NOT NULL REFERENCES prior_authorizations(id),
    status varchar(40) NOT NULL,
    actor_id uuid REFERENCES users(id),
    changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reason_code varchar(40),
    note varchar(2000)
);
CREATE INDEX authorization_history_idx ON authorization_status_history(authorization_id, id);
