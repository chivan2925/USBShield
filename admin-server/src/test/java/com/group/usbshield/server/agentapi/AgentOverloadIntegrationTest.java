package com.group.usbshield.server.agentapi;

import com.group.usbshield.server.IsolatedPostgresDb;
import com.group.usbshield.server.TestPostgresSchemas;
import com.group.usbshield.server.WorkspaceTestData;
import com.group.usbshield.server.endpoint.EndpointRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@IsolatedPostgresDb
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=250"})
class AgentOverloadIntegrationTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestPostgresSchemas.register(registry, AgentOverloadIntegrationTest.class);
    }

    @Autowired DataSource database;
    @Autowired TestRestTemplate http;
    @Autowired WorkspaceTestData workspace;
    @Autowired EndpointRepository endpoints;

    @Test
    void poolTimeoutDuringAgentAuthenticationOrEnrollmentReturnsRetryable503() throws Exception {
        String id = "EP-OVERLOAD";
        String token = WorkspaceTestData.digest(UUID.randomUUID().toString());
        endpoints.save(workspace.endpoint().endpointId(id).hostname("overload-fixture")
                .agentTokenHash(WorkspaceTestData.digest(token)).build());
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-USBShield-Protocol", "2");
        headers.set("X-Endpoint-Id", id);
        headers.set("X-Agent-Token", token);
        var heartbeat = new HttpEntity<>(Map.of("endpointId", id), headers);
        var enroll = new HttpEntity<>(Map.of("hostname", "fixture-enroll", "machineId", "fixture-machine",
                "installationId", UUID.randomUUID(), "requestId", UUID.randomUUID(),
                "enrollmentToken", UUID.randomUUID() + "." + token, "agentToken", token), headers);

        try (var occupied = database.getConnection()) {
            for (var path : Map.of("/heartbeat", heartbeat, "/enroll", enroll).entrySet()) {
                var reply = http.postForEntity("/api/agent" + path.getKey(), path.getValue(), String.class);
                assertThat(reply.getStatusCode()).as(path.getKey()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(reply.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).matches("[1-9][0-9]*");
            }
        }
        assertThat(http.postForEntity("/api/agent/heartbeat", heartbeat, String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
