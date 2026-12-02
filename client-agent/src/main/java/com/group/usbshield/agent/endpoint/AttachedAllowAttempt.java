package com.group.usbshield.agent.endpoint;

import com.group.usbshield.agent.event.UsbEventPayload;

import java.util.UUID;

/** Durable intent to inspect an attachment and, once available, its exact outbox record. */
public record AttachedAllowAttempt(int runtimeId, String hash, UUID eventId, UsbEventPayload evidence) {
    public AttachedAllowAttempt confirmed(UsbEventPayload payload) {
        return new AttachedAllowAttempt(runtimeId, hash, eventId, payload);
    }
}
