package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.agent.config.AgentProperties;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.sync.dto.WhitelistedDeviceDto;
import com.group.usbshield.agent.system.SystemInfoProvider;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import com.group.usbshield.agent.usbguard.UsbGuardCliGateway;
import com.group.usbshield.agent.usbguard.UsbGuardCommandRunner;
import com.group.usbshield.agent.usbguard.UsbGuardOutputParser;
import com.group.usbshield.agent.usbguard.CommandResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyCheckpointRecoveryTest {
    @TempDir Path data;
    private final ObjectMapper json = new ObjectMapper();
    private final AdminServerClient server = mock(AdminServerClient.class);
    private final UsbGuardGateway usbGuard = mock(UsbGuardGateway.class);

    @Test
    void aSupersededTemporaryCheckpointNeverBecomesRecoverable() throws Exception {
        var trusted = PolicySnapshot.read("EP-1", snapshot(1, "TrustedHash"), 0).checkpoint();
        Files.writeString(data.resolve("endpoint.json"), json.writeValueAsString(
                EndpointRegistration.builder().endpointId("EP-1").agentToken("fixture-token")
                        .currentPolicyVersion(1L).policyCheckpoint(trusted).build()));
        var mapper = spy(new ObjectMapper());
        var writer = spy(mapper.writerWithDefaultPrettyPrinter());
        var writing = new CountDownLatch(1);
        var releaseWrite = new CountDownLatch(1);
        doReturn(writer).when(mapper).writerWithDefaultPrettyPrinter();
        doAnswer(call -> {
            if (call.getArgument(0) instanceof EndpointRegistration registration
                    && registration.getPolicyCheckpoint().version() == 2) {
                writing.countDown();
                assertTrue(releaseWrite.await(5, TimeUnit.SECONDS));
            }
            return call.callRealMethod();
        }).when(writer).writeValueAsBytes(any());
        var endpoints = manager(mapper);
        var registration = endpoints.getCurrentRegistration();
        var service = new PolicySyncService(server, usbGuard, endpoints);
        var advertised = new AtomicLong(2);
        var publication = new Object();
        var fence = new PolicySyncService.RevisionFence(publication, version -> version >= advertised.get());
        when(server.fetchPolicy("EP-1", "fixture-token")).thenReturn(Optional.of(snapshot(2, "RevokedInV3")));
        when(usbGuard.applyWhitelist(List.of("TrustedHash"))).thenReturn(true);

        try (var executor = Executors.newSingleThreadExecutor()) {
            var sync = executor.submit(() -> service.syncPolicy(registration, 2, null, fence));
            try {
                assertTrue(writing.await(3, TimeUnit.SECONDS));
                synchronized (publication) {
                    advertised.set(3);
                }
            } finally {
                releaseWrite.countDown();
            }
            assertFalse(sync.get(3, TimeUnit.SECONDS));
        }

        service.recoverOffline(registration);
        verify(usbGuard).applyWhitelist(List.of("TrustedHash"));
        verify(usbGuard, never()).applyWhitelist(List.of("RevokedInV3"));
        assertEquals(trusted, manager().getCurrentRegistration().getPolicyCheckpoint());
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5})
    void supersedingDuringUsbGuardIpcLeavesNoNewManagedAllow(int pausedListCall) throws Exception {
        Files.writeString(data.resolve("endpoint.json"), """
                {"endpointId":"EP-1","agentToken":"fixture-token","currentPolicyVersion":1}
                """);
        var endpoints = manager();
        var advertised = new AtomicLong(2);
        var publication = new Object();
        var fence = new PolicySyncService.RevisionFence(publication, version -> version >= advertised.get());
        var enteredIpc = new CountDownLatch(1);
        var releaseIpc = new CountDownLatch(1);
        String baseRule = "1: allow with-interface none-of { 08:*:* }";
        var rules = new ArrayList<>(List.of(baseRule));
        var verbs = new ArrayList<String>();
        var runner = new UsbGuardCommandRunner() {
            private int listCalls;

            @Override public CommandResult run(String... args) {
                verbs.add(args[0]);
                return switch (args[0]) {
                    case "get-parameter" -> new CommandResult(0, "block");
                    case "list-rules" -> {
                        if (++listCalls == pausedListCall) {
                            enteredIpc.countDown();
                            try {
                                assertTrue(releaseIpc.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException failure) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException(failure);
                            }
                        }
                        yield new CommandResult(0, String.join("\n", rules));
                    }
                    case "append-rule" -> {
                        rules.add("2: " + args[1]);
                        yield new CommandResult(0, "ok");
                    }
                    case "remove-rule" -> {
                        rules.removeIf(rule -> rule.startsWith(args[1] + ":"));
                        yield new CommandResult(0, "ok");
                    }
                    default -> throw new IllegalStateException(args[0]);
                };
            }
        };
        var realGateway = new UsbGuardCliGateway(runner, new UsbGuardOutputParser(), null);
        var service = new PolicySyncService(server, realGateway, endpoints);
        when(server.fetchPolicy("EP-1", "fixture-token")).thenReturn(Optional.of(snapshot(2, "RevokedInV3")));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var sync = executor.submit(() -> service.syncPolicy(endpoints.getCurrentRegistration(), 2, null, fence));
            try {
                assertTrue(enteredIpc.await(3, TimeUnit.SECONDS));
                synchronized (publication) {
                    advertised.set(3);
                }
            } finally {
                releaseIpc.countDown();
            }
            assertFalse(sync.get(3, TimeUnit.SECONDS));
        }
        assertEquals(List.of(baseRule), rules);
        if (pausedListCall == 4) assertFalse(verbs.contains("append-rule"));
        verify(server, never()).acknowledgePolicy(any(), any(), any());
    }

    @Test
    void restartRejectsConflictingOrOlderSnapshotAndRetriesOriginalInCanonicalOrder() throws Exception {
        Files.writeString(data.resolve("endpoint.json"), """
                {"endpointId":"EP-1","agentToken":"fixture-token","currentPolicyVersion":1}
                """);
        var first = manager();
        when(server.fetchPolicy("EP-1", "fixture-token")).thenReturn(Optional.of(snapshot(3, "HashZ", "HashA")));
        when(usbGuard.applyWhitelist(List.of("HashA", "HashZ"))).thenReturn(false, true);
        assertFalse(new PolicySyncService(server, usbGuard, first).syncPolicy(first.getCurrentRegistration()));
        assertEquals(1L, first.getCurrentRegistration().getCurrentPolicyVersion());

        var restored = manager();
        var registration = restored.getCurrentRegistration();
        assertEquals(3, registration.getPolicyCheckpoint().version());
        assertNull(registration.getPendingAckVersion());
        var service = new PolicySyncService(server, usbGuard, restored);
        when(server.fetchPolicy("EP-1", "fixture-token")).thenReturn(
                Optional.of(snapshot(3, "DifferentHash")),
                Optional.of(snapshot(2, "HashA", "HashZ")),
                Optional.of(snapshot(3, "HashA", "HashZ")));
        assertFalse(service.syncPolicy(registration));
        assertFalse(service.syncPolicy(registration));
        verify(usbGuard, times(2)).applyWhitelist(List.of("HashA", "HashZ"));
        verifyNoMoreInteractions(usbGuard);
        verify(server, never()).acknowledgePolicy(any(), any(), any());

        assertTrue(service.syncPolicy(registration));
        assertEquals(3L, manager().getCurrentRegistration().getPendingAckVersion());
        verify(usbGuard, times(3)).applyWhitelist(List.of("HashA", "HashZ"));
        verify(server).acknowledgePolicy(eq("EP-1"), eq("fixture-token"),
                argThat(ack -> ack.getAppliedPolicyVersion() == 3L && ack.getRuleCount() == 2));
    }

    private EndpointManager manager() {
        return manager(json);
    }

    private EndpointManager manager(ObjectMapper mapper) {
        var config = new AgentProperties();
        config.setDataDir(data.toString());
        var manager = new EndpointManager(config, mock(SystemInfoProvider.class), server, mapper);
        manager.init();
        return manager;
    }

    @Test
    void rejectingAnOnlineSnapshotStillRestoresTheDurableRules() throws Exception {
        var trusted = PolicySnapshot.read("EP-1", snapshot(3, "TrustedHash"), 0).checkpoint();
        Files.writeString(data.resolve("endpoint.json"), json.writeValueAsString(
                EndpointRegistration.builder().endpointId("EP-1").agentToken("fixture-token")
                        .currentPolicyVersion(3L).policyCheckpoint(trusted).build()));
        var manager = manager();
        when(server.fetchPolicy("EP-1", "fixture-token")).thenReturn(Optional.of(snapshot(2, "UnexpectedHash")));
        when(usbGuard.applyWhitelist(List.of("TrustedHash"))).thenReturn(true);
        assertFalse(new PolicySyncService(server, usbGuard, manager).syncPolicy(manager.getCurrentRegistration()));
        verify(usbGuard).applyWhitelist(List.of("TrustedHash"));
        verify(server, never()).acknowledgePolicy(any(), any(), any());
    }

    @Test
    void recoversPersistedRevokeAfterRestartWhileCentralIsUnavailable() throws Exception {
        Files.writeString(data.resolve("endpoint.json"), """
                {"endpointId":"EP-1","agentToken":"fixture-token","currentPolicyVersion":1}
                """);
        var policy = snapshot(2);
        policy.setRevokeContract(1);
        policy.setRevokeObligations(List.of(new PolicyResponse.RevokeObligation(
                "00000000-0000-4000-8000-000000000001", "RevokedUsb", 2L)));
        var initial = manager();
        when(server.fetchPolicy("EP-1", "fixture-token")).thenReturn(Optional.of(policy), Optional.empty());
        when(usbGuard.applyWhitelist(List.of())).thenReturn(false, true);
        assertFalse(new PolicySyncService(server, usbGuard, initial).syncPolicy(initial.getCurrentRegistration()));

        var restored = manager();
        var helper = mock(com.group.usbshield.agent.usbguard.AttachedStorageRevoke.class);
        when(helper.block("RevokedUsb")).thenReturn(new com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Result(
                com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Outcome.CONFIRMED, 1, 1, null));
        var service = new PolicySyncService(server, usbGuard, restored, null, new RevokeSync(helper, restored, server));
        var registration = restored.getCurrentRegistration();
        assertFalse(service.syncPolicy(registration)); // No reply from Central.
        assertEquals(2L, registration.getCurrentPolicyVersion());
        assertEquals(2L, registration.getPendingAckVersion());
        service.recoverOffline(registration);
        verify(usbGuard, times(2)).applyWhitelist(List.of());
        verify(helper).block("RevokedUsb");
        verify(server, never()).acknowledgePolicy(any(), any(), any());
        verify(server, never()).reportEnforcement(any(), any(), any());
    }

    @Test
    void acceptsContractUpgradeAtSameRulesRevisionThenRejectsDowngradeAndConflictsAfterRestart() throws Exception {
        Files.writeString(data.resolve("endpoint.json"), """
                {"endpointId":"EP-1","agentToken":"fixture-token","currentPolicyVersion":3,
                 "policyCheckpoint":{"version":3,"digest":"%s"}}
                """.formatted(PolicySnapshot.read("EP-1", snapshot(3, "AllowedHash"), 0).checkpoint().digest()));
        var first = manager();
        var withRevokes = snapshot(3, "AllowedHash");
        withRevokes.setRevokeContract(1);
        var left = new PolicyResponse.RevokeObligation("00000000-0000-4000-8000-000000000001", "RevokedA", 2L);
        var right = new PolicyResponse.RevokeObligation("00000000-0000-4000-8000-000000000002", "RevokedB", 3L);
        withRevokes.setRevokeObligations(List.of(left, right));
        when(server.fetchPolicy(any(), any())).thenReturn(Optional.of(withRevokes));
        when(usbGuard.applyWhitelist(List.of("AllowedHash"))).thenReturn(true);
        assertTrue(new PolicySyncService(server, usbGuard, first).syncPolicy(first.getCurrentRegistration()));

        var restored = manager();
        var registration = restored.getCurrentRegistration();
        assertNotNull(registration.getPolicyCheckpoint().revokeDigest());
        var service = new PolicySyncService(server, usbGuard, restored);
        when(server.fetchPolicy(any(), any())).thenReturn(Optional.of(snapshot(4, "AllowedHash")));
        assertFalse(service.syncPolicy(registration));
        when(server.fetchPolicy(any(), any())).thenReturn(Optional.of(withRevokes));
        withRevokes.setRevokeObligations(List.of(left));
        assertFalse(service.syncPolicy(registration));
        verify(usbGuard, times(3)).applyWhitelist(List.of("AllowedHash"));
        verify(server, times(1)).acknowledgePolicy(any(), any(), any());

        withRevokes.setRevokeObligations(List.of(right, left));
        assertTrue(service.syncPolicy(registration));
        verify(usbGuard, times(4)).applyWhitelist(List.of("AllowedHash"));
    }

    @Test
    void refusesPartialOrConflictingRevokeSnapshots() {
        var policy = snapshot(3, "AllowedHash");
        policy.setRevokeContract(1);
        assertThrows(IllegalArgumentException.class, () -> PolicySnapshot.read("EP-1", policy, 0));
        String id = "00000000-0000-4000-8000-000000000001";
        var valid = new PolicyResponse.RevokeObligation(id, "RevokedA", 2L);
        for (var invalid : List.of(
                List.of(new PolicyResponse.RevokeObligation(id, "AllowedHash", 2L)),
                List.of(new PolicyResponse.RevokeObligation(id, "RevokedA", 4L)),
                List.of(new PolicyResponse.RevokeObligation("1-2-3-4-5", "RevokedA", 2L)),
                List.of(valid, new PolicyResponse.RevokeObligation(id, "RevokedB", 2L)),
                List.of(valid, new PolicyResponse.RevokeObligation("00000000-0000-4000-8000-000000000002", "RevokedA", 2L)))) {
            policy.setRevokeObligations(invalid);
            assertThrows(IllegalArgumentException.class, () -> PolicySnapshot.read("EP-1", policy, 0));
        }
    }

    private static PolicyResponse snapshot(long version, String... hashes) {
        return PolicyResponse.builder().policyVersion(version).whitelistedDevices(java.util.Arrays.stream(hashes)
                .map(hash -> WhitelistedDeviceDto.builder().fingerprintType("HASH").deviceHash(hash).build())
                .toList()).build();
    }
}
