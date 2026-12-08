package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.endpoint.RevokeDeliveryState;
import com.group.usbshield.agent.sync.AdminServerClient.EnforcementDelivery;
import com.group.usbshield.agent.sync.dto.EnforcementReport;
import com.group.usbshield.agent.sync.dto.PolicyResponse.RevokeObligation;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke;
import com.group.usbshield.agent.usbguard.UsbInsertionTracker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** Called by the serialized policy sync after rule reconciliation and durable application. */
@Component
@Slf4j
class RevokeSync {
    // The native IPC deadline is 8 seconds. Start a durable receipt during long batches
    // while the observation window is still fresh and without holding up the next helper.
    private static final int NATIVE_CHECKS_BEFORE_EARLY_REPORT = 4;

    private final AttachedStorageRevoke helper;
    private final EndpointManager endpoints;
    private final AdminServerClient server;
    private final UsbInsertionTracker insertions;
    private final FileActivityEvidence activity;
    private final Map<UUID, Long> acceptedInsertions = new LinkedHashMap<>();
    private EndpointRegistration reportedRegistration;
    private PolicySnapshot.Observation reportedWindow;
    private long reportedVersion;

    @Autowired
    RevokeSync(AttachedStorageRevoke helper, EndpointManager endpoints, AdminServerClient server,
               UsbInsertionTracker insertions, FileActivityEvidence activity) {
        this.helper = helper;
        this.endpoints = endpoints;
        this.server = server;
        this.insertions = insertions;
        this.activity = activity;
    }

    RevokeSync(AttachedStorageRevoke helper, EndpointManager endpoints, AdminServerClient server,
               UsbInsertionTracker insertions) {
        this(helper, endpoints, server, insertions, null);
    }

    RevokeSync(AttachedStorageRevoke helper, EndpointManager endpoints, AdminServerClient server) {
        this(helper, endpoints, server, new UsbInsertionTracker());
    }

    void recheckLiveEvidence() {
        acceptedInsertions.clear();
    }

    boolean recoverLocally(EndpointRegistration registration, PolicySnapshot policy) {
        if (endpoints.getCurrentRegistration() != registration) return false;
        boolean complete = true;
        if (activity != null) insertions.trackOnly(policy.obligations().stream().map(RevokeObligation::hash).toList());
        var pass = activity == null ? null : activity.revokePass(insertions, () -> endpoints.getCurrentRegistration() == registration);
        try {
            for (var item : policy.obligations()) {
                if (endpoints.getCurrentRegistration() != registration) return false;
                if (block(item.hash(), pass).outcome() == AttachedStorageRevoke.Outcome.FAILED) complete = false;
            }
            return complete;
        } finally {
            if (pass != null && endpoints.getCurrentRegistration() == registration) pass.passFinished();
        }
    }

