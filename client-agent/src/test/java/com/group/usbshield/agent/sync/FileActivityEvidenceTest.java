package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke;
import com.group.usbshield.agent.usbguard.UsbDeviceInfo;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import com.group.usbshield.agent.usbguard.UsbInsertionTracker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;

import static com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Failure.BACKEND_UNAVAILABLE;
import static com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class FileActivityEvidenceTest {
    private final Instant now = Instant.parse("2026-12-07T01:00:00.900Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final UsbGuardGateway guard = mock(UsbGuardGateway.class);
    private final ArrayDeque<Runnable> snapshots = new ArrayDeque<>();
    private final FileActivityEvidence evidence = new FileActivityEvidence(guard, clock, snapshots::addLast);

    @Test
    void usesRememberedStartHashAndExplicitRemoveWithinTheHelperClockWindow() {
        var device = device("KnownHash", "block");
        assertThat(device.physicalPort()).isEqualTo("1-2");
        var id = UUID.randomUUID().toString();
        assertThat(evidence.attribute(record("START", id, now, false), List.of(device)).hash()).isEqualTo("KnownHash");
        evidence.unplugged(device, now);
        var finish = record("FINISH", id, Instant.parse("2026-12-07T00:59:55Z"), false);
        assertThat(evidence.attribute(finish, List.of())).isEqualTo(new FileActivityEvidence.Attribution("KnownHash", "UNPLUGGED"));
        finish.put("occurredAt", "2026-12-07T00:59:54Z");
        assertThat(evidence.attribute(finish, List.of())).isEqualTo(new FileActivityEvidence.Attribution("KnownHash", null));
        finish.put("occurredAt", "2026-12-07T01:00:00Z");
        finish.put("transferId", UUID.randomUUID().toString());
        assertThat(evidence.attribute(finish, List.of())).isEqualTo(new FileActivityEvidence.Attribution("KnownHash", "UNPLUGGED"));
        ((ObjectNode) finish.get("device")).put("ambiguous", true);
        assertThat(evidence.attribute(finish, List.of())).isEqualTo(new FileActivityEvidence.Attribution("UNKNOWN", null));
    }

    @Test
    void confirmedRevokeTakesPrecedenceAndAnAmbiguousLiveMatchStaysUnknown() {
        var known = device("KnownHash", "block");
        var other = device("AnotherHash", "block");
        evidence.unplugged(known, now);
        var pass = pass();
        pass.blocked("KnownHash", pass.starting("KnownHash"), new AttachedStorageRevoke.Result(CONFIRMED, 1, 1, null));
        when(guard.listDevices()).thenReturn(List.of(known));
        pass.passFinished();
        snapshots.removeFirst().run();
        var finish = record("FINISH", UUID.randomUUID().toString(), now, false);
        assertThat(evidence.attribute(finish, List.of())).isEqualTo(new FileActivityEvidence.Attribution("KnownHash", "REVOKED"));
        assertThat(evidence.attribute(finish, List.of(known, other))).isEqualTo(new FileActivityEvidence.Attribution("UNKNOWN", null));
        evidence.unplugged(other, now);
        assertThat(evidence.attribute(finish, List.of()).hash()).isEqualTo("UNKNOWN");
    }

    @Test
    void attributesAnInterruptedUsbToHostCopyToConfirmedRevoke() {
        var revoked = device("KnownHash", "block");
        var pass = pass();
        pass.blocked("KnownHash", pass.starting("KnownHash"), new AttachedStorageRevoke.Result(CONFIRMED, 1, 1, null));
        when(guard.listDevices()).thenReturn(List.of(revoked));
        pass.passFinished();
        snapshots.removeFirst().run();

        var incoming = record("OP", UUID.randomUUID().toString(), now, false)
                .put("operation", "COPY").put("direction", "USB_TO_HOST").put("evidence", "INFERRED");
        assertThat(evidence.attribute(incoming, List.of()))
                .isEqualTo(new FileActivityEvidence.Attribution("KnownHash", "REVOKED"));
    }

    @Test
    void aNewAttachmentOfTheSameHashCannotInheritAnOlderRevoke() {
        var endpoint = EndpointRegistration.builder().endpointId("fixture").agentToken("test-token").build();
        var endpoints = mock(EndpointManager.class);
        var server = mock(AdminServerClient.class);
        var helper = mock(AttachedStorageRevoke.class);
        var insertions = new UsbInsertionTracker();
        when(endpoints.getCurrentRegistration()).thenReturn(endpoint);
        when(endpoints.storeRevokeDelivery(eq(endpoint), any())).thenReturn(true);
        when(server.reportEnforcement(any(), any(), any())).thenReturn(AdminServerClient.EnforcementDelivery.ACCEPTED);
        when(helper.block("KnownHash")).thenReturn(new AttachedStorageRevoke.Result(CONFIRMED, 1, 1, null));
        when(guard.listDevices()).thenReturn(List.of(device("KnownHash", "block")));
        var policy = PolicySnapshot.read("fixture", PolicyResponse.builder().policyVersion(2L).whitelistedDevices(List.of())
                .revokeContract(1).revokeObligations(List.of(
                        new PolicyResponse.RevokeObligation(UUID.randomUUID().toString(), "KnownHash", 2L)))
                .revokeObservation(new PolicyResponse.RevokeObservation(UUID.randomUUID().toString(), 1L)).build(), 1);
        var sync = new RevokeSync(helper, endpoints, server, insertions, evidence);
        sync.reconcile(endpoint, policy, "fixture");
        assertThat(snapshots).hasSize(1);
        insertions.inserted("KnownHash");
        snapshots.removeFirst().run();
        var finish = record("FINISH", UUID.randomUUID().toString(), now, false);
        assertThat(evidence.attribute(finish, List.of())).isEqualTo(new FileActivityEvidence.Attribution("UNKNOWN", null));
    }

    @Test
    void failedMatchedAndNotPresentDoNotRequestSnapshots() {
        var pass = pass();
        pass.blocked("KnownHash", pass.starting("KnownHash"), new AttachedStorageRevoke.Result(FAILED, 1, 0, BACKEND_UNAVAILABLE));
        pass.blocked("AnotherHash", pass.starting("AnotherHash"), new AttachedStorageRevoke.Result(NOT_PRESENT, 0, 0, null));
        pass.passFinished();
        assertThat(snapshots).isEmpty();
        verifyNoInteractions(guard);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void snapshotFailureCannotDelayBlocksOrEnforcementReports(boolean offline) {
        var endpoint = EndpointRegistration.builder().endpointId("fixture").agentToken("test-token").build();
        var endpoints = mock(EndpointManager.class);
        var server = mock(AdminServerClient.class);
        var helper = mock(AttachedStorageRevoke.class);
        when(endpoints.getCurrentRegistration()).thenReturn(endpoint);
        when(endpoints.storeRevokeDelivery(eq(endpoint), any())).thenReturn(true);
        when(server.reportEnforcement(any(), any(), any())).thenReturn(AdminServerClient.EnforcementDelivery.ACCEPTED);
        when(helper.block(anyString())).thenReturn(new AttachedStorageRevoke.Result(CONFIRMED, 1, 1, null));
        when(guard.listDevices()).thenThrow(new UnsupportedOperationException());
        var policy = PolicySnapshot.read("fixture", PolicyResponse.builder().policyVersion(2L).whitelistedDevices(List.of())
                .revokeContract(1).revokeObligations(List.of(
                        new PolicyResponse.RevokeObligation(UUID.randomUUID().toString(), "AnotherHash", 2L),
                        new PolicyResponse.RevokeObligation(UUID.randomUUID().toString(), "KnownHash", 2L)))
                .revokeObservation(new PolicyResponse.RevokeObservation(UUID.randomUUID().toString(), 1L)).build(), 1);
        var sync = new RevokeSync(helper, endpoints, server, new UsbInsertionTracker(), evidence);
        if (offline) assertThat(sync.recoverLocally(endpoint, policy)).isTrue();
        else sync.reconcile(endpoint, policy, "fixture");
        var order = inOrder(helper, server);
        order.verify(helper).block("AnotherHash");
        order.verify(helper).block("KnownHash");
        if (!offline) order.verify(server, times(2)).reportEnforcement(eq("fixture"), eq("test-token"), any());
        verify(guard, never()).listDevices();
        assertThat(snapshots).hasSize(1);
        snapshots.removeFirst().run();
        verify(guard).listDevices();
    }

    private static UsbDeviceInfo device(String hash, String target) {
        return new UsbDeviceInfo(1, target, "1234", "abcd", "serial", "Fixture", hash, List.of("08:06:50"), true,
                target + " id 1234:abcd name \"test \\x7f via-port\" via-port \"1-2\" hash \"" + hash + "\"");
    }

    private FileActivityEvidence.RevokePass pass() {
        var insertions = new UsbInsertionTracker();
        insertions.trackOnly(List.of("KnownHash", "AnotherHash"));
        return evidence.revokePass(insertions, () -> true);
    }

    private static ObjectNode record(String type, String transfer, Instant at, boolean ambiguous) {
        var row = new ObjectMapper().createObjectNode().put("type", type).put("transferId", transfer)
                .put("state", "INTERRUPTED").put("cause", "UNKNOWN").put("occurredAt", at.toString());
        row.putObject("device").put("port", "1-2").put("vidPid", "1234:ABCD")
                .put("serial", "serial").put("ambiguous", ambiguous);
        return row;
    }
}
