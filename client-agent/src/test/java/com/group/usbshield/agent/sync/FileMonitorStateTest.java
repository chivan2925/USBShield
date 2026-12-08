package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.endpoint.PolicyCheckpoint;
import com.group.usbshield.agent.event.EventSenderService;
import com.group.usbshield.agent.sync.dto.HeartbeatResponse;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class FileMonitorStateTest {
    @TempDir Path root;
    private final EndpointManager endpoints = mock(EndpointManager.class);
    private final AdminServerClient server = mock(AdminServerClient.class);
    private final UsbGuardGateway guard = mock(UsbGuardGateway.class);
    private final EndpointRegistration registration = EndpointRegistration.builder()
            .endpointId("fixture").agentToken("test-token").currentPolicyVersion(1L).build();

    @Test
    void restartsWithAnOfflineDisabledCheckpointAndDoesNotWriteWithoutEnrollment() throws Exception {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        var file = root.resolve("enabled");
        var monitor = new FileMonitorState(endpoints, file);
        monitor.restoreAtStartup();
        assertThat(file).doesNotExist();
        var snapshot = PolicySnapshot.read("fixture", extension(), 1);
        registration.setPolicyCheckpoint(snapshot.checkpoint());
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        when(endpoints.preparePolicy(registration, snapshot.checkpoint())).thenReturn(true);
        monitor.restoreAtStartup();
        assertThat(Files.readString(file)).isEqualTo("0\n");
        Files.delete(file);
        var sync = new PolicySyncService(server, guard, endpoints, null, null, null, monitor);
        sync.recoverOffline(registration);
        assertThat(Files.readString(file)).isEqualTo("0\n");
        assertThat(monitor.status()).isEqualTo("OFF");
        verifyNoInteractions(server);
    }

    @Test
    void doesNotPublishFromAnUnconfirmedOfflineCheckpointOrInvalidStartupCheckpoint() {
        var monitor = new FileMonitorState(endpoints, root.resolve("missing/enabled"));
        var off = PolicySnapshot.read("fixture", extension(), 1).checkpoint();
        registration.setPolicyCheckpoint(off);
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        when(endpoints.preparePolicy(registration, off)).thenReturn(false);
        var sync = new PolicySyncService(server, guard, endpoints, null, null, null, monitor);
        sync.recoverOffline(registration);
        assertThat(monitor.status()).isEqualTo("UNKNOWN");
        verifyNoInteractions(guard);

        var invalid = new PolicyCheckpoint(off.version(), "f".repeat(64), off.revokeDigest(), off.hashes(),
                off.obligations(), true);
        registration.setPolicyCheckpoint(invalid);
        monitor.restoreAtStartup();
        assertThat(monitor.status()).isEqualTo("UNKNOWN");
        verify(endpoints, never()).preparePolicy(registration, invalid);
    }

    @Test
    void checksPublicationFenceUnderItsLockImmediatelyBeforeAtomicRename() throws Exception {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        var file = root.resolve("enabled");
        Files.writeString(file, "0\n");
        var snapshot = extension();
        snapshot.setFileMonitorEnabled(true);
        var checkpoint = PolicySnapshot.read("fixture", snapshot, 1).checkpoint();
        registration.setPolicyCheckpoint(checkpoint);
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        var monitor = new FileMonitorState(endpoints, file);
        Object fence = new Object();
        var checkedAtRename = new java.util.concurrent.atomic.AtomicBoolean();
        monitor.publish(registration, checkpoint, () -> {
            checkedAtRename.set(Thread.holdsLock(fence));
            return false;
        }, fence);
        assertThat(checkedAtRename).isTrue();
        assertThat(Files.readString(file)).isEqualTo("0\n");
        assertThat(monitor.status()).isEqualTo("UNKNOWN");
        try (var files = Files.list(root)) {
            assertThat(files.toList()).containsExactly(file);
        }
    }

    @Test
    void offlineRecoveryDoesNotPublishAnOldFlagAfterHeartbeatLearnsANewerRevision() throws Exception {
        var checkpoint = pendingEnabledCheckpoint();
        Path file = root.resolve("enabled");
        Files.writeString(file, "0\n");
        var monitor = new FileMonitorState(endpoints, file);
        var prepared = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(endpoints.preparePolicy(registration, checkpoint)).thenAnswer(call -> {
            prepared.countDown();
            assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        when(endpoints.ensureEnrolled()).thenReturn(true);
        when(server.sendHeartbeat(any(), eq("test-token"))).thenReturn(Optional.empty(),
                Optional.of(HeartbeatResponse.builder().serverPolicyVersion(3L).build()));
        var sync = new PolicySyncService(server, guard, endpoints, null, null, null, monitor);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var heartbeat = new HeartbeatCoordinator(endpoints, server, sync, mock(EventSenderService.class),
                    null, null, null, () -> 0, worker, null, null, monitor, null);
            heartbeat.performHeartbeatCycle();
            try {
                assertThat(prepared.await(5, TimeUnit.SECONDS)).isTrue();
                heartbeat.performHeartbeatCycle();
            } finally {
                resume.countDown();
            }
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
        }
        verify(guard).applyWhitelist(List.of());
        assertThat(Files.readString(file)).isEqualTo("0\n");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void policyPullFallbackDoesNotPublishAnOldFlagAfterANewerRevision(boolean invalidSnapshot) throws Exception {
        var checkpoint = pendingEnabledCheckpoint();
        Path file = root.resolve("enabled");
        Files.writeString(file, "0\n");
        var monitor = new FileMonitorState(endpoints, file);
        Object publicationLock = new Object();
        var advertised = new AtomicLong(2);
        when(endpoints.preparePolicy(registration, checkpoint)).thenAnswer(call -> {
            synchronized (publicationLock) {
                advertised.set(3);
            }
            return true;
        });
        when(endpoints.canRecoverAfterSnapshotRejection(registration)).thenReturn(true);
        when(server.fetchPolicy("fixture", "test-token")).thenReturn(invalidSnapshot
                ? Optional.of(PolicyResponse.builder().policyVersion(2L).build()) : Optional.empty());
        var sync = new PolicySyncService(server, guard, endpoints, null, null, null, monitor);
        var fence = new PolicySyncService.RevisionFence(publicationLock, revision -> revision >= advertised.get());
        assertThat(sync.syncPolicy(registration, 2, null, fence)).isFalse();
        verify(guard).applyWhitelist(List.of());
        assertThat(Files.readString(file)).isEqualTo("0\n");
    }

    private PolicyCheckpoint pendingEnabledCheckpoint() throws Exception {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"));
        var response = extension();
        response.setFileMonitorEnabled(true);
        var checkpoint = PolicySnapshot.read("fixture", response, 1).checkpoint();
        registration.setPolicyCheckpoint(checkpoint);
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        return checkpoint;
    }

    @Test
    void writeFailureReportsUnavailableAndAllowsPolicyAck() {
        var monitor = new FileMonitorState(endpoints, root.resolve("missing/enabled"));
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        when(endpoints.ensureEnrolled()).thenReturn(true);
        when(endpoints.preparePolicy(eq(registration), any(PolicyCheckpoint.class))).thenAnswer(call -> {
            registration.setPolicyCheckpoint(call.getArgument(1));
            return true;
        });
        when(endpoints.updateAppliedPolicyVersion(2L)).thenReturn(true);
        when(server.fetchPolicy("fixture", "test-token")).thenReturn(Optional.of(extension()));
        when(guard.applyWhitelist(List.of())).thenReturn(true);
        var sync = new PolicySyncService(server, guard, endpoints, null, null, null, monitor);
        assertThat(sync.syncPolicy(registration)).isTrue();
        verify(server).acknowledgePolicy(eq("fixture"), eq("test-token"), argThat(r -> r.getAppliedPolicyVersion() == 2));
        var heartbeat = new HeartbeatCoordinator(endpoints, server, mock(PolicySyncService.class),
                mock(EventSenderService.class), null, null, null, () -> 0, Runnable::run, null, null, monitor, null);
        when(server.sendHeartbeat(any(), any())).thenReturn(Optional.empty());
        heartbeat.performHeartbeatCycle();
        verify(server).sendHeartbeat(argThat(req -> "UNAVAILABLE".equals(req.getFileMonitorStatus())), eq("test-token"));
    }

    private static PolicyResponse extension() {
        return PolicyResponse.builder().policyVersion(2L).whitelistedDevices(List.of())
                .fileMonitorContract(1).fileMonitorEnabled(false).build();
    }
}