    void reconcile(EndpointRegistration registration, PolicySnapshot policy, String linuxUsername) {
        var window = policy.observation();
        if (window == null || endpoints.getCurrentRegistration() != registration) return;
        var stored = registration.getRevokeDelivery();
        if (stored != null && stored.credentialGeneration() > window.generation()) return;
        long sequence = stored != null && stored.credentialGeneration() == window.generation()
                ? stored.lastSequence() : 0;
        long version = policy.checkpoint().version();
        var active = new LinkedHashMap<UUID, RevokeObligation>();
        policy.obligations().forEach(item -> active.put(UUID.fromString(item.id()), item));
        if (reportedRegistration != registration || !window.equals(reportedWindow) || reportedVersion != version) {
            recheckLiveEvidence();
            reportedRegistration = registration;
            reportedWindow = window;
            reportedVersion = version;
        }
        acceptedInsertions.keySet().retainAll(active.keySet());
        var hashes = new LinkedHashSet<String>();
        active.values().forEach(item -> hashes.add(item.hash()));
        insertions.trackOnly(hashes);
        var pending = new LinkedHashMap<UUID, EnforcementReport>();
        if (stored != null && stored.credentialGeneration() == window.generation()) {
            for (var report : stored.pending()) {
                if (active.containsKey(report.obligationId())) pending.put(report.obligationId(), report);
            }
        }
        if (active.isEmpty() && (stored == null || stored.pending().isEmpty())) return;

        var order = new LinkedHashSet<>(pending.keySet());
        active.forEach((id, obligation) -> {
            var accepted = acceptedInsertions.get(id);
            if (accepted == null || accepted != insertions.version(obligation.hash())) order.add(id);
        });
        var observedInsertions = new LinkedHashMap<UUID, Long>();
        FutureTask<EnforcementDelivery> early = null;
        int observed = 0;
        var pass = activity == null ? null : activity.revokePass(insertions, () -> endpoints.getCurrentRegistration() == registration);
        try {
            for (var id : order) {
                if (endpoints.getCurrentRegistration() != registration) return;

                // Recheck live evidence before replaying any durable observation.
                String hash = active.get(id).hash();
                observedInsertions.put(id, insertions.version(hash));
                var result = block(hash, pass);
                var report = pending.get(id);
                if (!sameEvidence(report, result, window, version)) {
                    report = new EnforcementReport(id, version, window.id(), ++sequence,
                            result.outcome(), result.matched(), result.verified(), result.failure(),
                            result.outcome() == AttachedStorageRevoke.Outcome.CONFIRMED ? linuxUsername : null);
                }
                pending.put(id, report);
                if (++observed == NATIVE_CHECKS_BEFORE_EARLY_REPORT && order.size() > observed
                        && save(registration, window, sequence, pending)) {
                    var firstReport = pending.get(order.getFirst());
                    early = new FutureTask<>(() -> reportIfCurrent(registration, firstReport));
                    Thread.ofVirtual().name("usbshield-early-revoke-report").start(early);
                }
            }
            if (!save(registration, window, sequence, pending) || pending.isEmpty()) return;

            deliver(registration, window, sequence, pending, observedInsertions, order, early);
        } finally {
            if (early != null) early.cancel(true);
            if (pass != null && endpoints.getCurrentRegistration() == registration) pass.passFinished();
        }
    }

    private AttachedStorageRevoke.Result block(String hash, FileActivityEvidence.RevokePass pass) {
        var at = pass == null ? null : pass.starting(hash);
        var result = helper.block(hash);
        if (pass != null) pass.blocked(hash, at, result);
        return result;
    }

    private void deliver(EndpointRegistration registration, PolicySnapshot.Observation window, long sequence,
                         Map<UUID, EnforcementReport> pending, Map<UUID, Long> observedInsertions, Iterable<UUID> order,
                         FutureTask<EnforcementDelivery> early) {
        boolean madeProgress = false;
        for (var id : order) {
            if (endpoints.getCurrentRegistration() != registration) return;
            var delivery = early == null ? reportIfCurrent(registration, pending.get(id)) : awaitEarlyReport(early);
            early = null;
            switch (delivery) {
                case ACCEPTED -> {
                    var outcome = pending.remove(id).outcome();
                    if (outcome == AttachedStorageRevoke.Outcome.CONFIRMED
                            || outcome == AttachedStorageRevoke.Outcome.NOT_PRESENT) {
                        acceptedInsertions.put(id, observedInsertions.get(id));
                    } else {
                        acceptedInsertions.remove(id);
                    }
                    madeProgress = true;
                }
                case REJECTED -> {
                    pending.remove(id);
                    madeProgress = true;
                    log.warn("Central rejected an enforcement report; the next pull will observe the current policy");
                }
                case WINDOW_EXPIRED, RETRY -> {
                    // If one item consumed the entire window, allow another to lead the next retry.
                    if (!madeProgress) pending.put(id, pending.remove(id));
                    save(registration, window, sequence, pending);
                    return;
                }
            }
        }
        save(registration, window, sequence, pending);
    }

    private EnforcementDelivery reportIfCurrent(EndpointRegistration registration, EnforcementReport report) {
        if (endpoints.getCurrentRegistration() != registration) return EnforcementDelivery.RETRY;
        return server.reportEnforcement(registration.getEndpointId(), registration.getAgentToken(), report);
    }

    private static EnforcementDelivery awaitEarlyReport(FutureTask<EnforcementDelivery> report) {
        try {
            return report.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failed) {
            log.warn("Early Revoke report did not complete; retaining durable evidence for retry");
        }
        return EnforcementDelivery.RETRY;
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
