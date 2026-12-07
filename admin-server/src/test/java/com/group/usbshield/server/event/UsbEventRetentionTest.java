package com.group.usbshield.server.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.server.IsolatedPostgresDb;
import com.group.usbshield.server.TestPostgresSchemas;
import com.group.usbshield.server.WorkspaceTestData;
import com.group.usbshield.server.auth.AdminProvisioningService;
import com.group.usbshield.server.auth.AdminUserRepository;
import com.group.usbshield.server.auth.WorkspaceRepository;
import com.group.usbshield.server.endpoint.Endpoint;
import com.group.usbshield.server.endpoint.EndpointRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@IsolatedPostgresDb
@SpringBootTest
@AutoConfigureMockMvc
class UsbEventRetentionTest {
    private static final Instant NOW = Instant.parse("2026-12-06T00:00:00Z");
    private static final Instant CUTOFF = NOW.minus(Duration.ofDays(30));
    private static final Instant OLD = CUTOFF.minusSeconds(1);
    private static final String HASH = "fixture-retention-hash";
    private static final Map<String, String> ANONYMOUS_USB = Map.of("vendorId", "0951", "productId", "1665");
    private static final Map<String, String> HASHED_USB = Map.of("hash", HASH, "vendorId", "0951",
            "productId", "1665", "interface", "08:06:50");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestPostgresSchemas.register(registry, UsbEventRetentionTest.class);
    }

    @Autowired WorkspaceTestData workspace;
    @Autowired AdminProvisioningService admins;
    @Autowired AdminUserRepository users;
    @Autowired WorkspaceRepository workspaces;
    @Autowired EndpointRepository endpoints;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void ageUsesReceiptTimeAndPreservesHashAndSerialStatesAndAllow() throws Exception {
        Agent agent = agent(workspace.workspaceId(), "EP-AGE");
        long keptHash = event(agent, HASHED_USB, OLD, NOW.minusSeconds(100));
        long earlierReceipt = event(agent, HASHED_USB, OLD.minusSeconds(1), NOW.minusSeconds(10));
        long oldSerial = event(agent, Map.of("vendorId", "0951", "productId", "1665", "serial", "fixture-serial"), OLD, NOW);
        long expiredAnonymous = event(agent, ANONYMOUS_USB, OLD, NOW);
        long atCutoff = event(agent, ANONYMOUS_USB, CUTOFF, NOW);
        long noDevice = jdbc.queryForObject("""
                INSERT INTO usb_events (workspace_id, endpoint_id, linux_username, event_type, decision, received_at, occurred_at)
                VALUES (?, ?, 'UNKNOWN', 'CONNECTED', 'BLOCKED', ?, ?) RETURNING id
                """, Long.class, agent.workspace(), agent.id(), Timestamp.from(OLD), Timestamp.from(NOW));
        var fixedStates = namedStates(agent);
        var fixedRows = deviceRows(agent, "blocked");
        assertThat(fixedStates).hasSize(2);
        assertThat(eventIds(agent)).containsExactlyInAnyOrder(keptHash, earlierReceipt, oldSerial,
                expiredAnonymous, atCutoff, noDevice);
        assertThat(summary("totalDevices")).isEqualTo(4);
        assertThat(summary("recentEvents")).isEqualTo(6);

        prune(200_000, 2);

        assertThat(eventIds(agent)).containsExactly(keptHash, atCutoff);
        assertThat(namedStates(agent)).isEqualTo(fixedStates);
        assertThat(deviceRows(agent, "blocked")).containsExactlyInAnyOrderElementsOf(
                fixedRows.stream().filter(row -> !row.path("id").asText().endsWith(":event:" + expiredAnonymous)).toList());
        assertThat(stateKeys(agent)).contains("event:" + atCutoff).doesNotContain("event:" + expiredAnonymous);
        assertThat(summary("totalDevices")).isEqualTo(3);
        assertThat(summary("blockedDevices")).isEqualTo(3);
        assertThat(summary("blockedToday")).isEqualTo(3);
        assertThat(summary("recentEvents")).isEqualTo(2);
        assertNoOrphanEventStates();
        long device = jdbc.queryForObject("SELECT usb_device_id FROM usb_events WHERE id = ?", Long.class, keptHash);
        mvc.perform(post("/api/admin/endpoints/{id}/whitelist", agent.id()).with(workspace.adminRequest()).with(csrf())
                        .contentType("application/json").content(json.writeValueAsBytes(Map.of("usbDeviceId", device,
                                "expectedRevision", 1, "operationId", UUID.randomUUID(), "reason", "Retention fixture"))))
                .andExpect(status().isOk());
    }

    @Test
    void capCountsProtectedRowsUsesIngestOrderForTiesAndStopsWhenOnlyProtectedRowsRemain() throws Exception {
        Agent a = agent(createWorkspace("retention-cap"), "EP-CAP");
        Agent otherEndpoint = agent(a.workspace(), "EP-CAP-PROTECTED");
        Agent b = agent(createWorkspace("retention-other"), "EP-OTHER");
        event(a, HASHED_USB, NOW, NOW);
        long winningHash = event(a, HASHED_USB, NOW, NOW.minusSeconds(1));
        long sameUsbOtherEndpoint = event(otherEndpoint, HASHED_USB, OLD, NOW);
        event(a, ANONYMOUS_USB, NOW, NOW);
        long middle = event(a, ANONYMOUS_USB, NOW, NOW);
        long newest = event(a, ANONYMOUS_USB, NOW, NOW);
        long bEvent = event(b, ANONYMOUS_USB, NOW, NOW);
        var bStates = stateKeys(b);

        prune(4, 1);

        assertThat(eventIds(a)).containsExactly(winningHash, middle, newest);
        assertThat(eventIds(otherEndpoint)).containsExactly(sameUsbOtherEndpoint);
        assertThat(eventIds(b)).containsExactly(bEvent);
        assertThat(stateKeys(b)).isEqualTo(bStates);
        assertNoOrphanEventStates();

        assertTimeout(Duration.ofSeconds(5), () -> prune(1, 1));
        assertThat(eventIds(a)).containsExactly(winningHash);
        assertThat(eventIds(otherEndpoint)).containsExactly(sameUsbOtherEndpoint);
        assertThat(eventIds(b)).containsExactly(bEvent);
        assertNoOrphanEventStates();
    }

    @Test
    void installedSchemaHasNoForeignKeyReferencingEvents() {
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM pg_constraint
                WHERE contype = 'f' AND confrelid = 'usb_events'::regclass
                """, Long.class)).isZero();
    }

    @Test
    void schedulesDailyAtTwoInVietnam() throws NoSuchMethodException {
        var schedule = UsbEventRetention.class.getDeclaredMethod("pruneDaily").getAnnotation(Scheduled.class);
        assertThat(schedule.cron()).isEqualTo("0 0 2 * * *");
        assertThat(schedule.zone()).isEqualTo("Asia/Ho_Chi_Minh");
    }

    @Test
    void aProjectionDeleteFailureRollsBackTheBatchAndPruningContinuesInTheNextWorkspace() throws Exception {
        Agent agent = agent(workspace.workspaceId(), "EP-ATOMIC");
        Agent next = agent(createWorkspace("retention-after-failure"), "EP-AFTER-ATOMIC");
        long expired = event(agent, ANONYMOUS_USB, OLD, NOW);
        event(next, ANONYMOUS_USB, OLD, NOW);
        long fresh = event(next, ANONYMOUS_USB, NOW, NOW);
        jdbc.execute("""
                CREATE FUNCTION reject_fixture_state_deletion() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'fixture rejected projection delete';
                END;
                $$
                """);
        jdbc.execute("""
                CREATE TRIGGER reject_fixture_state_deletion BEFORE DELETE ON usb_device_states
                FOR EACH ROW WHEN (OLD.endpoint_id = 'EP-ATOMIC')
                EXECUTE FUNCTION reject_fixture_state_deletion()
                """);
        try {
            assertAll(
                    () -> prune(200_000, 2),
                    () -> assertThat(eventIds(agent)).containsExactly(expired),
                    () -> assertThat(stateKeys(agent)).containsExactly("event:" + expired),
                    () -> assertThat(eventIds(next)).containsExactly(fresh),
                    () -> assertThat(stateKeys(next)).containsExactly("event:" + fresh)
            );
        } finally {
            jdbc.execute("DROP TRIGGER reject_fixture_state_deletion ON usb_device_states");
            jdbc.execute("DROP FUNCTION reject_fixture_state_deletion()");
            jdbc.update("DELETE FROM usb_device_states WHERE endpoint_id = ?", agent.id());
            jdbc.update("DELETE FROM usb_events WHERE endpoint_id = ?", agent.id());
        }
    }

    private void prune(int cap, int batchSize) {
        var job = new UsbEventRetention(new NamedParameterJdbcTemplate(jdbc), Clock.fixed(NOW, ZoneOffset.UTC));
        job.prune(cap, batchSize);
    }

    private Agent agent(long workspaceId, String id) {
        String token = WorkspaceTestData.digest(UUID.randomUUID().toString());
        endpoints.save(Endpoint.builder().workspaceId(workspaceId).installationId(UUID.randomUUID()).endpointId(id)
                .agentTokenHash(WorkspaceTestData.digest(token)).hostname("fixture-host").build());
        return new Agent(workspaceId, id, token);
    }

    private long createWorkspace(String owner) {
        admins.create(owner, WorkspaceTestData.PASSWORD);
        return workspaces.findByOwnerAdminId(users.findByUsername(owner).orElseThrow().getId()).orElseThrow().getId();
    }

    private long event(Agent agent, Map<String, String> device, Instant received, Instant occurred) throws Exception {
        var body = json.createObjectNode().put("endpointId", agent.id()).put("eventId", UUID.randomUUID().toString())
                .put("occurredAt", occurred.toString()).put("eventType", "CONNECTED").put("decision", "BLOCKED");
        if (device != null) body.set("device", json.valueToTree(device));
        long id = response(mvc.perform(post("/api/agent/events").header("X-USBShield-Protocol", "2")
                .header("X-Endpoint-Id", agent.id()).header("X-Agent-Token", agent.token())
                .contentType("application/json").content(json.writeValueAsBytes(body)))).path("eventId").asLong();
        jdbc.update("UPDATE usb_events SET received_at = ? WHERE id = ?", Timestamp.from(received), id);
        return id;
    }

    private List<Long> eventIds(Agent agent) {
        return jdbc.queryForList("SELECT id FROM usb_events WHERE workspace_id = ? AND endpoint_id = ? ORDER BY ingest_order",
                Long.class, agent.workspace(), agent.id());
    }

    private List<String> stateKeys(Agent agent) {
        return jdbc.queryForList("""
                SELECT identity_key FROM usb_device_states WHERE workspace_id = ? AND endpoint_id = ? ORDER BY identity_key
                """, String.class, agent.workspace(), agent.id());
    }

    private List<Map<String, Object>> namedStates(Agent agent) {
        return jdbc.queryForList("""
                SELECT * FROM usb_device_states WHERE workspace_id = ? AND endpoint_id = ?
                  AND (identity_key LIKE 'hash:%' OR identity_key LIKE 'serial:%') ORDER BY identity_key
                """, agent.workspace(), agent.id());
    }

    private List<JsonNode> deviceRows(Agent agent, String filter) throws Exception {
        var result = response(mvc.perform(get("/api/admin/device-states").with(workspace.adminRequest())
                .param("endpointId", agent.id()).param("status", filter)));
        return StreamSupport.stream(result.path("content").spliterator(), false).toList();
    }

    private long summary(String field) throws Exception {
        return response(mvc.perform(get("/api/admin/dashboard/summary").with(workspace.adminRequest())
                .param("from", NOW.minusSeconds(3600).toString()).param("to", NOW.plusSeconds(1).toString())))
                .path(field).asLong();
    }

    private void assertNoOrphanEventStates() {
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM usb_device_states s
                WHERE s.identity_key LIKE 'event:%' AND NOT EXISTS (
                    SELECT 1 FROM usb_events e WHERE e.workspace_id = s.workspace_id AND e.endpoint_id = s.endpoint_id
                      AND CONCAT('event:', CAST(e.id AS VARCHAR)) = s.identity_key
                )
                """, Long.class)).isZero();
    }

    private JsonNode response(ResultActions result) throws Exception {
        return json.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    private record Agent(long workspace, String id, String token) {}
}
