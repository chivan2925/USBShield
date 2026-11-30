package com.group.usbshield.desktop;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DemoBackendTest {
    @Test void demoRejectsAnEmptyOrUnchangedReplacementAndKeepsTheSession() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            for (String invalid : java.util.List.of(" ".repeat(12), DemoBackend.PASSWORD)) {
                var change = new CentralData.CredentialChange(DemoBackend.PASSWORD, null, invalid);
                assertEquals(400, assertThrows(DesktopBackend.RequestFailure.class,
                        () -> demo.changeCredentials(change)).status());
            }
            assertEquals(5, demo.endpoints(0, "", "").totalElements());
        }
    }

    @Test void eventAndAuditOrderingUsesTheInstantWithinTheSameSecond() throws Exception {
        var now = Instant.parse("2026-11-29T10:01:00.125Z");
        try (var demo = new DemoBackend(Clock.fixed(now, ZoneOffset.UTC))) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            String machine = "EP-DEMO-A-1";
            var usb = demo.devices(0, "", machine, "", 11L).content().getFirst();

            demo.allow(machine, usb.usbDeviceId(), "Same-second fixture", demo.endpoint(machine).policyVersion(), UUID.randomUUID());

            assertEquals(now.toString(), demo.events(0, Map.of()).content().getFirst().occurredAt());
            assertEquals("Same-second fixture", demo.audit(0).content().getFirst().reason());
        }
    }

    @Test void fixtureWorkspacesHaveSeparateHistoryAndConsistentPageLimits() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            var dashboard = demo.dashboard(Instant.EPOCH, Instant.now());
            assertEquals(3, dashboard.endpoints().onlineEndpoints());
            assertEquals(2, dashboard.endpoints().offlineEndpoints());
            assertEquals(15, dashboard.recent().size());
            assertEquals(20, demo.devices(0, "", "", "").totalElements());
            assertEquals(8, demo.whitelist(0, "", "").totalElements());
            assertEquals(80, demo.events(0, Map.of()).totalElements());
            assertEquals(35, demo.audit(0).totalElements());
            var rows = java.util.stream.IntStream.range(0, 8).mapToObj(i -> activity(demo, i))
                    .flatMap(p -> p.content().stream()).toList();
            assertEquals(120, rows.size());
            assertEquals(Set.of("HOST_TO_USB", "USB_TO_HOST", "UNKNOWN", "NOT_APPLICABLE"),
                    rows.stream().map(CentralData.FileActivity::direction).collect(java.util.stream.Collectors.toSet()));
            for (var row : rows) {
                var event = row.event();
                switch (row.direction()) {
                    case "HOST_TO_USB", "USB_TO_HOST" -> {
                        assertEquals("COPY", event.operation());
                        assertEquals("INFERRED", event.evidence());
                        assertEquals("UNKNOWN", event.result());
                        assertEquals(row.direction().startsWith("HOST") ? "HOST" : "USB", event.source().side());
                        assertNotEquals(event.source().side(), event.destination().side());
                    }
                    case "UNKNOWN" -> {
                        assertEquals("COPY", event.operation());
                        assertEquals("UNKNOWN", event.evidence());
                        assertEquals("USB", event.destination().side());
                    }
                    case "NOT_APPLICABLE" -> {
                        assertEquals("OPEN_WRITE", event.operation());
                        assertEquals("OBSERVED", event.evidence());
                        assertEquals("USB", event.destination().side());
                    }
                    default -> fail("Unexpected demo direction " + row.direction());
                }
            }
            assertFalse(demo.fileActivity(7, Map.of()).hasMore());
            var outcomes = new HashSet<String>();
            for (var endpoint : demo.endpoints(0, "", "").content()) {
                demo.endpointDetail(endpoint.endpointId()).enforcement().forEach(r -> outcomes.add(r.status()));
            }
            assertEquals(Set.of("PENDING", "CONFIRMED", "FAILED", "NOT_PRESENT"), outcomes);
            assertFalse(demo.fileMonitor("EP-DEMO-A-1").sample().volumes().isEmpty());

            demo.login("demo-audit", DemoBackend.PASSWORD);
            assertEquals(2, demo.endpoints(0, "", "").totalElements());
            assertTrue(demo.devices(0, "", "EP-DEMO-A-1", "", 1L).content().isEmpty());
            assertTrue(demo.events(0, Map.of("endpointId", "EP-DEMO-A-1")).content().isEmpty());
            assertEquals(404, assertThrows(DesktopBackend.RequestFailure.class,
                    () -> demo.fileMonitor("EP-DEMO-A-1")).status());
        }
    }

    @Test void allowTracksWhitelistWithoutChangingUsbDecisionAndRevokeRecordsIndependentEvidence() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            String id = "EP-DEMO-A-1";
            var usb = demo.devices(0, "", id, "", 11L).content().getFirst();
            var filter = Map.of("endpointId", id, "deviceId", usb.usbDeviceId().toString());
            var connections = Map.of("endpointId", id, "deviceId", usb.usbDeviceId().toString(), "eventType", "CONNECTED");
            long before = demo.events(0, connections).totalElements();
            long revision = demo.endpoint(id).policyVersion();
            demo.allow(id, usb.usbDeviceId(), "Sao lưu demo", revision, UUID.randomUUID());
            var allowed = demo.devices(0, "", id, "", usb.usbDeviceId()).content().getFirst();
            assertEquals(Boolean.TRUE, allowed.whitelisted());
            assertEquals("BLOCKED", allowed.decision());
            assertEquals("Sao lưu demo", demo.audit(0).content().getFirst().reason());
            var appliedAllow = demo.events(0, Map.of("endpointId", id, "eventType", "DEMO_ALLOW",
                    "deviceId", usb.usbDeviceId().toString())).content().getFirst();
            assertEquals("Thành công", DesktopLabels.eventResult(appliedAllow));
            assertEquals("BLOCKED", appliedAllow.decision());
            assertEquals(before, demo.events(0, connections).totalElements());

            var entry = demo.whitelist(0, "", id, usb.hash()).content().getFirst();
            demo.revoke(id, entry.id(), "Kết thúc sao lưu", revision + 1, UUID.randomUUID());
            assertEquals("BLOCKED", demo.events(0, filter).content().getFirst().decision());
            assertTrue(demo.whitelist(0, "", id, usb.hash()).content().isEmpty());
            var audit = revokeAudit(demo, id, revision + 2);
            assertEquals("Kết thúc sao lưu", audit.reason());
            assertEquals("CONFIRMED", audit.enforcementOutcome());
            assertEquals(revision + 2, audit.currentAppliedRevision());
        }
    }

    @Test void demoSearchMatchesInformationalColumnsAndKeepsStatusFiltersSeparate() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            assertEquals(3, demo.endpoints(0, "lab-user", "").totalElements());
            assertEquals(0, demo.endpoints(0, "7 / 7", "").totalElements());
            assertEquals(20, demo.devices(0, "0951:1665", "", "").totalElements());
            assertEquals(2, demo.whitelist(0, "EP-DEMO-A-1", "").totalElements());
            var failures = demo.events(0, Map.of("eventType", "DEMO_REVOKE", "outcome", "FAILED", "q", "lab-user"));
            assertEquals(1, failures.totalElements());
            assertEquals("Áp dụng Revoke", DesktopLabels.eventType(failures.content().getFirst()));
            assertEquals("Thất bại", DesktopLabels.eventResult(failures.content().getFirst()));
            assertEquals(0, demo.events(0, Map.of("q", "Thành công")).totalElements());
            var unplugged = demo.events(0, Map.of("eventType", "DISCONNECTED")).content();
            assertFalse(unplugged.isEmpty());
            assertTrue(unplugged.stream().allMatch(event -> "—".equals(DesktopLabels.eventResult(event))));
            assertEquals(0, demo.events(0, Map.of("eventType", "DISCONNECTED", "outcome", "BLOCKED")).totalElements());
            assertEquals(1, demo.fileActivity(0, Map.of("q", "/mau/nguon-8.bin")).content().size());
            assertEquals(1, demo.fileActivity(0, Map.of("q", "Ubuntu: /mau/nguon-8.bin → USB: /mau/dich-8.bin")).content().size());
            assertEquals(0, demo.fileActivity(0, Map.of("q", "Chưa xác định kết quả")).content().size());
        }
    }

    @Test void unavailableDemoUsbGuardKeepsTheDesiredChangeWithoutClaimingAnAckOrAUsbChange() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            String machine = "EP-DEMO-A-3";
            var before = demo.endpoint(machine);
            assertFalse(DemoBackend.usbGuardAvailable(before));
            var newUsb = demo.devices(0, "", machine, "", 13L).content().getFirst();
            demo.allow(machine, newUsb.usbDeviceId(), "Allow thử", before.policyVersion(), UUID.randomUUID());
            var afterAllow = demo.endpoint(machine);
            assertEquals(before.policyVersion() + 1, afterAllow.policyVersion());
            assertEquals(before.appliedPolicyVersion(), afterAllow.appliedPolicyVersion());
            var afterUsb = demo.devices(0, "", machine, "", 13L).content().getFirst();
            assertEquals(Boolean.TRUE, afterUsb.whitelisted());
            assertEquals("BLOCKED", afterUsb.decision());
            var allowEvent = demo.events(0, Map.of("endpointId", machine, "eventType", "DEMO_ALLOW",
                    "deviceId", "13")).content().getFirst();
            assertEquals("Thất bại", DesktopLabels.eventResult(allowEvent));

            var allowedUsb = demo.devices(0, "", machine, "", 3L).content().getFirst();
            var entry = demo.whitelist(0, "", machine, allowedUsb.hash()).content().getFirst();
            demo.revoke(machine, entry.id(), "Thu hồi thử", afterAllow.policyVersion(), UUID.randomUUID());
            var afterRevoke = demo.endpoint(machine);
            assertEquals(afterAllow.policyVersion() + 1, afterRevoke.policyVersion());
            assertEquals(before.appliedPolicyVersion(), afterRevoke.appliedPolicyVersion());
            assertEquals("ALLOWED", demo.devices(0, "", machine, "", 3L).content().getFirst().decision());
            var revokeEvent = demo.events(0, Map.of("endpointId", machine, "eventType", "DEMO_REVOKE",
                    "deviceId", "3")).content().getFirst();
            assertEquals("Thất bại", DesktopLabels.eventResult(revokeEvent));
            assertEquals("FAILED", revokeAudit(demo, machine, afterRevoke.policyVersion()).enforcementOutcome());
        }
    }

    @Test void applyingRevokeWithNoAttachedUsbSucceedsWhileEnforcementIsNotPresent() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            String machine = "EP-DEMO-A-1";
            var usb = demo.devices(0, "", machine, "", 16L).content().getFirst();
            assertEquals("disconnected", usb.status());
            long revision = demo.endpoint(machine).policyVersion();
            demo.allow(machine, usb.usbDeviceId(), "Allow thử", revision, UUID.randomUUID());
            var entry = demo.whitelist(0, "", machine, usb.hash()).content().getFirst();
            demo.revoke(machine, entry.id(), "Thu hồi thử", revision + 1, UUID.randomUUID());
            var event = demo.events(0, Map.of("endpointId", machine, "eventType", "DEMO_REVOKE",
                    "deviceId", "16")).content().getFirst();
            assertEquals("Thành công", DesktopLabels.eventResult(event));
            assertEquals("NOT_PRESENT", revokeAudit(demo, machine, revision + 2).enforcementOutcome());
        }
    }

    private static CentralData.Audit revokeAudit(DemoBackend demo, String workstation, long revision)
            throws DesktopBackend.RequestFailure {
        return demo.audit(0).content().stream()
                .filter(entry -> "POLICY_REVOKE".equals(entry.action()) && workstation.equals(entry.endpointId())
                        && Long.valueOf(revision).equals(entry.policyVersion()))
                .findFirst().orElseThrow();
    }

    private static CentralData.ActivityPage activity(DemoBackend demo, int page) {
        try {
            return demo.fileActivity(page, Map.of());
        } catch (DesktopBackend.RequestFailure failure) {
            throw new AssertionError(failure);
        }
    }
}
