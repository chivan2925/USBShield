package com.group.usbshield.agent.endpoint;

import com.group.usbshield.agent.sync.dto.EnforcementReport;

import java.util.List;

/** At most one pending result per obligation in the last observed policy window. */
public record RevokeDeliveryState(long credentialGeneration, long lastSequence, List<EnforcementReport> pending) {
    public RevokeDeliveryState {
        if (credentialGeneration < 1 || lastSequence < 0) throw new IllegalArgumentException("Invalid Revoke sequence");
        pending = List.copyOf(pending);
    }
}
