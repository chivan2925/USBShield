package com.group.usbshield.desktop;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

public final class CentralLiveProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static void main(String[] args) throws Exception {
        var config = DesktopConfiguration.environment();
        var agentOrigin = URI.create(System.getenv("P2_TEST_AGENT_ORIGIN"));
        try (var desktop = config.connect();
             var agent = HttpClient.newBuilder().sslContext(CentralTls.trust(config.ca()))
                     .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build()) {
            require("p2-synthetic-admin".equals(desktop.login("p2-synthetic-admin",
                    System.getenv("P2_TEST_ADMIN_PASSWORD")).username()), "login");
            var install = UUID.randomUUID();
            String endpoint = desktop.allocateSlot(install, "p2-fixture-host").endpointId();
            var issued = desktop.issueTicket(endpoint);
            byte[] bytes = new byte[32];
            new java.security.SecureRandom().nextBytes(bytes);
            String token = HexFormat.of().formatHex(bytes);
            post(agent, agentOrigin, "/api/agent/enroll", null, null, Map.of(
                    "installationId", install, "requestId", UUID.randomUUID(),
                    "machineId", "p2-synthetic-" + install, "hostname", "p2-fixture-host", "enrollmentToken", issued.enrollmentToken(), "agentToken", token));
            post(agent, agentOrigin, "/api/agent/heartbeat", endpoint, token, Map.of("endpointId", endpoint));
            postEvent(agent, agentOrigin, endpoint, token, install, "CONNECTED", Instant.parse("2025-10-15T12:00:00Z"));
            require("ONLINE".equals(desktop.endpoint(endpoint).status()), "endpoint status");
            require(desktop.endpoints(0, "p2-fixture", "online").totalElements() > 0, "endpoint listing");
            var contactRange = new CentralData.DateRange(Instant.now().minusSeconds(60), null);
            require(desktop.endpoints(0, "p2-fixture-host", "online", contactRange).content().stream()
                    .anyMatch(machine -> endpoint.equals(machine.endpointId())), "endpoint last contact date");
            require(desktop.dashboard(Instant.EPOCH, Instant.now().plusSeconds(2)).summary().totalDevices() > 0, "dashboard");
            var devices = desktop.devices(0, "", endpoint, "blocked");
            require(devices.content().size() == 1, "observed device");
            var device = devices.content().getFirst();
            var usbRange = new CentralData.DateRange(Instant.parse("2025-10-15T12:00:00Z"), Instant.parse("2025-10-15T12:00:01Z"));
            require(desktop.devices(0, "", endpoint, "", device.usbDeviceId(), usbRange).totalElements() == 1,
                    "USB observation date includes exact lower bound");
            desktop.allow(endpoint, device.usbDeviceId(), "Sao lưu fixture",
                    desktop.endpoint(endpoint).policyVersion(), java.util.UUID.randomUUID());
            var scoped = desktop.devices(0, "", endpoint, "", device.usbDeviceId()).content().getFirst();
            require(Boolean.TRUE.equals(scoped.whitelisted()) && "BLOCKED".equals(scoped.decision()),
                    "exact device lookup distinguishes Allow from the last block event");
            var whitelist = desktop.whitelist(0, "", endpoint, device.hash());
            require(whitelist.content().size() == 1, "allow mutation");
            require(desktop.whitelist(0, "", endpoint, "", contactRange).totalElements() == 1, "whitelist grant date");
            try {
                desktop.allow(endpoint, device.usbDeviceId(), "Phiên bản thử đã cũ", 1, UUID.randomUUID());
                throw new IllegalStateException("stale policy mutation accepted");
            } catch (DesktopBackend.RequestFailure expected) {
                require(expected.status() == 409, "stale policy mutation rejected");
            }
            require(desktop.audit(0).content().stream().anyMatch(row -> "POLICY_ALLOW".equals(row.action())
                    && "FAILED".equals(row.outcome()) && row.endpointId() == null), "rejected command has its own audit outcome");
            var policyRequest = HttpRequest.newBuilder(agentOrigin.resolve("/api/agent/policy"))
                    .header("X-USBShield-Protocol", "2").header("X-Endpoint-Id", endpoint).header("X-Agent-Token", token)
                    .timeout(java.time.Duration.ofSeconds(8)).GET().build();
            var policy = agent.send(policyRequest, HttpResponse.BodyHandlers.ofByteArray());
            require(policy.statusCode() == 200, "policy pull");
            long desired = JSON.readTree(policy.body()).required("policyVersion").asLong();
            post(agent, agentOrigin, "/api/agent/policy/ack", endpoint, token, Map.of("appliedPolicyVersion", desired));
            require(desktop.endpoint(endpoint).appliedPolicyVersion() == desired, "ACK visible in Desktop");
            var allowed = desktop.events(0, Map.of("endpointId", endpoint, "eventType", "POLICY_ALLOW_APPLIED"));
            require(allowed.totalElements() == 1 && "Áp dụng Allow".equals(DesktopLabels.eventType(allowed.content().getFirst())),
                    "one Allow event for the acknowledged rules");
            desktop.revoke(endpoint, whitelist.content().getFirst().id(), "Kết thúc fixture",
                    desktop.endpoint(endpoint).policyVersion(), java.util.UUID.randomUUID());
            require(desktop.whitelist(0, "", endpoint).content().isEmpty(), "revoke mutation");
            var events = desktop.events(0, Map.of("endpointId", endpoint, "eventType", "CONNECTED"));
            require(events.content().size() == 1 && "BLOCKED".equals(desktop.event(events.content().getFirst().id()).decision()), "event queries");
            verifyEventDateBoundary(desktop, agent, agentOrigin, endpoint, token, install);
            verifyRevokeEvidence(desktop, agent, agentOrigin, endpoint, token, device);
            postEvent(agent, agentOrigin, endpoint, token, install, "DISCONNECTED", Instant.now());
            var removal = Map.of("endpointId", endpoint, "deviceId", device.usbDeviceId().toString(), "eventType", "DISCONNECTED");
            var unplugged = desktop.events(0, removal).content().getFirst();
            require("BLOCKED".equals(unplugged.decision()) && "—".equals(DesktopLabels.eventResult(unplugged)),
                    "USB removal preserves the stored decision and renders an em dash");
            require(desktop.events(0, Map.of("endpointId", endpoint, "eventType", "DISCONNECTED",
                    "outcome", "BLOCKED")).content().isEmpty(), "USB removal excluded from the decision filter");
            require(desktop.devices(0, "", endpoint, "disconnected").totalElements() == 1,
                    "device catalog shows USB removal");
            System.out.println("PASS USB removal display and outcome filter through packaged HTTPS");
            require(desktop.audit(0).totalElements() > 0, "audit");
            verifyCredentialChange(config, desktop, endpoint);
            var policyAudit = desktop.audit(0).content().stream().filter(row -> endpoint.equals(row.endpointId())).toList();
            require(policyAudit.size() == 2 && policyAudit.stream().allMatch(row -> "p2-synthetic-admin".equals(row.actorUsername())),
                    "policy audit preserves the actor before rename");
            require(policyAudit.stream().anyMatch(row -> "POLICY_ALLOW".equals(row.action())
                    && "SUCCEEDED".equals(row.outcome()) && "Sao lưu fixture".equals(row.reason())
                    && row.policyVersion() == desired), "Allow outcome, reason and revision");
            require(policyAudit.stream().anyMatch(row -> "POLICY_REVOKE".equals(row.action())
                    && "Kết thúc fixture".equals(row.reason()) && row.policyVersion() == desired + 1), "Revoke reason and revision");
            require("USB_POLICY_BLOCKED".equals(desktop.event(events.content().getFirst().id()).decisionReason()), "derived block reason");
            System.out.println("PASS policy reasons and actor history through packaged HTTPS");
            desktop.revokeCredential(endpoint);
            desktop.logout();
            try {
                desktop.endpoint(endpoint);
                throw new IllegalStateException("logout left a usable session");
            } catch (CentralClient.RequestFailure expected) {
                require(expected.status() == 401, "logout status");
            }
            System.out.println("PASS Desktop HTTPS consumer against packaged Central and synthetic Agent on native Nginx");
        }
    }

    private static void verifyRevokeEvidence(CentralClient desktop, HttpClient agent, URI origin, String endpoint,
                                             String token, CentralData.Device usb) throws Exception {
        var request = HttpRequest.newBuilder(origin.resolve("/api/agent/policy")).timeout(java.time.Duration.ofSeconds(8))
                .header("X-USBShield-Protocol", "2").header("X-Endpoint-Id", endpoint).header("X-Agent-Token", token)
                .header("X-USBShield-Revoke", "1").header("X-USBShield-Enforcement", "1").GET().build();
        var pull = agent.send(request, HttpResponse.BodyHandlers.ofByteArray());
        require(pull.statusCode() == 200, "revoke policy pull");
        var snapshot = JSON.readTree(pull.body());
        long revision = snapshot.required("policyVersion").asLong();
        post(agent, origin, "/api/agent/policy/ack", endpoint, token, Map.of("appliedPolicyVersion", revision));
        require("PENDING".equals(desktop.endpointDetail(endpoint).enforcement().getFirst().status()), "ACK alone remains pending");
        var eventFilters = Map.of("endpointId", endpoint, "deviceId", usb.usbDeviceId().toString(),
                "eventType", "POLICY_REVOKE_APPLIED", "outcome", "SUCCEEDED", "q", "Áp dụng Revoke");
        var acknowledged = desktop.events(0, eventFilters);
        require(acknowledged.totalElements() == 1 && acknowledged.content().getFirst().revokeRuleAcknowledged(),
                "ACK produces a Revoke event while enforcement is pending");
        post(agent, origin, "/api/agent/policy/enforcement", endpoint, token, Map.of(
                "observedPolicyVersion", revision, "sequence", 1, "outcome", "CONFIRMED", "matched", 1, "verified", 1,
                "obligationId", snapshot.required("revokeObligations").get(0).required("id").asText(),
                "observationWindowId", snapshot.required("revokeObservation").required("id").asText()), 204);
        post(agent, origin, "/api/agent/events", endpoint, token, Map.of(
                "endpointId", endpoint, "eventId", UUID.randomUUID(), "eventType", "POLICY_APPLIED",
                "decision", "BLOCKED", "occurredAt", Instant.now().toString(),
                "device", Map.of("vendorId", usb.vendorId(), "productId", usb.productId(), "name", usb.name(), "hash", usb.hash())));
        var block = desktop.events(0, Map.of("endpointId", endpoint, "deviceId", usb.usbDeviceId().toString(),
                "eventType", "POLICY_APPLIED"));
        require(block.totalElements() == 0, "generic policy block is hidden from the USB event list");
        var revoke = desktop.events(0, eventFilters);
        require(revoke.totalElements() == 1 && "Áp dụng Revoke".equals(DesktopLabels.eventType(revoke.content().getFirst()))
                && revoke.content().getFirst().id().equals(acknowledged.content().getFirst().id()),
                "enforcement confirmation preserves the single Revoke ACK event");
        require("CONFIRMED".equals(desktop.endpointDetail(endpoint).enforcement().getFirst().status()), "current enforcement receipt");
        require(desktop.audit(0).content().stream().anyMatch(row -> endpoint.equals(row.endpointId())
                && Long.valueOf(revision).equals(row.policyVersion()) && Long.valueOf(revision).equals(row.currentAppliedRevision())
                && "CONFIRMED".equals(row.enforcementOutcome()) && Integer.valueOf(1).equals(row.enforcementVerified())),
                "same revoke revision links ACK and stored receipt in Desktop");
        System.out.println("PASS scoped policy event and revoke receipt through packaged HTTPS with synthetic Agent");
    }

    private static void verifyCredentialChange(DesktopConfiguration config, CentralClient desktop, String endpoint)
            throws Exception {
        String previous = System.getenv("P2_TEST_ADMIN_PASSWORD");
        String replacement = "fixture-" + UUID.randomUUID();
        String newUsername = "p2-renamed-admin";
        try (var peer = config.connect()) {
            peer.login("p2-synthetic-admin", previous);
            desktop.changeCredentials(new CentralData.CredentialChange(previous, newUsername, replacement));
            requireSignedOut(desktop, endpoint);
            requireSignedOut(peer, endpoint);
        }
        require(newUsername.equals(desktop.login(newUsername, replacement).username()), "sign in after credential change");
        require(endpoint.equals(desktop.endpoint(endpoint).endpointId()), "credential change retains workspace access");
        System.out.println("PASS credential change against packaged Central through Desktop HTTPS");
    }

    private static void requireSignedOut(CentralClient client, String endpoint) throws Exception {
        try {
            client.endpoint(endpoint);
            throw new IllegalStateException("credential change left a usable session");
        } catch (CentralClient.RequestFailure expected) {
            require(expected.status() == 401, "credential change forces sign-in");
        }
    }
    private static void verifyEventDateBoundary(CentralClient desktop, HttpClient agent, URI agentOrigin,
                                                String endpoint, String token, UUID install) throws Exception {
        var date = LocalDate.of(2025, 10, 16);
        var zone = ZoneId.of("Asia/Ho_Chi_Minh");
        var lastMicrosecond = Instant.parse("2025-10-16T16:59:59.999999Z");
        var nextMidnight = Instant.parse("2025-10-16T17:00:00Z");
        postEvent(agent, agentOrigin, endpoint, token, install, "CONNECTED", lastMicrosecond);
        postEvent(agent, agentOrigin, endpoint, token, install, "CONNECTED", nextMidnight);
        var allEvents = desktop.events(0, Map.of("endpointId", endpoint));
        require(allEvents.content().stream().anyMatch(event -> nextMidnight.equals(Instant.parse(event.occurredAt()))),
                "next-midnight event persisted before applying the filter");
        var filtered = desktop.events(0, Map.of("endpointId", endpoint,
                "from", date.atStartOfDay(zone).toInstant().toString(),
                "to", DesktopController.inclusiveEventEnd(date, zone).toString()));
        require(filtered.content().size() == 1 && lastMicrosecond.equals(Instant.parse(filtered.content().getFirst().occurredAt())),
                "inclusive event end retains the final microsecond and excludes next midnight");
        System.out.println("PASS event date boundary against packaged Central and PostgreSQL");
    }

    private static void postEvent(HttpClient agent, URI agentOrigin, String endpoint, String token,
                                  UUID install, String eventType, Instant occurredAt) throws Exception {
        post(agent, agentOrigin, "/api/agent/events", endpoint, token, Map.of(
                "endpointId", endpoint, "eventId", UUID.randomUUID(), "hostname", "p2-fixture-host",
                "eventType", eventType, "decision", "BLOCKED", "occurredAt", occurredAt.toString(),
                "device", Map.of("vendorId", "0951", "productId", "1666", "name", "P2 Synthetic USB", "hash", "p2-hash-" + install)));
    }

    private static void post(HttpClient client, URI origin, String path, String endpoint, String token,
                             Map<String, Object> body) throws Exception {
        post(client, origin, path, endpoint, token, body, 200);
    }

    private static void post(HttpClient client, URI origin, String path, String endpoint, String token,
                             Map<String, Object> body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(java.time.Duration.ofSeconds(8))
                .header("X-USBShield-Protocol", "2").header("Content-Type", "application/json");
        if (token != null) request.header("X-Endpoint-Id", endpoint).header("X-Agent-Token", token);
        int status = client.send(request.POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
        require(status == expected, path + " HTTP " + status);
    }
    private static void require(boolean condition, String subject) {
        if (!condition) throw new IllegalStateException("Fixture failed: " + subject);
    }
}
