package com.group.usbshield.agent.usbguard;

import com.group.usbshield.agent.endpoint.AttachedAllowAttempt;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.event.EventSenderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** In-place activation only follows a successful reconciliation of a Central snapshot. */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "usbshield.agent", name = "native-revoke-enabled", havingValue = "true")
public final class AttachedStorageAllow {
    interface NativeOperation {
        Optional<Confirmation> activate(String hash) throws IOException;
    }

    record Confirmation(int runtimeId, Instant observedAt) {}

    private record Candidate(int runtimeId, String hash) {
        Candidate(UsbDeviceInfo device) {
            this(device.runtimeId(), device.hash());
        }

        Candidate(AttachedAllowAttempt attempt) {
            this(attempt.runtimeId(), attempt.hash());
        }
    }

    private final EndpointManager endpoints;
    private final UsbGuardGateway usbGuard;
    private final NativeOperation helper;
    private final EventSenderService events;
    AttachedStorageAllow(EndpointManager endpoints, UsbGuardGateway usbGuard, NativeOperation helper,
                         EventSenderService events) {
        this.endpoints = endpoints;
        this.usbGuard = usbGuard;
        this.helper = helper;
        this.events = events;
    }

    public void reconcile(EndpointRegistration registration, List<String> allowed, String linuxUsername,
                          BooleanSupplier mayApply) {
        if (endpoints.getCurrentRegistration() != registration) return;
        List<AttachedAllowAttempt> previous = registration.getAttachedAllows() == null
                ? List.of() : registration.getAttachedAllows();

        Set<String> grants = Set.copyOf(allowed);
        List<UsbDeviceInfo> devices = grants.isEmpty() ? List.of() : usbGuard.listDevices();
        if (!mayApply.getAsBoolean()) return;
        var attached = new LinkedHashMap<Candidate, UsbDeviceInfo>();
        for (var device : devices) {
            if (device.massStorage() && device.runtimeId() > 0 && device.hash() != null
                    && grants.contains(device.hash())) attached.put(new Candidate(device), device);
        }

        var pending = new LinkedHashMap<Candidate, AttachedAllowAttempt>();
        for (var attempt : previous) {
            if (attempt.evidence() != null) events.enqueuePayload(attempt.evidence());
            else if (attached.containsKey(new Candidate(attempt))) pending.put(new Candidate(attempt), attempt);
        }
        attached.forEach((candidate, device) -> {
            if ("block".equalsIgnoreCase(device.state())) {
                pending.computeIfAbsent(candidate,
                        key -> new AttachedAllowAttempt(key.runtimeId(), key.hash(), UUID.randomUUID(), null));
            }
        });
        if (pending.isEmpty()) {
            if (!previous.isEmpty()) endpoints.storeAttachedAllows(registration, List.of());
            return;
        }

        // Spend at most one native operation per sync. Persist round-robin order before the call.
        var key = pending.keySet().iterator().next();
        var next = pending.remove(key);
        pending.put(key, next);
        if (!endpoints.storeAttachedAllows(registration, List.copyOf(pending.values()))) return;

        try {
            if (!mayApply.getAsBoolean()) return;
            var result = helper.activate(next.hash());
            if (!mayApply.getAsBoolean()) return;
            if (result.isEmpty() || result.get().runtimeId() != next.runtimeId()) {
                log.warn("USB Allow applied in rules; attached storage is not verified yet");
                return;
            }
            var evidence = events.verifiedAllow(registration, attached.get(key), linuxUsername,
                    result.get().observedAt(), next.eventId());
            pending.put(key, next.confirmed(evidence));
            if (!endpoints.storeAttachedAllows(registration, List.copyOf(pending.values()))) return;
            events.enqueuePayload(evidence);
            pending.remove(key);
            endpoints.storeAttachedAllows(registration, List.copyOf(pending.values()));
        } catch (IOException | RuntimeException failure) {
            log.warn("Attached USB Allow verification pending ({})", failure.getClass().getSimpleName());
        }
    }
}
