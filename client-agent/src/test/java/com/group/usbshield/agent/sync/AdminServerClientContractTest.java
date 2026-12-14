package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.agent.config.AgentProperties;
import com.group.usbshield.agent.event.UsbEventPayload;
import com.group.usbshield.agent.sync.dto.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static com.group.usbshield.agent.sync.AdminServerClient.EnforcementDelivery.*;
import static com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Outcome.CONFIRMED;

class AdminServerClientContractTest {

    private AdminServerClient client;
    private MockRestServiceServer mockServer;
    private ObjectMapper objectMapper;

    @ParameterizedTest
    @CsvSource({
            "86400, 60000",
            "'Fri, 2 Jan 2026 00:00:00 GMT', 60000",
            "3, 3000"
    })
    void capsRetryAfterFromHeartbeatAtSixtySeconds(String header, long expectedMillis) {
        var configuration = new AgentProperties();
        var builder = RestClient.builder().baseUrl(configuration.getServerUrl());
        var transport = MockRestServiceServer.bindTo(builder).build();
        var clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        var http = new AdminServerClient(configuration, builder.build(), clock);
        transport.expect(requestTo(configuration.getServerUrl() + "/api/agent/heartbeat"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", header));

        var heartbeat = HeartbeatRequest.builder().endpointId("EP-01").build();
        assertTrue(http.sendHeartbeat(heartbeat, "fixture-token").isEmpty());
        assertEquals(expectedMillis, http.retryAfterMillis());
        transport.verify();
    }

    @Test void retryAfterFromEnrollmentAndHeartbeatPausesAgentRequests() {
        var configuration = new AgentProperties();
        var builder = RestClient.builder().baseUrl(configuration.getServerUrl());
        var transport = MockRestServiceServer.bindTo(builder).build();
        var clock = mockClock();
        var http = new AdminServerClient(configuration, builder.build(), clock);
        var now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        org.mockito.Mockito.when(clock.instant()).thenReturn(now);

        transport.expect(requestTo("http://localhost:8080/api/agent/enroll"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", "5"));
        transport.expect(requestTo("http://localhost:8080/api/agent/heartbeat"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                        .header("Retry-After", "Thu, 1 Jan 2026 00:00:16 GMT"));

        var enrollment = EnrollmentRequest.builder().hostname("fixture").build();
        var heartbeat = HeartbeatRequest.builder().endpointId("EP-01").build();
        assertTrue(http.enroll(enrollment).isEmpty());
        assertEquals(5_000, http.retryAfterMillis());
        assertTrue(http.sendHeartbeat(heartbeat, "fixture-token").isEmpty());
        org.mockito.Mockito.when(clock.instant()).thenReturn(now.plusSeconds(5));
        assertEquals(0, http.retryAfterMillis());
        assertTrue(http.sendHeartbeat(heartbeat, "fixture-token").isEmpty());
        assertEquals(11_000, http.retryAfterMillis());
        assertFalse(http.sendEvent("EP-01", "fixture-token", UsbEventPayload.builder().build()));
        transport.verify();
    }

    private static java.time.Clock mockClock() {
        return org.mockito.Mockito.mock(java.time.Clock.class);
    }

    @ParameterizedTest
    @CsvSource({"413", "422"})
    void fileActivitySplitsOnlyWhenTheReceiverRejectsTheBatch(int code) {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/file-activity"))
                .andExpect(method(HttpMethod.POST)).andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(header("X-Endpoint-Id", "EP-TEST-001")).andExpect(header("X-Agent-Token", "fixture-token"))
                .andExpect(content().string("[]"))
                .andRespond(withStatus(HttpStatus.valueOf(code)));
        assertSame(AdminServerClient.FileActivityReply.SPLIT,
                client.sendFileActivity("EP-TEST-001", "fixture-token", "[]".getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
        mockServer.verify();
    }

    @Test
    void fileActivityDecodesValidReceiptsAndRetainsRowsOnServiceFailure() {
        var receipt = UUID.randomUUID().toString();
        var body = "[]".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        mockServer.expect(requestTo("http://localhost:8080/api/agent/file-activity"))
                .andRespond(withSuccess("[{\"eventId\":\"" + receipt + "\",\"result\":\"DUPLICATE\"}]", MediaType.APPLICATION_JSON));
        mockServer.expect(requestTo("http://localhost:8080/api/agent/file-activity"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "3"));
        assertEquals(List.of(new AdminServerClient.FileReceipt(receipt, AdminServerClient.FileResult.DUPLICATE)),
                client.sendFileActivity("EP-TEST-001", "fixture-token", body).receipts());
        assertSame(AdminServerClient.FileActivityReply.RETRY, client.sendFileActivity("EP-TEST-001", "fixture-token", body));
        assertTrue(client.retryAfterMillis() > 0);
        mockServer.verify();
    }

    @Test void reportEnforcementPostsExactReceiptAndKeepsRetryableFailures() throws Exception {
        var report = new EnforcementReport(UUID.randomUUID(), 13, UUID.randomUUID(), 4, CONFIRMED, 2, 2, null, "usbdev");
        var results = List.of(HttpStatus.NO_CONTENT, HttpStatus.CONFLICT, HttpStatus.GONE, HttpStatus.SERVICE_UNAVAILABLE);
        for (var result : results) {
            mockServer.expect(requestTo("http://localhost:8080/api/agent/policy/enforcement"))
                    .andExpect(method(HttpMethod.POST)).andExpect(header("X-USBShield-Protocol", "2"))
                    .andExpect(header("X-Endpoint-Id", "EP-TEST-001")).andExpect(header("X-Agent-Token", "fixture-token"))
                    .andExpect(content().json(objectMapper.writeValueAsString(report)))
                    .andRespond(withStatus(result));
        }
        assertEquals(ACCEPTED, client.reportEnforcement("EP-TEST-001", "fixture-token", report));
        assertEquals(REJECTED, client.reportEnforcement("EP-TEST-001", "fixture-token", report));
        assertEquals(WINDOW_EXPIRED, client.reportEnforcement("EP-TEST-001", "fixture-token", report));
        assertEquals(RETRY, client.reportEnforcement("EP-TEST-001", "fixture-token", report));
        mockServer.verify();
    }

    @BeforeEach
    void setUp() {
        AgentProperties properties = new AgentProperties();
        properties.setServerUrl("http://localhost:8080");

        RestClient.Builder builder = RestClient.builder().baseUrl("http://localhost:8080");
        this.mockServer = MockRestServiceServer.bindTo(builder).build();
        this.client = new AdminServerClient(properties, builder.build());
        this.objectMapper = new ObjectMapper();
    }

    @Test
    @DisplayName("enroll() should send enrollment request and parse response")
    void enrollSuccess() throws Exception {
        EnrollmentResponse response = EnrollmentResponse.builder()
                .endpointId("EP-TEST-001")
                .agentToken("token-secret-123")
                .currentPolicyVersion(1L)
                .build();

        mockServer.expect(requestTo("http://localhost:8080/api/agent/enroll"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andRespond(withSuccess(objectMapper.writeValueAsString(response), MediaType.APPLICATION_JSON));

        EnrollmentRequest request = EnrollmentRequest.builder()
                .hostname("ubuntu-test")
                .machineId("machine-uuid-1")
                .ipAddress("192.168.1.100")
                .enrollmentToken("secret")
                .build();

        Optional<EnrollmentResponse> result = client.enroll(request);
        assertTrue(result.isPresent());
        assertEquals("EP-TEST-001", result.get().getEndpointId());
        assertEquals("token-secret-123", result.get().getAgentToken());
        assertEquals(1L, result.get().getCurrentPolicyVersion());
        mockServer.verify();
    }

    @Test
    @DisplayName("sendHeartbeat() should attach X-Endpoint-Id and X-Agent-Token headers")
    void sendHeartbeatWithAuthHeaders() throws Exception {
        HeartbeatResponse response = HeartbeatResponse.builder()
                .status("ONLINE")
                .serverPolicyVersion(3L)
                .build();

        mockServer.expect(requestTo("http://localhost:8080/api/agent/heartbeat"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Endpoint-Id", "EP-TEST-001"))
                .andExpect(header("X-Agent-Token", "token-secret-123"))
                .andRespond(withSuccess(objectMapper.writeValueAsString(response), MediaType.APPLICATION_JSON));

        HeartbeatRequest request = HeartbeatRequest.builder()
                .endpointId("EP-TEST-001")
                .currentPolicyVersion(2L)
                .build();

        Optional<HeartbeatResponse> result = client.sendHeartbeat(request, "token-secret-123");
        assertTrue(result.isPresent());
        assertEquals(3L, result.get().getServerPolicyVersion());
        mockServer.verify();
    }

    @Test
    @DisplayName("fetchPolicy() should deserialize policy and handle allowedDevices alias")
    void fetchPolicyWithAlias() {
        String jsonPayload = """
                {
                  "policyVersion": 5,
                  "allowedDevices": [
                    {
                      "vendorId": "0951",
                      "productId": "1666",
                      "serialNumber": "SN001",
                      "deviceHash": "hash001",
                      "deviceName": "Kingston USB",
                      "fingerprintValue": "id 0951:1666 serial \\"SN001\\""
                    }
                  ]
                }
                """;

        mockServer.expect(requestTo("http://localhost:8080/api/agent/policy"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(header("X-USBShield-Revoke", "1"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Endpoint-Id", "EP-TEST-001"))
                .andExpect(header("X-Agent-Token", "token-secret-123"))
                .andRespond(withSuccess(jsonPayload, MediaType.APPLICATION_JSON));

        Optional<PolicyResponse> result = client.fetchPolicy("EP-TEST-001", "token-secret-123");
        assertTrue(result.isPresent());
        assertEquals(5L, result.get().getPolicyVersion());
        assertEquals(1, result.get().getWhitelistedDevices().size());
        assertEquals("0951", result.get().getWhitelistedDevices().get(0).getVendorId());
        mockServer.verify();
    }

    @Test
    void conflictingWhitelistAliasesAreRejectedByHttpDecoder() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/policy"))
                .andRespond(withSuccess("""
                        {"policyVersion":5,"allowedDevices":null,"whitelistedDevices":[]}
                        """, MediaType.APPLICATION_JSON));
        assertTrue(client.fetchPolicy("EP-TEST-001", "token-secret-123").isEmpty());
        mockServer.verify();
    }

    @Test
    void malformedRevisionsAndHashTypesAreRejectedBeforeDtoCoercion() {
        var malformed = List.of(
                "{\"policyVersion\":5,\"policyVersion\":6,\"whitelistedDevices\":[]}",
                "{\"policyVersion\":5.3,\"whitelistedDevices\":[]}",
                "{\"policyVersion\":\"5\",\"whitelistedDevices\":[]}",
                "{\"policyVersion\":5,\"whitelistedDevices\":[{\"deviceHash\":123}]}",
                "{\"policyVersion\":5,\"whitelistedDevices\":[{\"deviceHash\":\"HashA\",\"deviceHash\":\"HashB\"}]}",
                "{\"policyVersion\":5,\"whitelistedDevices\":[],\"revokeContract\":null}",
                "{\"policyVersion\":5,\"whitelistedDevices\":[],\"revokeContract\":1,\"revokeObligations\":null}",
                "{\"policyVersion\":5,\"whitelistedDevices\":[],\"revokeContract\":\"1\",\"revokeObligations\":[]}",
                "{\"policyVersion\":5,\"whitelistedDevices\":[],\"revokeContract\":1,\"revokeObligations\":[null]}",
                "{\"policyVersion\":5,\"whitelistedDevices\":[]} {}");
        for (String json : malformed) {
            mockServer.expect(requestTo("http://localhost:8080/api/agent/policy"))
                    .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
        }
        for (String json : malformed) {
            assertTrue(client.fetchPolicy("EP-TEST-001", "token-secret-123").isEmpty(), json);
        }
        mockServer.verify();
    }

    @Test
    void heartbeatRejectsARevisionThatWouldRequireCoercion() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/heartbeat"))
                .andRespond(withSuccess("{\"serverPolicyVersion\":5.3}", MediaType.APPLICATION_JSON));
        var request = HeartbeatRequest.builder().endpointId("EP-TEST-001").build();
        assertTrue(client.sendHeartbeat(request, "token-secret-123").isEmpty());
        mockServer.verify();
    }

    @Test
    void redirectDoesNotConfirmPolicyAck() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/policy/ack"))
                .andRespond(withStatus(HttpStatus.FOUND));
        assertTrue(client.acknowledgePolicy("EP-TEST-001", "token-secret-123",
                PolicyAckRequest.builder().appliedPolicyVersion(5L).build()).isEmpty());
        mockServer.verify();
    }

    @Test
    @DisplayName("acknowledgePolicy() should send ACK payload with authentication headers")
    void acknowledgePolicySuccess() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/policy/ack"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Endpoint-Id", "EP-TEST-001"))
                .andExpect(header("X-Agent-Token", "token-secret-123"))
                .andRespond(withSuccess());

        PolicyAckRequest ack = PolicyAckRequest.builder()
                .appliedPolicyVersion(5L)
                .ruleCount(1)
                .build();

        var result = client.acknowledgePolicy("EP-TEST-001", "token-secret-123", ack).orElseThrow();
        assertFalse(result.canActivateAttachedUsb());
        mockServer.verify();
    }

    @Test
    void onlyCurrentAckFromSupportingCentralAllowsInPlaceActivation() {
        var route = "http://localhost:8080/api/agent/policy/ack";
        mockServer.expect(requestTo(route)).andRespond(withSuccess("""
                {"acknowledged":true,"attachedAllowSupported":true,"appliedPolicyVersion":5,"desiredPolicyVersion":6}
                """, MediaType.APPLICATION_JSON));
        mockServer.expect(requestTo(route)).andRespond(withSuccess("""
                {"acknowledged":true,"attachedAllowSupported":true,"appliedPolicyVersion":5,"desiredPolicyVersion":5}
                """, MediaType.APPLICATION_JSON));
        var request = PolicyAckRequest.builder().appliedPolicyVersion(5L).build();

        assertFalse(client.acknowledgePolicy("EP-1", "token", request).orElseThrow().canActivateAttachedUsb());
        assertTrue(client.acknowledgePolicy("EP-1", "token", request).orElseThrow().canActivateAttachedUsb());
        mockServer.verify();
    }

    @Test
    @DisplayName("sendEvent() should send real USB event payload")
    void sendEventSuccess() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/events"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Endpoint-Id", "EP-TEST-001"))
                .andExpect(header("X-Agent-Token", "token-secret-123"))
                .andRespond(withSuccess());

        UsbEventPayload payload = UsbEventPayload.builder()
                .endpointId("EP-TEST-001")
                .hostname("ubuntu-test")
                .linuxUsername("student01")
                .linuxUid(1000L)
                .sessionId("2")
                .sessionType("wayland")
                .seat("seat0")
                .eventType("CONNECTED")
                .decision("BLOCKED")
                .device(Map.of("vendorId", "0951", "productId", "1666"))
                .build();

        boolean ok = client.sendEvent("EP-TEST-001", "token-secret-123", payload);
        assertTrue(ok);
        mockServer.verify();
    }

    @Test
    @DisplayName("enroll() should return empty when server returns 401 Unauthorized or 400 Bad Request")
    void enrollFailureReturnsEmpty() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/enroll"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withUnauthorizedRequest());

        EnrollmentRequest request = EnrollmentRequest.builder()
                .hostname("ubuntu-test")
                .machineId("machine-bad-token")
                .enrollmentToken("wrong-token")
                .build();

        Optional<EnrollmentResponse> result = client.enroll(request);
        assertTrue(result.isEmpty());
        mockServer.verify();
    }

    @Test
    @DisplayName("sendHeartbeat() should return empty when token is rejected with 401 or 403")
    void sendHeartbeatAuthFailure() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/heartbeat"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withUnauthorizedRequest());

        HeartbeatRequest request = HeartbeatRequest.builder()
                .endpointId("EP-TEST-001")
                .currentPolicyVersion(1L)
                .build();

        Optional<HeartbeatResponse> result = client.sendHeartbeat(request, "invalid-token");
        assertTrue(result.isEmpty());
        mockServer.verify();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void warnsOnceForRepeatedSyncStatusesPerRouteAndResetsAfterSuccess(CapturedOutput output) throws Exception {
        String heartbeat = "http://localhost:8080/api/agent/heartbeat";
        String rejectedToken = "synthetic-credential-not-for-logs";
        String responseBody = "synthetic-auth-response-not-for-logs";
        var request = HeartbeatRequest.builder().endpointId("EP-TEST-001").currentPolicyVersion(1L).build();
        var success = HeartbeatResponse.builder().status("ONLINE").serverPolicyVersion(3L).build();
        mockServer.expect(ExpectedCount.twice(), requestTo(heartbeat)).andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Agent-Token", rejectedToken)).andRespond(withUnauthorizedRequest().body(responseBody));
        mockServer.expect(requestTo("http://localhost:8080/api/agent/policy")).andExpect(method(HttpMethod.GET))
                .andRespond(withUnauthorizedRequest());
        mockServer.expect(requestTo(heartbeat)).andRespond(withSuccess(objectMapper.writeValueAsString(success), MediaType.APPLICATION_JSON));
        mockServer.expect(requestTo(heartbeat)).andRespond(withUnauthorizedRequest());

        assertTrue(client.sendHeartbeat(request, rejectedToken).isEmpty());
        assertTrue(client.sendHeartbeat(request, rejectedToken).isEmpty());
        assertTrue(client.fetchPolicy("EP-TEST-001", rejectedToken).isEmpty());
        assertTrue(client.sendHeartbeat(request, rejectedToken).isPresent());
        assertTrue(client.sendHeartbeat(request, rejectedToken).isEmpty());
        mockServer.verify();

        String prefix = "Central returned HTTP ";
        var warnings = output.getAll().lines().filter(line -> line.contains("WARN") && line.contains(prefix))
                .map(line -> line.substring(line.indexOf(prefix))).toList();
        assertEquals(List.of("Central returned HTTP 401 for heartbeat", "Central returned HTTP 401 for policy",
                "Central returned HTTP 401 for heartbeat"), warnings);
        assertFalse(output.getAll().contains(rejectedToken));
        assertFalse(output.getAll().contains(responseBody));
    }

    @Test
    @DisplayName("fetchPolicy() should return empty on 500 Server Error or 403 Forbidden")
    void fetchPolicyServerError() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/policy"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withServerError());

        Optional<PolicyResponse> result = client.fetchPolicy("EP-TEST-001", "token-secret-123");
        assertTrue(result.isEmpty());
        mockServer.verify();
    }

    @Test
    @DisplayName("acknowledgePolicy() should return no result when server returns an error")
    void acknowledgePolicyFailure() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/policy/ack"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());

        PolicyAckRequest ack = PolicyAckRequest.builder()
                .appliedPolicyVersion(2L)
                .ruleCount(1)
                .build();

        assertTrue(client.acknowledgePolicy("EP-TEST-001", "token-secret-123", ack).isEmpty());
        mockServer.verify();
    }

    @Test
    void sendEventRequiresCentralAcknowledgement() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/events"))
                .andExpect(method(HttpMethod.POST)).andRespond(withStatus(HttpStatus.FOUND));
        UsbEventPayload payload = UsbEventPayload.builder().endpointId("EP-TEST-001")
                .eventType("CONNECTED").decision("BLOCKED").build();

        assertFalse(client.sendEvent("EP-TEST-001", "fixture-token", payload));
        assertFalse(client.lastEventWasPermanentlyRejected());
        mockServer.verify();
    }

    @Test
    @DisplayName("sendEvent() should return false when server returns error or network flaps")
    void sendEventFailure() {
        mockServer.expect(requestTo("http://localhost:8080/api/agent/events"))
                .andExpect(header("X-USBShield-Protocol", "2"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withServerError());

        UsbEventPayload payload = UsbEventPayload.builder()
                .endpointId("EP-TEST-001")
                .eventType("CONNECTED")
                .decision("BLOCKED")
                .build();

        boolean ok = client.sendEvent("EP-TEST-001", "token-secret-123", payload);
        assertFalse(ok);
        mockServer.verify();
    }
}
