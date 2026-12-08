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
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.support.SimpleTriggerContext;

import java.util.Optional;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.Executor;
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

    @Test
    void schedulesStartupJitterAndEnrollmentRetryWithTheCentralDelayAsAFloor() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        var context = new SimpleTriggerContext(Clock.fixed(now, ZoneOffset.UTC));
        var scheduler = mock(TaskScheduler.class);
        var task = ArgumentCaptor.forClass(Runnable.class);
        var trigger = ArgumentCaptor.forClass(Trigger.class);
        var backoff = new HeartbeatBackoff(5_000, bound -> bound - 1);
        coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService,
                eventSenderService, null, null, null, () -> 1, Runnable::run, scheduler, backoff);
        coordinator.start();
        verify(scheduler).schedule(task.capture(), trigger.capture());
        assertEquals(now.plusSeconds(5), trigger.getValue().nextExecution(context));
        long[] expected = {5, 10, 20, 40, 60, 60};
        for (long seconds : expected) {
            task.getValue().run();
            context.update(now, now, now);
            assertEquals(now.plusSeconds(seconds), trigger.getValue().nextExecution(context));
        }
        verify(endpointManager, times(expected.length)).ensureEnrolled();
        when(adminServerClient.retryAfterMillis()).thenReturn(65_000L);
        assertEquals(now.plusSeconds(65), trigger.getValue().nextExecution(context));
        task.getValue().run();
        verify(endpointManager, times(expected.length)).ensureEnrolled();
        assertEquals(0, new HeartbeatBackoff(5_000, bound -> 0).initialDelayMs());
        assertEquals(0, new HeartbeatBackoff(5_000, bound -> 0).nextDelayMs(false));
        assertEquals(5_000, backoff.nextDelayMs(true));
        assertEquals(5_000, backoff.nextDelayMs(false));
    }

    @Test
    void aDelayedSnapshotCannotApplyAfterHeartbeatLearnsOfANewerRevision() throws Exception {
        var registration = EndpointRegistration.builder().endpointId("EP-01").agentToken("fixture-token")
                .currentPolicyVersion(1L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(registration);
        when(endpointManager.preparePolicy(eq(registration), any(), any(), any())).thenReturn(true);
        when(adminServerClient.sendHeartbeat(any(), anyString())).thenReturn(
                Optional.of(HeartbeatResponse.builder().serverPolicyVersion(2L).build()),
                Optional.of(HeartbeatResponse.builder().serverPolicyVersion(3L).build()));
        var pullEntered = new CountDownLatch(1);
        var releasePull = new CountDownLatch(1);
        when(adminServerClient.fetchPolicy("EP-01", "fixture-token")).thenAnswer(call -> {
            pullEntered.countDown();
            assertTrue(releasePull.await(5, TimeUnit.SECONDS));
            return Optional.of(com.group.usbshield.agent.sync.dto.PolicyResponse.builder().policyVersion(2L)
                    .whitelistedDevices(java.util.List.of(com.group.usbshield.agent.sync.dto.WhitelistedDeviceDto
                            .builder().fingerprintType("HASH").deviceHash("RevokedInV3").build()))
                    .build());
        });
        var rules = mock(com.group.usbshield.agent.usbguard.UsbGuardGateway.class);
        var service = new PolicySyncService(adminServerClient, rules, endpointManager);
        try (var worker = Executors.newSingleThreadExecutor()) {
            coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient, service,
                    eventSenderService, null, null, null, () -> 1, worker, null, null);
            try {
                coordinator.performHeartbeatCycle();
                assertTrue(pullEntered.await(3, TimeUnit.SECONDS));
                coordinator.performHeartbeatCycle();
            } finally {
                releasePull.countDown();
            }
            worker.submit(() -> {}).get(3, TimeUnit.SECONDS);
        }
        verify(endpointManager, never()).preparePolicy(any(), any(), any(), any());
        verify(rules, never()).applyWhitelist(any(), any());
        verify(adminServerClient, never()).acknowledgePolicy(any(), any(), any());
    }

    @Test
    void pendingPolicyWorkerDoesNotBlockTheNextHeartbeatOrQueueDuplicateWork() {
        var worker = mock(Executor.class);
        var work = ArgumentCaptor.forClass(Runnable.class);
        var reg = EndpointRegistration.builder().endpointId("EP-01").agentToken("fixture-token")
                .currentPolicyVersion(1L).build();
        when(endpointManager.ensureEnrolled()).thenReturn(true);
        when(endpointManager.getCurrentRegistration()).thenReturn(reg);
        when(adminServerClient.sendHeartbeat(any(), anyString())).thenReturn(
                Optional.of(HeartbeatResponse.builder().serverPolicyVersion(2L).build()),
                Optional.of(HeartbeatResponse.builder().serverPolicyVersion(3L).build()));
        coordinator = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService,
                eventSenderService, null, null, null, () -> 1, worker, null, null);
        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();
        verify(adminServerClient, times(2)).sendHeartbeat(any(), anyString());
        verify(eventSenderService, times(2)).requestOutboxDrain();
        verify(worker).execute(work.capture());
        verifyNoInteractions(policySyncService);
        work.getValue().run();
        coordinator.performHeartbeatCycle();
        verify(worker, times(2)).execute(work.capture());
        work.getValue().run();
        verify(policySyncService).syncPolicy(same(reg), eq(3L), isNull(), any());
    }

    @BeforeEach
    void setUp() {
        endpointManager = mock(EndpointManager.class);
        adminServerClient = mock(AdminServerClient.class);
        policySyncService = mock(PolicySyncService.class);
        eventSenderService = mock(EventSenderService.class);
        when(policySyncService.syncPolicy(any(), anyLong(), nullable(String.class), any())).thenReturn(true);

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
        verify(policySyncService, never()).syncPolicy(any(), anyLong(), nullable(String.class), any());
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

        verify(policySyncService, times(1)).syncPolicy(same(reg), eq(2L), eq("usbdev"), any());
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
            return false;
        }).when(spool).drainOutbox("EP-01", "fixture-token", adminServerClient);
        var events = new EventSenderService(endpointManager, null, null, adminServerClient, spool);
        var heartbeat = new HeartbeatCoordinator(endpointManager, adminServerClient, policySyncService, events);

        try (var executor = Executors.newSingleThreadExecutor()) {
            try {
                executor.submit(heartbeat::performHeartbeatCycle).get(3, TimeUnit.SECONDS);
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                executor.submit(heartbeat::performHeartbeatCycle).get(3, TimeUnit.SECONDS);
                verify(policySyncService).syncPolicy(same(registration), eq(3L), isNull(), any());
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

        verify(policySyncService).syncPolicy(same(reg), eq(3L), isNull(), any());
        coordinator.performHeartbeatCycle();
        verify(policySyncService, times(1)).syncPolicy(same(reg), eq(3L), isNull(), any());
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
        verify(policySyncService, times(1)).syncPolicy(same(reg), eq(4L), isNull(), any());
        clock.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(15));
        coordinator.performHeartbeatCycle();

        verify(policySyncService, times(2)).syncPolicy(same(reg), eq(4L), isNull(), any());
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
        when(policySyncService.syncPolicy(same(reg), eq(5L), isNull(), any())).thenReturn(false);

        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();

        verify(policySyncService).syncPolicy(same(reg), eq(5L), isNull(), any());
        verify(policySyncService).syncPolicy(same(reg), eq(6L), isNull(), any());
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
        when(policySyncService.syncPolicy(same(reg), eq(6L), isNull(), any())).thenReturn(false, true);

        coordinator.performHeartbeatCycle();
        clock.addAndGet(java.util.concurrent.TimeUnit.SECONDS.toNanos(15));
        coordinator.performHeartbeatCycle();
        coordinator.performHeartbeatCycle();

        verify(policySyncService, never()).syncPolicy(same(reg), eq(5L), isNull(), any());
        verify(policySyncService).recoverOffline(same(reg), any(PolicySyncService.RevisionFence.class));
        verify(policySyncService, times(2)).syncPolicy(same(reg), eq(6L), isNull(), any());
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
        when(policySyncService.syncPolicy(same(reg), eq(4L), isNull(), any())).thenReturn(false);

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

        verify(policySyncService, never()).syncPolicy(any(), anyLong(), nullable(String.class), any());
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
