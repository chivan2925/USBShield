package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.session.ActiveUserResolver;
import com.group.usbshield.agent.session.ActiveUserInfo;
import com.group.usbshield.agent.system.SystemInfoProvider;
import org.springframework.beans.factory.annotation.Autowired;
import com.group.usbshield.agent.event.EventSenderService;
import com.group.usbshield.agent.sync.dto.HeartbeatRequest;
import com.group.usbshield.agent.sync.dto.HeartbeatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.LongSupplier;

@Slf4j
@Component
public class HeartbeatCoordinator {

    private final EndpointManager endpointManager;
    private final AdminServerClient adminServerClient;
    private final PolicySyncService policySyncService;
    private final EventSenderService eventSenderService;
    private final ActiveUserResolver activeUserResolver;
    private final SystemInfoProvider systemInfoProvider;
    private final UsbGuardHealthProbe healthProbe;
    private final LongSupplier monotonicTime;
    private static final long SUCCESS_VERIFY_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
    private static final long FAILURE_RETRY_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
    private long lastVerificationAttempt;
    private long lastVerificationSuccess;
    private Long lastRequestedVersion;
    private EndpointRegistration trackedRegistration;

    @Autowired
    public HeartbeatCoordinator(EndpointManager endpointManager,
                                AdminServerClient adminServerClient,
                                PolicySyncService policySyncService,
                                EventSenderService eventSenderService,
                                ActiveUserResolver activeUserResolver,
                                SystemInfoProvider systemInfoProvider,
                                UsbGuardHealthProbe healthProbe) {
        this(endpointManager, adminServerClient, policySyncService, eventSenderService, activeUserResolver,
                systemInfoProvider, healthProbe, System::nanoTime);
    }

    HeartbeatCoordinator(EndpointManager endpointManager, AdminServerClient adminServerClient,
                         PolicySyncService policySyncService, EventSenderService eventSenderService,
                         ActiveUserResolver activeUserResolver, SystemInfoProvider systemInfoProvider,
                         UsbGuardHealthProbe healthProbe, LongSupplier monotonicTime) {
        this.endpointManager = endpointManager;
        this.adminServerClient = adminServerClient;
        this.policySyncService = policySyncService;
        this.eventSenderService = eventSenderService;
        this.activeUserResolver = activeUserResolver;
        this.systemInfoProvider = systemInfoProvider;
        this.healthProbe = healthProbe;
        this.monotonicTime = monotonicTime;
    }

    // Preserve the existing six-argument construction route used outside Spring.
    public HeartbeatCoordinator(EndpointManager endpointManager,
                                AdminServerClient adminServerClient,
                                PolicySyncService policySyncService,
                                EventSenderService eventSenderService,
                                ActiveUserResolver activeUserResolver,
                                SystemInfoProvider systemInfoProvider) {
        this(endpointManager, adminServerClient, policySyncService, eventSenderService,
                activeUserResolver, systemInfoProvider, null);
    }

    // Preserve existing isolated unit tests and their constructor.
    public HeartbeatCoordinator(EndpointManager endpointManager,
                                AdminServerClient adminServerClient,
                                PolicySyncService policySyncService,
                                EventSenderService eventSenderService) {
        this(endpointManager, adminServerClient, policySyncService, eventSenderService, null, null);
    }

