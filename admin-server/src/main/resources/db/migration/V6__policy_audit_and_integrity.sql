ALTER TABLE admin_audit
    ADD COLUMN actor_username VARCHAR(100),
    ADD COLUMN endpoint_id VARCHAR(100),
    ADD COLUMN device_hash VARCHAR(255),
    ADD COLUMN policy_version BIGINT,
    ADD COLUMN reason VARCHAR(240),
    ADD CONSTRAINT fk_audit_policy_whitelist FOREIGN KEY (workspace_id, endpoint_id, device_hash)
        REFERENCES endpoint_whitelist_entries(workspace_id, endpoint_id, fingerprint_value),
    ADD CONSTRAINT chk_audit_policy_fields CHECK (
        (action IN ('POLICY_ALLOW', 'POLICY_REVOKE') AND endpoint_id IS NOT NULL AND device_hash IS NOT NULL
            AND actor_username IS NOT NULL AND policy_version IS NOT NULL AND policy_version > 1
            AND (reason IS NULL OR (
                btrim(reason, U&' \00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000') <> ''
                AND reason COLLATE "C" !~ U&'[\0001-\001F\007F-\009F]')))
        OR (action NOT IN ('POLICY_ALLOW', 'POLICY_REVOKE') AND endpoint_id IS NULL
            AND device_hash IS NULL AND policy_version IS NULL AND reason IS NULL)
    );

CREATE UNIQUE INDEX uk_audit_policy_revision ON admin_audit (workspace_id, endpoint_id, policy_version)
    WHERE policy_version IS NOT NULL;

ALTER TABLE endpoints
    ADD CONSTRAINT chk_endpoint_policy_versions CHECK (
        policy_version >= 1 AND applied_policy_version BETWEEN 0 AND policy_version
    );

ALTER TABLE policy_revoke_obligations
    ADD CONSTRAINT fk_revoke_policy_whitelist FOREIGN KEY (workspace_id, endpoint_id, device_hash)
        REFERENCES endpoint_whitelist_entries(workspace_id, endpoint_id, fingerprint_value);

ALTER TABLE policy_observation_windows
    ADD CONSTRAINT chk_observation_policy_identity CHECK (credential_generation > 0 AND policy_version > 0);

ALTER TABLE policy_enforcement_receipts
    ADD CONSTRAINT chk_receipt_policy_identity CHECK (credential_generation > 0 AND policy_version > 0),
    ADD CONSTRAINT chk_receipt_window_time CHECK (received_at <= expires_at),
    ADD CONSTRAINT chk_receipt_outcome_evidence CHECK (
        (outcome = 'CONFIRMED' AND matched > 0 AND verified = matched AND failure IS NULL)
        OR (outcome = 'NOT_PRESENT' AND matched = 0 AND verified = 0 AND failure IS NULL)
        OR (outcome = 'FAILED' AND failure IS NOT NULL
            AND failure IN ('BACKEND_UNAVAILABLE', 'INCOMPLETE_VERIFICATION')
            AND (matched = 0 OR verified < matched))
    );
