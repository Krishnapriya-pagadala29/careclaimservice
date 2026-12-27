CREATE TABLE payments (
    id uuid PRIMARY KEY,
    claim_id uuid NOT NULL UNIQUE REFERENCES claims(id),
    amount numeric(16,2) NOT NULL CHECK (amount > 0),
    status varchar(12) NOT NULL CHECK (status = 'PROCESSED'),
    processed_by uuid NOT NULL REFERENCES users(id),
    processed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX payments_history_idx ON payments(processed_at DESC, id);

CREATE TABLE appeals (
    id uuid PRIMARY KEY,
    claim_id uuid NOT NULL REFERENCES claims(id),
    original_decision_id uuid NOT NULL REFERENCES adjudication_results(id),
    filed_by uuid NOT NULL REFERENCES users(id),
    reviewer_id uuid REFERENCES users(id),
    reason varchar(2000) NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('DRAFT','SUBMITTED','UNDER_REVIEW','APPROVED','REJECTED')),
    outcome_note varchar(2000),
    corrected_claim_id uuid REFERENCES claims(id),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX active_appeal_by_decision_idx ON appeals(original_decision_id)
    WHERE status IN ('DRAFT','SUBMITTED','UNDER_REVIEW','APPROVED');
CREATE INDEX appeals_queue_idx ON appeals(status, created_at DESC, id);

CREATE TABLE appeal_history (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    appeal_id uuid NOT NULL REFERENCES appeals(id),
    actor_id uuid NOT NULL REFERENCES users(id),
    status varchar(16) NOT NULL,
    note varchar(2000),
    changed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX appeal_timeline_idx ON appeal_history(appeal_id, id);
