CREATE TABLE policy_revoke_obligations (
    id UUID PRIMARY KEY,
    workspace_id BIGINT NOT NULL,
    endpoint_id VARCHAR(100) NOT NULL,
    device_hash VARCHAR(255) NOT NULL,
    revoke_revision BIGINT NOT NULL CHECK (revoke_revision > 0),
    superseded_revision BIGINT CHECK (superseded_revision > revoke_revision),
    FOREIGN KEY (workspace_id, endpoint_id) REFERENCES endpoints(workspace_id, endpoint_id)
);

CREATE UNIQUE INDEX uk_active_policy_revoke
    ON policy_revoke_obligations (workspace_id, endpoint_id, device_hash)
    WHERE superseded_revision IS NULL;
