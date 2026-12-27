CREATE TABLE eligibility_checks (
    id uuid PRIMARY KEY,
    checked_at timestamptz NOT NULL,
    checked_by uuid NOT NULL REFERENCES users(id),
    member_number varchar(30) NOT NULL,
    provider_id uuid NOT NULL REFERENCES providers(id),
    service_date date NOT NULL,
    procedure_code varchar(16) NOT NULL,
    eligible boolean NOT NULL,
    result jsonb NOT NULL
);

CREATE INDEX eligibility_checks_provider_history_idx ON eligibility_checks(provider_id, checked_at DESC);
