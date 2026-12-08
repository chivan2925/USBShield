package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.AttachedAllowAttempt;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.event.EventSenderService;
import com.group.usbshield.agent.event.UsbEventPayload;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.sync.dto.WhitelistedDeviceDto;
import com.group.usbshield.agent.usbguard.AttachedAllowFixture;
import com.group.usbshield.agent.usbguard.UsbDeviceInfo;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttachedAllowRevisionFenceTest {
    private static final String HASH = "RevokedInV3";
    private static final UsbDeviceInfo BLOCKED = new UsbDeviceInfo(6, "block", "1234", "abcd", null,
            "Lab USB", HASH, List.of("08:06:50"), true, null);
    private final AdminServerClient server = mock(AdminServerClient.class);
    private final EndpointManager endpoints = mock(EndpointManager.class);
    private final UsbGuardGateway usbGuard = mock(UsbGuardGateway.class);
    private final EventSenderService events = mock(EventSenderService.class);
    private final Activation activation = mock(Activation.class);
    private final EndpointRegistration registration = EndpointRegistration.builder()
            .endpointId("EP-A").agentToken("fixture-token").currentPolicyVersion(1L).build();
    private final Object publicationLock = new Object();
    private final AtomicLong advertised = new AtomicLong(2);
    private final CountDownLatch paused = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);

    private interface Activation {
        void activate(String hash);
    }

    @BeforeEach
    void acknowledgeRevisionTwoAndCaptureDurableAttempts() {
        var snapshot = PolicyResponse.builder().policyVersion(2L).whitelistedDevices(List.of(
                WhitelistedDeviceDto.builder().fingerprintType("HASH").deviceHash(HASH).build())).build();
        when(server.fetchPolicy("EP-A", "fixture-token")).thenReturn(Optional.of(snapshot));
        when(server.acknowledgePolicy(eq("EP-A"), eq("fixture-token"), any()))
                .thenReturn(Optional.of(new AdminServerClient.Acknowledgment(true)));
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        when(endpoints.preparePolicy(same(registration), any(), any(), same(publicationLock))).thenReturn(true);
        when(endpoints.updateAppliedPolicyVersion(2L)).thenReturn(true);
        when(endpoints.clearPendingAck()).thenReturn(true);
        when(endpoints.storeAttachedAllows(same(registration), anyList())).thenAnswer(call -> {
            saveAttempts(call.getArgument(1));
            return true;
        });
        when(usbGuard.applyWhitelist(eq(List.of(HASH)), any())).thenReturn(true);
        when(usbGuard.listDevices()).thenReturn(List.of(BLOCKED));
        when(events.verifiedAllow(any(), any(), any(), any(), any())).thenReturn(UsbEventPayload.builder().build());
    }

    @Test
    void supersededWhileListingAfterAckSkipsActivationAndAttempt() throws Exception {
        when(usbGuard.listDevices()).thenAnswer(call -> {
            pauseWorker();
            return List.of(BLOCKED);
        });

        publishRevisionThreeWhilePaused();

        verifyNoInteractions(activation, events);
        verify(endpoints, never()).storeAttachedAllows(any(), anyList());
    }

    @Test
    void supersededAfterSavingAttemptButBeforeActivationKeepsPendingAttempt() throws Exception {
        when(endpoints.storeAttachedAllows(same(registration), anyList())).thenAnswer(call -> {
            saveAttempts(call.getArgument(1));
            pauseWorker();
            return true;
        });

        publishRevisionThreeWhilePaused();

        verifyNoInteractions(activation, events);
        assertUnconfirmedAttempt();
    }

    @Test
    void supersededDuringActivationSuppressesEvidenceAndKeepsPendingAttempt() throws Exception {
        doAnswer(call -> {
            assertFalse(Thread.holdsLock(publicationLock));
            pauseWorker();
            return null;
        }).when(activation).activate(HASH);

        publishRevisionThreeWhilePaused();

        verify(activation).activate(HASH);
        verifyNoInteractions(events);
        assertUnconfirmedAttempt();
    }

    private void publishRevisionThreeWhilePaused() throws Exception {
        var allow = AttachedAllowFixture.create(endpoints, usbGuard, events, activation::activate, 6,
                Instant.parse("2026-12-06T00:00:00Z"));
        var service = new PolicySyncService(server, usbGuard, endpoints, null, null, allow);
        var fence = new PolicySyncService.RevisionFence(publicationLock, version -> version >= advertised.get());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var sync = executor.submit(() -> service.syncPolicy(registration, 2, "usbdev", fence));
            try {
                assertTrue(paused.await(5, TimeUnit.SECONDS));
                verify(server).acknowledgePolicy(eq("EP-A"), eq("fixture-token"),
                        argThat(request -> request.getAppliedPolicyVersion() == 2L));
                synchronized (publicationLock) {
                    advertised.set(3);
                }
            } finally {
                resume.countDown();
            }
            sync.get(5, TimeUnit.SECONDS);
        }
    }

    private void pauseWorker() throws InterruptedException {
        paused.countDown();
        assertTrue(resume.await(5, TimeUnit.SECONDS));
    }

    private void saveAttempts(List<AttachedAllowAttempt> attempts) {
        registration.setAttachedAllows(List.copyOf(attempts));
    }

    private void assertUnconfirmedAttempt() {
        var attempts = registration.getAttachedAllows();
        assertEquals(1, attempts.size());
        assertEquals(HASH, attempts.getFirst().hash());
        assertNull(attempts.getFirst().evidence());
    }
}
