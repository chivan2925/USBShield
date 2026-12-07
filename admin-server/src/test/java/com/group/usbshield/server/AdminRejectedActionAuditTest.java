package com.group.usbshield.server;

import com.group.usbshield.server.agentapi.EnrollmentService;
import com.group.usbshield.server.auth.AdminCredentialService;
import com.group.usbshield.server.policy.EndpointPolicyService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@IsolatedPostgresDb
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AdminRejectedActionAuditTest {
    private static final String ALLOW = "/api/admin/endpoints/unchecked-fixture/whitelist";
    private static final String ENROLL = "/api/admin/enrollment";
    private static final String CREDENTIALS = "/api/admin/account/credentials";
    private static final String SLOT_BODY = """
            {"installationId":"cfa71de0-53e0-4916-bdb0-0e873a570b31","hostname":"submitted-fixture"}
            """;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestPostgresSchemas.register(registry, AdminRejectedActionAuditTest.class);
    }

    @Autowired MockMvc mvc;
    @Autowired WorkspaceTestData workspace;
    @Autowired JdbcTemplate jdbc;
    @SpyBean EndpointPolicyService policies;
    @SpyBean EnrollmentService enrollment;
    @SpyBean AdminCredentialService credentials;

    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                Arguments.of("POLICY_ALLOW", HttpMethod.POST, ALLOW, null),
                Arguments.of("POLICY_ALLOW", HttpMethod.POST, ALLOW, "{"),
                Arguments.of("POLICY_REVOKE", HttpMethod.DELETE, ALLOW + "/not-a-number", "{}"),
                Arguments.of("ENDPOINT_SLOT_CREATED", HttpMethod.POST, ENROLL + "/slots", null),
                Arguments.of("ENDPOINT_SLOT_CREATED", HttpMethod.POST, ENROLL + "/slots", "{"),
                Arguments.of("ENDPOINT_SLOT_CREATED", HttpMethod.POST, ENROLL + "/slots", "{}"),
                Arguments.of("ADMIN_CREDENTIAL_CHANGED", HttpMethod.POST, CREDENTIALS, null),
                Arguments.of("ADMIN_CREDENTIAL_CHANGED", HttpMethod.POST, CREDENTIALS, "{"),
                Arguments.of("ADMIN_CREDENTIAL_CHANGED", HttpMethod.POST, CREDENTIALS, "{}")
        );
    }

    @ParameterizedTest
    @MethodSource("invalidRequests")
    void validatesAtTheBoundaryAndAuditsTheAuthenticatedAction(String action, HttpMethod method,
                                                               String path, String body) throws Exception {
        assertOneRejection(action, withBody(method, path, body), 400);
    }

    @Test
    void logsExactlyOnceWhenAValidationFailureIsAlreadyAuditedByTheController() throws Exception {
        assertOneRejection("POLICY_ALLOW", withBody(HttpMethod.POST, ALLOW, "{}"), 400);
    }

    static Stream<Arguments> dataConflicts() {
        return Stream.of(
                Arguments.of("POLICY_ALLOW", HttpMethod.POST, ALLOW, "{}"),
                Arguments.of("POLICY_REVOKE", HttpMethod.DELETE, ALLOW + "/12", "{}"),
                Arguments.of("ENDPOINT_SLOT_CREATED", HttpMethod.POST, ENROLL + "/slots", SLOT_BODY),
                Arguments.of("ENROLLMENT_TICKET_ISSUED", HttpMethod.POST, ENROLL + "/unchecked-fixture/ticket", null),
                Arguments.of("ENDPOINT_CREDENTIAL_REVOKED", HttpMethod.DELETE, ENROLL + "/unchecked-fixture/credential", null),
                Arguments.of("ADMIN_CREDENTIAL_CHANGED", HttpMethod.POST, CREDENTIALS,
                        "{\"currentPassword\":\"fixture-password\",\"newUsername\":\"submitted-fixture\"}")
        );
    }

    @ParameterizedTest
    @MethodSource("dataConflicts")
    void aServiceConstraintFailureIsAuditedOnce(String action, HttpMethod method,
                                                String path, String body) throws Exception {
        var conflict = new DataIntegrityViolationException("fixture submitted values");
        switch (action) {
            case "POLICY_ALLOW" -> doThrow(conflict).when(policies).allow(any(), anyString(), any());
            case "POLICY_REVOKE" -> doThrow(conflict).when(policies).revoke(any(), anyString(), anyLong(), any());
            case "ENDPOINT_SLOT_CREATED" -> doThrow(conflict).when(enrollment).createSlot(any(), any(), anyString());
            case "ENROLLMENT_TICKET_ISSUED" -> doThrow(conflict).when(enrollment).issue(any(), anyString());
            case "ENDPOINT_CREDENTIAL_REVOKED" -> doThrow(conflict).when(enrollment).revoke(any(), anyString());
            case "ADMIN_CREDENTIAL_CHANGED" -> doThrow(conflict).when(credentials)
                    .change(any(), anyLong(), anyString(), anyString(), isNull());
            default -> throw new AssertionError(action);
        }
        assertOneRejection(action, withBody(method, path, body), 409);
    }

    @Test
    void securityRejectionsDoNotCreateAuditRows() throws Exception {
        var before = failedRows();
        mvc.perform(withBody(HttpMethod.POST, ALLOW, "{").with(csrf()))
                .andExpect(status().isUnauthorized());
        mvc.perform(withBody(HttpMethod.POST, ALLOW, "{").with(workspace.adminRequest()))
                .andExpect(status().isForbidden());
        assertThat(failedRows()).containsExactlyInAnyOrderElementsOf(before);
    }

    private void assertOneRejection(String action, MockHttpServletRequestBuilder request, int expectedStatus)
            throws Exception {
        var before = failedRows();
        mvc.perform(request.with(workspace.adminRequest()).with(csrf())).andExpect(status().is(expectedStatus));
        assertThat(failedRows().stream().filter(row -> !before.contains(row)).toList()).singleElement()
                .satisfies(row -> {
                    assertThat(row.actorId()).isEqualTo(workspace.admin().adminUserId());
                    assertThat(row.actorName()).isEqualTo(workspace.admin().username());
                    assertThat(row.action()).isEqualTo(action);
                    assertThat(row.target()).isEqualTo("—");
                    assertThat(row.endpoint()).isNull();
                    assertThat(row.hash()).isNull();
                    assertThat(row.reason()).isNull();
                });
    }

    private List<Rejection> failedRows() {
        return jdbc.query("""
                SELECT id, actor_admin_id, actor_username, action, target_id, endpoint_id, device_hash, reason
                FROM admin_audit WHERE workspace_id = ? AND outcome = 'FAILED'
                """, (rs, index) -> new Rejection(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8)), workspace.workspaceId());
    }

    private static MockHttpServletRequestBuilder withBody(HttpMethod method, String path, String body) {
        var request = request(method, path).contentType(MediaType.APPLICATION_JSON);
        return body == null ? request : request.content(body);
    }

    private record Rejection(long id, long actorId, String actorName, String action, String target,
                             String endpoint, String hash, String reason) {}
}
