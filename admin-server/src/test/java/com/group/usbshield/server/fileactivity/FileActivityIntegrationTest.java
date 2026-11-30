package com.group.usbshield.server.fileactivity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.group.usbshield.server.IsolatedPostgresDb;
import com.group.usbshield.server.TestPostgresSchemas;
import com.group.usbshield.server.WorkspaceTestData;
import com.group.usbshield.server.auth.AdminProvisioningService;
import com.group.usbshield.server.endpoint.EndpointRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.util.UUID;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@IsolatedPostgresDb
@SpringBootTest(properties = {"usbshield.file-activity.enabled=true", "usbshield.file-activity.max-rows=2"})
@AutoConfigureMockMvc
class FileActivityIntegrationTest {
    private static final String INGEST = "/api/agent/file-activity";
    private static final String READ = "/api/admin/file-activity";
    private static final String TOKEN = "a5".repeat(32);

    @DynamicPropertySource
    static void schema(DynamicPropertyRegistry registry) {
        TestPostgresSchemas.register(registry, FileActivityIntegrationTest.class);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired WorkspaceTestData workspace;
    @Autowired EndpointRepository endpoints;
    @Autowired AdminProvisioningService admins;
    @Autowired FileActivityRetention retention;
    private final Map<String, Long> sequences = new HashMap<>();

    @Test void onlyTheOwningWorkspaceCanReadTypedActivityAndRetryIsIdempotent() throws Exception {
        String endpoint = newEndpoint();
        var event = fixture();
        event.put("workspaceId", -1);
        String replay = event.path("eventId").asText();
        mvc.perform(post(INGEST).header("X-USBShield-Protocol", "2")
                        .contentType("application/json").content(json.writeValueAsBytes(event)))
                .andExpect(status().isUnauthorized());
        send(endpoint, event).andExpect(status().isNoContent());
        send(endpoint, event).andExpect(status().isNoContent());

        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].endpointId").value(endpoint))
                .andExpect(jsonPath("$.content[0].direction").value("NOT_APPLICABLE"))
                .andExpect(jsonPath("$.content[0].event.eventId").value(replay))
                .andExpect(jsonPath("$.content[0].event.workspaceId").doesNotExist());
        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", endpoint)
                        .param("direction", "NOT_APPLICABLE").param("uid", "1000")
                        .param("usbHash", "SyntheticStorageHash").param("result", "SUCCEEDED")
                        .param("from", Instant.now().minusSeconds(60).toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1));
        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", endpoint).param("uid", "1001"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());
        mvc.perform(get(READ).with(workspace.adminRequest()).param("q", "/synthetic.txt").param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1));
        mvc.perform(get(READ).with(workspace.adminRequest()).param("q", "USB: /synthetic.txt → Chưa ghi nhận")
                        .param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1));
        mvc.perform(get(READ).with(workspace.adminRequest()).param("q", "Mở để đọc").param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1));
        var other = "file-activity-reader";
        admins.create(other, WorkspaceTestData.PASSWORD);
        mvc.perform(get(READ).session(login(other)).param("endpointId", endpoint).param("q", "/synthetic.txt"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());

        event.put("uid", 2001);
        send(endpoint, event).andExpect(status().isConflict());
        assertThat(db.queryForObject("SELECT count(*) FROM file_activity_events WHERE endpoint_id=?", Long.class, endpoint))
                .isEqualTo(1);
    }

    @Test void rejectsEscapingPathsAndCopySuccessWithOnlyInferredEvidence() throws Exception {
        String endpoint = newEndpoint();
        for (String path : new String[]{"../private.txt", "/private.txt", "C:/private.txt", "a\\..\\private.txt",
                "nested//private.txt", "root/./private.txt", "line\nbreak", "C:/private\u2028file", "D:other\u2029file"}) {
            var invalid = fixture();
            path(invalid, "source", "USB", path);
            send(endpoint, invalid).andExpect(status().isBadRequest());
        }
        var hostOnly = fixture();
        path(hostOnly, "source", "HOST", "synthetic.txt");
        send(endpoint, hostOnly).andExpect(status().isBadRequest());

        var copy = fixture().put("operation", "COPY").put("evidence", "INFERRED");
        path(copy, "destination", "HOST", "pilot/out.txt");
        copy.put("correlationId", UUID.randomUUID().toString());
        copy.putObject("process").put("pid", 78).put("startTicks", 2900);
        send(endpoint, copy).andExpect(status().isBadRequest());
        copy.put("result", "UNKNOWN");
        send(endpoint, copy).andExpect(status().isNoContent());
        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].direction").value("USB_TO_HOST"))
                .andExpect(jsonPath("$.content[0].event.result").value("UNKNOWN"));
    }

    @Test void fileSearchMatchesTheVietnameseRenameLabelUnderTheDatabaseLocale() throws Exception {
        String endpoint = newEndpoint();
        var event = fixture().put("operation", "RENAME");
        path(event, "destination", "USB", "Đề xuất_100%.txt");
        send(endpoint, event).andExpect(status().isNoContent());
        mvc.perform(get(READ).with(workspace.adminRequest()).param("q", "Đổi tên").param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1));
        mvc.perform(get(READ).with(workspace.adminRequest())
                        .param("q", "USB: /synthetic.txt → USB: /Đề xuất_100%.txt").param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content.length()").value(1));
        mvc.perform(get(READ).with(workspace.adminRequest()).param("q", "%_").param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());
    }

    @Test void rejectsPairedOpenAndKeepsUncorrelatedTransferDirectionUnknown() throws Exception {
        String endpoint = newEndpoint();
        var event = fixture();
        path(event, "destination", "HOST", "pilot/out.txt");
        send(endpoint, event).andExpect(status().isBadRequest());

        event.put("operation", "MOVE").put("result", "UNKNOWN").put("evidence", "INFERRED");
        send(endpoint, event).andExpect(status().isBadRequest());
        event.put("evidence", "UNKNOWN");
        send(endpoint, event).andExpect(status().isNoContent());
        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].direction").value("UNKNOWN"));

        var rename = fixture().put("operation", "RENAME");
        path(rename, "destination", "HOST", "pilot/moved.txt");
        send(endpoint, rename).andExpect(status().isBadRequest());
        rename.put("result", "FAILED");
        send(endpoint, rename).andExpect(status().isNoContent());
        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].direction").value("NOT_APPLICABLE"))
                .andExpect(jsonPath("$.content[0].event.result").value("FAILED"));
    }

    @Test void appliesWorkspaceCapAndHidesThenPrunesExpiredRows() throws Exception {
        String a = newEndpoint();
        String b = newEndpoint();
        send(a, fixture()).andExpect(status().isNoContent());
        // Make the first receipt look newer, as it would after a Central clock correction.
        db.update("UPDATE file_activity_events SET received_at=now()+interval '1 day' WHERE endpoint_id=?", a);
        send(b, fixture()).andExpect(status().isNoContent());
        send(b, fixture()).andExpect(status().isNoContent());

        assertThat(db.queryForObject("SELECT count(*) FROM file_activity_events WHERE endpoint_id=?", Long.class, a))
                .isZero();
        assertThat(db.queryForObject("SELECT entry_count FROM file_activity_usage WHERE workspace_id=?",
                Integer.class, workspace.workspaceId())).isEqualTo(2);
        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", b).param("size", "1"))
                .andExpect(jsonPath("$.content.length()").value(1)).andExpect(jsonPath("$.hasMore").value(true));

        db.update("UPDATE file_activity_events SET received_at=now()-interval '8 days' WHERE endpoint_id=?", b);
        mvc.perform(get(READ).with(workspace.adminRequest()).param("endpointId", b))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content").isEmpty());
        retention.prune();
        assertThat(db.queryForObject("SELECT entry_count FROM file_activity_usage WHERE workspace_id=?",
                Integer.class, workspace.workspaceId())).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM file_activity_events WHERE endpoint_id=?", Long.class, b))
                .isZero();
    }

    private String newEndpoint() {
        String id = "EP-F1-" + UUID.randomUUID();
        endpoints.save(workspace.endpoint().endpointId(id).hostname("synthetic-host")
                .credentialGeneration(1).agentTokenHash(WorkspaceTestData.digest(TOKEN)).build());
        return id;
    }

    private ResultActions send(String endpoint, ObjectNode event) throws Exception {
        return mvc.perform(post(INGEST).header("X-USBShield-Protocol", "2")
                .header("X-Endpoint-Id", endpoint).header("X-Agent-Token", TOKEN)
                .header("X-File-Activity-Sequence", sequences.computeIfAbsent(event.path("eventId").asText(),
                        ignored -> sequences.size() + 1L))
                .contentType("application/json").content(json.writeValueAsBytes(event)));
    }

    @Test void acknowledgesLostResponseEvenAfterTheActivityWasEvicted() throws Exception {
        String pending = newEndpoint();
        String busy = newEndpoint();
        var original = fixture();
        send(pending, original).andExpect(status().isNoContent());
        send(busy, fixture()).andExpect(status().isNoContent());
        send(busy, fixture()).andExpect(status().isNoContent());

        send(pending, original).andExpect(status().isNoContent());
        assertThat(db.queryForObject("SELECT count(*) FROM file_activity_events WHERE endpoint_id=?", Long.class, pending))
                .isZero();
        send(pending, original.deepCopy().put("uid", 2000)).andExpect(status().isConflict());
    }

    @Test void inventoryRequiresScopedPathsAndHidesStaleOrForeignSnapshots() throws Exception {
        String endpoint = newEndpoint();
        String request = "/api/agent/file-monitor-state";
        String read = "/api/admin/file-monitor-state";
        var sample = json.createObjectNode().put("sequence", 3).put("observedAt", Instant.now().toString())
                .put("status", "DEGRADED").put("gaps", 2).put("lastGapAt", Instant.now().minusSeconds(1).toString());
        var volume = sample.putArray("volumes").addObject().put("usbHash", "SyntheticStorageHash")
                .put("volumeId", "8:4").put("mountGeneration", UUID.randomUUID().toString()).put("partial", true);
        var item = volume.putArray("items").addObject().put("relativePath", "../outside")
                .put("kind", "FILE").put("size", 31).put("modifiedAt", Instant.now().toString());
        reportState(endpoint, request, sample).andExpect(status().isBadRequest());
        item.put("relativePath", "nested/tệp.txt");
        reportState(endpoint, request, sample).andExpect(status().isNoContent());
        reportState(endpoint, request, sample.deepCopy().put("sequence", 2).put("gaps", 0).putNull("lastGapAt"))
                .andExpect(status().isNoContent());
        mvc.perform(get(read).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DEGRADED"))
                .andExpect(jsonPath("$.gaps").value(2))
                .andExpect(jsonPath("$.sample.volumes[0].items[0].relativePath").value("nested/tệp.txt"));
        var other = "file-monitor-reader";
        admins.create(other, WorkspaceTestData.PASSWORD);
        mvc.perform(get(read).session(login(other)).param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.sample").doesNotExist());
        db.update("UPDATE file_monitor_states SET received_at=now()-interval '46 seconds' WHERE endpoint_id=?", endpoint);
        mvc.perform(get(read).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.sample").doesNotExist());
    }

    @Test void inventoryExpiresImmediatelyOnRevocationAndAcceptsOnlyTheReplacementGeneration() throws Exception {
        String endpoint = newEndpoint();
        String request = "/api/agent/file-monitor-state";
        String read = "/api/admin/file-monitor-state";
        var sample = json.createObjectNode().put("sequence", 50).put("observedAt", Instant.now().toString())
                .put("status", "IDLE").put("gaps", 0);
        sample.putArray("volumes");
        reportState(endpoint, request, sample).andExpect(status().isNoContent());
        db.update("UPDATE endpoints SET agent_token_hash=NULL, credential_generation=2 WHERE endpoint_id=?", endpoint);
        mvc.perform(get(read).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.sample").doesNotExist());
        reportState(endpoint, request, sample).andExpect(status().isUnauthorized());

        String replacement = "b3".repeat(32);
        db.update("UPDATE endpoints SET agent_token_hash=?, credential_generation=3 WHERE endpoint_id=?",
                WorkspaceTestData.digest(replacement), endpoint);
        mvc.perform(get(read).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sample").doesNotExist());
        reportState(endpoint, request, sample.put("sequence", 1).put("status", "BLOCKED_QUEUE_SCOPE"), replacement)
                .andExpect(status().isNoContent());
        mvc.perform(get(read).with(workspace.adminRequest()).param("endpointId", endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("BLOCKED_QUEUE_SCOPE"))
                .andExpect(jsonPath("$.sample.sequence").value(1));
    }

    private ResultActions reportState(String endpoint, String path, ObjectNode sample) throws Exception {
        return reportState(endpoint, path, sample, TOKEN);
    }

    private ResultActions reportState(String endpoint, String path, ObjectNode sample, String token) throws Exception {
        return mvc.perform(post(path).header("X-USBShield-Protocol", "2")
                .header("X-Endpoint-Id", endpoint).header("X-Agent-Token", token)
                .contentType("application/json").content(json.writeValueAsBytes(sample)));
    }

    private MockHttpSession login(String username) throws Exception {
        var csrf = mvc.perform(get("/api/auth/csrf")).andExpect(status().isOk()).andReturn();
        String token = json.readTree(csrf.getResponse().getContentAsByteArray()).path("token").asText();
        var login = json.createObjectNode().put("username", username).put("password", WorkspaceTestData.PASSWORD);
        return (MockHttpSession) mvc.perform(post("/api/auth/login").header("X-CSRF-TOKEN", token)
                        .session((MockHttpSession) csrf.getRequest().getSession(false))
                        .contentType("application/json").content(json.writeValueAsBytes(login)))
                .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
    }

    private ObjectNode fixture() {
        var event = json.createObjectNode().put("eventId", UUID.randomUUID().toString())
                .put("observedAt", Instant.now().toString()).put("usbHash", "SyntheticStorageHash")
                .put("volumeId", "synthetic-volume").put("mountGeneration", UUID.randomUUID().toString())
                .put("uid", 1000).put("operation", "OPEN_READ").put("result", "SUCCEEDED")
                .put("evidence", "OBSERVED");
        path(event, "source", "USB", "synthetic.txt");
        return event;
    }

    private static void path(ObjectNode event, String key, String side, String path) {
        event.putObject(key).put("side", side).put("relativePath", path);
    }
}
