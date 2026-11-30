package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.agent.config.AgentProperties;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.sync.dto.WhitelistedDeviceDto;
import com.group.usbshield.agent.system.SystemInfoProvider;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PolicyCheckpointRecoveryTest {
    @TempDir Path data;
    private final ObjectMapper json = new ObjectMapper();
    private final AdminServerClient server = mock(AdminServerClient.class);
    private final UsbGuardGateway usbGuard = mock(UsbGuardGateway.class);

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
        verify(usbGuard).applyWhitelist(List.of("HashA", "HashZ"));
        verifyNoMoreInteractions(usbGuard);
        verify(server, never()).acknowledgePolicy(any(), any(), any());

        assertTrue(service.syncPolicy(registration));
        assertEquals(3L, manager().getCurrentRegistration().getPendingAckVersion());
        verify(usbGuard, times(2)).applyWhitelist(List.of("HashA", "HashZ"));
        verify(server).acknowledgePolicy(eq("EP-1"), eq("fixture-token"),
                argThat(ack -> ack.getAppliedPolicyVersion() == 3L && ack.getRuleCount() == 2));
    }

    private EndpointManager manager() {
        var config = new AgentProperties();
        config.setDataDir(data.toString());
        var manager = new EndpointManager(config, mock(SystemInfoProvider.class), server, json);
        manager.init();
        return manager;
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
        verify(usbGuard, times(1)).applyWhitelist(any());

        withRevokes.setRevokeObligations(List.of(right, left));
        assertTrue(service.syncPolicy(registration));
        verify(usbGuard, times(2)).applyWhitelist(List.of("AllowedHash"));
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
