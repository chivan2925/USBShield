package com.group.usbshield.desktop;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DesktopLabelsTest {
    private static final String WARNING = "Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay";

    @Test void filtersFormatControlsAndCollapsesLineBreaksWithoutChangingOrdinaryNames() {
        record Example(String raw, String visible, boolean changed) {}
        var samples = List.of(
                new Example("a\u202eb", "ab", true),
                new Example("a\u2066b\u2069", "ab", true),
                new Example("a\u200eb\u200f", "ab", true),
                new Example("a\u061cb", "ab", true),
                new Example("a\u200bb\ufeff", "ab", true),
                new Example("a\u00ad\u2060\u2064b", "ab", true),
                new Example("a" + Character.toString(0xE0061) + "b", "ab", true),
                new Example("a\u2028b", "a b", true),
                new Example("a\r\n\t\u200b\u0085\u2029b", "a b", true),
                new Example("a\u200cb", "a\u200cb", false),
                new Example("a\u200db", "a\u200db", false),
                new Example("Ma\u0301y", "Ma\u0301y", false),
                new Example("USB sao lưu", "USB sao lưu", false),
                new Example("", "", false));
        for (var example : samples) {
            String result = DesktopLabels.displayName(example.raw());
            assertEquals(example.visible(), result);
            assertEquals(example.changed(), DesktopLabels.hasHiddenControls(example.raw()));
            assertEquals(!example.raw().equals(result), DesktopLabels.hasHiddenControls(example.raw()));
        }
        assertNull(DesktopLabels.displayName(null));
        assertFalse(DesktopLabels.hasHiddenControls(null));
        assertEquals("USB: —\n" + WARNING + " (USB)\n", DesktopLabels.field("USB", "\u202e"));
        assertEquals("USB: —\n", DesktopLabels.field("USB", null));
        assertEquals("USB: —\n", DesktopLabels.field("USB", ""));
    }

    @Test void confirmationsWarnImmediatelyAfterUsbNameAndKeepIdentifiers() {
        var usb = new CentralData.Device(12L, "full-hash", "USB\u202esao lưu", "EP-1", "host",
                "0951", "1665", "serial-fixture", null, null);
        var rule = new CentralData.Rule(15L, "EP-1", "host", "full-hash", "USB\u202esao lưu",
                "0951", "1665", "serial-fixture", null);
        for (String detail : List.of(DesktopController.deviceIdentity(usb), DesktopController.ruleIdentity(rule))) {
            assertTrue(detail.startsWith("USB: USBsao lưu\n" + WARNING + " (USB)\nID máy trạm: EP-1\n"));
            assertTrue(detail.endsWith("HASH: full-hash"));
            assertFalse(detail.contains("Serial"));
        }
        assertTrue(DesktopController.deviceIdentity(usb).contains("USB ID: 12\n"));
        assertTrue(DesktopController.ruleIdentity(rule).contains("Rule ID: 15\n"));
        var normal = new CentralData.Rule(15L, "EP-1", "host", "full-hash", "USB thường",
                "0951", "1665", "serial-fixture", null);
        var normalUsb = new CentralData.Device(12L, "full-hash", "USB thường", "EP-1", "host",
                "0951", "1665", "serial-fixture", null, null);
        assertFalse(DesktopController.ruleIdentity(normal).contains(WARNING));
        assertFalse(DesktopController.deviceIdentity(normalUsb).contains(WARNING));
    }

    @Test void auditNamesUseTheExistingFallbackWhenFormatCharactersDisappear() {
        var audit = audit("POLICY_ALLOW", "42", "EP-1", "full-hash", "\u202e\u200b", "\ufeff");
        assertEquals("EP-1", DesktopLabels.auditWorkstation(audit));
        assertEquals("USB chưa có tên (full-hash)", DesktopLabels.auditUsb(audit));
    }

    @Test void enforcementDetailWarnsBesideTheAgentFailureText() {
        var report = new CentralData.Enforcement("full-hash", 2, "FAILED", null, null, 1, 0, "lỗi\u202e thử");
        var detail = new CentralData.EndpointDetail(null, List.of(report));
        var text = DesktopController.enforcementText(detail, null, Instant.EPOCH);
        assertTrue(text.contains("Lỗi: lỗi thử\n" + WARNING + " (Lỗi)\n"));
    }

    @Test void detailFieldsKeepWarningsNextToTheCorrespondingReportedValues() {
        var house = reportedEndpoint();
        var usbEvent = reportedEvent();
        var rule = new CentralData.Rule(15L, "EP-1", house.hostname(), "full-hash", usbEvent.device().name(),
                "0951", "1665", "seri\u202eal", null);
        var audit = new CentralData.Audit("fixture-admin", "POLICY_REVOKE", "42", null, house.endpointId(), "full-hash",
                2L, null, null, "FAILED", null, 1, 0, "kh\u202eông rõ", "SUCCEEDED", "má\u202ey", "U\u202eSB");

        assertWarns(DesktopController.ruleDetailText(rule), "Serial", "serial");
        var auditText = DesktopController.auditDetailText(audit);
        assertWarns(auditText, "Máy trạm", "máy");
        assertWarns(auditText, "USB", "USB");
        assertWarns(auditText, "Lỗi", "không rõ");
        var endpoint = DesktopController.endpointSummary(house, "Hoạt động");
        assertWarns(endpoint, "Tên máy", "host");
        assertWarns(endpoint, "Hệ điều hành", "Ubuntu");
        assertWarns(endpoint, "Người dùng Ubuntu", "user");
        var event = DesktopController.eventDetailText(usbEvent);
        assertWarns(event, "Máy trạm", "host");
        assertWarns(event, "USB", "USB");
        assertWarns(event, "Người dùng", "user");
        assertWarns(event, "Loại phiên", "wayland");
        assertWarns(event, "Seat", "seat0");
        assertTrue(event.contains("HASH: full-hash\n"));
    }

    @Test void cellsForEveryPageFilterNamesWithoutWarningRows() {
        var endpoint = reportedEndpoint();
        var event = reportedEvent();
        var device = new CentralData.Device(12L, "full-hash", "U\u202eSB", "EP-1", endpoint.hostname(),
                "0951", "1665", "seri\u202eal", "blocked", null);
        var rule = new CentralData.Rule(15L, "EP-1", endpoint.hostname(), "full-hash", "U\u202eSB",
                "0951", "1665", "seri\u202eal", null);
        var audit = audit("POLICY_ALLOW", "42", "EP-1", "full-hash", "ho\u202est", "U\u202eSB");
        var endpointCells = DesktopController.endpointCells(endpoint, "Hoạt động");
        var deviceCells = DesktopController.deviceCells(device);
        var ruleCells = DesktopController.ruleCells(rule);
        // Both Recent Activity on the dashboard and the full Events page use eventCells.
        var eventCells = DesktopController.eventCells(event);
        var auditCells = DesktopController.auditCells(audit);
        assertEquals(List.of("host", "Ubuntu", "user"),
                List.of(endpointCells.get(0), endpointCells.get(3), endpointCells.get(4)));
        assertEquals(List.of("USB", "host", "0951:1665", "serial"), deviceCells.subList(0, 4));
        assertEquals(List.of("USB", "host", "0951:1665", "serial"), ruleCells.subList(0, 4));
        assertEquals(List.of("host", "USB", "user"), eventCells.subList(3, 6));
        assertEquals(List.of("host", "USB"), auditCells.subList(4, 6));
        for (var row : List.of(endpointCells, deviceCells, ruleCells, eventCells, auditCells)) {
            assertFalse(row.stream().anyMatch(value -> value.contains(WARNING) || value.contains("\u202e")));
        }
    }

    private static void assertWarns(String detail, String label, String value) {
        assertTrue(detail.contains(label + ": " + value + "\n" + WARNING + " (" + label + ")\n"), detail);
    }

    private static CentralData.Endpoint reportedEndpoint() {
        return new CentralData.Endpoint("EP-1", "ho\u202est", null, "Ubun\u202etu", "us\u202eer",
                "ONLINE", null, 3L, 2L, "HEALTHY", null, false, null, null);
    }

    private static CentralData.Event reportedEvent() {
        var device = new CentralData.EventDevice("U\u202eSB", "full-hash", "0951", "1665", null);
        return new CentralData.Event(1L, "EP-1", "ho\u202est", "us\u202eer", 1000L, null, "way\u202eland",
                "se\u202eat0", device, "CONNECTED", "BLOCKED", null, null, null, 12L, null, false, null);
    }

    @Test void malformedEnforcementExpiryCannotDisplayVerifiedEvidence() {
        var evidence = new CentralData.Enforcement("fixture-hash", 2, "CONFIRMED", null,
                "invalid-instant", 1, 1, null);
        var snapshot = new CentralData.EndpointDetail(null, List.of(evidence));
        String detail = DesktopController.enforcementText(snapshot, null, Instant.EPOCH);
        assertTrue(detail.contains("Bằng chứng đã hết hạn"));
        assertTrue(detail.contains("Hết hạn lúc: Không rõ thời điểm"));
        assertFalse(detail.contains("Đã xác minh chặn"));
    }

    @Test void auditWorkstationChoosesTheCurrentNameOrAnEndpointIdentifier() {
        assertEquals("Máy sao lưu", DesktopLabels.auditWorkstation(
                audit("POLICY_ALLOW", "another-target", "EP-OLD", null, "Máy sao lưu", null)));
        assertEquals("EP-OLD", DesktopLabels.auditWorkstation(
                audit("POLICY_ALLOW", "another-target", "EP-OLD", null, " ", null)));
        for (String action : List.of("ENDPOINT_SLOT_CREATED", "ENROLLMENT_TICKET_ISSUED",
                "ENDPOINT_CREDENTIAL_REVOKED")) {
            assertEquals("EP-SLOT", DesktopLabels.auditWorkstation(audit(action, "EP-SLOT", null, null, null, null)));
        }
        assertEquals("—", DesktopLabels.auditWorkstation(audit("ADMIN_CREATED", "12", null, null, null, null)));
        assertEquals("—", DesktopLabels.auditWorkstation(
                audit("ENROLLMENT_TICKET_ISSUED", "—", null, null, null, null)));
    }

    @Test void auditUsbShortensOnlyTheFallbackHash() {
        assertEquals("USB sao lưu", DesktopLabels.auditUsb(
                audit("POLICY_ALLOW", "42", null, "0123456789abcdef", null, "USB sao lưu")));
        assertEquals("USB chưa có tên (0123456789ab…)", DesktopLabels.auditUsb(
                audit("POLICY_ALLOW", "42", null, "0123456789abcdef", null, " ")));
        assertEquals("USB chưa có tên (short-hash)", DesktopLabels.auditUsb(
                audit("POLICY_ALLOW", "42", null, "short-hash", null, null)));
        assertEquals("—", DesktopLabels.auditUsb(audit("ADMIN_CREATED", "12", null, null, null, null)));
    }

    @Test void auditNamesStayOnOneLineAndUseFallbackWhenOnlySeparatorsRemain() {
        assertEquals("Máy sao lưu", DesktopLabels.auditWorkstation(
                audit("POLICY_ALLOW", "42", "EP-1", null, "Máy\r\nsao lưu", null)));
        assertEquals("USB sao lưu", DesktopLabels.auditUsb(
                audit("POLICY_ALLOW", "42", "EP-1", "short-hash", null, "USB\u2028sao lưu")));
        assertEquals("EP-1", DesktopLabels.auditWorkstation(
                audit("POLICY_ALLOW", "42", "EP-1", null, "\u0085\u2029", null)));
    }

    private static CentralData.Audit audit(String action, String targetId, String endpointId, String deviceHash,
                                           String endpointName, String deviceName) {
        return new CentralData.Audit("fixture-admin", action, targetId, null, endpointId, deviceHash,
                null, null, null, null, null, null, null, null, "SUCCEEDED", endpointName, deviceName);
    }
}
