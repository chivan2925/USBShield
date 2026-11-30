CREATE TABLE policy_observation_windows (
    workspace_id BIGINT NOT NULL,
    endpoint_id VARCHAR(100) NOT NULL,
    credential_generation BIGINT NOT NULL,
    policy_version BIGINT NOT NULL,
    window_id UUID NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (workspace_id, endpoint_id),
    FOREIGN KEY (workspace_id, endpoint_id) REFERENCES endpoints(workspace_id, endpoint_id)
);

CREATE TABLE policy_enforcement_receipts (
    obligation_id UUID NOT NULL REFERENCES policy_revoke_obligations(id),
    credential_generation BIGINT NOT NULL,
    sequence BIGINT NOT NULL CHECK (sequence > 0),
    policy_version BIGINT NOT NULL,
    window_id UUID NOT NULL,
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('CONFIRMED', 'NOT_PRESENT', 'FAILED')),
    matched INTEGER NOT NULL CHECK (matched >= 0),
    verified INTEGER NOT NULL CHECK (verified BETWEEN 0 AND matched),
    failure VARCHAR(32),
    received_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (obligation_id, credential_generation)
);
