package com.group.usbshield.server.device;

import com.group.usbshield.server.agentapi.dto.AgentUsbDeviceDto;
import com.group.usbshield.server.policy.UsbHashIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class UsbCatalogWriter {
    private final JdbcTemplate jdbc;

    public long observe(long workspaceId, AgentUsbDeviceDto device) {
        String hash = UsbHashIdentity.valid(device.getHash()) ? device.getHash() : null;
        String vendor = fallback(device.getVendorId());
        String product = fallback(device.getProductId());
        String serial = device.getSerial();
        if (hash != null) {
            var existing = jdbc.queryForList("SELECT id FROM usb_devices WHERE workspace_id = ? AND device_hash = ?",
                    Long.class, workspaceId, hash);
            if (!existing.isEmpty()) return existing.getFirst();
        } else if (serial != null && !serial.isBlank()) {
            // Different endpoints may concurrently observe the same un-hashed serial.
            jdbc.query("""
                    SELECT pg_advisory_xact_lock(hashtextextended(jsonb_build_array('usbshield:serial',
                        CAST(? AS bigint), CAST(? AS text), CAST(? AS text), CAST(? AS text))::text, 0))
                    """, row -> {}, workspaceId, vendor, product, serial);
            var existing = jdbc.queryForList("""
                    SELECT id FROM usb_devices WHERE workspace_id = ? AND device_hash IS NULL
                        AND vendor_id = ? AND product_id = ? AND serial_number = ?
                    ORDER BY id LIMIT 1
                    """, Long.class, workspaceId, vendor, product, serial);
            if (!existing.isEmpty()) return existing.getFirst();
        }
        var inserted = jdbc.queryForList("""
                INSERT INTO usb_devices (workspace_id, device_hash, vendor_id, product_id, serial_number,
                                         device_name, device_interfaces, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (workspace_id, device_hash) DO NOTHING RETURNING id
                """, Long.class, workspaceId, hash, vendor, product, serial, device.getName(), device.getInterfaceClass());
        if (!inserted.isEmpty()) return inserted.getFirst();
        return jdbc.queryForObject("SELECT id FROM usb_devices WHERE workspace_id = ? AND device_hash = ?",
                Long.class, workspaceId, hash);
    }

    private static String fallback(String id) { return id == null ? "UNKNOWN" : id; }
}
