package com.group.usbshield.server.agentapi;

import com.group.usbshield.server.WorkspaceTestData;

import com.group.usbshield.server.device.UsbDeviceRepository;
import com.group.usbshield.server.endpoint.Endpoint;
import com.group.usbshield.server.endpoint.EndpointRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import com.group.usbshield.server.IsolatedPostgresDb;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@IsolatedPostgresDb
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.jpa.hibernate.ddl-auto=create-drop"})
class ConcurrentUsbCatalogIntegrationTest {
    @org.springframework.test.context.DynamicPropertySource
    static void isolatedPostgres(org.springframework.test.context.DynamicPropertyRegistry registry) {
        com.group.usbshield.server.TestPostgresSchemas.register(registry, ConcurrentUsbCatalogIntegrationTest.class);
    }

    @Autowired WorkspaceTestData workspace;
    @Autowired TestRestTemplate http;
    @Autowired EndpointRepository endpoints;
    @Autowired UsbDeviceRepository devices;

    @Test void twoIndependentEndpointsShareOneCanonicalUsbHash() throws Exception {
        checkTwoEndpoints("R02-same-hash-" + UUID.randomUUID(), null, 1);
    }

    @Test void serialOnlyObservationsShareOneRowButUnidentifiableObservationsDoNot() throws Exception {
        checkTwoEndpoints(null, "R02-same-serial-" + UUID.randomUUID(), 1);
        checkTwoEndpoints(null, null, 2);
    }

    private void checkTwoEndpoints(String hash, String serial, long expected) throws Exception {
        long before = matchingDevices(hash, serial);
        String token = WorkspaceTestData.digest(UUID.randomUUID().toString());
        String a = "EP-R02-A-" + UUID.randomUUID();
        String b = "EP-R02-B-" + UUID.randomUUID();
        endpoints.save(workspace.endpoint().endpointId(a).hostname("ubuntu-a")
                .agentTokenHash(WorkspaceTestData.digest(token)).build());
        endpoints.save(workspace.endpoint().endpointId(b).hostname("ubuntu-b")
                .agentTokenHash(WorkspaceTestData.digest(token)).build());
        CountDownLatch gate = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> post(gate, a, token, hash, serial));
            var second = pool.submit(() -> post(gate, b, token, hash, serial));
            gate.countDown();
            assertEquals(HttpStatus.OK, first.get(20, TimeUnit.SECONDS));
            assertEquals(HttpStatus.OK, second.get(20, TimeUnit.SECONDS));
            assertEquals(expected, matchingDevices(hash, serial) - before);
        } finally { pool.shutdownNow(); }
    }

    private long matchingDevices(String hash, String serial) {
        return devices.findAll().stream()
                .filter(device -> device.getWorkspaceId() == workspace.workspaceId()
                        && java.util.Objects.equals(hash, device.getDeviceHash())
                        && java.util.Objects.equals(serial, device.getSerialNumber())).count();
    }

    private HttpStatusCode post(CountDownLatch gate, String id, String token, String hash, String serial) {
        try { gate.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Endpoint-Id", id);
        headers.set("X-Agent-Token", token);
        headers.set("X-USBShield-Protocol", "2");
        var device = new java.util.HashMap<>(Map.of("vendorId", "0951", "productId", "1665",
                "name", "UsbDevice", "interfaceClass", "08:06:50"));
        if (hash != null) device.put("hash", hash);
        if (serial != null) device.put("serial", serial);
        Map<String, Object> body = Map.of(
                "endpointId", id, "hostname", "ubuntu-test", "linuxUsername", "UNKNOWN",
                "eventId", UUID.randomUUID().toString(), "eventType", "CONNECTED",
                "decision", "BLOCKED", "occurredAt", "2026-11-03T01:53:03Z",
                "device", device);
        return http.postForEntity("/api/agent/events", new HttpEntity<>(body, headers), String.class).getStatusCode();
    }
}
