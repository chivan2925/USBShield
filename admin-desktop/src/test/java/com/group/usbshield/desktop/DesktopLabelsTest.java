package com.group.usbshield.desktop;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DesktopLabelsTest {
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
