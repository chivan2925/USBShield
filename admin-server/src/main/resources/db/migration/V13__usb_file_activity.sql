CREATE TABLE usb_file_activity (
    id bigint NOT NULL DEFAULT allocate_public_id() UNIQUE,
    workspace_id bigint NOT NULL,
    endpoint_id varchar(100) NOT NULL,
    record_key uuid NOT NULL,
    record_type varchar(16) NOT NULL CHECK (record_type IN ('TRANSFER', 'OP', 'GAP', 'UNSUPPORTED')),
    operation varchar(32) NOT NULL,
    direction varchar(16) NOT NULL,
    evidence varchar(16) NOT NULL,
    state varchar(16) NOT NULL,
    cause varchar(16) NOT NULL,
    agent_cause varchar(16) CHECK (agent_cause IS NULL OR
        (agent_cause IN ('REVOKED', 'UNPLUGGED') AND state = 'INTERRUPTED' AND cause = 'UNKNOWN')),
    device_hash varchar(255) CHECK (device_hash <> 'UNKNOWN'),
    usb_path text,
    home_path text,
    file_name text,
    size_bytes numeric(20,0),
    source_size_bytes numeric(20,0),
    linux_username text,
    program text,
    exe text,
    group_id text,
    file_count bigint,
    occurred_at timestamptz NOT NULL,
    finished_at timestamptz,
    received_at timestamptz NOT NULL,
    device_port text,
    device_vid_pid varchar(9),
    device_serial text,
    device_ambiguous boolean NOT NULL,
    truncated boolean NOT NULL DEFAULT false,
    lossy_fields text[] NOT NULL DEFAULT '{}',
    raw_b64 jsonb,
    PRIMARY KEY (workspace_id, endpoint_id, record_key)
);
CREATE INDEX idx_usb_file_activity_workspace_time ON usb_file_activity (workspace_id, occurred_at DESC);
CREATE INDEX idx_usb_file_activity_endpoint_time ON usb_file_activity (workspace_id, endpoint_id, occurred_at DESC);
CREATE INDEX idx_usb_file_activity_group ON usb_file_activity (workspace_id, endpoint_id, group_id);

CREATE TABLE usb_file_activity_receipts (
    workspace_id bigint NOT NULL,
    endpoint_id varchar(100) NOT NULL,
    event_id uuid NOT NULL,
    payload_digest char(64) NOT NULL,
    received_at timestamptz NOT NULL,
    PRIMARY KEY (workspace_id, endpoint_id, event_id)
);

ALTER TABLE endpoints
    ADD COLUMN file_monitor_enabled boolean NOT NULL DEFAULT true,
    ADD COLUMN file_monitor_reported varchar(11) CHECK (file_monitor_reported IN ('ON', 'OFF', 'UNAVAILABLE', 'UNKNOWN'));

ALTER TABLE admin_audit DROP CONSTRAINT chk_audit_policy_fields;
ALTER TABLE admin_audit ADD CONSTRAINT chk_audit_policy_fields CHECK (
    (outcome = 'SUCCEEDED'
        AND ((action IN ('POLICY_ALLOW', 'POLICY_REVOKE') AND device_hash IS NOT NULL)
            OR (action IN ('FILE_MONITOR_ENABLED', 'FILE_MONITOR_DISABLED') AND device_hash IS NULL))
        AND endpoint_id IS NOT NULL
        AND actor_username IS NOT NULL AND policy_version IS NOT NULL AND policy_version > 1
        AND (reason IS NULL OR (
            btrim(reason, U&' \00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000') <> ''
            AND reason COLLATE "C" !~ U&'[\0001-\001F\007F-\009F]')))
    OR ((outcome = 'FAILED' OR action NOT IN ('POLICY_ALLOW', 'POLICY_REVOKE', 'FILE_MONITOR_ENABLED', 'FILE_MONITOR_DISABLED'))
        AND endpoint_id IS NULL AND device_hash IS NULL AND policy_version IS NULL AND reason IS NULL)
);
