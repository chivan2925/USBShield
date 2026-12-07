package com.group.usbshield.agent.endpoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.agent.config.AgentProperties;
import com.group.usbshield.agent.sync.AdminServerClient;
import com.group.usbshield.agent.sync.PolicySyncService;
import com.group.usbshield.agent.sync.dto.EnrollmentRequest;
import com.group.usbshield.agent.sync.dto.EnrollmentResponse;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.sync.dto.WhitelistedDeviceDto;
import com.group.usbshield.agent.system.SystemInfoProvider;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EndpointManagerTest {

    @TempDir
    Path tempDir;

    private AgentProperties properties;
    private SystemInfoProvider systemInfoProvider;
    private AdminServerClient adminServerClient;
    private ObjectMapper objectMapper;
    private EndpointManager endpointManager;

    @BeforeEach
    void setUp() {
        properties = new AgentProperties();
        properties.setDataDir(tempDir.toString());
        properties.setEnrollmentToken("test-secret");

        systemInfoProvider = mock(SystemInfoProvider.class);
        when(systemInfoProvider.getHostname()).thenReturn("ubuntu-test-host");
        when(systemInfoProvider.getMachineId()).thenReturn("machine-123");
        when(systemInfoProvider.getIpAddress()).thenReturn("192.168.1.50");

        adminServerClient = mock(AdminServerClient.class);
        objectMapper = new ObjectMapper();

        endpointManager = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        endpointManager.init();
    }

    @Test
    @DisplayName("ensureEnrolled performs enrollment, saves credentials, and returns true")
    void ensureEnrolledSuccess() {
        EnrollmentResponse response = EnrollmentResponse.builder()
                .endpointId("EP-UUID-999")
                .agentToken("token-secret-xyz")
                .currentPolicyVersion(0L)
                .build();
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(invocation -> {
            EnrollmentRequest request = invocation.getArgument(0);
            response.setAgentToken(request.getAgentToken());
            return Optional.of(response);
        });

        boolean enrolled = endpointManager.ensureEnrolled();

        assertTrue(enrolled);
        assertEquals("EP-UUID-999", endpointManager.getEndpointId());
        assertNotNull(endpointManager.getCurrentRegistration());
        assertTrue(endpointManager.getCurrentRegistration().getAgentToken().matches("[0-9a-f]{64}"));

        // File persistence check
        Path storageFile = tempDir.resolve("endpoint.json");
        assertTrue(Files.exists(storageFile), "endpoint.json must be persisted");
    }

    @Test
    @DisplayName("loadLocalRegistration reloads existing credentials across restarts")
    void loadExistingRegistration() throws Exception {
        EndpointRegistration saved = EndpointRegistration.builder()
                .endpointId("EP-EXISTING")
                .agentToken("tok-existing")
                .currentPolicyVersion(5L)
                .pendingAckVersion(5L)
                .build();

        Path storageFile = tempDir.resolve("endpoint.json");
        objectMapper.writeValue(storageFile.toFile(), saved);

        // Create new EndpointManager instance pointing to the same directory
        EndpointManager reloaded = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        reloaded.init();

        assertTrue(reloaded.ensureEnrolled(), "Should be enrolled immediately from disk");
        assertEquals("EP-EXISTING", reloaded.getEndpointId());
        assertEquals(5L, reloaded.getCurrentRegistration().getCurrentPolicyVersion());
        assertEquals(5L, reloaded.getCurrentRegistration().getPendingAckVersion());
        verify(adminServerClient, never()).enroll(any());
    }

    @Test
    @DisplayName("updateAppliedPolicyVersion and clearPendingAck update registration correctly")
    void policyVersionAndPendingAckCycle() {
        EnrollmentResponse response = EnrollmentResponse.builder()
                .endpointId("EP-01")
                .agentToken("tok-01")
                .currentPolicyVersion(1L)
                .build();
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(invocation -> {
            EnrollmentRequest request = invocation.getArgument(0);
            response.setAgentToken(request.getAgentToken());
            return Optional.of(response);
        });
        endpointManager.ensureEnrolled();

        endpointManager.updateAppliedPolicyVersion(2L);
        assertEquals(2L, endpointManager.getCurrentRegistration().getCurrentPolicyVersion());
        assertEquals(2L, endpointManager.getCurrentRegistration().getPendingAckVersion());

        endpointManager.clearPendingAck();
        assertEquals(2L, endpointManager.getCurrentRegistration().getCurrentPolicyVersion());
        assertNull(endpointManager.getCurrentRegistration().getPendingAckVersion());
    }

    @Test
    @DisplayName("loadLocalRegistration with corrupted file handles error gracefully and allows fresh enrollment")
    void corruptedStorageFileReEnrolls() throws Exception {
        Path storageFile = tempDir.resolve("endpoint.json");
        Files.writeString(storageFile, "{ corrupted invalid json content !!!");

        EndpointManager reloaded = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        reloaded.init();

        EnrollmentResponse response = EnrollmentResponse.builder()
                .endpointId("EP-RECOVERED")
                .agentToken("token-recovered")
                .currentPolicyVersion(0L)
                .build();
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(invocation -> {
            EnrollmentRequest request = invocation.getArgument(0);
            response.setAgentToken(request.getAgentToken());
            return Optional.of(response);
        });

        assertTrue(reloaded.ensureEnrolled(), "Should enroll afresh when storage file is corrupted");
        assertEquals("EP-RECOVERED", reloaded.getEndpointId());
    }

    @Test
    @DisplayName("ensureEnrolled returns false and aborts when credential cannot be persisted to disk")
    void ensureEnrolledFailsSafelyOnDiskWriteError() throws Exception {
        Path blockerFile = tempDir.resolve("blocker");
        Files.writeString(blockerFile, "I am a file, not a directory");

        AgentProperties brokenProps = new AgentProperties();
        brokenProps.setDataDir(blockerFile.resolve("subpath").toString());
        brokenProps.setEnrollmentToken("test-secret");

        EndpointManager failManager = new EndpointManager(brokenProps, systemInfoProvider, adminServerClient, objectMapper);
        failManager.init();

        EnrollmentResponse response = EnrollmentResponse.builder()
                .endpointId("EP-UNSAVED")
                .agentToken("tok-unsaved")
                .currentPolicyVersion(0L)
                .build();
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(invocation -> {
            EnrollmentRequest request = invocation.getArgument(0);
            response.setAgentToken(request.getAgentToken());
            return Optional.of(response);
        });

        boolean enrolled = failManager.ensureEnrolled();
        assertFalse(enrolled, "Enrollment must be marked failed if credentials cannot be written to disk");
        assertNull(failManager.getCurrentRegistration(), "Registration must not be retained in memory when disk save fails");
    }

    @Test
    @DisplayName("updateAppliedPolicyVersion rolls back in-memory version on disk persistence failure")
    void updateAppliedPolicyVersionRollsBackOnDiskWriteFailure() throws Exception {
        EnrollmentResponse response = EnrollmentResponse.builder()
                .endpointId("EP-01")
                .agentToken("tok-01")
                .currentPolicyVersion(1L)
                .build();
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(invocation -> {
            EnrollmentRequest request = invocation.getArgument(0);
            response.setAgentToken(request.getAgentToken());
            return Optional.of(response);
        });
        endpointManager.ensureEnrolled();

        // Simulate disk write failure by replacing endpoint.json file with a directory
        Path storageFile = tempDir.resolve("endpoint.json");
        Files.deleteIfExists(storageFile);
        Files.createDirectory(storageFile);

        boolean updated = endpointManager.updateAppliedPolicyVersion(2L);
        assertFalse(updated, "Must report failure when persistence to disk fails");
        // Verify in-memory state was rolled back to previous valid values
        assertEquals(1L, endpointManager.getCurrentRegistration().getCurrentPolicyVersion(),
                "In-memory policy version must rollback to previous version on disk failure");
        assertNull(endpointManager.getCurrentRegistration().getPendingAckVersion(),
                "In-memory pending ACK must rollback to previous state on disk failure");
    }

    @Test
    void startupRemovesOnlyTheCredentialWriterTemporaryFiles() throws Exception {
        Path temporary = tempDir.resolve(".endpoint-11111111-2222-4333-8444-555555555555.tmp");
        Path unrelated = tempDir.resolve(".endpoint-keep.tmp");
        Path directory = tempDir.resolve(".endpoint-22222222-3333-4444-8555-666666666666.tmp");
        Files.writeString(temporary, "incomplete fixture");
        Files.writeString(unrelated, "keep");
        Files.createDirectory(directory);

        endpointManager.init();

        assertFalse(Files.exists(temporary));
        assertTrue(Files.isRegularFile(unrelated));
        assertTrue(Files.isDirectory(directory));
    }

    @Test
    void directorySyncFailurePinsCheckpointUntilOriginalSnapshotIsDurable() throws Exception {
        objectMapper.writeValue(tempDir.resolve("endpoint.json").toFile(), EndpointRegistration.builder()
                .endpointId("EP-1").agentToken("fixture").currentPolicyVersion(1L).build());
        endpointManager.loadLocalRegistration();
        var manager = spy(endpointManager);
        doThrow(new IOException("directory force failed")).doCallRealMethod()
                .when(manager).syncDirectory(tempDir.toAbsolutePath());
        var usbGuard = mock(UsbGuardGateway.class);
        var original = PolicyResponse.builder().policyVersion(2L).whitelistedDevices(List.of()).build();
        var conflicting = PolicyResponse.builder().policyVersion(2L).whitelistedDevices(List.of(
                WhitelistedDeviceDto.builder().deviceHash("DifferentHash").build())).build();
        when(adminServerClient.fetchPolicy("EP-1", "fixture")).thenReturn(
                Optional.of(original), Optional.of(conflicting), Optional.of(original));

        var registration = manager.getCurrentRegistration();
        var service = new PolicySyncService(adminServerClient, usbGuard, manager);
        assertFalse(service.syncPolicy(registration));
        assertEquals(1L, registration.getCurrentPolicyVersion());
        assertNull(registration.getPendingAckVersion());
        assertEquals(2L, registration.getPolicyCheckpoint().version());
        assertFalse(service.syncPolicy(registration));
        verifyNoInteractions(usbGuard);
        verify(adminServerClient, never()).acknowledgePolicy(any(), any(), any());
        verify(manager, times(1)).syncDirectory(tempDir.toAbsolutePath());

        when(usbGuard.applyWhitelist(List.of())).thenReturn(true);
        assertTrue(service.syncPolicy(registration));
        assertEquals(2L, registration.getCurrentPolicyVersion());
        assertEquals(2L, registration.getPendingAckVersion());
        verify(usbGuard).applyWhitelist(List.of());
        verify(adminServerClient).acknowledgePolicy(eq("EP-1"), eq("fixture"), any());
    }

    @Test
    void reloadedCheckpointMustBeMadeDurableBeforeReuse() throws Exception {
        var checkpoint = new PolicyCheckpoint(2, "a".repeat(64));
        objectMapper.writeValue(tempDir.resolve("endpoint.json").toFile(), EndpointRegistration.builder()
                .endpointId("EP-1").agentToken("fixture").currentPolicyVersion(1L)
                .policyCheckpoint(checkpoint).build());
        endpointManager.loadLocalRegistration();
        var manager = spy(endpointManager);
        doThrow(new IOException("directory force failed")).when(manager).syncDirectory(tempDir.toAbsolutePath());
        assertFalse(manager.preparePolicy(manager.getCurrentRegistration(), checkpoint));
    }

    @Test
    @DisplayName("clearPendingAck rolls back and retains pending ACK in memory when disk persistence fails")
    void clearPendingAckRollsBackOnDiskWriteFailure() throws Exception {
        EnrollmentResponse response = EnrollmentResponse.builder()
                .endpointId("EP-01")
                .agentToken("tok-01")
                .currentPolicyVersion(1L)
                .build();
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(invocation -> {
            EnrollmentRequest request = invocation.getArgument(0);
            response.setAgentToken(request.getAgentToken());
            return Optional.of(response);
        });
        endpointManager.ensureEnrolled();

        // Successfully update version to 2 (pendingAck = 2)
        assertTrue(endpointManager.updateAppliedPolicyVersion(2L));
        assertEquals(2L, endpointManager.getCurrentRegistration().getPendingAckVersion());

        // Now simulate disk write failure by replacing endpoint.json with a directory
        Path storageFile = tempDir.resolve("endpoint.json");
        Files.deleteIfExists(storageFile);
        Files.createDirectory(storageFile);

        boolean cleared = endpointManager.clearPendingAck();
        assertFalse(cleared, "clearPendingAck must return false when disk persistence fails");
        // In-memory pendingAckVersion must NOT be lost, must retain 2L for retry
        assertEquals(2L, endpointManager.getCurrentRegistration().getPendingAckVersion(),
                "Pending ACK version must be retained in memory when disk write fails");
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings = "machine-from-os")
    void lostHttpResponseRetainsStagedCredentialAcrossAgentRestart(String machineId) {
        when(systemInfoProvider.getMachineId()).thenReturn(machineId);
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(call -> {
            EnrollmentRequest request = call.getArgument(0);
            if (attempts.incrementAndGet() == 1) return Optional.empty();
            return Optional.of(EnrollmentResponse.builder().endpointId("EP-STAGED")
                    .agentToken(request.getAgentToken()).currentPolicyVersion(1L).build());
        });

        assertFalse(endpointManager.ensureEnrolled());
        assertTrue(Files.exists(tempDir.resolve("enrollment-pending.json")));
        EndpointManager restarted = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        restarted.init();
        assertTrue(restarted.ensureEnrolled());
        assertEquals("EP-STAGED", restarted.getEndpointId());
        assertFalse(Files.exists(tempDir.resolve("enrollment-pending.json")));
        var sent = org.mockito.ArgumentCaptor.forClass(EnrollmentRequest.class);
        verify(adminServerClient, times(2)).enroll(sent.capture());
        assertEquals(sent.getAllValues().get(0).getAgentToken(), sent.getAllValues().get(1).getAgentToken());
        assertEquals(sent.getAllValues().get(0).getMachineId(), sent.getAllValues().get(1).getMachineId());
        assertEquals(sent.getAllValues().get(0).getRequestId(), sent.getAllValues().get(1).getRequestId());
        assertEquals(sent.getAllValues().get(0).getInstallationId(), sent.getAllValues().get(1).getInstallationId());
        assertTrue(sent.getAllValues().get(0).getAgentToken().matches("[0-9a-f]{64}"));
    }

    @Test
    void committedEnrollmentCanRecoverAfterEndpointJsonSaveFailure() throws Exception {
        Files.createDirectory(tempDir.resolve("endpoint.json")); // fail credential rename AFTER HTTP success
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(call -> {
            EnrollmentRequest request = call.getArgument(0);
            return Optional.of(EnrollmentResponse.builder().endpointId("EP-PERSIST-RETRY")
                    .agentToken(request.getAgentToken()).currentPolicyVersion(1L).build());
        });
        assertFalse(endpointManager.ensureEnrolled());
        assertNull(endpointManager.getCurrentRegistration());
        assertTrue(Files.exists(tempDir.resolve("enrollment-pending.json")));

        Files.delete(tempDir.resolve("endpoint.json"));
        EndpointManager restarted = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        restarted.init();
        assertTrue(restarted.ensureEnrolled());
        assertEquals("EP-PERSIST-RETRY", restarted.getEndpointId());
        var sent = org.mockito.ArgumentCaptor.forClass(EnrollmentRequest.class);
        verify(adminServerClient, times(2)).enroll(sent.capture());
        assertEquals(sent.getAllValues().get(0).getAgentToken(), sent.getAllValues().get(1).getAgentToken());
    }

    @Test
    void stagedEnrollmentWithChangedMachineIdRefusesUntrustedIdentityReuse() {
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenReturn(Optional.empty());
        assertFalse(endpointManager.ensureEnrolled());
        reset(adminServerClient);
        when(systemInfoProvider.getMachineId()).thenReturn("different-machine");
        assertFalse(endpointManager.ensureEnrolled());
        verifyNoInteractions(adminServerClient);
    }

    @Test
    void replacingTicketRestagesProofButKeepsInstallationIdentity() {
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenReturn(Optional.empty());
        assertFalse(endpointManager.ensureEnrolled());
        properties.setEnrollmentToken("replacement-synthetic-ticket");
        assertFalse(endpointManager.ensureEnrolled());
        var sent = org.mockito.ArgumentCaptor.forClass(EnrollmentRequest.class);
        verify(adminServerClient, times(2)).enroll(sent.capture());
        var original = sent.getAllValues().get(0);
        var replacement = sent.getAllValues().get(1);
        assertEquals(original.getInstallationId(), replacement.getInstallationId());
        assertNotEquals(original.getRequestId(), replacement.getRequestId());
        assertNotEquals(original.getAgentToken(), replacement.getAgentToken());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(value = {
            "unavailable, machine-123", "machine-123, unavailable"
    }, nullValues = "unavailable")
    void successfulEnrollmentRecoversSameBindingWhenMachineIdAvailabilityChanges(
            String initialMachineId, String recoveryMachineId) throws Exception {
        when(systemInfoProvider.getMachineId()).thenReturn(initialMachineId);
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(call -> {
            EnrollmentRequest request = call.getArgument(0);
            return Optional.of(EnrollmentResponse.builder().endpointId("EP-RECOVERY")
                    .agentToken(request.getAgentToken()).currentPolicyVersion(0L).build());
        });

        assertTrue(endpointManager.ensureEnrolled());
        assertFalse(Files.exists(tempDir.resolve("enrollment-pending.json")));
        Files.move(tempDir.resolve("endpoint.json"), tempDir.resolve("archived-endpoint.json"));
        properties.setEnrollmentToken("replacement-synthetic-ticket");
        when(systemInfoProvider.getMachineId()).thenReturn(recoveryMachineId);

        EndpointManager restarted = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        restarted.init();
        assertTrue(restarted.ensureEnrolled());
        assertEquals("EP-RECOVERY", restarted.getEndpointId());
        var sent = org.mockito.ArgumentCaptor.forClass(EnrollmentRequest.class);
        verify(adminServerClient, times(2)).enroll(sent.capture());
        var original = sent.getAllValues().get(0);
        var recovery = sent.getAllValues().get(1);
        assertEquals(original.getInstallationId(), recovery.getInstallationId());
        assertEquals(original.getMachineId(), recovery.getMachineId());
        assertNotEquals(original.getRequestId(), recovery.getRequestId());
        assertNotEquals(original.getAgentToken(), recovery.getAgentToken());
    }

    @Test
    void recoveryRefusesDifferentKnownMachineAfterSuccessfulEnrollment() throws Exception {
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenAnswer(call -> {
            EnrollmentRequest request = call.getArgument(0);
            return Optional.of(EnrollmentResponse.builder().endpointId("EP-RECOVERY")
                    .agentToken(request.getAgentToken()).currentPolicyVersion(0L).build());
        });
        assertTrue(endpointManager.ensureEnrolled());
        assertFalse(Files.exists(tempDir.resolve("enrollment-pending.json")));
        Files.move(tempDir.resolve("endpoint.json"), tempDir.resolve("archived-endpoint.json"));
        clearInvocations(adminServerClient);
        when(systemInfoProvider.getMachineId()).thenReturn("different-machine");
        properties.setEnrollmentToken("replacement-synthetic-ticket");

        EndpointManager restarted = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        restarted.init();
        assertFalse(restarted.ensureEnrolled());
        verifyNoInteractions(adminServerClient);
    }

    @Test
    void adoptsPendingClaimWhenIndependentBindingIsAbsent() throws Exception {
        when(systemInfoProvider.getMachineId()).thenReturn(null);
        when(adminServerClient.enroll(any(EnrollmentRequest.class))).thenReturn(Optional.empty());
        assertFalse(endpointManager.ensureEnrolled());
        Files.delete(tempDir.resolve("enrollment-binding.json"));
        when(systemInfoProvider.getMachineId()).thenReturn("machine-123");

        EndpointManager restarted = new EndpointManager(properties, systemInfoProvider, adminServerClient, objectMapper);
        restarted.init();
        assertFalse(restarted.ensureEnrolled());
        assertTrue(Files.exists(tempDir.resolve("enrollment-binding.json")));
        var sent = org.mockito.ArgumentCaptor.forClass(EnrollmentRequest.class);
        verify(adminServerClient, times(2)).enroll(sent.capture());
        var original = sent.getAllValues().get(0);
        var replay = sent.getAllValues().get(1);
        assertEquals(original.getMachineId(), replay.getMachineId());
        assertEquals(original.getRequestId(), replay.getRequestId());
        assertEquals(original.getAgentToken(), replay.getAgentToken());
    }

    @Test
    void unreadableEnrollmentBindingPreventsClaim() throws Exception {
        Files.writeString(tempDir.resolve("enrollment-binding.json"), "{invalid");

        assertFalse(endpointManager.ensureEnrolled());
        verifyNoInteractions(adminServerClient);
        assertFalse(Files.exists(tempDir.resolve("enrollment-pending.json")));
    }

}
