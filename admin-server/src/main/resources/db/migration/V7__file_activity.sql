CREATE TABLE file_activity_events (
    workspace_id BIGINT NOT NULL,
    endpoint_id VARCHAR(100) NOT NULL,
    event_id UUID NOT NULL,
    arrival_order BIGINT GENERATED ALWAYS AS IDENTITY,
    received_at TIMESTAMPTZ NOT NULL,
    direction VARCHAR(16) NOT NULL,
    metadata JSONB NOT NULL CHECK (jsonb_typeof(metadata) = 'object'),
    PRIMARY KEY (workspace_id, endpoint_id, event_id),
    FOREIGN KEY (workspace_id, endpoint_id) REFERENCES endpoints(workspace_id, endpoint_id)
);

CREATE UNIQUE INDEX idx_file_activity_workspace_arrival
    ON file_activity_events (workspace_id, arrival_order);

CREATE INDEX idx_file_activity_received ON file_activity_events (received_at, workspace_id);

CREATE TABLE file_activity_usage (
    workspace_id BIGINT PRIMARY KEY REFERENCES workspaces(id),
    entry_count INTEGER NOT NULL CHECK (entry_count >= 0)
);

CREATE TABLE file_activity_receipts (
    workspace_id BIGINT NOT NULL,
    endpoint_id VARCHAR(100) NOT NULL,
    sequence BIGINT NOT NULL CHECK (sequence > 0),
    payload_digest VARCHAR(64) NOT NULL,
    PRIMARY KEY (workspace_id, endpoint_id),
    FOREIGN KEY (workspace_id, endpoint_id) REFERENCES endpoints(workspace_id, endpoint_id)
);

CREATE TABLE file_monitor_states (
    workspace_id BIGINT NOT NULL,
    endpoint_id VARCHAR(100) NOT NULL,
    sequence BIGINT NOT NULL CHECK (sequence > 0),
    credential_generation BIGINT NOT NULL CHECK (credential_generation > 0),
    received_at TIMESTAMPTZ NOT NULL,
    metadata JSONB NOT NULL CHECK (jsonb_typeof(metadata) = 'object'),
    PRIMARY KEY (workspace_id, endpoint_id),
    FOREIGN KEY (workspace_id, endpoint_id) REFERENCES endpoints(workspace_id, endpoint_id)
);
