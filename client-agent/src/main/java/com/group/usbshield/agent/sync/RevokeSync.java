package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.endpoint.RevokeDeliveryState;
import com.group.usbshield.agent.sync.dto.EnforcementReport;
import com.group.usbshield.agent.sync.dto.PolicyResponse.RevokeObligation;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Called by the serialized policy sync after rule reconciliation and durable application. */
@Component
@RequiredArgsConstructor
@Slf4j
class RevokeSync {
    private final AttachedStorageRevoke helper;
    private final EndpointManager endpoints;
    private final AdminServerClient server;

    void reconcile(EndpointRegistration registration, PolicySnapshot policy) {
        var window = policy.observation();
        if (window == null || endpoints.getCurrentRegistration() != registration) return;
        var stored = registration.getRevokeDelivery();
        if (stored != null && stored.credentialGeneration() > window.generation()) return;
        long sequence = stored != null && stored.credentialGeneration() == window.generation()
                ? stored.lastSequence() : 0;
        long version = policy.checkpoint().version();
        var active = new LinkedHashMap<UUID, RevokeObligation>();
        policy.obligations().forEach(item -> active.put(UUID.fromString(item.id()), item));
        var pending = new LinkedHashMap<UUID, EnforcementReport>();
        if (stored != null && stored.credentialGeneration() == window.generation()) {
            for (var report : stored.pending()) {
                if (active.containsKey(report.obligationId())) pending.put(report.obligationId(), report);
            }
        }
        if (active.isEmpty() && (stored == null || stored.pending().isEmpty())) return;

        var order = new LinkedHashSet<>(pending.keySet());
        order.addAll(active.keySet());
        boolean canDeliver = true;
        boolean madeProgress = false;
        UUID deferFirst = null;
        for (var id : order) {
            if (endpoints.getCurrentRegistration() != registration) return;

            // Recheck live evidence after a reconnect or restart before replaying a durable observation.
            var result = helper.block(active.get(id).hash());
            var report = pending.get(id);
            if (!sameEvidence(report, result, window, version)) {
                report = new EnforcementReport(id, version, window.id(), ++sequence,
                        result.outcome(), result.matched(), result.verified(), result.failure());
            }
            pending.put(id, report);
            // A report stall must not prevent other local Revoke operations from running.
            if (!canDeliver) continue;
            if (!save(registration, window, sequence, pending)) {
                canDeliver = false;
                continue;
            }

            var delivery = server.reportEnforcement(registration.getEndpointId(), registration.getAgentToken(), report);
            switch (delivery) {
                case ACCEPTED -> {
                    pending.remove(id);
                    madeProgress = true;
                }
                case REJECTED -> {
                    pending.remove(id);
                    madeProgress = true;
                    log.warn("Central rejected an enforcement report; the next pull will observe the current policy");
                }
                case WINDOW_EXPIRED, RETRY -> {
                    canDeliver = false;
                    if (!madeProgress) deferFirst = id;
                }
            }
        }
        if (deferFirst != null) {
            // If one item consumed the entire window, let another pending item go first next time.
            pending.put(deferFirst, pending.remove(deferFirst));
        }
        save(registration, window, sequence, pending);
    }

    private static boolean sameEvidence(EnforcementReport report, AttachedStorageRevoke.Result result,
                                        PolicySnapshot.Observation window, long version) {
        return report != null && report.observedPolicyVersion() == version
                && report.observationWindowId().equals(window.id()) && report.outcome() == result.outcome()
                && report.matched() == result.matched() && report.verified() == result.verified()
                && report.failure() == result.failure();
    }

    private boolean save(EndpointRegistration registration, PolicySnapshot.Observation window, long sequence,
                         Map<UUID, EnforcementReport> pending) {
        boolean saved = endpoints.storeRevokeDelivery(registration,
                new RevokeDeliveryState(window.generation(), sequence, List.copyOf(pending.values())));
        if (!saved) {
            log.warn("Could not persist Revoke results; withholding pending enforcement reports");
        }
        return saved;
    }
}
