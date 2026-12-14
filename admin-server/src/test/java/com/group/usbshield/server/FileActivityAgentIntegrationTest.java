package com.group.usbshield.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.group.usbshield.server.agentapi.AgentCredentialService;
import com.group.usbshield.server.auth.AdminProvisioningService;
import com.group.usbshield.server.auth.AdminUserRepository;
import com.group.usbshield.server.auth.WorkspaceRepository;
import com.group.usbshield.server.endpoint.Endpoint;
import com.group.usbshield.server.endpoint.EndpointRepository;
import com.group.usbshield.server.fileactivity.FileActivityRetention;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@IsolatedPostgresDb
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest
@AutoConfigureMockMvc
class FileActivityAgentIntegrationTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestPostgresSchemas.register(registry, FileActivityAgentIntegrationTest.class);
    }

    @Autowired WorkspaceTestData workspace;
    @Autowired AdminProvisioningService admins;
    @Autowired AdminUserRepository users;
    @Autowired WorkspaceRepository workspaces;
    @Autowired EndpointRepository endpoints;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @SpyBean AgentCredentialService credentials;

    @Test
    void storesAndReturnsPreviousUsbPathForRename() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var eventId = UUID.randomUUID();
        var rename = json.createObjectNode().put("schema", 1).put("eventId", eventId.toString())
                .put("type", "OP").put("transferId", "").put("occurredAt", Instant.now().toString())
                .put("operation", "RENAME").put("direction", "ON_USB").put("evidence", "OBSERVED")
                .put("state", "DONE").put("cause", "").put("fileName", "abc-moi.txt")
                .put("usbPath", "abc-moi.txt").put("previousUsbPath", "abc.txt");
        rename.putObject("device").put("ambiguous", false);
        post(ep, batch(rename, "UNKNOWN", null)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].result").value("ACCEPTED"));

        var stored = row(ep, eventId);
        assertAll(
                () -> assertThat(stored.get("previous_usb_path")).isEqualTo("abc.txt"),
                () -> mvc.perform(get("/api/admin/file-activity").param("endpointId", ep.id)
                                .with(workspace.adminRequest()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.content[0].previousUsbPath").value("abc.txt")),
                () -> mvc.perform(get("/api/admin/file-activity/{id}", stored.get("id")).with(workspace.adminRequest()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.previousUsbPath").value("abc.txt")));
    }

    @Test
    void liveActivityIsScopedAndCompletesUnderTheHistoryKey() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var otherName = "activity-live-other";
        admins.create(otherName, WorkspaceTestData.PASSWORD);
        var owner = users.findByUsername(otherName).orElseThrow();
        var other = endpoint(workspaces.findByOwnerAdminId(owner.getId()).orElseThrow().getId());
        var records = helperRecords();
        var finish = records.stream().filter(r -> r.path("type").asText().equals("FINISH")).findFirst().orElseThrow();
        var incoming = records.stream().filter(r -> r.path("operation").asText().equals("COPY")
                && r.path("direction").asText().equals("USB_TO_HOST")).findFirst().orElseThrow();
        String outgoingId = finish.path("transferId").asText();
        String incomingId = UUID.randomUUID().toString();
        incoming.put("transferId", incomingId);

        postLive(ep, 10, liveItem(outgoingId, "HOST_TO_USB", 20), liveItem(incomingId, "USB_TO_HOST", 40))
                .andExpect(status().isNoContent());
        postLive(ep, 9, liveItem(outgoingId, "HOST_TO_USB", 5)).andExpect(status().isNoContent());
        postLive(other, 10, liveItem(UUID.randomUUID().toString(), "HOST_TO_USB", 80))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/admin/file-activity/live").with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[?(@.transferId=='" + outgoingId + "')].bytesDone").value(20))
                .andExpect(jsonPath("$[0].endpointName").value("fixture-host"));
        mvc.perform(get("/api/admin/file-activity/live").param("endpointId", other.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));

        post(ep, batch(finish, "UNKNOWN", null)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        postLive(ep, 10, liveItem(outgoingId, "HOST_TO_USB", 20), liveItem(incomingId, "USB_TO_HOST", 40))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/admin/file-activity/live").with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].transferId").value(incomingId));
        post(ep, batch(incoming, "UNKNOWN", null)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        mvc.perform(get("/api/admin/file-activity/live").param("endpointId", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/admin/file-activity").param("endpointId", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.content[?(@.direction=='USB_TO_HOST')].recordKey").value(incomingId));
    }

    @Test
    void interruptedUsbToHostCopyCompletesLiveAndKeepsRevocationCause() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var incoming = incomingCopyRecord();
        String transferId = incoming.path("transferId").asText();

        postLive(ep, 1, liveItem(transferId, "USB_TO_HOST", 40)).andExpect(status().isNoContent());
        mvc.perform(get("/api/admin/file-activity/live").param("endpointId", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].transferId").value(transferId));

        incoming.put("state", "INTERRUPTED").put("cause", "UNKNOWN");
        post(ep, batch(incoming, "UNKNOWN", "REVOKED")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].result").value("ACCEPTED"));

        mvc.perform(get("/api/admin/file-activity").param("endpointId", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].state").value("INTERRUPTED"))
                .andExpect(jsonPath("$.content[0].cause").value("UNKNOWN"))
                .andExpect(jsonPath("$.content[0].agentCause").value("REVOKED"))
                .andExpect(jsonPath("$.content[0].recordKey").value(transferId));
        mvc.perform(get("/api/admin/file-activity/live").param("endpointId", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void rejectsStaleUsbToHostCopy() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var incoming = incomingCopyRecord().put("state", "UNKNOWN").put("cause", "STALE");

        post(ep, batch(incoming, "UNKNOWN", null)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].result").value("INVALID"));
    }

    private ObjectNode incomingCopyRecord() throws Exception {
        return helperRecords().stream()
                .filter(record -> record.path("type").asText().equals("OP")
                        && record.path("operation").asText().equals("COPY")
                        && record.path("direction").asText().equals("USB_TO_HOST"))
                .findFirst().orElseThrow().put("transferId", UUID.randomUUID().toString());
    }

    @Test
    void acceptsHelperRecordsAndKeepsOnlyFinalFileMetadata() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var records = helperRecords();
        var start = records.get(0);
        var finish = records.get(1);
        post(ep, batch(start, "FixtureHash", null)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        assertThat(db.queryForObject("select raw_b64 ->> 'fileName' from usb_file_activity where endpoint_id=?", String.class, ep.id))
                .isEqualTo(start.path("fileNameB64").asText());
        assertThat(db.queryForObject("select lossy_fields @> array['device.serial','fileName'] from usb_file_activity where endpoint_id=?",
                Boolean.class, ep.id)).isTrue();

        ArrayNode rest = json.createArrayNode();
        for (var record : records.subList(1, records.size())) rest.add(item(record, "UNKNOWN", null));
        var response = send(ep, json.writeValueAsBytes(rest)).andExpect(status().isOk()).andReturn();
        var results = json.readTree(response.getResponse().getContentAsByteArray());
        assertThat(results.size()).isEqualTo(rest.size());
        assertThat(results).allSatisfy(result -> assertThat(result.path("result").asText()).isEqualTo("ACCEPTED"));
        var row = row(ep, UUID.fromString(start.path("transferId").asText()));
        assertThat(row.get("state")).isEqualTo("DONE");
        assertThat(row.get("device_hash")).isEqualTo("FixtureHash");
        assertThat(row.get("file_name")).isEqualTo(finish.path("fileName").asText());
        assertThat(row.get("raw_b64")).isNull();
    }

    @Test
    void handlesRetryAndConflictAndSeparatesWorkspaceAndAgentCause() throws Exception {
        var first = endpoint(workspace.workspaceId());
        var username = "activity-other";
        admins.create(username, WorkspaceTestData.PASSWORD);
        var secondOwner = users.findByUsername(username).orElseThrow();
        var second = endpoint(workspaces.findByOwnerAdminId(secondOwner.getId()).orElseThrow().getId());
        var records = helperRecords();
        var interrupted = records.get(3);

        post(first, batch(interrupted, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        post(first, batch(interrupted, "FirstHash", "REVOKED")).andExpect(jsonPath("$[0].result").value("DUPLICATE"));
        post(first, batch(interrupted, "LaterHash", "UNPLUGGED")).andExpect(jsonPath("$[0].result").value("DUPLICATE"));
        post(second, batch(interrupted, "SecondHash", "UNPLUGGED")).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        var key = UUID.fromString(interrupted.path("transferId").asText());
        assertThat(row(first, key)).containsEntry("cause", "UNKNOWN").containsEntry("agent_cause", "REVOKED")
                .containsEntry("device_hash", "FirstHash");
        assertThat(row(second, key)).containsEntry("agent_cause", "UNPLUGGED").containsEntry("device_hash", "SecondHash");
        mvc.perform(get("/api/admin/file-activity/{id}", row(second, key).get("id")).with(workspace.adminRequest()))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/file-activity").param("endpointId", second.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        var altered = interrupted.deepCopy().put("fileName", "changed");
        post(first, batch(altered, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("CONFLICT"));
        var collision = records.get(5).deepCopy().put("eventId", key.toString());
        for (int attempt = 0; attempt < 2; attempt++) {
            post(first, batch(collision, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("CONFLICT"));
        }
        assertThat(db.queryForObject("select count(*) from usb_file_activity_receipts where endpoint_id=? and event_id=?",
                Long.class, first.id, key)).isZero();
    }

    @Test
    void recoveryFinishAndItsRetryLeaveAnObservedFinishUntouched() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var records = helperRecords();
        var finish = records.get(1);
        var restart = records.get(2).deepCopy().put("fileName", "from-restart");
        UUID key = UUID.fromString(finish.path("transferId").asText());
        post(ep, batch(finish, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        post(ep, batch(restart, "RestartHash", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        post(ep, batch(restart, "RestartHash", null)).andExpect(jsonPath("$[0].result").value("DUPLICATE"));
        assertThat(row(ep, key)).containsEntry("state", "DONE").containsEntry("device_hash", null)
                .containsEntry("file_name", finish.path("fileName").asText());
    }

    @Test
    void aChildDuplicateCanPopulateAnExistingSummaryHash() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var records = helperRecords();
        var child = records.get(0);
        var summary = records.get(14);
        UUID key = UUID.fromString(summary.path("eventId").asText());
        post(ep, batch(summary, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        post(ep, batch(child, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        assertThat(row(ep, key)).containsEntry("device_hash", null);
        post(ep, batch(child, "ChildHash", null)).andExpect(jsonPath("$[0].result").value("DUPLICATE"));
        assertThat(row(ep, key)).containsEntry("device_hash", "ChildHash");
    }

    @Test
    void finishBeforeStartAndInvalidRequests() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var records = helperRecords();
        var start = records.get(0);
        var finish = records.get(1);
        var key = UUID.fromString(start.path("transferId").asText());
        post(ep, batch(finish, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        post(ep, batch(start, "FixtureHash", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        var row = row(ep, key);
        assertThat(row).containsEntry("state", "DONE").containsEntry("device_hash", "FixtureHash");
        assertThat(((java.sql.Timestamp) row.get("occurred_at")).toInstant().toString()).isEqualTo(start.path("occurredAt").asText());

        var newer = records.get(5).deepCopy().put("occurredAt", "2090-01-01T00:00:00Z");
        post(ep, batch(newer, "1234:abcd", null)).andExpect(jsonPath("$[0].result").value("INVALID"));
        post(ep, batch(newer, "UNKNOWN", null)).andExpect(jsonPath("$[0].result").value("ACCEPTED"));
        String valid = json.writeValueAsString(batch(records.get(6), "UNKNOWN", null));
        send(ep, valid.replaceFirst("\"schema\":1", "\"schema\":1,\"schema\":1").getBytes(StandardCharsets.UTF_8))
                .andExpect(status().isUnprocessableEntity());
        send(ep, "{}".getBytes(StandardCharsets.UTF_8)).andExpect(status().isUnprocessableEntity());
        send(ep, new byte[512 * 1024]).andExpect(status().isPayloadTooLarge());
        var longBatch = json.createArrayNode();
        for (int i = 0; i < 201; i++) longBatch.add(item(records.get(6), "UNKNOWN", null));
        post(ep, longBatch).andExpect(status().isPayloadTooLarge());
    }

    @Test
    void hidesGroupedFilesAndResolvesNamesAndHashWithinEndpoint() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var other = endpoint(workspace.workspaceId());
        var records = helperRecords();
        post(ep, batch(records.get(0), "GroupingHash", null)).andExpect(status().isOk());
        post(other, batch(records.get(0), "OtherGroupingHash", null)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/file-activity").param("endpointId", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].operation").value("COPY"));
        post(ep, batch(records.get(14), "UNKNOWN", null)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/file-activity").param("endpointId", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].operation").value("COPY_DIRECTORY"));
        db.update("""
                INSERT INTO usb_devices (workspace_id, device_hash, vendor_id, product_id, device_name, created_at)
                VALUES (?, 'GroupingHash', '1234', 'abcd', 'Fixture USB', CURRENT_TIMESTAMP)
                """, workspace.workspaceId());
        var found = mvc.perform(get("/api/admin/file-activity").param("endpointId", ep.id)
                        .param("deviceHash", "GroupingHash").param("q", "draft").with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].operation").value("COPY_DIRECTORY"))
                .andExpect(jsonPath("$.content[0].deviceName").value("Fixture USB")).andReturn();
        long id = json.readTree(found.getResponse().getContentAsByteArray()).path("content").get(0).path("id").longValue();
        mvc.perform(get("/api/admin/file-activity/{id}", id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deviceVidPid").value("1234:abcd"))
                .andExpect(jsonPath("$.children.length()").value(1))
                .andExpect(jsonPath("$.children[0].lossyFields").isArray());
        mvc.perform(get("/api/admin/file-activity").param("endpointId", other.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].operation").value("COPY"));
    }

    @Test
    void monitorCommandReplaysWithoutChangingRevisionAndReportsStateSeparately() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        String uri = "/api/admin/endpoints/" + ep.id;
        var change = json.createObjectNode().put("enabled", false).put("reason", "test log")
                .put("expectedRevision", 1).put("operationId", UUID.randomUUID().toString());
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(put(uri + "/file-monitor").with(workspace.adminRequest()).with(csrf())
                    .contentType("application/json").content(change.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.policyVersion").value(2))
                    .andExpect(jsonPath("$.fileMonitorEnabled").value(false));
        }
        var same = change.deepCopy().put("expectedRevision", 2).put("operationId", UUID.randomUUID().toString());
        mvc.perform(put(uri + "/file-monitor").with(workspace.adminRequest()).with(csrf())
                        .contentType("application/json").content(same.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.policyVersion").value(2));
        var bad = same.deepCopy().put("enabled", true).put("operationId", change.get("operationId").asText());
        mvc.perform(put(uri + "/file-monitor").with(workspace.adminRequest()).with(csrf())
                .contentType("application/json").content(bad.toString())).andExpect(status().isConflict());
        assertThat(db.queryForObject("select count(*) from admin_audit where endpoint_id=? and action='FILE_MONITOR_DISABLED'",
                Long.class, ep.id)).isEqualTo(1);
        assertThat(db.queryForObject("select count(*) from admin_audit where action='FILE_MONITOR_ENABLED' and outcome='FAILED'",
                Long.class)).isEqualTo(1);
        mvc.perform(get("/api/admin/audit").with(workspace.adminRequest())).andExpect(status().isOk())
                .andExpect(jsonPath("$.content[?(@.endpointId == '%s')].endpointName", ep.id).value(org.hamcrest.Matchers.hasItem("fixture-host")))
                .andExpect(jsonPath("$.content[?(@.endpointId == '%s')].currentAppliedRevision", ep.id).value(org.hamcrest.Matchers.hasItem((Object) null)));
        mvc.perform(get("/api/agent/policy").header("X-USBShield-Protocol", "2").header("X-Endpoint-Id", ep.id)
                        .header("X-Agent-Token", ep.token)).andExpect(status().isOk())
                .andExpect(jsonPath("$.fileMonitorContract").value(1)).andExpect(jsonPath("$.fileMonitorEnabled").value(false));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/agent/heartbeat")
                .header("X-USBShield-Protocol", "2").header("X-Endpoint-Id", ep.id)
                .header("X-Agent-Token", ep.token).contentType("application/json")
                .content(json.createObjectNode().put("endpointId", ep.id).put("fileMonitorStatus", "UNAVAILABLE").toString()))
                .andExpect(status().isOk());
        mvc.perform(get(uri).with(workspace.adminRequest())).andExpect(status().isOk())
                .andExpect(jsonPath("$.fileMonitorEnabled").value(false))
                .andExpect(jsonPath("$.fileMonitorReported").value("UNAVAILABLE"));
        mvc.perform(get("/api/admin/endpoints/page").param("q", ep.id).with(workspace.adminRequest()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].fileMonitorEnabled").value(false))
                .andExpect(jsonPath("$.content[0].fileMonitorReported").value("UNAVAILABLE"));
    }

    @Test
    void unrepresentableTimestampDoesNotRollBackTheValidRecordsInTheBatch() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var records = helperRecords();
        var beyondStorage = records.get(5).deepCopy().put("occurredAt", "+999999999-12-31T23:59:59.999999999Z");
        var normal = records.get(6);
        post(ep, json.createArrayNode().add(item(beyondStorage, "UNKNOWN", null)).add(item(normal, "UNKNOWN", null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].result").value("INVALID"))
                .andExpect(jsonPath("$[1].result").value("ACCEPTED"));
        assertThat(db.queryForObject("select count(*) from usb_file_activity_receipts where endpoint_id=?", Long.class, ep.id))
                .isEqualTo(1);
    }

    @Test
    void checksCredentialAfterWaitingForAnotherBatchOfTheSameGroup() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        var record = helperRecords().get(0);
        var body = batch(record, "UNKNOWN", null);
        String key = "file-activity:" + workspace.workspaceId() + ":" + ep.id + ":" + record.path("groupId").asText();
        try (var holder = db.getDataSource().getConnection(); var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            holder.setAutoCommit(false);
            try (var lock = holder.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                lock.setString(1, key);
                lock.execute();
            }
            var pending = workers.submit(() -> post(ep, body));
            try {
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                boolean blocked = false;
                while (!blocked && System.nanoTime() < deadline && !pending.isDone()) {
                    blocked = Boolean.TRUE.equals(db.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE datname=current_database()
                               AND wait_event='advisory' AND query LIKE 'SELECT pg_advisory_xact_lock%')
                            """, Boolean.class));
                    if (!blocked) Thread.sleep(20);
                }
                assertThat(blocked).as("file batch is waiting on the group lock").isTrue();
                db.update("update endpoints set credential_generation=credential_generation+1, agent_token_hash=null where endpoint_id=?",
                        ep.id);
            } finally {
                holder.rollback();
            }
            pending.get(5, java.util.concurrent.TimeUnit.SECONDS).andExpect(status().isUnauthorized());
        }
        assertThat(db.queryForObject("select count(*) from usb_file_activity_receipts where endpoint_id=?", Long.class, ep.id))
                .isZero();
    }

    @Test
    void rejectsIngestWhenGenerationChangesAfterAuthentication() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        doAnswer(invocation -> {
            Object identity = invocation.callRealMethod();
            db.update("update endpoints set credential_generation=credential_generation+1 where endpoint_id=?", ep.id);
            return identity;
        }).when(credentials).authenticate(ep.id, ep.token);
        post(ep, batch(helperRecords().get(0), "UNKNOWN", null)).andExpect(status().isUnauthorized());
        assertThat(db.queryForObject("select count(*) from usb_file_activity_receipts where endpoint_id=?", Long.class, ep.id))
                .isZero();
    }

    @Test
    void retentionUsesReceiveTimeAndCapsEachWorkspace() throws Exception {
        var ep = endpoint(workspace.workspaceId());
        Instant now = Instant.parse("2030-02-01T00:00:00Z");
        var record = helperRecords().get(5);
        for (int i = 0; i < 4; i++) {
            UUID id = UUID.randomUUID();
            post(ep, batch(record.deepCopy().put("eventId", id.toString()), "UNKNOWN", null))
                    .andExpect(jsonPath("$[0].result").value("ACCEPTED"));
            var time = now.minusSeconds(i == 0 ? 31 * 86400L : 4 - i).atOffset(ZoneOffset.UTC);
            db.update("UPDATE usb_file_activity SET received_at=? WHERE record_key=?", time, id);
            db.update("UPDATE usb_file_activity_receipts SET received_at=? WHERE event_id=?", time, id);
        }
        new FileActivityRetention(new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(db),
                Clock.fixed(now, ZoneOffset.UTC)).prune(2, 1);
        assertThat(db.queryForObject("select count(*) from usb_file_activity where endpoint_id=?", Long.class, ep.id))
                .isEqualTo(2);
        assertThat(db.queryForObject("select count(*) from usb_file_activity_receipts where endpoint_id=?", Long.class, ep.id))
                .isEqualTo(3);
    }

    private List<ObjectNode> helperRecords() throws Exception {
        var rows = new ArrayList<ObjectNode>();
        try (var input = new BufferedReader(new InputStreamReader(getClass().getResourceAsStream("/file-activity/helper-records.jsonl"),
                StandardCharsets.UTF_8))) {
            for (String line; (line = input.readLine()) != null;) rows.add((ObjectNode) json.readTree(line));
        }
        assertThat(rows).hasSize(20);
        return rows;
    }

    private EndpointFixture endpoint(long workspaceId) {
        var token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        var id = "fixture-" + UUID.randomUUID();
        endpoints.save(Endpoint.builder().workspaceId(workspaceId).installationId(UUID.randomUUID())
                .endpointId(id).hostname("fixture-host").agentTokenHash(WorkspaceTestData.digest(token)).build());
        return new EndpointFixture(id, token);
    }

    private ObjectNode item(JsonNode record, String hash, String cause) {
        var item = json.createObjectNode().put("deviceHash", hash).put("agentCause", cause);
        item.set("record", record);
        return item;
    }

    private ArrayNode batch(JsonNode record, String hash, String cause) {
        return json.createArrayNode().add(item(record, hash, cause));
    }

    private ResultActions post(EndpointFixture ep, JsonNode body) throws Exception {
        return send(ep, json.writeValueAsBytes(body));
    }

    private ObjectNode liveItem(String key, String direction, int bytes) {
        return json.createObjectNode().put("transferId", key).put("direction", direction)
                .put("bytesDone", bytes).put("bytesTotal", 100).put("deviceHash", "UNKNOWN")
                .put("fileName", "fixture.txt").put("startedAt", "2026-12-07T00:00:01Z")
                .put("updatedAt", "2026-12-07T00:00:02Z");
    }

    private ResultActions postLive(EndpointFixture ep, long generation, ObjectNode... items) throws Exception {
        var body = json.createObjectNode().put("generation", generation);
        var list = body.putArray("items");
        for (var item : items) list.add(item);
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/agent/file-activity/live")
                .header("X-USBShield-Protocol", "2").header("X-Endpoint-Id", ep.id)
                .header("X-Agent-Token", ep.token).contentType("application/json").content(body.toString()));
    }

    private ResultActions send(EndpointFixture ep, byte[] body) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/agent/file-activity")
                .header("X-USBShield-Protocol", "2").header("X-Endpoint-Id", ep.id)
                .header("X-Agent-Token", ep.token).contentType("application/json").content(body));
    }

    private java.util.Map<String, Object> row(EndpointFixture ep, UUID key) {
        return db.queryForMap("select * from usb_file_activity where endpoint_id=? and record_key=?", ep.id, key);
    }

    private record EndpointFixture(String id, String token) {}
}