    @Scheduled(fixedDelayString = "${usbshield.agent.heartbeat-interval-ms:5000}")
    public void performHeartbeatCycle() {
        // 1. Đảm bảo Endpoint đã được đăng ký
        if (!endpointManager.ensureEnrolled()) {
            log.debug("Heartbeat skipped: endpoint enrollment is pending.");
            return;
        }

        EndpointRegistration registration = endpointManager.getCurrentRegistration();
        if (trackedRegistration != registration) {
            trackedRegistration = registration;
            lastRequestedVersion = null;
            lastVerificationSuccess = 0;
        }
        String endpointId = registration.getEndpointId();
        String agentToken = registration.getAgentToken();
        Long localVersion = registration.getCurrentPolicyVersion() != null ? registration.getCurrentPolicyVersion() : 0L;

        // 2. Gửi nhịp tim lên Admin Server
        String currentUser = null;
        if (activeUserResolver != null) {
            try {
                ActiveUserInfo user = activeUserResolver.resolveCurrentActiveUser();
                currentUser = user != null && "RESOLVED".equals(user.status())
                        ? user.username() : "UNKNOWN";
            } catch (RuntimeException error) {
                currentUser = "UNKNOWN";
            }
        }
        HeartbeatRequest request = HeartbeatRequest.builder()
                .endpointId(endpointId)
                .currentPolicyVersion(localVersion)
                .ipAddress(systemInfoProvider == null ? null :
                        systemInfoProvider.getIpAddressForServer(adminServerClient.getServerUrl()))
                .operatingSystem(systemInfoProvider == null ? null : systemInfoProvider.getOperatingSystem())
                .currentUser(currentUser)
                .usbGuardStatus(healthProbe == null ? "UNKNOWN" : healthProbe.measure(
                        lastVerificationSuccess != 0 &&
                        monotonicTime.getAsLong() - lastVerificationSuccess <= SUCCESS_VERIFY_NANOS +
                                java.util.concurrent.TimeUnit.SECONDS.toNanos(15)))
                .build();

        Optional<HeartbeatResponse> responseOpt = adminServerClient.sendHeartbeat(request, agentToken);
        if (responseOpt.isEmpty()) {
            log.debug("Heartbeat response empty (Server unreachable).");
            policySyncService.recoverOffline(registration);
            return;
        }

        HeartbeatResponse response = responseOpt.get();
        if ("OK".equals(response.getStatus())) {
            try {
                com.group.usbshield.agent.config.LiveReadiness.heartbeat(endpointId);
            } catch (java.io.IOException unavailable) {
                log.warn("Could not write local online marker");
            }
        }
        log.debug("Heartbeat ACK from server: status={}, serverPolicyVersion={}",
                response.getStatus(), response.getServerPolicyVersion());

        // Retry ACK through a fresh snapshot/reconcile. A cached verification cannot authorize another ACK.
        Long desiredVersion = response.getServerPolicyVersion();
        long floor = lastRequestedVersion == null ? localVersion : Math.max(localVersion, lastRequestedVersion);
        if (registration.getPolicyCheckpoint() != null) {
            floor = Math.max(floor, registration.getPolicyCheckpoint().version());
        }
        if (desiredVersion == null || desiredVersion < floor) {
            lastVerificationSuccess = 0;
            log.error("Missing/stale server policy version; local enforcement not verified");
        } else {
            long now = monotonicTime.getAsLong();
            boolean newer = desiredVersion > localVersion
                    && (lastRequestedVersion == null || desiredVersion > lastRequestedVersion);
            var revoke = registration.getRevokeDelivery();
            boolean needsRetry = lastVerificationSuccess == 0 || registration.getPendingAckVersion() != null
                    || (revoke != null && !revoke.pending().isEmpty())
                    || (registration.getAttachedAllows() != null && !registration.getAttachedAllows().isEmpty());
            long interval = needsRetry ? FAILURE_RETRY_NANOS : SUCCESS_VERIFY_NANOS;
            if (newer || lastRequestedVersion == null || now - lastVerificationAttempt >= interval) {
                lastRequestedVersion = desiredVersion;
                lastVerificationAttempt = now;
                lastVerificationSuccess = policySyncService.syncPolicy(registration, desiredVersion, currentUser) ? now : 0;
            }
        }

        // 5. Nếu Server đang ONLINE, gửi bù các sự kiện cũ trong hàng đợi spool ngoại tuyến
        eventSenderService.requestOutboxDrain();
    }

}
