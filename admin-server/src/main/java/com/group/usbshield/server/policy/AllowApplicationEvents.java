package com.group.usbshield.server.policy;

import com.group.usbshield.server.endpoint.Endpoint;
import com.group.usbshield.server.event.UsbEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class AllowApplicationEvents {
    private final JdbcTemplate db;

    // Caller holds the endpoint lock and commits these events together with its ACK.
    void recordAcknowledged(Endpoint endpoint, long version, String linuxUsername) {
        db.update("""
                INSERT INTO usb_events (workspace_id, endpoint_id, event_id, hostname, usb_device_id,
                                        linux_username, event_type, decision, occurred_at, received_at)
                SELECT a.workspace_id, a.endpoint_id, 'allow-ack:' || a.policy_version, ?, w.usb_device_id,
                       COALESCE(NULLIF(BTRIM(?), ''), 'UNKNOWN'), ?, 'ALLOWED',
                       statement_timestamp(), statement_timestamp()
                FROM admin_audit a
                JOIN endpoint_whitelist_entries w ON w.workspace_id = a.workspace_id
                    AND w.endpoint_id = a.endpoint_id AND w.fingerprint_value = a.device_hash
                WHERE a.workspace_id = ? AND a.endpoint_id = ?
                    AND a.action = 'POLICY_ALLOW' AND a.outcome = 'SUCCEEDED'
                    AND a.policy_version > ? AND a.policy_version <= ? AND w.usb_device_id IS NOT NULL
                    AND NOT EXISTS (
                        SELECT 1 FROM admin_audit later
                        WHERE later.workspace_id = a.workspace_id AND later.endpoint_id = a.endpoint_id
                            AND later.device_hash = a.device_hash AND later.outcome = 'SUCCEEDED'
                            AND later.policy_version > a.policy_version AND later.policy_version <= ?)
                ON CONFLICT (workspace_id, endpoint_id, event_id) DO NOTHING
                """, endpoint.getHostname(), linuxUsername, UsbEvent.POLICY_ALLOW_APPLIED,
                endpoint.getWorkspaceId(), endpoint.getEndpointId(), endpoint.getAppliedPolicyVersion(), version, version);
    }
}
