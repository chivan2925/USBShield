package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.endpoint.PolicyCheckpoint;
import com.group.usbshield.agent.sync.dto.PolicyAckRequest;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.usbguard.AttachedStorageAllow;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import org.springframework.lang.Nullable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Slf4j
@Service
public class PolicySyncService {

    private final AdminServerClient adminServerClient;
    private final UsbGuardGateway usbGuardGateway;
    private final EndpointManager endpointManager;
    private final UsbGuardHealthProbe healthProbe;
    private final RevokeSync revokeSync;
    private final AttachedStorageAllow attachedAllow;
    private EndpointRegistration recoveredRegistration;
    private PolicyCheckpoint recoveredCheckpoint;

    @org.springframework.beans.factory.annotation.Autowired
    PolicySyncService(AdminServerClient adminServerClient,
                             UsbGuardGateway usbGuardGateway,
                             EndpointManager endpointManager,
                             UsbGuardHealthProbe healthProbe, RevokeSync revokeSync,
                             @Nullable AttachedStorageAllow attachedAllow) {
        this.adminServerClient = adminServerClient;
        this.usbGuardGateway = usbGuardGateway;
        this.endpointManager = endpointManager;
        this.healthProbe = healthProbe;
        this.revokeSync = revokeSync;
        this.attachedAllow = attachedAllow;
    }

    PolicySyncService(AdminServerClient adminServerClient, UsbGuardGateway usbGuardGateway,
                      EndpointManager endpointManager, UsbGuardHealthProbe healthProbe, RevokeSync revokeSync) {
        this(adminServerClient, usbGuardGateway, endpointManager, healthProbe, revokeSync, null);
    }

    public PolicySyncService(AdminServerClient adminServerClient, UsbGuardGateway usbGuardGateway,
                             EndpointManager endpointManager, UsbGuardHealthProbe healthProbe) {
        this(adminServerClient, usbGuardGateway, endpointManager, healthProbe, null);
    }

    /** Backward-compatible constructor for isolated unit tests. */
    public PolicySyncService(AdminServerClient adminServerClient,
                             UsbGuardGateway usbGuardGateway,
                             EndpointManager endpointManager) {
        this(adminServerClient, usbGuardGateway, endpointManager, null);
    }

    /**
     * Kéo desired policy mới từ Admin Server và nạp vào USBGuard Engine
     */
    public boolean syncPolicy(EndpointRegistration registration) {
        return syncPolicy(registration, 0, null);
    }

