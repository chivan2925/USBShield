ALTER TABLE admin_audit
    ADD COLUMN outcome VARCHAR(9) NOT NULL DEFAULT 'SUCCEEDED',
    ADD CONSTRAINT chk_admin_audit_outcome CHECK (outcome IN ('SUCCEEDED', 'FAILED')),
    DROP CONSTRAINT chk_audit_policy_fields;

ALTER TABLE admin_audit ADD CONSTRAINT chk_audit_policy_fields CHECK (
    (outcome = 'SUCCEEDED' AND action IN ('POLICY_ALLOW', 'POLICY_REVOKE')
        AND endpoint_id IS NOT NULL AND device_hash IS NOT NULL
        AND actor_username IS NOT NULL AND policy_version IS NOT NULL AND policy_version > 1
        AND (reason IS NULL OR (
            btrim(reason, U&' \00A0\1680\2000\2001\2002\2003\2004\2005\2006\2007\2008\2009\200A\2028\2029\202F\205F\3000') <> ''
            AND reason COLLATE "C" !~ U&'[\0001-\001F\007F-\009F]')))
    OR ((outcome = 'FAILED' OR action NOT IN ('POLICY_ALLOW', 'POLICY_REVOKE'))
        AND endpoint_id IS NULL AND device_hash IS NULL AND policy_version IS NULL AND reason IS NULL)
);
