package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.agent.config.AgentProperties;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.sync.dto.EnforcementReport;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.sync.dto.PolicyResponse.RevokeObligation;
import com.group.usbshield.agent.sync.dto.PolicyResponse.RevokeObservation;
import com.group.usbshield.agent.sync.dto.WhitelistedDeviceDto;
import com.group.usbshield.agent.system.SystemInfoProvider;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.group.usbshield.agent.sync.AdminServerClient.EnforcementDelivery.*;
import static com.group.usbshield.agent.usbguard.AttachedStorageRevoke.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyEnforcementRecoveryTest {
    private static final String ENDPOINT = "EP-1";
    private static final String TOKEN = "fixture-token";
    private static final String HASH = "RevokedHash";
    private static final UUID OBLIGATION = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID WINDOW = UUID.fromString("00000000-0000-4000-8000-000000000002");
    @TempDir Path data;
    private final ObjectMapper json = new ObjectMapper();
    private final AdminServerClient server = mock(AdminServerClient.class);
    private final UsbGuardGateway rules = mock(UsbGuardGateway.class);
    private final Session backend = mock(Session.class);
    private final Attachment before = new Attachment("first-connection", HASH, StorageClass.MASS_STORAGE, false);
    private final Attachment after = new Attachment("first-connection", HASH, StorageClass.MASS_STORAGE, true);

    @BeforeEach void prepare() throws IOException {
        Files.writeString(data.resolve("endpoint.json"), """
                {"endpointId":"EP-1","agentToken":"fixture-token","currentPolicyVersion":1}
                """);
        when(rules.applyWhitelist(anyList())).thenReturn(true);
        when(server.acknowledgePolicy(eq(ENDPOINT), eq(TOKEN), any()))
                .thenReturn(Optional.of(new AdminServerClient.Acknowledgment(false)));
        when(backend.observe()).thenReturn(List.of(before), List.of(after));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ruleFailureStillBlocksAttachedRevokedUsbWithoutAck(boolean throwsDuringReconcile) throws Exception {
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenReturn(Optional.of(snapshot(3, WINDOW, 2, true)));
        if (throwsDuringReconcile) {
            when(rules.applyWhitelist(List.of())).thenThrow(new IllegalStateException("rules unavailable"));
        } else {
            when(rules.applyWhitelist(List.of())).thenReturn(false);
        }
        var manager = manager();
        var registration = manager.getCurrentRegistration();
        long previous = registration.getCurrentPolicyVersion();
        var helper = new AttachedStorageRevoke(() -> backend);
        var service = new PolicySyncService(server, rules, manager, null, new RevokeSync(helper, manager, server));

        assertFalse(service.syncPolicy(registration));

        verify(backend).block(before);
        verify(server, never()).acknowledgePolicy(any(), any(), any());
        verify(server, never()).reportEnforcement(any(), any(), any());
        assertEquals(previous, registration.getCurrentPolicyVersion());
    }

    @Test void persistsResultBeforeSendingAndReplaysExactReportAfterRestart() throws Exception {
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenReturn(Optional.of(snapshot(3, WINDOW, 2, true)));
        var outbound = ArgumentCaptor.forClass(EnforcementReport.class);
        when(server.reportEnforcement(eq(ENDPOINT), eq(TOKEN), outbound.capture())).thenAnswer(call -> {
            EnforcementReport report = call.getArgument(2);
            var saved = json.readValue(data.resolve("endpoint.json").toFile(), EndpointRegistration.class);
            assertEquals(List.of(report), saved.getRevokeDelivery().pending());
            assertEquals(3L, saved.getCurrentPolicyVersion());
            return outbound.getAllValues().size() == 1 ? RETRY : ACCEPTED;
        });

        var initial = manager();
        var helper = new AttachedStorageRevoke(() -> backend);
        var service = new PolicySyncService(server, rules, initial, null, new RevokeSync(helper, initial, server));
        assertTrue(service.syncPolicy(initial.getCurrentRegistration(), 3, "usbdev"));
        assertEquals(Outcome.CONFIRMED, outbound.getValue().outcome());
        assertEquals("usbdev", outbound.getValue().linuxUsername());
        verify(server).acknowledgePolicy(eq(ENDPOINT), eq(TOKEN), argThat(ack -> "usbdev".equals(ack.getLinuxUsername())));
        var restored = manager();
        assertEquals(1, restored.getCurrentRegistration().getRevokeDelivery().pending().size());
        sync(restored, new AttachedStorageRevoke(() -> backend));
        assertEquals(2, outbound.getAllValues().size());
        assertEquals(outbound.getAllValues().getFirst(), outbound.getValue());
        assertTrue(manager().getCurrentRegistration().getRevokeDelivery().pending().isEmpty());

        var order = inOrder(rules, backend, server);
        order.verify(rules).applyWhitelist(List.of());
        order.verify(backend).block(before);
        order.verify(server, calls(1)).reportEnforcement(ENDPOINT, TOKEN, outbound.getValue());
        order.verify(server).acknowledgePolicy(eq(ENDPOINT), eq(TOKEN), any());
        verify(backend, times(4)).observe();
        verify(backend).block(before);
    }

    @Test void successfulEvidenceIsNotReobservedForTheSameWindow() {
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenReturn(Optional.of(snapshot(3, WINDOW, 2, true)));
        when(server.reportEnforcement(eq(ENDPOINT), eq(TOKEN), any())).thenReturn(ACCEPTED);
        var manager = manager();
        var helper = mock(AttachedStorageRevoke.class);
        when(helper.block(HASH)).thenReturn(new AttachedStorageRevoke.Result(Outcome.CONFIRMED, 1, 1, null));
        var insertions = new com.group.usbshield.agent.usbguard.UsbInsertionTracker();
        var service = new PolicySyncService(server, rules, manager, null, new RevokeSync(helper, manager, server, insertions));
        assertTrue(service.syncPolicy(manager.getCurrentRegistration()));
        assertTrue(service.syncPolicy(manager.getCurrentRegistration()));
        verify(helper).block(HASH);
        verify(server).reportEnforcement(eq(ENDPOINT), eq(TOKEN), any());
        insertions.inserted(HASH);
        assertTrue(service.syncPolicy(manager.getCurrentRegistration()));
        verify(helper, times(2)).block(HASH);
        verify(server, times(2)).reportEnforcement(eq(ENDPOINT), eq(TOKEN), any());
        service.recheckRevokeAfterReconnect();
        assertTrue(service.syncPolicy(manager.getCurrentRegistration()));
        verify(helper, times(3)).block(HASH);
        verify(server, times(3)).reportEnforcement(eq(ENDPOINT), eq(TOKEN), any());
    }

    @Test void changedLiveEvidenceAfterRestartUsesNewSequenceWithinTheSameWindow() throws Exception {
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenReturn(Optional.of(snapshot(3, WINDOW, 2, true)));
        when(backend.observe()).thenReturn(List.of(before), List.of(after)).thenReturn(List.of());
        when(server.reportEnforcement(eq(ENDPOINT), eq(TOKEN), any())).thenReturn(RETRY, ACCEPTED);
        sync(manager(), new AttachedStorageRevoke(() -> backend));
        sync(manager(), new AttachedStorageRevoke(() -> backend));

        var reports = ArgumentCaptor.forClass(EnforcementReport.class);
        verify(server, times(2)).reportEnforcement(eq(ENDPOINT), eq(TOKEN), reports.capture());
        assertEquals(List.of(Outcome.CONFIRMED, Outcome.NOT_PRESENT),
                reports.getAllValues().stream().map(EnforcementReport::outcome).toList());
        assertEquals(List.of(1L, 2L), reports.getAllValues().stream().map(EnforcementReport::sequence).toList());
        verify(backend).block(before);
    }

    @Test void rotatesObservationThenDiscardsSupersededResultsWithoutBlockingAgain() throws Exception {
        var newWindow = UUID.randomUUID();
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenReturn(
                Optional.of(snapshot(3, WINDOW, 2, true)),
                Optional.of(snapshot(3, newWindow, 2, true)),
                Optional.of(snapshot(4, UUID.randomUUID(), 2, false)));
        when(backend.observe()).thenReturn(List.of(before), List.of(after), List.of(after), List.of(after));
        when(server.reportEnforcement(eq(ENDPOINT), eq(TOKEN), any())).thenReturn(RETRY);

        var manager = manager();
        var helper = new AttachedStorageRevoke(() -> backend);
        sync(manager, helper);
        sync(manager, helper);
        sync(manager, helper);

        var reports = ArgumentCaptor.forClass(EnforcementReport.class);
        verify(server, times(2)).reportEnforcement(eq(ENDPOINT), eq(TOKEN), reports.capture());
        assertEquals(List.of(WINDOW, newWindow), reports.getAllValues().stream().map(EnforcementReport::observationWindowId).toList());
        assertEquals(List.of(1L, 2L), reports.getAllValues().stream().map(EnforcementReport::sequence).toList());
        verify(backend, times(4)).observe();
        verify(backend).block(before);
        verify(rules).applyWhitelist(List.of(HASH));
        assertTrue(manager().getCurrentRegistration().getRevokeDelivery().pending().isEmpty());
    }

    @Test void resumesWithPendingObligationsWhenEachWindowExpiresBeforeTheTail() throws Exception {
        var ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var obligations = List.of(new RevokeObligation(ids.get(0).toString(), "AAA", 3L),
                new RevokeObligation(ids.get(1).toString(), "BBB", 3L),
                new RevokeObligation(ids.get(2).toString(), "CCC", 3L));
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenAnswer(call -> {
            var policy = snapshot(3, UUID.randomUUID(), 2, true);
            policy.setRevokeObligations(obligations);
            return Optional.of(policy);
        });
        when(backend.observe()).thenReturn(List.of());
        var seenWindows = new HashSet<UUID>();
        var accepted = new ArrayList<UUID>();
        when(server.reportEnforcement(eq(ENDPOINT), eq(TOKEN), any())).thenAnswer(call -> {
            EnforcementReport report = call.getArgument(2);
            if (!seenWindows.add(report.observationWindowId())) return WINDOW_EXPIRED;
            if (accepted.isEmpty()) verify(backend, times(obligations.size())).observe();
            accepted.add(report.obligationId());
            return ACCEPTED;
        });

        var helper = new AttachedStorageRevoke(() -> backend);
        sync(manager(), helper);
        sync(manager(), helper);
        sync(manager(), helper);

        assertEquals(ids, accepted);
        verify(backend, times(9)).observe();
        verify(server, times(6)).reportEnforcement(eq(ENDPOINT), eq(TOKEN), any());
    }

    @Test void largeBatchCanSendADurableReceiptWhileStillCheckingLocalUsb() throws Exception {
        var hashes = List.of("AAAA", "BBBB", "CCCC", "DDDD", "EEEE");
        var ids = hashes.stream().map(hash -> UUID.randomUUID()).toList();
        var obligations = java.util.stream.IntStream.range(0, hashes.size())
                .mapToObj(i -> new RevokeObligation(ids.get(i).toString(), hashes.get(i), 3L)).toList();
        var policy = snapshot(3, WINDOW, 2, true);
        policy.setRevokeObligations(obligations);
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenReturn(Optional.of(policy));

        var helper = mock(AttachedStorageRevoke.class);
        var unavailable = new Result(Outcome.FAILED, 0, 0, Failure.BACKEND_UNAVAILABLE);
        var firstSendStarted = new CountDownLatch(1);
        var lastCheckEntered = new CountDownLatch(1);
        when(helper.block(anyString())).thenReturn(unavailable);
        when(helper.block("EEEE")).thenAnswer(call -> {
            lastCheckEntered.countDown();
            assertTrue(firstSendStarted.await(5, TimeUnit.SECONDS), "first receipt must start before the last native check ends");
            return unavailable;
        });
        when(server.reportEnforcement(eq(ENDPOINT), eq(TOKEN), any())).thenAnswer(call -> {
            EnforcementReport report = call.getArgument(2);
            if (!ids.getFirst().equals(report.obligationId())) return WINDOW_EXPIRED;
            assertTrue(lastCheckEntered.await(5, TimeUnit.SECONDS), "local checks must continue before HTTPS responds");
            var saved = json.readValue(data.resolve("endpoint.json").toFile(), EndpointRegistration.class);
            assertTrue(saved.getRevokeDelivery().pending().contains(report));
            firstSendStarted.countDown();
            return ACCEPTED;
        });

        sync(manager(), helper);

        verify(helper).block("EEEE");
        var durable = manager().getCurrentRegistration().getRevokeDelivery().pending();
        assertEquals(ids.subList(1, ids.size()), durable.stream().map(EnforcementReport::obligationId).toList());
    }

    @Test void springWiresTheHelperAndReportsUnavailableWhenThereIsNoNativeBackend() throws Exception {
        var manager = manager();
        when(server.fetchPolicy(ENDPOINT, TOKEN)).thenReturn(Optional.of(snapshot(3, WINDOW, 2, true)));
        when(server.reportEnforcement(eq(ENDPOINT), eq(TOKEN), any())).thenReturn(ACCEPTED);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(EndpointManager.class, () -> manager);
            context.registerBean(AdminServerClient.class, () -> server);
            context.registerBean(UsbGuardGateway.class, () -> rules);
            context.registerBean(UsbGuardHealthProbe.class, () -> mock(UsbGuardHealthProbe.class));
            context.register(AttachedStorageRevoke.class, com.group.usbshield.agent.usbguard.UsbInsertionTracker.class,
                    FileActivityEvidence.class, FileMonitorState.class, RevokeSync.class, PolicySyncService.class);
            context.refresh();
            assertTrue(context.getBean(PolicySyncService.class).syncPolicy(manager.getCurrentRegistration()));
        }
        verify(server).reportEnforcement(eq(ENDPOINT), eq(TOKEN),
                eq(new EnforcementReport(OBLIGATION, 3, WINDOW, 1, Outcome.FAILED, 0, 0, Failure.BACKEND_UNAVAILABLE, null)));
    }

    private void sync(EndpointManager manager, AttachedStorageRevoke helper) {
        var service = new PolicySyncService(server, rules, manager, null, new RevokeSync(helper, manager, server));
        assertTrue(service.syncPolicy(manager.getCurrentRegistration()));
    }

    private EndpointManager manager() {
        var properties = new AgentProperties();
        properties.setDataDir(data.toString());
        var manager = new EndpointManager(properties, mock(SystemInfoProvider.class), server, json);
        manager.init();
        return manager;
    }

    private static PolicyResponse snapshot(long version, UUID window, long generation, boolean revoked) {
        return PolicyResponse.builder().policyVersion(version).revokeContract(1)
                .whitelistedDevices(revoked ? List.of() : List.of(WhitelistedDeviceDto.builder().deviceHash(HASH).build()))
                .revokeObligations(revoked ? List.of(new RevokeObligation(OBLIGATION.toString(), HASH, 3L)) : List.of())
                .revokeObservation(new RevokeObservation(window.toString(), generation)).build();
    }
}
