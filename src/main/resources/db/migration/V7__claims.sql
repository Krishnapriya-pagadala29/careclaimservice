CREATE TABLE claims (
    id uuid PRIMARY KEY,
    member_id uuid NOT NULL REFERENCES members(id),
    provider_id uuid NOT NULL REFERENCES providers(id),
    claim_type varchar(20) NOT NULL CHECK (claim_type IN ('PROFESSIONAL','INSTITUTIONAL','PHARMACY')),
    status varchar(24) NOT NULL CHECK (status IN ('DRAFT','SUBMITTED','VALIDATED','UNDER_REVIEW','ADJUDICATED',
        'APPROVED','PARTIALLY_APPROVED','DENIED','VALIDATION_FAILED','PENDING_INFORMATION','PAYMENT_PENDING',
        'PAID','APPEALED','CANCELLED')),
    analyst_id uuid REFERENCES users(id),
    submitted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    fingerprint char(64),
    version bigint NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX submitted_claim_duplicate_idx ON claims(fingerprint)
    WHERE fingerprint IS NOT NULL AND status NOT IN ('DRAFT','VALIDATION_FAILED','CANCELLED');
CREATE INDEX claims_provider_status_idx ON claims(provider_id, status, created_at DESC);
CREATE INDEX claims_member_status_idx ON claims(member_id, status, created_at DESC);
CREATE INDEX claims_analyst_queue_idx ON claims(status, analyst_id, created_at DESC);

CREATE TABLE claim_service_lines (
    claim_id uuid REFERENCES claims(id),
    line_number integer CHECK (line_number > 0),
    procedure_code varchar(16) NOT NULL REFERENCES procedure_codes(code),
    diagnosis_code varchar(16) NOT NULL REFERENCES diagnosis_codes(code),
    service_date date NOT NULL,
    units integer NOT NULL CHECK (units > 0),
    billed numeric(14,2) NOT NULL CHECK (billed > 0),
    authorization_id uuid REFERENCES prior_authorizations(id),
    PRIMARY KEY (claim_id, line_number)
);
CREATE INDEX claim_lines_authorization_idx ON claim_service_lines(authorization_id) WHERE authorization_id IS NOT NULL;

CREATE TABLE claim_status_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    claim_id uuid NOT NULL REFERENCES claims(id),
    actor_id uuid REFERENCES users(id),
    status varchar(24) NOT NULL,
    reason_code varchar(60),
    note varchar(2000),
    changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX claim_status_history_claim_idx ON claim_status_history(claim_id, id);

CREATE TABLE adjudication_results (
    id uuid PRIMARY KEY,
    claim_id uuid NOT NULL REFERENCES claims(id),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    final_decision boolean NOT NULL,
    outcome varchar(24) NOT NULL,
    breakdown jsonb NOT NULL
);
CREATE INDEX adjudication_claim_versions_idx ON adjudication_results(claim_id, created_at DESC, id);
CREATE UNIQUE INDEX adjudication_final_decision_idx ON adjudication_results(claim_id) WHERE final_decision;

CREATE TABLE adjudication_rule_results (
    adjudication_id uuid NOT NULL REFERENCES adjudication_results(id),
    line_number integer NOT NULL,
    policy_id uuid REFERENCES policies(id),
    policy_revision integer,
    reason_code varchar(60) NOT NULL,
    rule_version varchar(40) NOT NULL,
    PRIMARY KEY (adjudication_id, line_number)
);
