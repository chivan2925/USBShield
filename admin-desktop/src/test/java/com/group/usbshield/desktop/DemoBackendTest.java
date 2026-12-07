package com.group.usbshield.desktop;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DemoBackendTest {
    @Test void fileActivityDemoFiltersFoldersAndChangesDesiredMonitorState() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            var rows = demo.fileActivity(0, java.util.Map.of()).content();
            assertEquals(15, rows.size());
            for (String state : java.util.List.of("ACTIVE", "DONE", "INCOMPLETE", "INTERRUPTED", "UNKNOWN")) {
                var filtered = demo.fileActivity(0, java.util.Map.of("state", state)).content();
                assertFalse(filtered.isEmpty());
                assertTrue(filtered.stream().allMatch(r -> state.equals(r.state())));
            }
            for (String direction : java.util.List.of("HOST_TO_USB", "USB_TO_HOST", "READ", "EXEC", "ON_USB")) {
                var filtered = demo.fileActivity(0, java.util.Map.of("direction", direction)).content();
                assertFalse(filtered.isEmpty());
                assertTrue(filtered.stream().allMatch(r -> direction.equals(r.direction())));
            }
            var folder = demo.fileActivity(0, java.util.Map.of("q", "kế hoạch.txt")).content().getFirst();
            assertEquals("COPY_DIRECTORY", folder.operation());
            assertEquals(3, demo.fileActivityDetail(folder.id()).children().size());
            assertEquals(folder.id(), demo.fileActivity(0, java.util.Map.of("q", "kế hoạch.txt",
                    "endpointId", folder.endpointId(), "deviceHash", folder.deviceHash(),
                    "from", folder.occurredAt(), "to", folder.occurredAt())).content().getFirst().id());
            var endpoint = demo.endpoint(folder.endpointId());
            assertTrue(endpoint.fileMonitorEnabled());
            demo.setFileMonitor(endpoint.endpointId(), false, "Tạm dừng", endpoint.policyVersion(), java.util.UUID.randomUUID());
            assertFalse(demo.endpoint(endpoint.endpointId()).fileMonitorEnabled());
            assertEquals("ON", demo.endpoint(endpoint.endpointId()).fileMonitorReported());
            assertEquals(409, assertThrows(DesktopBackend.RequestFailure.class, () ->
                    demo.setFileMonitor(endpoint.endpointId(), true, "Bật lại", endpoint.policyVersion(),
                            java.util.UUID.randomUUID())).status());
        }
    }
    @Test void demoFilterSemanticsMatchTheAdminPages() throws Exception {
        var now = Instant.parse("2026-12-06T12:00:00Z");
        var oneSecond = new CentralData.DateRange(now, now.plusSeconds(1));
        var previousSecond = new CentralData.DateRange(now.minusSeconds(1), now);
        var all = CentralData.DateRange.ALL;
        var ruleTime = now.minusSeconds(6300);
        try (var demo = new DemoBackend(Clock.fixed(now, ZoneOffset.UTC))) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            for (String search : List.of(" BUNTU-A-1 ", "demo-a-1", "192.0.2.20")) {
                assertEquals(1, demo.endpoints(0, search, "online").totalElements(), search);
            }
            assertEquals(5, demo.endpoints(0, "24.04", "").totalElements());
            assertEquals(1, demo.endpoints(0, "", "", oneSecond).totalElements());
            assertEquals(0, demo.endpoints(0, "", "", previousSecond).totalElements());

            record Case(String filter, long matches) {}
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> {
                        for (var example : List.of(new Case("0951 1665", 20), new Case("DEMO-A-1", 4),
                                new Case("USB MẪU 1", 11), new Case("fixture-A-usb-20", 1), new Case("%", 0))) {
                            assertEquals(example.matches(), demo.devices(0, example.filter(), "", "").totalElements(), example.filter());
                        }
                        assertEquals(0, demo.devices(0, "", "ep-demo-a-1", "").totalElements());
                        assertEquals(1, demo.devices(0, "", "EP-DEMO-A-1", "allowed", 1L, oneSecond).totalElements());
                        assertEquals(0, demo.devices(0, "", "", "", null, previousSecond).totalElements());
                    },
                    () -> {
                        for (String search : List.of("TURE-A-USB-1", "A-DEMO-1", "USB MẪU 1")) {
                            assertEquals(1, demo.whitelist(0, search, "EP-DEMO-A-1").totalElements(), search);
                        }
                        assertEquals(2, demo.whitelist(0, "untu-a-1", "").totalElements());
                        assertEquals(0, demo.whitelist(0, "", "ep-demo-a-1").totalElements());
                        assertEquals(0, demo.whitelist(0, "", "EP-DEMO-A-1", "FIXTURE-A-USB-1").totalElements());
                        assertEquals(1, demo.whitelist(0, "", "EP-DEMO-A-1", "fixture-A-usb-1",
                                new CentralData.DateRange(ruleTime, ruleTime.plusSeconds(1))).totalElements());
                        assertEquals(0, demo.whitelist(0, "", "", "",
                                new CentralData.DateRange(ruleTime.minusSeconds(1), ruleTime)).totalElements());
                    },
                    () -> {
                        for (var example : List.of(
                                Map.entry(Map.of("endpointId", "ep-demo-a-1"), 0L),
                                Map.entry(Map.of("endpoint", "BUNTU-A-1"), 16L),
                                Map.entry(Map.of("linuxUsername", "lab-use"), 0L),
                                Map.entry(Map.of("username", "AB-USE"), 80L),
                                Map.entry(Map.of("device", "01"), 4L),
                                Map.entry(Map.of("device", "1"), 44L),
                                Map.entry(Map.of("q", "01"), 4L),
                                Map.entry(Map.of("q", "ĐÃ RÚT"), 22L),
                                Map.entry(Map.of("deviceId", "1"), 4L),
                                Map.entry(Map.of("outcome", "SUCCEEDED", "eventType", "POLICY_ALLOW_APPLIED"), 8L),
                                Map.entry(Map.of("decision", "DETECTED"), 0L),
                                Map.entry(Map.of("from", now.toString(), "to", now.toString()), 1L))) {
                            assertEquals(example.getValue(), demo.events(0, example.getKey()).totalElements(), example.getKey().toString());
                        }
                    });
        }
    }

    @Test void searchesTheVisiblePolicyEventCodes() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            assertAll(
                    () -> assertEquals(8, demo.events(0, Map.of("q", "POLICY_ALLOW_APPLIED")).totalElements()),
                    () -> assertEquals(8, demo.events(0, Map.of("q", "POLICY_REVOKE_APPLIED")).totalElements()),
                    () -> assertEquals(0, demo.events(0, Map.of("q", "POLICY_APPLIED")).totalElements()),
                    () -> assertEquals(0, demo.events(0, Map.of("eventType", "POLICY_APPLIED")).totalElements()));
        }
    }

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
            var outcomes = new HashSet<String>();
            for (var endpoint : demo.endpoints(0, "", "").content()) {
                demo.endpointDetail(endpoint.endpointId()).enforcement().forEach(r -> outcomes.add(r.status()));
            }
            assertEquals(Set.of("PENDING", "CONFIRMED", "FAILED", "NOT_PRESENT"), outcomes);

            demo.login("demo-audit", DemoBackend.PASSWORD);
            assertEquals(2, demo.endpoints(0, "", "").totalElements());
            assertTrue(demo.devices(0, "", "EP-DEMO-A-1", "", 1L).content().isEmpty());
            assertTrue(demo.events(0, Map.of("endpointId", "EP-DEMO-A-1")).content().isEmpty());
        }
    }

    @Test void auditResolvesNamesFromTheSignedInDemoAccount() throws Exception {
        try (var demo = new DemoBackend()) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            var policy = demo.audit(0).content().getFirst();
            assertEquals("ubuntu-a-4", policy.endpointName());
            assertEquals("USB mẫu 9", policy.deviceName());
            assertTrue(demo.audit(0).content().stream().anyMatch(row ->
                    row.deviceHash() != null && row.deviceName() == null && "ubuntu-a-1".equals(row.endpointName())));

            var slot = demo.allocateSlot(UUID.randomUUID(), "demo-audit-new-host");
            var slotAudit = demo.audit(0).content().getFirst();
            assertEquals("ENDPOINT_SLOT_CREATED", slotAudit.action());
            assertEquals(slot.endpointId(), slotAudit.targetId());
            assertEquals("demo-audit-new-host", slotAudit.endpointName());
            assertNull(slotAudit.endpointId());
            assertNull(slotAudit.currentAppliedRevision());
            assertNull(slotAudit.deviceName());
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

}
