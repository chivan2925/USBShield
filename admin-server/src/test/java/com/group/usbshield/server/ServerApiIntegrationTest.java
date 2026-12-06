package com.group.usbshield.server;

import com.fasterxml.jackson.databind.*;
import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.auth.AdminProvisioningService;
import com.group.usbshield.server.endpoint.*;
import com.group.usbshield.server.event.*;
import com.group.usbshield.server.device.*;
import com.group.usbshield.server.policy.EndpointPolicyService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.*;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@IsolatedPostgresDb
@SpringBootTest
@AutoConfigureMockMvc
class ServerApiIntegrationTest {
    @org.springframework.test.context.DynamicPropertySource
    static void isolatedPostgres(org.springframework.test.context.DynamicPropertyRegistry registry) {
        com.group.usbshield.server.TestPostgresSchemas.register(registry, ServerApiIntegrationTest.class);
    }

    @Autowired WorkspaceTestData workspace;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired EndpointRepository endpoints;
    @Autowired UsbDeviceRepository devices;
    @Autowired UsbEventRepository events;
    @Autowired AdminProvisioningService admins;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    MockHttpSession session;
    String csrf;
    record Agent(String id,String token){}
    @BeforeEach void setup() throws Exception {
        login(WorkspaceTestData.ADMIN);
    }

    private void login(String username) throws Exception {
        session=null;refreshCsrf();
        session=(MockHttpSession)mvc.perform(post("/api/auth/login").session(session).header("X-CSRF-TOKEN",csrf)
            .contentType("application/json").content(mapper.writeValueAsString(
                    Map.of("username", username, "password", WorkspaceTestData.PASSWORD))))
            .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        refreshCsrf();
    }
    void refreshCsrf() throws Exception {
        var request=get("/api/auth/csrf");if(session!=null)request.session(session);
        var result=mvc.perform(request).andExpect(status().isOk()).andReturn();
        session=(MockHttpSession)result.getRequest().getSession();csrf=mapper.readTree(result.getResponse().getContentAsString()).get("token").asText();
    }
    Agent enroll() throws Exception {
        var installationId = UUID.randomUUID();
        var slot = createSlot(installationId);
        var id = slot.get("endpointId").asText();
        var issued = response(mvc.perform(post("/api/admin/enrollment/{id}/ticket", id)
                .session(session).header("X-CSRF-TOKEN", csrf)).andExpect(status().isCreated()));
        var request = claimData(installationId, issued.get("enrollmentToken").asText());
        var body = response(mvc.perform(claim(request)).andExpect(status().isOk()));
        assertThat(body.get("endpointId").asText()).isEqualTo(id);
        return new Agent(id, body.get("agentToken").asText());
    }

