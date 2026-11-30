CREATE TABLE policy_command_receipts (
    workspace_id BIGINT NOT NULL,
    endpoint_id VARCHAR(100) NOT NULL,
    operation_id UUID NOT NULL,
    command_digest CHAR(64) NOT NULL,
    response JSONB,
    PRIMARY KEY (workspace_id, endpoint_id, operation_id),
    FOREIGN KEY (workspace_id, endpoint_id) REFERENCES endpoints(workspace_id, endpoint_id)
);
