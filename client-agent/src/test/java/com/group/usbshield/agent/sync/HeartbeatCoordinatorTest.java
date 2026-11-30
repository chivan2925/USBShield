package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.event.EventSenderService;
import com.group.usbshield.agent.outbox.OutboxSpoolService;
import com.group.usbshield.agent.sync.dto.HeartbeatRequest;
import com.group.usbshield.agent.sync.dto.HeartbeatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HeartbeatCoordinatorTest {

    private EndpointManager endpointManager;
    private AdminServerClient adminServerClient;
    private PolicySyncService policySyncService;
    private EventSenderService eventSenderService;
    private HeartbeatCoordinator coordinator;

    @BeforeEach
    void setUp() {
        endpointManager = mock(EndpointManager.class);
        adminServerClient = mock(AdminServerClient.class);
        policySyncService = mock(PolicySyncService.class);
        eventSenderService = mock(EventSenderService.class);
        when(policySyncService.syncPolicy(any(), anyLong(), nullable(String.class))).thenReturn(true);

        coordinator = new HeartbeatCoordinator(
                endpointManager,
                adminServerClient,
                policySyncService,
                eventSenderService
        );
    }

    @Test
    @DisplayName("performHeartbeatCycle should do nothing if endpoint cannot enroll")
    void skipIfEnrollmentPending() {
        when(endpointManager.ensureEnrolled()).thenReturn(false);

        coordinator.performHeartbeatCycle();

        verify(adminServerClient, never()).sendHeartbeat(any(), any());
        verify(policySyncService, never()).syncPolicy(any(), anyLong(), nullable(String.class));
        verify(eventSenderService, never()).requestOutboxDrain();
    }

    @Test
    @DisplayName("performHeartbeatCycle triggers policy sync when server policy version is newer")
    void triggerSyncOnNewerServerVersion() {
        coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService, eventSenderService,
                () -> com.group.usbshield.agent.session.ActiveUserInfo.resolved("usbdev", 1000L, "4", "wayland", "seat0"), null);
        EndpointRegistration reg = EndpointRegistration.builder()
                .endpointId("EP-01")
                .agentToken("tok-01")
                .currentPolicyVersion(1L)
                .build();

        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);

        HeartbeatResponse hbResp = HeartbeatResponse.builder()
                .status("ONLINE")
                .serverPolicyVersion(2L)
                .build();
        when(adminServerClient.sendHeartbeat(any(HeartbeatRequest.class), eq("tok-01")))
                .thenReturn(Optional.of(hbResp));

        coordinator.performHeartbeatCycle();

        verify(policySyncService, times(1)).syncPolicy(reg, 2L, "usbdev");
        verify(eventSenderService, times(1)).requestOutboxDrain();
    }

    @Test
    void policyPullContinuesWhileTheEventBacklogIsSending() throws Exception {
        var registration = EndpointRegistration.builder().endpointId("EP-01").agentToken("fixture-token")
                .currentPolicyVersion(1L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(registration);
        when(adminServerClient.sendHeartbeat(any(), eq("fixture-token"))).thenReturn(
                Optional.of(HeartbeatResponse.builder().status("ONLINE").serverPolicyVersion(2L).build()),
                Optional.of(HeartbeatResponse.builder().status("ONLINE").serverPolicyVersion(3L).build()));
        var spool = mock(OutboxSpoolService.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            release.await();
            return null;
        }).when(spool).drainOutbox("EP-01", "fixture-token", adminServerClient);
        var events = new EventSenderService(endpointManager, null, null, adminServerClient, spool);
        var heartbeat = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService, events);

        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                executor.submit(heartbeat::performHeartbeatCycle).get(3, TimeUnit.SECONDS);
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                executor.submit(heartbeat::performHeartbeatCycle).get(3, TimeUnit.SECONDS);
                verify(policySyncService).syncPolicy(registration, 3L, null);
            } finally {
                release.countDown();
                events.stopTransportWorker();
            }
        }
    }

    @Test
    @DisplayName("performHeartbeatCycle verifies equal-version rules on first heartbeat")
    void initialSameVersionStillReconciles() {
        EndpointRegistration reg = EndpointRegistration.builder()
                .endpointId("EP-01")
                .agentToken("tok-01")
                .currentPolicyVersion(3L)
                .build();

        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);

        HeartbeatResponse hbResp = HeartbeatResponse.builder()
                .status("ONLINE")
                .serverPolicyVersion(3L)
                .build();
        when(adminServerClient.sendHeartbeat(any(HeartbeatRequest.class), eq("tok-01")))
                .thenReturn(Optional.of(hbResp));

        coordinator.performHeartbeatCycle();

        verify(policySyncService).syncPolicy(reg, 3L, null);
        coordinator.performHeartbeatCycle();
        verify(policySyncService, times(1)).syncPolicy(reg, 3L, null);
        verify(eventSenderService, times(2)).requestOutboxDrain();
    }

    @Test
    void pendingAckRetriesOnlyThroughFreshReconciliationAfterBackoff() {
        var clock = new java.util.concurrent.atomic.AtomicLong(1);
        coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService,
                eventSenderService, null, null, null, clock::get);
        var reg = EndpointRegistration.builder().endpointId("EP-01").agentToken("tok-01")
                .currentPolicyVersion(4L).pendingAckVersion(4L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);
        when(adminServerClient.sendHeartbeat(any(), eq("tok-01"))).thenReturn(Optional.of(
                HeartbeatResponse.builder().serverPolicyVersion(4L).build()));

        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();
        verify(policySyncService, times(1)).syncPolicy(reg, 4L, null);
        clock.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(15));
        coordinator.performHeartbeatCycle();

        verify(policySyncService, times(2)).syncPolicy(reg, 4L, null);
        verify(adminServerClient, never()).acknowledgePolicy(any(), any(), any());
        verify(eventSenderService, times(3)).requestOutboxDrain();
    }

    @Test
    void aNewDesiredRevisionCanBeTriedDuringBackoffForThePreviousRevision() {
        var clock = new java.util.concurrent.atomic.AtomicLong(1);
        coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService,
                eventSenderService, null, null, null, clock::get);
        var reg = EndpointRegistration.builder().endpointId("EP-01").agentToken("tok-01")
                .currentPolicyVersion(4L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);
        var first = Optional.of(HeartbeatResponse.builder().serverPolicyVersion(5L).build());
        var second = Optional.of(HeartbeatResponse.builder().serverPolicyVersion(6L).build());
        when(adminServerClient.sendHeartbeat(any(), eq("tok-01"))).thenReturn(first, first, second);
        when(policySyncService.syncPolicy(reg, 5L, null)).thenReturn(false);

        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();

        verify(policySyncService).syncPolicy(reg, 5L, null);
        verify(policySyncService).syncPolicy(reg, 6L, null);
        verify(adminServerClient, never()).acknowledgePolicy(any(), any(), any());
    }

    @Test
    void olderHeartbeatAfterFailedPullCannotApplyAnIntermediateRevision() {
        var clock = new java.util.concurrent.atomic.AtomicLong(1);
        coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService,
                eventSenderService, null, null, null, clock::get);
        var reg = EndpointRegistration.builder().endpointId("EP-01").agentToken("tok-01")
                .currentPolicyVersion(4L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);
        var newest = Optional.of(HeartbeatResponse.builder().serverPolicyVersion(6L).build());
        var stale = Optional.of(HeartbeatResponse.builder().serverPolicyVersion(5L).build());
        when(adminServerClient.sendHeartbeat(any(), eq("tok-01"))).thenReturn(newest, stale, newest);
        when(policySyncService.syncPolicy(reg, 6L, null)).thenReturn(false, true);

        coordinator.performHeartbeatCycle();
        clock.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(15));
        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();

        verify(policySyncService, never()).syncPolicy(reg, 5L, null);
        verify(policySyncService, times(2)).syncPolicy(reg, 6L, null);
        verify(eventSenderService, times(3)).requestOutboxDrain();
    }

    @Test
    void pendingAckIsNotSentWhenFreshUsbGuardVerificationFails() {
        EndpointRegistration reg = EndpointRegistration.builder()
                .endpointId("EP-01").agentToken("tok-01")
                .currentPolicyVersion(4L).pendingAckVersion(4L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);
        when(adminServerClient.sendHeartbeat(any(), eq("tok-01"))).thenReturn(Optional.of(
                HeartbeatResponse.builder().serverPolicyVersion(4L).build()));
        when(policySyncService.syncPolicy(reg, 4L, null)).thenReturn(false);

        coordinator.performHeartbeatCycle();

        verify(adminServerClient, never()).acknowledgePolicy(any(), any(), any());
        verify(endpointManager, never()).clearPendingAck();
    }

    @Test
    @DisplayName("performHeartbeatCycle handles server unreachable gracefully without throwing exception")
    void serverUnreachableHandledGracefully() {
        EndpointRegistration reg = EndpointRegistration.builder()
                .endpointId("EP-01")
                .agentToken("tok-01")
                .currentPolicyVersion(2L)
                .build();

        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);
        when(adminServerClient.sendHeartbeat(any(), eq("tok-01"))).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> coordinator.performHeartbeatCycle());

        verify(policySyncService, never()).syncPolicy(any(), anyLong(), nullable(String.class));
        verify(eventSenderService, never()).requestOutboxDrain();
    }
    @Test
    void heartbeatIncludesLiveHealthEvidenceWithoutConflatingPolicyAck() {
        var health = mock(UsbGuardHealthProbe.class);
        when(health.measure(false)).thenReturn("DEGRADED");
        when(health.measure(true)).thenReturn("HEALTHY");
        coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient,
                policySyncService, eventSenderService, null, null, health);
        var reg = EndpointRegistration.builder().endpointId("EP-H").agentToken("tok-H")
                .currentPolicyVersion(2L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);
        when(adminServerClient.sendHeartbeat(any(HeartbeatRequest.class), eq("tok-H")))
                .thenReturn(Optional.of(HeartbeatResponse.builder().serverPolicyVersion(2L).build()));
        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();
        var captor = ArgumentCaptor.forClass(HeartbeatRequest.class);
        verify(adminServerClient, times(2)).sendHeartbeat(captor.capture(), eq("tok-H"));
        assertEquals("DEGRADED", captor.getAllValues().get(0).getUsbGuardStatus());
        assertEquals("HEALTHY", captor.getAllValues().get(1).getUsbGuardStatus());
    }

}