    private JsonNode createSlot(UUID installationId) throws Exception {
        return response(mvc.perform(slot(installationId)).andExpect(status().isCreated()));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder slot(UUID installationId) throws Exception {
        return post("/api/admin/enrollment/slots").session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(mapper.writeValueAsString(
                        Map.of("installationId", installationId, "hostname", "LAB")));
    }

    private Map<String, Object> claimData(UUID installationId, String ticket) {
        return new HashMap<>(Map.of("machineId", UUID.randomUUID(), "hostname", "LAB",
                "installationId", installationId, "requestId", UUID.randomUUID(),
                "enrollmentToken", ticket, "agentToken", WorkspaceTestData.digest(UUID.randomUUID().toString())));
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder claim(Map<String, Object> body) throws Exception {
        return post("/api/agent/enroll").header("X-USBShield-Protocol", "2")
                .contentType("application/json").content(mapper.writeValueAsString(body));
    }

    private JsonNode response(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }
    org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder agentPost(String path,Agent agent,Object body)throws Exception{
        return post(path).header("X-USBShield-Protocol", "2").header("X-Endpoint-Id",agent.id()).header("X-Agent-Token",agent.token()).contentType("application/json").content(mapper.writeValueAsString(body));
    }
    org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder policy(Agent a){return get("/api/agent/policy").header("X-USBShield-Protocol", "2").header("X-Endpoint-Id",a.id()).header("X-Agent-Token",a.token());}
    JsonNode sample(Agent a)throws Exception {
        Path p=Path.of("../docs/agent-contract/sample-usb-event.json");if(!Files.exists(p))p=Path.of("docs/agent-contract/sample-usb-event.json");
        var node=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.readTree(Files.readString(p));node.put("endpointId",a.id());return node;
    }
    @Test void adminSessionAndCsrfLifecycle() throws Exception {
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/endpoints")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.username").value("test-admin"));
        mvc.perform(post("/api/admin/endpoints/missing/whitelist").session(session).contentType("application/json").content("{}" )).andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/login").session(session).header("X-CSRF-TOKEN",csrf).contentType("application/json").content("{\"username\":\"test-admin\",\"password\":\"wrong\"}" )).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/auth/logout").session(session).header("X-CSRF-TOKEN",csrf)).andExpect(status().isOk());
        assertThat(session.isInvalid()).isTrue();
        mvc.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
    }
    @Test void unpluggingPreservesTheLastDecisionWithoutReportingANewBlock() throws Exception {
        var agent = enroll();
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) sample(agent);
        payload.put("eventId", java.util.UUID.randomUUID().toString());
        payload.put("occurredAt", java.time.Instant.now().minusSeconds(10).toString());
        payload.put("eventType", "CONNECTED");
        payload.put("decision", "BLOCKED");
        mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk());

        payload.put("eventId", java.util.UUID.randomUUID().toString());
        payload.put("occurredAt", java.time.Instant.now().toString());
        payload.put("eventType", "DISCONNECTED");
        mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk());

        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id())
                .param("status", "disconnected"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].status").value("disconnected"))
                .andExpect(jsonPath("$.content[0].decision").value("BLOCKED"))
                .andExpect(jsonPath("$.content[0].blockedAt").doesNotExist())
                .andExpect(jsonPath("$.content[0].blockReason").doesNotExist());
    }

    @Test void verifiedAllowUpdatesDeviceStateWithoutAddingAVisibleUsbEvent() throws Exception {
        var agent = enroll();
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) sample(agent);
        var time = java.time.Instant.now().minusSeconds(10);
        payload.put("eventId", UUID.randomUUID().toString()).put("occurredAt", time.toString())
                .put("eventType", "CONNECTED").put("decision", "BLOCKED");
        mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk());
        payload.put("eventId", UUID.randomUUID().toString()).put("occurredAt", time.plusSeconds(1).toString())
                .put("eventType", "POLICY_APPLIED").put("decision", "ALLOWED");
        mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("blocked"));

        payload.put("eventId", UUID.randomUUID().toString()).put("occurredAt", time.plusSeconds(2).toString())
                .put("eventType", "POLICY_ALLOW_VERIFIED");
        mvc.perform(agentPost("/api/agent/events", agent, payload.deepCopy().put("decision", "BLOCKED")))
                .andExpect(status().isBadRequest());
        var verification = response(mvc.perform(agentPost("/api/agent/events", agent, payload))
                .andExpect(status().isOk())).path("eventId").asLong();
        mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("eventType", "POLICY_ALLOW_VERIFIED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/admin/events/{id}", verification).session(session)).andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("allowed"));

        var removal = payload.deepCopy().put("eventId", UUID.randomUUID().toString())
                .put("occurredAt", time.plusSeconds(3).toString()).put("eventType", "DISCONNECTED");
        mvc.perform(agentPost("/api/agent/events", agent, removal)).andExpect(status().isOk());
        // A verification performed before removal can reach Central afterwards.
        payload.put("eventId", UUID.randomUUID().toString());
        mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("disconnected"));
    }

    @Test void enrollmentRejectsInvalidAndDuplicateAndHashesCredential() throws Exception {
        mvc.perform(post("/api/agent/enroll").contentType("application/json").content("{}"))
                .andExpect(status().isUpgradeRequired());
        mvc.perform(claim(Map.of())).andExpect(status().isBadRequest());
        var invalid = claimData(UUID.randomUUID(), "wrong");
        mvc.perform(claim(invalid)).andExpect(status().isUnauthorized());
        invalid.put("enrollmentToken", "x".repeat(257));
        mvc.perform(claim(invalid)).andExpect(status().isBadRequest());
        invalid.put("enrollmentToken", "wrong");
        invalid.put("ipAddress", "1".repeat(51));
        mvc.perform(claim(invalid)).andExpect(status().isBadRequest());
        var a=enroll();var e=endpoints.findByEndpointId(a.id()).orElseThrow();
        assertThat(e.getAgentTokenHash()).isEqualTo(WorkspaceTestData.digest(a.token()));
        mvc.perform(slot(e.getInstallationId())).andExpect(status().isConflict());
    }
    @Test void agentRoutesRejectMissingInvalidAndCrossEndpointCredentials() throws Exception {
        var a=enroll();var b=enroll();
        for(String route:List.of("/api/agent/heartbeat","/api/agent/events","/api/agent/policy/ack", "/api/agent/policy/enforcement")) {
            mvc.perform(post(route).header("X-USBShield-Protocol", "2").contentType("application/json").content("{}" )).andExpect(status().isUnauthorized());
            mvc.perform(post(route).header("X-USBShield-Protocol", "2").header("X-Endpoint-Id",a.id()).header("X-Agent-Token","wrong").contentType("application/json").content("{}" )).andExpect(status().isUnauthorized());
        }
        mvc.perform(get("/api/agent/policy").header("X-USBShield-Protocol", "2")).andExpect(status().isUnauthorized());
        mvc.perform(policy(new Agent(b.id(), a.token()))).andExpect(status().isUnauthorized());
        mvc.perform(policy(a).param("endpointId",b.id())).andExpect(status().isForbidden());
        mvc.perform(agentPost("/api/agent/heartbeat",a,Map.of("endpointId",b.id()))).andExpect(status().isForbidden());
        mvc.perform(agentPost("/api/agent/events",a,sample(b))).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/endpoints").header("X-Endpoint-Id",a.id()).header("X-Agent-Token",a.token())).andExpect(status().isUnauthorized());
    }
    @Test void enforcementReceiptIsScopedDurableAndExpiresIndependentlyOfRuleAck() throws Exception {
        var agent = enroll();
        var other = enroll();
        var payload = sample(agent);
        var storage = (com.fasterxml.jackson.databind.node.ObjectNode) payload.get("device");
        storage.put("name", "Revoke fixture").put("hash", UUID.randomUUID().toString()).put("interface", "08:06:50");
        long eventId = response(mvc.perform(agentPost("/api/agent/events", agent, payload))
                .andExpect(status().isOk())).path("eventId").asLong();
        long device = response(mvc.perform(get("/api/admin/events/{id}", eventId).session(session))
                .andExpect(status().isOk())).path("usbDeviceId").asLong();
        String whitelistUrl = "/api/admin/endpoints/" + agent.id() + "/whitelist";
        long entry = response(mvc.perform(post(whitelistUrl).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(1, device)))
                .andExpect(status().isOk())).path("id").asLong();
        mvc.perform(delete(whitelistUrl + "/" + entry).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(2, null)))
                .andExpect(status().isNoContent());

        String resultUrl = "/api/admin/endpoints/" + agent.id() + "/policy-enforcement";
        String reportUrl = "/api/agent/policy/enforcement";
        var pull = response(mvc.perform(policy(agent).header("X-USBShield-Revoke", "1")
                        .header("X-USBShield-Enforcement", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revokeObservation.credentialGeneration").isNumber()));
        var obligation = UUID.fromString(pull.path("revokeObligations").get(0).path("id").asText());
        var report = mapper.createObjectNode().put("obligationId", obligation.toString())
                .put("observedPolicyVersion", pull.path("policyVersion").asLong())
                .put("observationWindowId", pull.path("revokeObservation").path("id").asText())
                .put("sequence", 1).put("outcome", "CONFIRMED").put("matched", 2).put("verified", 2);
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("eventType", "POLICY_REVOKE_APPLIED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        long revokeRevision = report.path("observedPolicyVersion").asLong();
        mvc.perform(agentPost("/api/agent/policy/ack", agent,
                Map.of("appliedPolicyVersion", revokeRevision, "linuxUsername", "usbdev"))).andExpect(status().isOk());
        mvc.perform(agentPost("/api/agent/policy/ack", agent,
                Map.of("appliedPolicyVersion", revokeRevision, "linuxUsername", "other-linux-user"))).andExpect(status().isOk());
        var ackEvent = response(mvc.perform(get("/api/admin/events").session(session)
                        .param("endpointId", agent.id()).param("eventType", "POLICY_REVOKE_APPLIED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].revokeRuleAcknowledged").value(true))
                .andExpect(jsonPath("$.content[0].linuxUsername").value("usbdev")))
                .path("content").get(0);
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("eventType", "POLICY_ALLOW_APPLIED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get(resultUrl).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("PENDING"));
        mvc.perform(agentPost(reportUrl, other, report)).andExpect(status().isNotFound());
        mvc.perform(agentPost(reportUrl, agent, report.deepCopy().put("verified", 1))).andExpect(status().isBadRequest());
        mvc.perform(agentPost(reportUrl, agent, report.deepCopy().put("outcome", 0))).andExpect(status().isBadRequest());
        var observedBlock = ((com.fasterxml.jackson.databind.node.ObjectNode) payload).deepCopy()
                .put("eventId", UUID.randomUUID().toString()).put("occurredAt", java.time.Instant.now().toString())
                .put("eventType", "POLICY_APPLIED").put("decision", "BLOCKED");
        long blockId = response(mvc.perform(agentPost("/api/agent/events", agent, observedBlock))
                .andExpect(status().isOk())).path("eventId").asLong();
        mvc.perform(get("/api/admin/events/{id}", blockId).session(session)).andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(2));
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("blocked"));
        var removal = ((com.fasterxml.jackson.databind.node.ObjectNode) payload).deepCopy()
                .put("eventId", UUID.randomUUID().toString()).put("occurredAt", java.time.Instant.now().toString())
                .put("eventType", "DISCONNECTED");
        mvc.perform(agentPost("/api/agent/events", agent, removal.deepCopy().put("eventType", "POLICY_REVOKE_APPLIED")))
                .andExpect(status().isBadRequest());
        mvc.perform(agentPost("/api/agent/events", agent, removal)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("eventType", "POLICY_REVOKE_APPLIED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(agentPost("/api/agent/heartbeat", agent, Map.of("endpointId", agent.id(), "currentUser", "other-linux-user")))
                .andExpect(status().isOk());
        report.put("linuxUsername", "reporting-user");
        mvc.perform(agentPost(reportUrl, agent, report)).andExpect(status().isNoContent());
        mvc.perform(agentPost(reportUrl, agent, report.deepCopy().put("linuxUsername", "other-linux-user")))
                .andExpect(status().isNoContent());
        var visibleRevoke = response(mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("eventType", "POLICY_REVOKE_APPLIED").param("outcome", "SUCCEEDED")
                        .param("q", "Áp dụng Revoke"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].eventType").value("POLICY_REVOKE_APPLIED"))
                .andExpect(jsonPath("$.content[0].decision").value("BLOCKED"))
                .andExpect(jsonPath("$.content[0].usbDeviceId").value(device))
                .andExpect(jsonPath("$.content[0].linuxUsername").value("usbdev"))
                .andExpect(jsonPath("$.content[0].revokeRequestedBy").value(WorkspaceTestData.ADMIN)))
                .path("content").get(0);
        assertThat(visibleRevoke.path("id")).isEqualTo(ackEvent.path("id"));
        mvc.perform(get("/api/admin/events/{id}", ackEvent.path("id").asLong()).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revokeRequestedBy").value(WorkspaceTestData.ADMIN))
                .andExpect(jsonPath("$.linuxUsername").value("usbdev"))
                .andExpect(jsonPath("$.revokeRuleAcknowledged").value(true));
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("outcome", "SUCCEEDED").param("q", "usbdev"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("outcome", "SUCCEEDED").param("q", "Admin · " + WorkspaceTestData.ADMIN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("outcome", "SUCCEEDED").param("q", "UNKNOWN"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("disconnected"));
        var before = response(mvc.perform(get(resultUrl).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("CONFIRMED")).andExpect(jsonPath("$[0].verified").value(2)));
        var revokeAudit = response(mvc.perform(get("/api/admin/audit").param("size", "100").session(session))
                .andExpect(status().isOk())).path("content");
        var savedAudit = java.util.stream.StreamSupport.stream(revokeAudit.spliterator(), false)
                .filter(audit -> agent.id().equals(audit.path("endpointId").asText())
                        && "POLICY_REVOKE".equals(audit.path("action").asText())).findFirst().orElseThrow();
        assertThat(savedAudit.path("policyVersion").asInt()).isEqualTo(3);
        assertThat(savedAudit.path("outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(savedAudit.path("currentAppliedRevision").asInt()).isEqualTo(3);
        assertThat(savedAudit.path("enforcementOutcome").asText()).isEqualTo("CONFIRMED");
        assertThat(savedAudit.path("enforcementVerified").asInt()).isEqualTo(2);
        assertThat(savedAudit.path("enforcementReceivedAt").isTextual()).isTrue();
        mvc.perform(agentPost(reportUrl, agent, report)).andExpect(status().isNoContent());
        assertThat(response(mvc.perform(get(resultUrl).session(session)).andExpect(status().isOk()))).isEqualTo(before);
        mvc.perform(agentPost(reportUrl, agent, report.deepCopy().put("matched", 3).put("verified", 3)))
                .andExpect(status().isConflict());

        var failure = report.deepCopy().put("sequence", 2).put("outcome", "FAILED").put("verified", 1)
                .put("failure", "INCOMPLETE_VERIFICATION");
        mvc.perform(agentPost(reportUrl, agent, failure)).andExpect(status().isNoContent());
        mvc.perform(agentPost(reportUrl, agent, report)).andExpect(status().isConflict());
        mvc.perform(get(resultUrl).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("FAILED"));
        jdbc.update("UPDATE policy_observation_windows SET expires_at = now() - interval '1 second' WHERE endpoint_id = ?",
                agent.id());
        jdbc.update("UPDATE policy_enforcement_receipts SET received_at = now() - interval '2 seconds', "
                        + "expires_at = now() - interval '1 second' WHERE obligation_id = ?",
                obligation);
        mvc.perform(agentPost(reportUrl, agent, failure)).andExpect(status().isNoContent());
        mvc.perform(agentPost(reportUrl, agent, failure.deepCopy().put("sequence", 3))).andExpect(status().isGone());
        mvc.perform(get(resultUrl).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("PENDING"));

        var fresh = response(mvc.perform(policy(agent).header("X-USBShield-Revoke", "1")
                .header("X-USBShield-Enforcement", "1")).andExpect(status().isOk()));
        var newResult = report.deepCopy().put("sequence", 3)
                .put("observationWindowId", fresh.path("revokeObservation").path("id").asText());
        mvc.perform(agentPost(reportUrl, agent, newResult)).andExpect(status().isNoContent());

        String enrollment = "/api/admin/enrollment/" + agent.id();
        var enrolledEndpoint = endpoints.findByEndpointId(agent.id()).orElseThrow();
        mvc.perform(delete(enrollment + "/credential").session(session).header("X-CSRF-TOKEN", csrf))
                .andExpect(status().isNoContent());
        mvc.perform(agentPost(reportUrl, agent, newResult)).andExpect(status().isUnauthorized());
        var ticket = response(mvc.perform(post(enrollment + "/ticket").session(session).header("X-CSRF-TOKEN", csrf))
                .andExpect(status().isCreated())).path("enrollmentToken").asText();
        var replacementClaim = claimData(enrolledEndpoint.getInstallationId(), ticket);
        replacementClaim.put("machineId", enrolledEndpoint.getMachineId());
        var replacement = response(mvc.perform(claim(replacementClaim)).andExpect(status().isOk()));
        var newAgent = new Agent(agent.id(), replacement.path("agentToken").asText());
        mvc.perform(agentPost(reportUrl, newAgent, newResult)).andExpect(status().isGone());
        mvc.perform(get(resultUrl).session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].status").value("PENDING"));
        var historicalAudit = response(mvc.perform(get("/api/admin/audit").param("size", "100").session(session))
                .andExpect(status().isOk())).path("content");
        var historicalRevoke = java.util.stream.StreamSupport.stream(historicalAudit.spliterator(), false)
                .filter(audit -> agent.id().equals(audit.path("endpointId").asText())
                        && "POLICY_REVOKE".equals(audit.path("action").asText())).findFirst().orElseThrow();
        assertThat(historicalRevoke.path("enforcementOutcome").asText()).isEqualTo("CONFIRMED");
        assertThat(historicalRevoke.path("currentAppliedRevision").asInt()).isZero();
        var newGeneration = response(mvc.perform(policy(newAgent).header("X-USBShield-Revoke", "1")
                .header("X-USBShield-Enforcement", "1")).andExpect(status().isOk())).path("revokeObservation");
        assertThat(newGeneration.path("credentialGeneration").asLong())
                .isGreaterThan(pull.path("revokeObservation").path("credentialGeneration").asLong());
        var newCredentialResult = newResult.deepCopy().put("sequence", 1)
                .put("observationWindowId", newGeneration.path("id").asText());
        mvc.perform(agentPost(reportUrl, newAgent, newCredentialResult)).andExpect(status().isNoContent());
        mvc.perform(post(whitelistUrl).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(newResult.path("observedPolicyVersion").asLong(), device)))
                .andExpect(status().isOk());
        mvc.perform(agentPost(reportUrl, newAgent, newCredentialResult)).andExpect(status().isNoContent());
        mvc.perform(agentPost(reportUrl, newAgent, newCredentialResult.deepCopy().put("sequence", 2)))
                .andExpect(status().isConflict());
        mvc.perform(get(resultUrl).session(session)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("eventType", "POLICY_REVOKE_APPLIED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));

        // Historical results still carry their own username after re-enrollment.
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("eventType", "POLICY_REVOKE_APPLIED").param("q", "usbdev"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].linuxUsername").value("usbdev"));
    }

    @Test void workspaceOwnsCatalogMetadataPolicyAndAdminReadSurfaces() throws Exception {
        admins.create("scope-admin-a", WorkspaceTestData.PASSWORD);
        admins.create("scope-admin-b", WorkspaceTestData.PASSWORD);
        String url = "/api/admin/endpoints/{id}/whitelist";
        login("scope-admin-a");
        var a = enroll();
        var eventA = ingestWorkspaceEvent(a, "Storage A", "scope-host-a");
        long deviceA = eventA.path("usbDeviceId").asLong();
        long eventIdA = eventA.path("id").asLong();
        assertThat(deviceA).isPositive();
        var entry = response(mvc.perform(post(url, a.id()).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(1, deviceA)))
                .andExpect(status().isOk()));
        long entryId = entry.path("id").asLong();
        var workspaceASession = session;
        var workspaceACsrf = csrf;
        mvc.perform(get("/api/admin/whitelist/page").session(workspaceASession).param("q", "LAB"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].endpointId").value(a.id()))
                .andExpect(jsonPath("$.content[0].endpointName").value("LAB"));

        login("scope-admin-b");
        var b = enroll();
        var eventB = ingestWorkspaceEvent(b, "Storage B", "scope-host-b");
        long deviceB = eventB.path("usbDeviceId").asLong();
        assertThat(deviceB).isPositive().isNotEqualTo(deviceA);
        mvc.perform(get("/api/admin/endpoints/page").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].endpointId").value(b.id()));
        mvc.perform(get("/api/admin/endpoints/{id}", a.id()).session(session)).andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/endpoints/{id}/policy-enforcement", a.id()).session(session))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/events/{id}", eventIdA).session(session)).andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/events").session(session).param("deviceId", Long.toString(deviceA)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/admin/events").session(session).param("endpoint", "scope-host-a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/admin/events").session(session).param("q", "Storage A"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/admin/device-states").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].name").value("Storage B"));
        mvc.perform(get("/api/admin/dashboard/summary").session(session)
                        .param("from", "2026-09-28T00:00:00Z").param("to", "2026-09-29T00:00:00Z"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalDevices").value(1))
                .andExpect(jsonPath("$.recentEvents").value(1));
        mvc.perform(get("/api/admin/whitelist/page").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get(url, a.id()).session(session)).andExpect(status().isNotFound());
        mvc.perform(post(url, b.id()).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(1, deviceA)))
                .andExpect(status().isNotFound());
        mvc.perform(delete(url + "/{entryId}", b.id(), entryId).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(1, null)))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/admin/enrollment/{id}/ticket", a.id()).session(session).header("X-CSRF-TOKEN", csrf))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/admin/audit").session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(6))
                .andExpect(jsonPath("$.content[?(@.outcome == 'FAILED')]").value(org.hamcrest.Matchers.hasSize(3)))
                .andExpect(jsonPath("$.content[?(@.outcome == 'FAILED' && @.targetId != '—')]").isEmpty())
                .andExpect(jsonPath("$.content[0].actorUsername").value("scope-admin-b"))
                .andExpect(jsonPath("$.content[0].actorAdminId").doesNotExist())
                .andExpect(jsonPath("$.content[?(@.targetId == '%s')]", a.id()).isEmpty());
        mvc.perform(policy(new Agent(a.id(), b.token()))).andExpect(status().isUnauthorized());
        mvc.perform(policy(b)).andExpect(status().isOk()).andExpect(jsonPath("$.whitelistedDevices").isEmpty());
        mvc.perform(get("/api/admin/events/{id}", eventIdA).session(workspaceASession))
                .andExpect(status().isOk()).andExpect(jsonPath("$.device.name").value("Storage A"));
        mvc.perform(policy(a)).andExpect(status().isOk()).andExpect(jsonPath("$.whitelistedDevices.length()").value(1));
        mvc.perform(delete(url + "/{entryId}", a.id(), entryId).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(2, null)))
                .andExpect(status().isNotFound());
        mvc.perform(delete(url + "/{entryId}", a.id(), entryId).session(workspaceASession)
                .header("X-CSRF-TOKEN", workspaceACsrf).contentType("application/json")
                .content(policyCommand(2, null))).andExpect(status().isNoContent());
        mvc.perform(policy(a).header("X-USBShield-Revoke", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revokeObligations.length()").value(1));
        mvc.perform(policy(b).header("X-USBShield-Revoke", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.revokeObligations").isEmpty());
    }

    @Test void auditReadsCurrentNamesFromTheOwningWorkspace() throws Exception {
        admins.create("audit-names-a", WorkspaceTestData.PASSWORD);
        admins.create("audit-names-b", WorkspaceTestData.PASSWORD);

        login("audit-names-a");
        var agentA = enroll();
        String hashA = createAuditPolicyRows(agentA, "Audit Storage A", "audit-host-a");
        var sessionA = session;

        login("audit-names-b");
        var agentB = enroll();
        String hashB = createAuditPolicyRows(agentB, "Audit Storage B", "audit-host-b");
        assertThat(hashB).isNotBlank().isEqualTo(hashA);
        mvc.perform(post("/api/admin/enrollment/{id}/ticket", agentA.id())
                .session(session).header("X-CSRF-TOKEN", csrf)).andExpect(status().isNotFound());

        assertAuditNames(sessionA, agentA.id(), "audit-host-a", hashA, "Audit Storage A", 0);
        assertAuditNames(session, agentB.id(), "audit-host-b", hashB, "Audit Storage B", 1);
    }

    private String createAuditPolicyRows(Agent agent, String deviceName, String hostname) throws Exception {
        var event = ingestWorkspaceEvent(agent, deviceName, hostname);
        long device = event.path("usbDeviceId").asLong();
        String url = "/api/admin/endpoints/{id}/whitelist";
        long entry = response(mvc.perform(post(url, agent.id()).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(1, device)))
                .andExpect(status().isOk())).path("id").asLong();
        mvc.perform(delete(url + "/{entryId}", agent.id(), entry).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(2, null))).andExpect(status().isNoContent());
        // Rename after the policy, slot and ticket audit entries have been recorded.
        mvc.perform(agentPost("/api/agent/heartbeat", agent, Map.of("endpointId", agent.id(), "hostname", hostname)))
                .andExpect(status().isOk());
        mvc.perform(delete("/api/admin/enrollment/{id}/credential", agent.id())
                .session(session).header("X-CSRF-TOKEN", csrf)).andExpect(status().isNoContent());
        return event.path("device").path("hash").asText();
    }

    private void assertAuditNames(MockHttpSession adminSession, String endpointId, String endpointName,
                                  String hash, String deviceName, int expectedFailures) throws Exception {
        var page = response(mvc.perform(get("/api/admin/audit").session(adminSession)).andExpect(status().isOk()));
        var rows = new HashMap<String, JsonNode>();
        int failures = 0;
        for (var row : page.path("content")) {
            if ("FAILED".equals(row.path("outcome").asText())) {
                failures++;
                assertThat(row.path("targetId").asText()).isEqualTo("—");
                assertThat(row.path("endpointName").isNull()).isTrue();
                assertThat(row.path("deviceName").isNull()).isTrue();
            } else if (row.path("endpointId").asText().equals(endpointId)
                    || row.path("targetId").asText().equals(endpointId)) {
                assertThat(rows.put(row.path("action").asText(), row)).isNull();
                assertThat(row.path("endpointName").asText()).isEqualTo(endpointName);
            }
        }
        assertThat(failures).isEqualTo(expectedFailures);
        assertThat(rows).containsOnlyKeys("POLICY_ALLOW", "POLICY_REVOKE", "ENDPOINT_SLOT_CREATED",
                "ENROLLMENT_TICKET_ISSUED", "ENDPOINT_CREDENTIAL_REVOKED");
        for (var row : rows.values()) {
            if (row.path("action").asText().startsWith("POLICY_")) {
                assertThat(row.path("endpointId").asText()).isEqualTo(endpointId);
                assertThat(row.path("deviceHash").asText()).isEqualTo(hash);
                assertThat(row.path("deviceName").asText()).isEqualTo(deviceName);
            } else {
                assertThat(row.path("targetId").asText()).isEqualTo(endpointId);
                assertThat(row.path("endpointId").isNull()).isTrue();
                assertThat(row.path("currentAppliedRevision").isNull()).isTrue();
                assertThat(row.path("deviceName").isNull()).isTrue();
            }
        }
        assertThat(page.path("totalElements").asInt()).isEqualTo(6 + expectedFailures);
        assertThat(page.path("content").size()).isEqualTo(6 + expectedFailures);
    }

    @Test void policyReasonsAreAuditedWithTheActorAtTheTimeAndRollbackWithTheChange() throws Exception {
        String original = "policy-history-admin";
        String renamed = "policy-history-renamed";
        admins.create(original, WorkspaceTestData.PASSWORD);
        login(original);
        var agent = enroll();
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) sample(agent);
        String hash = UUID.randomUUID().toString();
        ((com.fasterxml.jackson.databind.node.ObjectNode) payload.get("device")).put("hash", hash);
        payload.put("decision", "BLOCKED");
        long eventId = response(mvc.perform(agentPost("/api/agent/events", agent, payload))
                .andExpect(status().isOk())).path("eventId").asLong();
        long device = response(mvc.perform(get("/api/admin/events/{id}", eventId).session(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.decisionReason").value("USB_POLICY_BLOCKED")))
                .path("usbDeviceId").asLong();
        String whitelistUrl = "/api/admin/endpoints/" + agent.id() + "/whitelist";
        var allow = policyFields(1, device).put("reason", "\u00A0 Sao lưu định kỳ \u202F");
        mvc.perform(post(whitelistUrl).session(session).header("X-CSRF-TOKEN", csrf).contentType("application/json")
                .content(mapper.writeValueAsBytes(allow.deepCopy().put("reason", " \u00A0\u202F "))))
                .andExpect(status().isBadRequest());
        long entry = response(mvc.perform(post(whitelistUrl).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(mapper.writeValueAsBytes(allow)))
                .andExpect(status().isOk())).path("id").asLong();
        mvc.perform(post(whitelistUrl).session(session).header("X-CSRF-TOKEN", csrf).contentType("application/json")
                .content(mapper.writeValueAsBytes(allow.deepCopy().put("reason", "Retry must not replace reason"))))
                .andExpect(status().isConflict());
        mvc.perform(post(whitelistUrl).session(session).header("X-CSRF-TOKEN", csrf).contentType("application/json")
                .content(mapper.writeValueAsBytes(allow))).andExpect(status().isOk());

        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id())
                .param("deviceId", Long.toString(device)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].decision").value("BLOCKED"))
                .andExpect(jsonPath("$.content[0].whitelisted").value(true));
        String occurredAt = payload.get("occurredAt").asText();
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id())
                .param("from", occurredAt).param("before", java.time.Instant.parse(occurredAt).plusSeconds(1).toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()).param("before", occurredAt))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get("/api/admin/device-states").session(session).param("deviceId", Long.toString(device)))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/whitelist/page").session(session).param("endpointId", agent.id()).param("hash", hash))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].fingerprintValue").value(hash));
        mvc.perform(get("/api/admin/whitelist/page").session(session).param("endpointId", agent.id())
                .param("hash", hash.substring(1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));

        // An audit FK failure must roll back the already-written obligation and rule change.
        long scopedWorkspace = endpoints.findByEndpointId(agent.id()).orElseThrow().getWorkspaceId();
        var invalidActor = new AdminIdentity(-1, scopedWorkspace, "fixture-invalid-actor");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> policyService.revoke(invalidActor, agent.id(), entry,
                new EndpointPolicyService.RevokeRequest("Synthetic rollback", 2L, UUID.randomUUID())))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        mvc.perform(policy(agent).header("X-USBShield-Revoke", "1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.policyVersion").value(2)).andExpect(jsonPath("$.whitelistedDevices[0].deviceHash").value(hash))
                .andExpect(jsonPath("$.revokeObligations").isEmpty());

        byte[] revoke = mapper.writeValueAsBytes(policyFields(2, null).put("reason", "Kết thúc đợt sao lưu"));
        mvc.perform(delete(whitelistUrl + "/" + entry).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(revoke)).andExpect(status().isNoContent());
        mvc.perform(delete(whitelistUrl + "/" + entry).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(revoke))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/admin/account/credentials").session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(mapper.writeValueAsBytes(Map.of("currentPassword",
                        WorkspaceTestData.PASSWORD, "newUsername", renamed)))).andExpect(status().isNoContent());
        login(renamed);

        var rows = response(mvc.perform(get("/api/admin/audit").session(session)).andExpect(status().isOk()));
        assertThat(java.util.stream.StreamSupport.stream(rows.path("content").spliterator(), false)
                .filter(row -> "FAILED".equals(row.path("outcome").asText()) && "POLICY_ALLOW".equals(row.path("action").asText()))
                .peek(row -> {
                    assertThat(row.path("endpointId").isNull()).isTrue();
                    assertThat(row.path("deviceHash").isNull()).isTrue();
                    assertThat(row.path("reason").isNull()).isTrue();
                }).count()).isEqualTo(2);
        var byAction = new HashMap<String, JsonNode>();
        for (var record : rows.path("content")) {
            if (agent.id().equals(record.path("endpointId").asText())) {
                assertThat(byAction.put(record.path("action").asText(), record)).isNull();
                assertThat(record.path("actorUsername").asText()).isEqualTo(original);
                assertThat(record.path("deviceHash").asText()).isEqualTo(hash);
                assertThat(record.path("targetId").asText()).isEqualTo(Long.toString(entry));
            }
        }
        assertThat(byAction).containsOnlyKeys("POLICY_ALLOW", "POLICY_REVOKE");
        assertThat(byAction.get("POLICY_ALLOW").path("policyVersion").asLong()).isEqualTo(2);
        assertThat(byAction.get("POLICY_ALLOW").path("reason").asText()).isEqualTo("Sao lưu định kỳ");
        assertThat(byAction.get("POLICY_REVOKE").path("policyVersion").asLong()).isEqualTo(3);
        assertThat(byAction.get("POLICY_REVOKE").path("reason").asText()).isEqualTo("Kết thúc đợt sao lưu");
        login(WorkspaceTestData.ADMIN);
        var otherWorkspaceRows = response(mvc.perform(get("/api/admin/audit").session(session)).andExpect(status().isOk()));
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id())
                .param("deviceId", Long.toString(device)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        for (var record : otherWorkspaceRows.path("content")) {
            assertThat(record.path("endpointId").asText()).isNotEqualTo(agent.id());
        }
    }

    @Test void policyAuditReflectsMutationOrderEvenWhenATransactionStartsEarlier() throws Exception {
        var admin = workspace.admin();
        var agent = enroll();
        long device = ingestWorkspaceEvent(agent, "Audit order fixture", "audit-order-host")
                .path("usbDeviceId").asLong();
        var newTransaction = new TransactionTemplate(transactions);
        newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        new TransactionTemplate(transactions).executeWithoutResult(earlier -> {
            // Let this transaction's start time precede both writes, then apply Allow in a separate transaction.
            jdbc.execute("SELECT pg_sleep(0.02)");
            var entry = newTransaction.execute(later -> policyService.allow(admin, agent.id(),
                    new EndpointPolicyService.AllowRequest(device, "Synthetic Allow", 1L, UUID.randomUUID())));
            policyService.revoke(admin, agent.id(), entry.id(), new EndpointPolicyService.RevokeRequest("Synthetic Revoke", 2L, UUID.randomUUID()));
        });
        var rows = response(mvc.perform(get("/api/admin/audit").session(session)).andExpect(status().isOk()));
        var versions = new ArrayList<Long>();
        for (var record : rows.path("content")) {
            if (agent.id().equals(record.path("endpointId").asText())) versions.add(record.path("policyVersion").asLong());
        }
        assertThat(versions).containsExactly(3L, 2L);
    }

    @Test void latestDeviceStateUsesIngestionOrderForEqualOccurredTime() throws Exception {
        var agent = enroll();
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) sample(agent);
        payload.put("decision", "BLOCKED");
        var first = response(mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk()));
        payload.put("decision", "ALLOWED");
        var second = response(mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk()));
        assertThat(first.path("eventId").asLong()).isBetween(1L, 1L << 52);
        assertThat(second.path("eventId").asLong()).isBetween(1L, 1L << 52)
                .isNotEqualTo(first.path("eventId").asLong());
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("allowed"));
    }

    private JsonNode ingestWorkspaceEvent(Agent agent, String name, String hostname) throws Exception {
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) sample(agent);
        ((com.fasterxml.jackson.databind.node.ObjectNode) payload.get("device")).put("name", name);
        payload.put("hostname", hostname);
        var receipt = response(mvc.perform(agentPost("/api/agent/events", agent, payload)).andExpect(status().isOk()));
        return response(mvc.perform(get("/api/admin/events/{id}", receipt.path("eventId").asLong())
                .session(session)).andExpect(status().isOk()));
    }
    @Test void perEndpointAllowRevokeVersionAckAndCanonicalPolicy() throws Exception {
        var a=enroll();var b=enroll();
        var device=devices.save(UsbDevice.builder().workspaceId(workspace.workspaceId()).vendorId("0951").productId("1666").deviceHash(UUID.randomUUID().toString()).deviceName("Storage").build());
        // Real endpoint A must have observed the device before it can whitelist it.
        events.save(UsbEvent.builder().workspaceId(workspace.workspaceId()).endpointId(a.id()).usbDeviceId(device.getId())
            .eventType("CONNECTED").decision("BLOCKED").occurredAt(java.time.Instant.now()).build());
        String url="/api/admin/endpoints/"+a.id()+"/whitelist";
        mvc.perform(policy(a)).andExpect(status().isOk()).andExpect(jsonPath("$.whitelistedDevices").isEmpty()).andExpect(jsonPath("$.allowedDevices").doesNotExist());
        mvc.perform(policy(a).header("X-USBShield-Revoke", "1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.revokeContract").value(1)).andExpect(jsonPath("$.revokeObligations").isEmpty());
        byte[] firstAllow = mapper.writeValueAsBytes(policyFields(1, device.getId()).put("endpointId", b.id()));
        var result=mvc.perform(post(url).session(session).header("X-CSRF-TOKEN",csrf).contentType("application/json").content(firstAllow)).andExpect(status().isOk()).andReturn();
        long entry=mapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
        mvc.perform(post(url).session(session).header("X-CSRF-TOKEN",csrf).contentType("application/json").content(firstAllow)).andExpect(status().isOk());
        assertThat(endpoints.findByEndpointId(a.id()).orElseThrow().getPolicyVersion()).isEqualTo(2L);
        assertThat(endpoints.findByEndpointId(b.id()).orElseThrow().getPolicyVersion()).isEqualTo(1L);
        mvc.perform(policy(a)).andExpect(jsonPath("$.whitelistedDevices[0].deviceHash").value(device.getDeviceHash())).andExpect(jsonPath("$.policyVersion").value(2));
        mvc.perform(policy(b)).andExpect(jsonPath("$.whitelistedDevices").isEmpty());
        mvc.perform(agentPost("/api/agent/heartbeat",a,Map.of("endpointId",a.id(),"currentPolicyVersion",999))).andExpect(status().isOk()).andExpect(jsonPath("$.lastAppliedPolicyVersion").value(0));
        mvc.perform(agentPost("/api/agent/policy/ack",a,Map.of("appliedPolicyVersion",-1))).andExpect(status().isBadRequest());
        mvc.perform(agentPost("/api/agent/policy/ack",a,Map.of("appliedPolicyVersion",3))).andExpect(status().isConflict());
        mvc.perform(agentPost("/api/agent/policy/ack",a,Map.of("appliedPolicyVersion",2))).andExpect(status().isOk());
        mvc.perform(agentPost("/api/agent/policy/ack",a,Map.of("appliedPolicyVersion",2))).andExpect(status().isOk());
        mvc.perform(agentPost("/api/agent/policy/ack",a,Map.of("appliedPolicyVersion",1))).andExpect(status().isConflict());
        mvc.perform(delete("/api/admin/endpoints/"+b.id()+"/whitelist/"+entry).session(session).header("X-CSRF-TOKEN",csrf)
                .contentType("application/json").content(policyCommand(1, null))).andExpect(status().isNotFound());
        byte[] firstRevoke = policyCommand(2, null);
        for (int i = 0; i < 2; i++) {
            mvc.perform(delete(url + "/" + entry).session(session).header("X-CSRF-TOKEN", csrf)
                    .contentType("application/json").content(firstRevoke)).andExpect(status().isNoContent());
        }
        mvc.perform(policy(a)).andExpect(jsonPath("$.whitelistedDevices").isEmpty()).andExpect(jsonPath("$.policyVersion").value(3));
        mvc.perform(policy(a)).andExpect(jsonPath("$.revokeContract").doesNotExist())
                .andExpect(jsonPath("$.revokeObligations").doesNotExist());
        var revoked = response(mvc.perform(policy(a).header("X-USBShield-Revoke", "1"))
                .andExpect(jsonPath("$.revokeObligations.length()").value(1))
                .andExpect(jsonPath("$.revokeObligations[0].hash").value(device.getDeviceHash()))
                .andExpect(jsonPath("$.revokeObligations[0].revokeRevision").value(3)));
        var obligationId = UUID.fromString(revoked.path("revokeObligations").get(0).path("id").asText());
        mvc.perform(policy(b).header("X-USBShield-Revoke", "1"))
                .andExpect(jsonPath("$.revokeObligations").isEmpty());
        assertThat(endpoints.findByEndpointId(b.id()).orElseThrow().getPolicyVersion()).isEqualTo(1L);
        mvc.perform(agentPost("/api/agent/policy/ack",a,Map.of("appliedPolicyVersion",3))).andExpect(status().isOk());
        mvc.perform(policy(a).header("X-USBShield-Revoke", "1"))
                .andExpect(jsonPath("$.revokeObligations[0].id").value(obligationId.toString()));

        mvc.perform(post(url).session(session).header("X-CSRF-TOKEN", csrf).contentType("application/json")
                .content(policyCommand(3, device.getId()))).andExpect(status().isOk());
        mvc.perform(delete(url + "/" + entry).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(firstRevoke)).andExpect(status().isNoContent());
        mvc.perform(delete(url + "/" + entry).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(2, null))).andExpect(status().isConflict());
        mvc.perform(policy(a).header("X-USBShield-Revoke", "1"))
                .andExpect(jsonPath("$.policyVersion").value(4)).andExpect(jsonPath("$.revokeObligations").isEmpty());
        mvc.perform(delete(url + "/" + entry).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(4, null))).andExpect(status().isNoContent());
        var revokedAgain = response(mvc.perform(policy(a).header("X-USBShield-Revoke", "1"))
                .andExpect(jsonPath("$.revokeObligations.length()").value(1))
                .andExpect(jsonPath("$.revokeObligations[0].revokeRevision").value(5)));
        assertThat(UUID.fromString(revokedAgain.path("revokeObligations").get(0).path("id").asText()))
                .isNotEqualTo(obligationId);
    }
    @Test void retryingSameEventKeyReturnsStoredEventInsteadOfDuplicatingAudit() throws Exception {
        var a = enroll();
        var b = enroll();
        String key = UUID.randomUUID().toString();
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) sample(a);
        payload.put("eventId", key);
        long before = events.count();
        var first = mvc.perform(agentPost("/api/agent/events", a, payload))
                .andExpect(status().isOk()).andReturn();
        var second = mvc.perform(agentPost("/api/agent/events", a, payload))
                .andExpect(status().isOk()).andReturn();
        assertThat(mapper.readTree(first.getResponse().getContentAsString()).get("eventId").asLong())
                .isEqualTo(mapper.readTree(second.getResponse().getContentAsString()).get("eventId").asLong());
        assertThat(events.count()).isEqualTo(before + 1L);
        var tampered = payload.deepCopy();
        tampered.put("decision", "BLOCKED".equals(payload.get("decision").asText()) ? "ALLOWED" : "BLOCKED");
        mvc.perform(agentPost("/api/agent/events", a, tampered)).andExpect(status().isConflict());
        assertThat(events.count()).isEqualTo(before + 1L);
        var otherEndpoint = (com.fasterxml.jackson.databind.node.ObjectNode) sample(b);
        otherEndpoint.put("eventId", key);
        mvc.perform(agentPost("/api/agent/events", b, otherEndpoint)).andExpect(status().isOk());
        assertThat(events.count()).isEqualTo(before + 2L);
    }

    @Test void reusedEventIdRejectsChangesToEveryAuditRelevantField() throws Exception {
        var a = enroll();
        var original = (com.fasterxml.jackson.databind.node.ObjectNode) sample(a);
        original.put("eventId", UUID.randomUUID().toString());
        mvc.perform(agentPost("/api/agent/events", a, original)).andExpect(status().isOk());
        long before = events.count();
        for (String field : List.of("linuxUid", "sessionId", "sessionType", "seat", "hostname")) {
            var modified = original.deepCopy();
            if ("linuxUid".equals(field)) modified.put(field, 999L);
            else modified.put(field, "different-" + field);
            mvc.perform(agentPost("/api/agent/events", a, modified)).andExpect(status().isConflict());
        }
        for (String field : List.of("vendorId", "productId", "serial", "name", "hash", "interface")) {
            var modified = original.deepCopy();
            var device = (com.fasterxml.jackson.databind.node.ObjectNode) modified.get("device");
            if ("vendorId".equals(field) || "productId".equals(field)) device.put(field, "1234");
            else device.put(field, "other-" + field);
            mvc.perform(agentPost("/api/agent/events", a, modified)).andExpect(status().isConflict());
        }
        mvc.perform(agentPost("/api/agent/events", a, original)).andExpect(status().isOk());
        assertThat(events.count()).isEqualTo(before);
    }

    @Test void preDigestEventsStillRequireAllPersistedFieldsToMatch() throws Exception {
        var a = enroll();
        var original = (com.fasterxml.jackson.databind.node.ObjectNode) sample(a);
        original.put("eventId", UUID.randomUUID().toString());
        var created = mvc.perform(agentPost("/api/agent/events", a, original))
                .andExpect(status().isOk()).andReturn();
        long databaseId = mapper.readTree(created.getResponse().getContentAsString()).get("eventId").asLong();
        var stored = events.findById(databaseId).orElseThrow();
        stored.setPayloadDigest(null); // emulate the database before the new nullable column existed
        events.saveAndFlush(stored);
        mvc.perform(agentPost("/api/agent/events", a, original)).andExpect(status().isOk());
        var changed = original.deepCopy();
        changed.put("sessionId", "different-session");
        mvc.perform(agentPost("/api/agent/events", a, changed)).andExpect(status().isConflict());
    }

    @Test void concurrentDuplicateDeliveriesShareOneDatabaseEvent() throws Exception {
        var a = enroll();
        var original = (com.fasterxml.jackson.databind.node.ObjectNode) sample(a);
        original.put("eventId", UUID.randomUUID().toString());
        long before = events.count();
        var start = new java.util.concurrent.CountDownLatch(1);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var send = (java.util.concurrent.Callable<org.springframework.test.web.servlet.MvcResult>) () -> {
                start.await();
                return mvc.perform(agentPost("/api/agent/events", a, original))
                        .andExpect(status().isOk()).andReturn();
            };
            var one = workers.submit(send);
            var two = workers.submit(send);
            start.countDown();
            var first = mapper.readTree(one.get(15, java.util.concurrent.TimeUnit.SECONDS)
                    .getResponse().getContentAsString());
            var second = mapper.readTree(two.get(15, java.util.concurrent.TimeUnit.SECONDS)
                    .getResponse().getContentAsString());
            assertThat(first.get("eventId").asLong()).isEqualTo(second.get("eventId").asLong());
        }
        assertThat(events.count()).isEqualTo(before + 1);
    }

    @Test void allowAckCreatesOneSearchableEventWithoutChangingTheObservedUsbState() throws Exception {
        var a = enroll();
        var initial = (com.fasterxml.jackson.databind.node.ObjectNode) sample(a);
        initial.put("eventId", UUID.randomUUID().toString());
        initial.put("eventType", "CONNECTED");
        initial.put("decision", "BLOCKED");
        long initialId = response(mvc.perform(agentPost("/api/agent/events", a, initial)).andExpect(status().isOk()))
                .path("eventId").asLong();
        long usbId = response(mvc.perform(get("/api/admin/events/{id}", initialId).session(session))
                .andExpect(status().isOk())).path("usbDeviceId").asLong();
        mvc.perform(agentPost("/api/agent/heartbeat", a, Map.of("endpointId", a.id(), "currentUser", "other-linux-user")))
                .andExpect(status().isOk());
        mvc.perform(post("/api/admin/endpoints/{id}/whitelist", a.id()).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType("application/json").content(policyCommand(1, usbId))).andExpect(status().isOk());
        String eventsUrl = "/api/admin/events";
        String allowEvent = "POLICY_ALLOW_APPLIED";
        mvc.perform(get(eventsUrl).session(session).param("endpointId", a.id()).param("eventType", allowEvent))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(agentPost("/api/agent/policy/ack", a, Map.of("appliedPolicyVersion", 2, "linuxUsername", "usbdev")))
                .andExpect(status().isOk());
        mvc.perform(agentPost("/api/agent/policy/ack", a, Map.of("appliedPolicyVersion", 2, "linuxUsername", "other-linux-user")))
                .andExpect(status().isOk());
        mvc.perform(get(eventsUrl).session(session).param("endpointId", a.id()).param("eventType", allowEvent)
                        .param("q", "Áp dụng Allow").param("outcome", "SUCCEEDED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].usbDeviceId").value(usbId))
                .andExpect(jsonPath("$.content[0].linuxUsername").value("usbdev"));
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", a.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("blocked"));
        var applied = initial.deepCopy();
        applied.put("eventId", UUID.randomUUID().toString());
        applied.put("eventType", "POLICY_APPLIED");
        applied.put("decision", "ALLOWED");
        mvc.perform(agentPost("/api/agent/events", a, applied)).andExpect(status().isOk());
        mvc.perform(agentPost("/api/agent/events", a, applied.deepCopy().put("eventType", allowEvent)))
                .andExpect(status().isBadRequest());
        var history = events.findByWorkspaceIdAndEndpointIdOrderByOccurredAtDesc(workspace.workspaceId(), a.id());
        assertThat(history.stream().filter(e -> "CONNECTED".equals(e.getEventType())).count()).isEqualTo(1L);
        assertThat(history.stream().filter(e -> "POLICY_APPLIED".equals(e.getEventType())).count()).isEqualTo(1L);
        mvc.perform(get(eventsUrl).session(session).param("endpointId", a.id()).param("eventType", "POLICY_APPLIED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(0));
        mvc.perform(get(eventsUrl).session(session).param("endpointId", a.id())
                .param("q", "Áp dụng policy").param("outcome", "SUCCEEDED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test void allowedInsertionAndUnresolvedInsertionProjectTheirObservedDecisions() throws Exception {
        var agent = enroll();
        var connected = (com.fasterxml.jackson.databind.node.ObjectNode) sample(agent);
        connected.put("eventId", UUID.randomUUID().toString());
        connected.put("decision", "ALLOWED");
        mvc.perform(agentPost("/api/agent/events", agent, connected)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("allowed"));

        var detected = connected.deepCopy().put("eventId", UUID.randomUUID().toString()).put("decision", "DETECTED")
                .put("occurredAt", "2026-09-28T08:00:00Z");
        mvc.perform(agentPost("/api/agent/events", agent, detected)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/events").session(session).param("endpointId", agent.id())
                        .param("outcome", "DETECTED"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1));
        mvc.perform(get("/api/admin/device-states").session(session).param("endpointId", agent.id()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.content[0].status").value("detected"));
        mvc.perform(agentPost("/api/agent/events", agent, detected.deepCopy()
                        .put("eventId", UUID.randomUUID().toString()).put("eventType", "POLICY_APPLIED")))
                .andExpect(status().isBadRequest());
    }

    @Test void ingestedEventCanBeFilteredPagedAndQueriedWithoutCredentialsLeaking() throws Exception {
        var a=enroll();var payload=sample(a);
        var result=mvc.perform(agentPost("/api/agent/events",a,payload)).andExpect(status().isOk()).andReturn();
        long eventId=mapper.readTree(result.getResponse().getContentAsString()).get("eventId").asLong();
        var stored=events.findById(eventId).orElseThrow();assertThat(stored.getSessionId()).isEqualTo("21");assertThat(stored.getDecision()).isEqualTo("ALLOWED");
        mvc.perform(get("/api/admin/events").session(session).param("endpointId",a.id()).param("linuxUsername","usbdev").param("decision","ALLOWED").param("eventType","CONNECTED").param("deviceId",stored.getUsbDeviceId().toString()).param("from","2026-09-28T07:00:00Z").param("to","2026-09-28T08:00:00Z").param("size","1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.totalElements").value(1)).andExpect(jsonPath("$.content[0].sessionId").value("21")).andExpect(jsonPath("$.content[0].device.name").value("USB Optical Mouse"));
        mvc.perform(get("/api/admin/events").session(session).param("endpointId",a.id()).param("decision","BLOCKED")).andExpect(jsonPath("$.content").isEmpty());
        mvc.perform(get("/api/admin/events").session(session).param("size","101")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/admin/events/"+eventId).session(session)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/endpoints/"+a.id()).session(session)).andExpect(jsonPath("$.agentTokenHash").doesNotExist()).andExpect(jsonPath("$.hostname").isNotEmpty());
        var invalid=(com.fasterxml.jackson.databind.node.ObjectNode)payload;invalid.put("decision","MAYBE");
        mvc.perform(agentPost("/api/agent/events",a,invalid)).andExpect(status().isBadRequest());
    }

    @Autowired com.group.usbshield.server.policy.EndpointPolicyService policyService;

    @Test void concurrentWhitelistChangesDoNotLoseDesiredVersion() throws Exception {
        var a=enroll();
        var first=devices.save(UsbDevice.builder().workspaceId(workspace.workspaceId()).vendorId("0951").productId("1666").deviceHash(UUID.randomUUID().toString()).build());
        var second=devices.save(UsbDevice.builder().workspaceId(workspace.workspaceId()).vendorId("0951").productId("1666").deviceHash(UUID.randomUUID().toString()).build());
        // F10: concurrent Allow is only valid after this exact endpoint observed
        // both device IDs. Do not bypass production's isolation check in tests.
        for (var device : java.util.List.of(first, second)) {
            events.save(UsbEvent.builder().workspaceId(workspace.workspaceId()).endpointId(a.id()).usbDeviceId(device.getId())
                    .eventType("CONNECTED").decision("BLOCKED")
                    .occurredAt(java.time.Instant.now()).build());
        }
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var x = executor.submit(() -> allowAfterStaleRevision(a.id(), first.getId()));
            var y = executor.submit(() -> allowAfterStaleRevision(a.id(), second.getId()));
            assertThat(List.of(x.get(15, java.util.concurrent.TimeUnit.SECONDS),
                    y.get(15, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(false, true);
        }
        assertThat(endpoints.findByEndpointId(a.id()).orElseThrow().getPolicyVersion()).isEqualTo(3L);
        assertThat(policyService.list(workspace.workspaceId(), a.id())).hasSize(2);
    }

    @Test void unknownUserAndOfflineStateRemainTruthful() throws Exception {
        var a=enroll();var payload=(com.fasterxml.jackson.databind.node.ObjectNode)sample(a);
        payload.put("linuxUsername"," ");
        var result=mvc.perform(agentPost("/api/agent/events",a,payload)).andExpect(status().isOk()).andReturn();
        long id=mapper.readTree(result.getResponse().getContentAsString()).get("eventId").asLong();
        var event=events.findById(id).orElseThrow();
        assertThat(event.getLinuxUsername()).isEqualTo("UNKNOWN");
        assertThat(event.getLinuxUid()).isNull();assertThat(event.getSessionId()).isNull();
        var endpoint=endpoints.findByEndpointId(a.id()).orElseThrow();endpoint.setLastSeen(java.time.Instant.now().minusSeconds(120));endpoints.save(endpoint);
        mvc.perform(get("/api/admin/endpoints/"+a.id()).session(session)).andExpect(jsonPath("$.status").value("OFFLINE"));
        mvc.perform(agentPost("/api/agent/heartbeat",a,Map.of("endpointId",a.id()))).andExpect(status().isOk());
        mvc.perform(get("/api/admin/endpoints/"+a.id()).session(session)).andExpect(jsonPath("$.status").value("ONLINE"));
    }
    @Test void rejectsFutureTimestampButPreservesOldOfflineAudit() throws Exception {
        var a = enroll();
        var payload = (com.fasterxml.jackson.databind.node.ObjectNode) sample(a);
        payload.put("eventId", UUID.randomUUID().toString());
        payload.put("occurredAt", java.time.Instant.now().plusSeconds(600).toString());
        long before = events.count();
        mvc.perform(agentPost("/api/agent/events", a, payload)).andExpect(status().isBadRequest());
        assertThat(events.count()).isEqualTo(before);
        payload.put("occurredAt", java.time.Instant.now().minusSeconds(90L * 24 * 3600).toString());
        mvc.perform(agentPost("/api/agent/events", a, payload)).andExpect(status().isOk());
        assertThat(events.count()).isEqualTo(before + 1L);
    }

    @Test void invalidHashCannotEnterWorkspaceCatalogOrBecomeAnAllowRule() throws Exception {
        var a = enroll();
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> devices.saveAndFlush(UsbDevice.builder().workspaceId(workspace.workspaceId())
                        .vendorId("0951").productId("1666").deviceHash("0951:1666").build()));
        var d = devices.saveAndFlush(UsbDevice.builder().workspaceId(workspace.workspaceId())
                .vendorId("0951").productId("1666").deviceName("USB without a usable hash").build());
        events.save(UsbEvent.builder().workspaceId(workspace.workspaceId()).endpointId(a.id()).usbDeviceId(d.getId())
                .eventType("CONNECTED").decision("BLOCKED").occurredAt(java.time.Instant.now()).build());
        long before = endpoints.findByEndpointId(a.id()).orElseThrow().getPolicyVersion();
        mvc.perform(post("/api/admin/endpoints/" + a.id() + "/whitelist")
                .session(session).header("X-CSRF-TOKEN", csrf).contentType("application/json")
                .content(policyCommand(before, d.getId())))
                .andExpect(status().isConflict());
        assertThat(endpoints.findByEndpointId(a.id()).orElseThrow().getPolicyVersion()).isEqualTo(before);
    }

    private boolean allowAfterStaleRevision(String endpoint, long device) {
        try {
            policyService.allow(workspace.admin(), endpoint,
                    new EndpointPolicyService.AllowRequest(device, "Concurrent fixture", 1L, UUID.randomUUID()));
            return false;
        } catch (org.springframework.web.server.ResponseStatusException stale) {
            assertThat(stale.getStatusCode()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
            policyService.allow(workspace.admin(), endpoint,
                    new EndpointPolicyService.AllowRequest(device, "Concurrent fixture", 2L, UUID.randomUUID()));
            return true;
        }
    }

    private byte[] policyCommand(long revision, Long device) throws Exception {
        return mapper.writeValueAsBytes(policyFields(revision, device));
    }

    private com.fasterxml.jackson.databind.node.ObjectNode policyFields(long revision, Long device) {
        var fields = mapper.createObjectNode().put("expectedRevision", revision)
                .put("operationId", UUID.randomUUID().toString()).put("reason", "Synthetic policy action");
        if (device != null) fields.put("usbDeviceId", device);
        return fields;
    }

}
