package com.group.usbshield.agent.usbguard;

import com.group.usbshield.agent.endpoint.AttachedAllowAttempt;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.event.EventSenderService;
import com.group.usbshield.agent.event.UsbEventPayload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttachedStorageAllowTest {
    private static final BooleanSupplier CURRENT_REVISION = () -> true;
    private final UsbGuardGateway gateway = mock(UsbGuardGateway.class);
    private final AttachedStorageAllow.NativeOperation helper = mock(AttachedStorageAllow.NativeOperation.class);
    private final EventSenderService events = mock(EventSenderService.class);
    private final EndpointManager endpoints = mock(EndpointManager.class);
    private final AttachedStorageAllow allow = new AttachedStorageAllow(endpoints, gateway, helper, events);
    private final EndpointRegistration endpoint = EndpointRegistration.builder().endpointId("EP-A").build();
    private final Instant observed = Instant.parse("2026-12-02T06:00:00Z");

    @BeforeEach
    void persistEndpointAttempts() {
        when(endpoints.getCurrentRegistration()).thenReturn(endpoint);
        when(endpoints.storeAttachedAllows(eq(endpoint), anyList())).thenAnswer(call -> {
            List<AttachedAllowAttempt> attempts = call.getArgument(1);
            endpoint.setAttachedAllows(List.copyOf(attempts));
            return true;
        });
        when(events.verifiedAllow(eq(endpoint), any(), nullable(String.class), any(), any())).thenAnswer(call ->
                UsbEventPayload.builder().eventId(call.getArgument(4, UUID.class).toString())
                        .occurredAt(call.getArgument(3)).build());
    }

    @Test
    void reportsVerifiedStorageSeparatelyAndDoesNotReapplyAnAlreadyAllowedDevice() throws Exception {
        var blocked = device(6, "block", "granted-hash", true);
        var unrelated = device(8, "block", "ungranted", true);
        var keyboard = device(9, "block", "keyboard", false);
        var active = device(6, "allow", "granted-hash", true);
        when(gateway.listDevices()).thenReturn(List.of(blocked, unrelated, keyboard), List.of(active));
        when(helper.activate("granted-hash")).thenReturn(confirmation(6));

        allow.reconcile(endpoint, List.of("granted-hash", "keyboard"), "usbdev", CURRENT_REVISION);
        allow.reconcile(endpoint, List.of("granted-hash", "keyboard"), "usbdev", CURRENT_REVISION);

        verify(helper).activate("granted-hash");
        verifyNoMoreInteractions(helper);
        verify(events).verifiedAllow(eq(endpoint), eq(blocked), eq("usbdev"), eq(observed), any());
        verify(events).enqueuePayload(argThat(payload -> observed.equals(payload.getOccurredAt())));
    }

    @Test
    void waitsForTheSameRuntimeIdAndRetriesConfirmationWhenStorageEnumerationLags() throws Exception {
        var blocked = device(6, "block", "storage", true);
        var active = device(6, "allow", "storage", true);
        when(gateway.listDevices()).thenReturn(List.of(blocked), List.of(active), List.of(active));
        when(helper.activate("storage")).thenReturn(Optional.empty(), confirmation(8), confirmation(6));

        allow.reconcile(endpoint, List.of("storage"), "usbdev", CURRENT_REVISION);
        allow.reconcile(endpoint, List.of("storage"), "usbdev", CURRENT_REVISION);
        verify(events, never()).enqueuePayload(any());
        allow.reconcile(endpoint, List.of("storage"), "usbdev", CURRENT_REVISION);
        verify(events).verifiedAllow(eq(endpoint), eq(active), eq("usbdev"), eq(observed), any());
    }

    @Test
    void doesNotRetryPendingActivationAfterTheGrantHasBeenWithdrawn() throws Exception {
        var blocked = device(6, "block", "storage", true);
        var active = device(6, "allow", "storage", true);
        when(gateway.listDevices()).thenReturn(List.of(blocked), List.of(active), List.of(active));
        when(helper.activate("storage")).thenReturn(Optional.empty());

        allow.reconcile(endpoint, List.of("storage"), null, CURRENT_REVISION);
        allow.reconcile(endpoint, List.of("another"), null, CURRENT_REVISION);
        allow.reconcile(endpoint, List.of("storage"), null, CURRENT_REVISION);

        verify(helper).activate("storage");
        verify(events, never()).enqueuePayload(any());
    }

    @Test
    void stillVerifiesAlreadyAuthorizedUsbAfterAgentRestart() throws Exception {
        var blocked = device(6, "block", "storage", true);
        var active = device(6, "allow", "storage", true);
        when(gateway.listDevices()).thenReturn(List.of(blocked), List.of(active));
        when(helper.activate("storage")).thenReturn(Optional.empty(), confirmation(6));
        allow.reconcile(endpoint, List.of("storage"), null, CURRENT_REVISION);
        var eventId = endpoint.getAttachedAllows().getFirst().eventId();

        new AttachedStorageAllow(endpoints, gateway, helper, events)
                .reconcile(endpoint, List.of("storage"), null, CURRENT_REVISION);
        verify(events).verifiedAllow(endpoint, active, null, observed, eventId);
        assertTrue(endpoint.getAttachedAllows().isEmpty());
    }

    @Test
    void retriesTheExactEvidenceAfterAnOutboxFailureWithoutReauthorizing() throws Exception {
        var blocked = device(6, "block", "storage", true);
        when(gateway.listDevices()).thenReturn(List.of(blocked), List.of());
        when(helper.activate("storage")).thenReturn(confirmation(6));
        doThrow(new IllegalStateException("spool fixture")).doNothing().when(events).enqueuePayload(any());
        allow.reconcile(endpoint, List.of("storage"), "usbdev", CURRENT_REVISION);
        var proof = endpoint.getAttachedAllows().getFirst().evidence();
        assertNotNull(proof);

        new AttachedStorageAllow(endpoints, gateway, helper, events)
                .reconcile(endpoint, List.of("storage"), null, CURRENT_REVISION);

        verify(helper).activate("storage");
        verify(events, times(2)).enqueuePayload(same(proof));
        assertTrue(endpoint.getAttachedAllows().isEmpty());
    }

    @Test
    void boundsEachSyncAndRotatesPastAnUnverifiedDevice() throws Exception {
        when(gateway.listDevices()).thenReturn(List.of(
                device(6, "block", "first", true), device(7, "block", "second", true)));
        when(helper.activate("first")).thenReturn(Optional.empty());
        when(helper.activate("second")).thenReturn(confirmation(7));

        allow.reconcile(endpoint, List.of("first", "second"), null, CURRENT_REVISION);
        verify(helper, never()).activate("second");
        allow.reconcile(endpoint, List.of("first", "second"), null, CURRENT_REVISION);
        verify(helper).activate("second");
        verify(helper).activate("first");
    }

    private Optional<AttachedStorageAllow.Confirmation> confirmation(int runtimeId) {
        return Optional.of(new AttachedStorageAllow.Confirmation(runtimeId, observed));
    }

    private static UsbDeviceInfo device(int id, String state, String hash, boolean storage) {
        return new UsbDeviceInfo(id, state, "1234", "abcd", null, "Lab USB", hash,
                List.of(storage ? "08:06:50" : "03:01:01"), storage, null);
    }
}
