CREATE TABLE usb_device_states (
    workspace_id bigint NOT NULL,
    endpoint_id varchar(100) NOT NULL,
    identity_key text NOT NULL,
    usb_device_id bigint NOT NULL,
    event_type varchar(50) NOT NULL,
    decision varchar(50) NOT NULL,
    occurred_at timestamp(6) with time zone NOT NULL,
    ingest_order bigint NOT NULL,
    event_hostname varchar(150),
    PRIMARY KEY (workspace_id, endpoint_id, identity_key),
    FOREIGN KEY (workspace_id, endpoint_id) REFERENCES endpoints (workspace_id, endpoint_id),
    FOREIGN KEY (workspace_id, usb_device_id) REFERENCES usb_devices (workspace_id, id)
);

-- Backfill and live ingest use the same lifecycle identity and observation filter.
CREATE VIEW usb_device_observations AS
SELECT e.id, e.workspace_id, e.endpoint_id, e.usb_device_id, e.event_type, e.decision,
       e.occurred_at, e.ingest_order, e.hostname AS event_hostname,
       CASE WHEN d.device_hash IS NOT NULL AND TRIM(d.device_hash) <> ''
                THEN CONCAT('hash:', d.device_hash)
            WHEN d.serial_number IS NOT NULL AND TRIM(d.serial_number) <> ''
                THEN CONCAT('serial:', d.vendor_id, ':', d.product_id, ':', d.serial_number)
            ELSE CONCAT('event:', CAST(e.id AS VARCHAR)) END AS identity_key
FROM usb_events e
JOIN usb_devices d ON d.workspace_id = e.workspace_id AND d.id = e.usb_device_id
WHERE e.event_type NOT IN ('POLICY_REVOKE_APPLIED', 'POLICY_ALLOW_APPLIED')
  AND NOT (e.event_type = 'POLICY_APPLIED' AND e.decision = 'ALLOWED');

INSERT INTO usb_device_states (workspace_id, endpoint_id, identity_key, usb_device_id,
    event_type, decision, occurred_at, ingest_order, event_hostname)
SELECT DISTINCT ON (workspace_id, endpoint_id, identity_key)
    workspace_id, endpoint_id, identity_key, usb_device_id,
    event_type, decision, occurred_at, ingest_order, event_hostname
FROM usb_device_observations
ORDER BY workspace_id, endpoint_id, identity_key, occurred_at DESC, ingest_order DESC;

CREATE INDEX idx_usb_device_states_workspace_time ON usb_device_states (workspace_id, occurred_at DESC);
CREATE INDEX idx_event_workspace_endpoint_device ON usb_events (workspace_id, endpoint_id, usb_device_id);
CREATE INDEX idx_event_workspace_received ON usb_events (workspace_id, received_at, ingest_order);

-- Give the first reads after upgrade statistics for the freshly backfilled table.
ANALYZE usb_device_states;
