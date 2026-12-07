package com.group.usbshield.agent.usbguard;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.event.EventSenderService;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Consumer;

/** Wires the real attached-Allow path with a controllable, synthetic helper. */
public final class AttachedAllowFixture {
    private AttachedAllowFixture() {}

    public static AttachedStorageAllow create(EndpointManager endpoints, UsbGuardGateway usbGuard,
                                              EventSenderService events, Consumer<String> activate,
                                              int runtimeId, Instant observedAt) {
        return new AttachedStorageAllow(endpoints, usbGuard, hash -> {
            activate.accept(hash);
            return Optional.of(new AttachedStorageAllow.Confirmation(runtimeId, observedAt));
        }, events);
    }
}
