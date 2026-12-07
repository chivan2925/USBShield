package com.group.usbshield.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.server.auth.AdminProvisioningService;
import com.group.usbshield.server.auth.AdminUserRepository;
import com.group.usbshield.server.auth.WorkspaceRepository;
import com.group.usbshield.server.device.UsbDevice;
import com.group.usbshield.server.device.UsbDeviceRepository;
import com.group.usbshield.server.endpoint.Endpoint;
import com.group.usbshield.server.endpoint.EndpointRepository;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@IsolatedPostgresDb
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest
@AutoConfigureMockMvc
class UsbDeviceStateProjectionTest {
    private static final String HASH = "synthetic-shared-hash";
    private static final Instant WHEN = Instant.parse("2026-11-01T10:00:00Z");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestPostgresSchemas.register(registry, UsbDeviceStateProjectionTest.class);
        registry.add("spring.flyway.target", () -> "11");
    }

    @Autowired WorkspaceTestData workspace;
    @Autowired AdminProvisioningService admins;
    @Autowired AdminUserRepository users;
    @Autowired WorkspaceRepository workspaces;
    @Autowired EndpointRepository endpoints;
    @Autowired UsbDeviceRepository devices;
    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway flyway;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired javax.sql.DataSource dataSource;

    @Test
    void enforcementStatusDoesNotWaitForAnEndpointWriteLock() throws Exception {
        String endpointId = "EP-ENFORCEMENT-READER";
        endpoint(workspace.workspaceId(), endpointId, "fixture-host", WorkspaceTestData.digest("synthetic-agent"));
        try (var held = dataSource.getConnection(); var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            held.setAutoCommit(false);
            try (var lock = held.prepareStatement("SELECT 1 FROM endpoints WHERE endpoint_id = ? FOR UPDATE")) {
                lock.setString(1, endpointId);
                try (var locked = lock.executeQuery()) { assertThat(locked.next()).isTrue(); }
                var result = worker.submit(() -> mvc.perform(get("/api/admin/endpoints/{id}/policy-enforcement", endpointId)
                        .with(workspace.adminRequest())).andExpect(status().isOk()));
                try { result.get(2, java.util.concurrent.TimeUnit.SECONDS); }
                finally { held.rollback(); }
            }
        }
    }

    @Test
    void migrationAndLiveEventIngestMatchTheOriginalLatestQuery() throws Exception {
        long a = workspace.workspaceId();
        admins.create("projection-other", WorkspaceTestData.PASSWORD);
        long b = workspaces.findByOwnerAdminId(users.findByUsername("projection-other").orElseThrow().getId())
                .orElseThrow().getId();
        String token = WorkspaceTestData.digest(UUID.randomUUID().toString());
        endpoint(a, "EP-PROJECTION-A", "host-a", token);
        endpoint(b, "EP-PROJECTION-B", "host-b", token);

        long deviceA = device(a, HASH, null);
        event(a, "EP-PROJECTION-A", deviceA, "CONNECTED", "BLOCKED", WHEN);
        event(a, "EP-PROJECTION-A", deviceA, "DISCONNECTED", "BLOCKED", WHEN);
        event(a, "EP-PROJECTION-A", deviceA, "POLICY_ALLOW_APPLIED", "ALLOWED", WHEN.plusSeconds(1));
        event(a, "EP-PROJECTION-A", deviceA, "POLICY_REVOKE_APPLIED", "BLOCKED", WHEN.plusSeconds(2));
        event(a, "EP-PROJECTION-A", deviceA, "POLICY_APPLIED", "ALLOWED", WHEN.plusSeconds(3));
        event(a, "EP-PROJECTION-A", device(a, null, "same-serial"), "CONNECTED", "BLOCKED", WHEN);
        event(a, "EP-PROJECTION-A", device(a, null, "same-serial"), "DISCONNECTED", "BLOCKED", WHEN.plusSeconds(1));
        event(a, "EP-PROJECTION-A", device(a, null, null), "CONNECTED", "DETECTED", WHEN);
        event(a, "EP-PROJECTION-A", device(a, null, null), "CONNECTED", "DETECTED", WHEN);
        event(b, "EP-PROJECTION-B", device(b, HASH, null), "CONNECTED", "ALLOWED", WHEN);

        Flyway.configure().configuration(flyway.getConfiguration()).target(MigrationVersion.LATEST).load().migrate();
        assertEquivalent();

        postEvent(token, WHEN.plusSeconds(10), "CONNECTED", "BLOCKED", "observed-host-a");
        postEvent(token, WHEN.plusSeconds(8), "DISCONNECTED", "BLOCKED", null);
        postEvent(token, WHEN.plusSeconds(12), "POLICY_APPLIED", "ALLOWED", null);
        postEvent(token, WHEN.plusSeconds(10), "CONNECTED", "ALLOWED", null);
        assertEquivalent();

        jdbc.update("UPDATE endpoints SET hostname='renamed-host-a' WHERE workspace_id = ? AND endpoint_id = ?", a,
                "EP-PROJECTION-A");
        mvc.perform(get("/api/admin/device-states").with(workspace.adminRequest()).param("q", HASH))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].endpointName").value("renamed-host-a"))
                .andExpect(jsonPath("$.content[0].status").value("allowed"));
    }

    private void assertEquivalent() {
        // This is the baseline ranking expression, independent of the migration and projection writer.
        var original = jdbc.queryForList("""
                WITH ranked AS (
                    SELECT e.workspace_id, e.endpoint_id, e.usb_device_id, e.event_type, e.decision,
                        e.occurred_at, e.ingest_order, e.hostname AS event_hostname,
                        CASE WHEN d.device_hash IS NOT NULL AND TRIM(d.device_hash) <> ''
                              THEN CONCAT('hash:', d.device_hash)
                             WHEN d.serial_number IS NOT NULL AND TRIM(d.serial_number) <> ''
                              THEN CONCAT('serial:', d.vendor_id, ':', d.product_id, ':', d.serial_number)
                             ELSE CONCAT('event:', CAST(e.id AS VARCHAR)) END AS identity_key
                    FROM usb_events e JOIN usb_devices d ON d.workspace_id = e.workspace_id AND d.id = e.usb_device_id
                    WHERE e.event_type NOT IN ('POLICY_REVOKE_APPLIED', 'POLICY_ALLOW_APPLIED')
                      AND NOT (e.event_type = 'POLICY_APPLIED' AND e.decision = 'ALLOWED')
                ), latest AS (
                    SELECT *, ROW_NUMBER() OVER (PARTITION BY workspace_id, endpoint_id, identity_key
                        ORDER BY occurred_at DESC, ingest_order DESC) AS rank FROM ranked
                )
                SELECT workspace_id, endpoint_id, usb_device_id, event_type, decision, occurred_at, ingest_order,
                    event_hostname, identity_key FROM latest WHERE rank = 1 ORDER BY workspace_id, endpoint_id, identity_key
                """);
        var projection = jdbc.queryForList("""
                SELECT workspace_id, endpoint_id, usb_device_id, event_type, decision, occurred_at, ingest_order,
                    event_hostname, identity_key FROM usb_device_states ORDER BY workspace_id, endpoint_id, identity_key
                """);
        assertThat(projection).isEqualTo(original).hasSize(5);
    }

    private void endpoint(long workspaceId, String id, String hostname, String token) {
        endpoints.save(Endpoint.builder().workspaceId(workspaceId).installationId(UUID.randomUUID())
                .endpointId(id).hostname(hostname).agentTokenHash(WorkspaceTestData.digest(token)).build());
    }

    private long device(long workspaceId, String hash, String serial) {
        return devices.save(UsbDevice.builder().workspaceId(workspaceId).deviceHash(hash).serialNumber(serial)
                .vendorId("0951").productId("1665").build()).getId();
    }

    private void event(long workspace, String endpoint, long device, String type, String decision, Instant time) {
        jdbc.update("""
                INSERT INTO usb_events (workspace_id, endpoint_id, usb_device_id, linux_username,
                    event_type, decision, occurred_at, received_at)
                VALUES (?, ?, ?, 'UNKNOWN', ?, ?, ?, ?)
                """, workspace, endpoint, device, type, decision, Timestamp.from(time), Timestamp.from(time));
    }

    private void postEvent(String token, Instant time, String type, String decision, String hostname) throws Exception {
        var body = json.valueToTree(Map.of("endpointId", "EP-PROJECTION-A", "eventId", UUID.randomUUID().toString(),
                "occurredAt", time.toString(), "eventType", type, "decision", decision,
                "device", Map.of("hash", HASH, "vendorId", "0951", "productId", "1665")));
        if (hostname != null) ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("hostname", hostname);
        mvc.perform(post("/api/agent/events").header("X-USBShield-Protocol", "2").header("X-Endpoint-Id", "EP-PROJECTION-A")
                .header("X-Agent-Token", token).contentType("application/json").content(json.writeValueAsBytes(body)))
                .andExpect(status().isOk());
    }
}
