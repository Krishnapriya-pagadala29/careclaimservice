CREATE TABLE audit_logs (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    actor_reference varchar(100) NOT NULL,
    action varchar(80) NOT NULL,
    resource_type varchar(80) NOT NULL,
    resource_reference varchar(100) NOT NULL
);

CREATE INDEX audit_logs_resource_history_idx
    ON audit_logs (resource_type, resource_reference, occurred_at DESC);