    synchronized boolean syncPolicy(EndpointRegistration registration, long advertisedVersion, String linuxUsername) {
        String endpointId = registration.getEndpointId();
        String agentToken = registration.getAgentToken();

        Optional<PolicyResponse> policyOpt = adminServerClient.fetchPolicy(endpointId, agentToken);
        if (policyOpt.isEmpty()) {
            log.warn("Could not retrieve desired policy from Admin Server");
            recoverOffline(registration);
            return false;
        }

        long appliedVersion = registration.getCurrentPolicyVersion() == null ? 0 : registration.getCurrentPolicyVersion();
        PolicySnapshot snapshot;
        try {
            snapshot = PolicySnapshot.read(endpointId, policyOpt.get(), Math.max(appliedVersion, advertisedVersion));
        } catch (IllegalArgumentException invalid) {
            log.warn("Refusing policy snapshot: {}", invalid.getMessage());
            return false;
        }
        long newVersion = snapshot.checkpoint().version();
        if (!endpointManager.preparePolicy(registration, snapshot.checkpoint())) {
            log.warn("Policy revision {} conflicts with local state or its checkpoint could not be saved", newVersion);
            return false;
        }
        var fingerprints = snapshot.hashes();
        log.info("Reconciling policy revision {} with {} allowed HASHes", newVersion, fingerprints.size());

        // Nạp vào USBGuard Engine (qua Adapter của Member 2)
        boolean applied = false;
        try {
            applied = usbGuardGateway.applyWhitelist(fingerprints);
        } catch (RuntimeException error) {
            log.error("USBGuard reconciliation failed; withholding policy ACK: {}", error.getMessage());
        }
        if (!applied) {
            log.error("Failed to apply policy rules to USBGuard; withholding version update and ACK.");
            if (revokeSync != null) revokeSync.recoverLocally(registration, snapshot);
            return false;
        }

        // Cập nhật version local và đánh dấu cần ACK (fail-safe persistence)
        boolean persisted = endpointManager.updateAppliedPolicyVersion(newVersion);
        if (!persisted) {
            log.error("Failed to persist applied policy version {} to disk. Aborting acknowledgment to maintain fail-safe state.", newVersion);
            if (revokeSync != null) revokeSync.recoverLocally(registration, snapshot);
            return false;
        }

        // Keep the complete verified managed-rule set for live health inspection.
        if (healthProbe != null) healthProbe.recordAppliedHashes(fingerprints);

        if (revokeSync != null) {
            try {
                revokeSync.reconcile(registration, snapshot, linuxUsername);
            } catch (RuntimeException failure) {
                log.warn("Revoke enforcement failed before reporting ({})", failure.getClass().getSimpleName());
            }
        }

        // Gửi ACK lên Server
        PolicyAckRequest ackRequest = PolicyAckRequest.builder()
                .appliedPolicyVersion(newVersion)
                .ruleCount(fingerprints.size())
                .linuxUsername(linuxUsername)
                .build();
        var ack = adminServerClient.acknowledgePolicy(endpointId, agentToken, ackRequest);
        if (ack.isPresent()) {
            boolean cleared = endpointManager.clearPendingAck();
            if (cleared) {
                log.info("Policy synchronization to version {} completed and ACK confirmed by server.", newVersion);
            } else {
                log.warn("Server confirmed ACK for version {}, but failed to clear pending ACK from disk. Will retry clearing on next cycle.", newVersion);
            }
        } else {
            log.warn("Policy version {} applied locally, but server ACK failed. Will retry on next heartbeat cycle.", newVersion);
        }

        if (attachedAllow != null && ack.filter(AdminServerClient.Acknowledgment::canActivateAttachedUsb).isPresent()) {
            try {
                attachedAllow.reconcile(registration, fingerprints, linuxUsername);
            } catch (RuntimeException failure) {
                log.warn("Attached USB Allow could not be inspected ({})", failure.getClass().getSimpleName());
            }
        }
        return true;
    }

    synchronized void recoverOffline(EndpointRegistration registration) {
        var saved = registration.getPolicyCheckpoint();
        if (saved == null || saved.hashes() == null) return;
        if (registration == recoveredRegistration && saved.equals(recoveredCheckpoint)
                && (healthProbe == null || "HEALTHY".equals(healthProbe.measure(true)))) return;
        long applied = registration.getCurrentPolicyVersion() == null ? 0 : registration.getCurrentPolicyVersion();
        try {
            var snapshot = PolicySnapshot.restore(registration.getEndpointId(), saved, applied);
            if (!endpointManager.preparePolicy(registration, saved)) return;
            if (!usbGuardGateway.applyWhitelist(snapshot.hashes())) {
                if (revokeSync != null) revokeSync.recoverLocally(registration, snapshot);
                return;
            }
            boolean blocked = revokeSync == null ? snapshot.obligations().isEmpty()
                    : revokeSync.recoverLocally(registration, snapshot);
            if (applied < saved.version() && !endpointManager.updateAppliedPolicyVersion(saved.version())) return;
            if (healthProbe != null) healthProbe.recordAppliedHashes(snapshot.hashes());
            if (blocked) {
                recoveredRegistration = registration;
                recoveredCheckpoint = saved;
            }
        } catch (RuntimeException failure) {
            log.warn("Offline policy recovery is pending ({})", failure.getClass().getSimpleName());
        }
    }
}
