package com.group.usbshield.server.event;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class UsbDeviceStateProjection {
    private final JdbcTemplate jdbc;

    /** Run in the transaction that appended the event, while it still holds the endpoint lock. */
    public void observe(long workspaceId, long eventId) {
        jdbc.update("""
                INSERT INTO usb_device_states AS current_state (workspace_id, endpoint_id, identity_key,
                    usb_device_id, event_type, decision, occurred_at, ingest_order, event_hostname)
                SELECT workspace_id, endpoint_id, identity_key, usb_device_id, event_type,
                    decision, occurred_at, ingest_order, event_hostname
                FROM usb_device_observations WHERE workspace_id = ? AND id = ?
                ON CONFLICT (workspace_id, endpoint_id, identity_key) DO UPDATE SET
                    usb_device_id = EXCLUDED.usb_device_id,
                    event_type = EXCLUDED.event_type,
                    decision = EXCLUDED.decision,
                    occurred_at = EXCLUDED.occurred_at,
                    ingest_order = EXCLUDED.ingest_order,
                    event_hostname = EXCLUDED.event_hostname
                WHERE (EXCLUDED.occurred_at, EXCLUDED.ingest_order) >
                    (current_state.occurred_at, current_state.ingest_order)
                """, workspaceId, eventId);
    }
}
