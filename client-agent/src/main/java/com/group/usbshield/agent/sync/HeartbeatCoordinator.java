package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.session.ActiveUserResolver;
import com.group.usbshield.agent.session.ActiveUserInfo;
import com.group.usbshield.agent.system.SystemInfoProvider;
import org.springframework.beans.factory.annotation.Autowired;
import com.group.usbshield.agent.config.AgentProperties;
import jakarta.annotation.PreDestroy;
import com.group.usbshield.agent.event.EventSenderService;
import com.group.usbshield.agent.sync.dto.HeartbeatRequest;
import com.group.usbshield.agent.sync.dto.HeartbeatResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final Executor policyWorker;
    private final TaskScheduler scheduler;
    private final HeartbeatBackoff backoff;
    private final FileMonitorState fileMonitor;
    private final FileActivityForwarder fileActivity;
    private final AtomicBoolean policyInProgress = new AtomicBoolean();
    private final Object revisionPublication = new Object();
    private ScheduledFuture<?> heartbeat;
    private long nextDelayMs;
    private boolean centralOnline;
    private boolean reconnectPending;
    private volatile long connectionEpoch;
    private static final long SUCCESS_VERIFY_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
    private static final long FAILURE_RETRY_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
    private long lastVerificationAttempt;
    private volatile Verification lastVerification;
    private Long lastRequestedVersion;
    private volatile Long highestAdvertisedVersion;
    private EndpointRegistration trackedRegistration;
    private record Verification(long epoch, long monotonicTime) {}

    @Autowired
    public HeartbeatCoordinator(EndpointManager endpointManager,
                                AdminServerClient adminServerClient,
                                PolicySyncService policySyncService,
                                EventSenderService eventSenderService,
                                ActiveUserResolver activeUserResolver,
                                SystemInfoProvider systemInfoProvider,
                                UsbGuardHealthProbe healthProbe, AgentProperties properties, TaskScheduler scheduler,
                                FileMonitorState fileMonitor, FileActivityForwarder fileActivity) {
        this(endpointManager, adminServerClient, policySyncService, eventSenderService, activeUserResolver,
                systemInfoProvider, healthProbe, System::nanoTime,
                Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("usbshield-policy-sync").factory()),
                scheduler, new HeartbeatBackoff(properties.getHeartbeatIntervalMs(),
                        bound -> ThreadLocalRandom.current().nextLong(bound)), fileMonitor, fileActivity);
    }

    public HeartbeatCoordinator(EndpointManager endpointManager, AdminServerClient adminServerClient,
                                PolicySyncService policySyncService, EventSenderService eventSenderService,
                                ActiveUserResolver activeUserResolver, SystemInfoProvider systemInfoProvider,
                                UsbGuardHealthProbe healthProbe) {
        this(endpointManager, adminServerClient, policySyncService, eventSenderService, activeUserResolver,
                systemInfoProvider, healthProbe, System::nanoTime);
    }

    HeartbeatCoordinator(EndpointManager endpointManager, AdminServerClient adminServerClient,
                         PolicySyncService policySyncService, EventSenderService eventSenderService,
                         ActiveUserResolver activeUserResolver, SystemInfoProvider systemInfoProvider,
                         UsbGuardHealthProbe healthProbe, LongSupplier monotonicTime) {
        this(endpointManager, adminServerClient, policySyncService, eventSenderService, activeUserResolver,
                systemInfoProvider, healthProbe, monotonicTime, Runnable::run, null, null);
    }

    HeartbeatCoordinator(EndpointManager endpointManager, AdminServerClient adminServerClient,
                         PolicySyncService policySyncService, EventSenderService eventSenderService,
                         ActiveUserResolver activeUserResolver, SystemInfoProvider systemInfoProvider,
                         UsbGuardHealthProbe healthProbe, LongSupplier monotonicTime,
                         Executor policyWorker, TaskScheduler scheduler, HeartbeatBackoff backoff) {
        this(endpointManager, adminServerClient, policySyncService, eventSenderService, activeUserResolver,
                systemInfoProvider, healthProbe, monotonicTime, policyWorker, scheduler, backoff, null, null);
    }

    HeartbeatCoordinator(EndpointManager endpointManager, AdminServerClient adminServerClient,
                         PolicySyncService policySyncService, EventSenderService eventSenderService,
                         ActiveUserResolver activeUserResolver, SystemInfoProvider systemInfoProvider,
                         UsbGuardHealthProbe healthProbe, LongSupplier monotonicTime,
                         Executor policyWorker, TaskScheduler scheduler, HeartbeatBackoff backoff,
                         FileMonitorState fileMonitor, FileActivityForwarder fileActivity) {
        this.endpointManager = endpointManager;
        this.adminServerClient = adminServerClient;
        this.policySyncService = policySyncService;
        this.eventSenderService = eventSenderService;
        this.activeUserResolver = activeUserResolver;
        this.systemInfoProvider = systemInfoProvider;
        this.healthProbe = healthProbe;
        this.monotonicTime = monotonicTime;
        this.policyWorker = policyWorker;
        this.scheduler = scheduler;
        this.backoff = backoff;
        this.fileMonitor = fileMonitor;
        this.fileActivity = fileActivity;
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

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        // Restore the saved flag before any heartbeat can advertise a revision.
        if (fileMonitor != null) fileMonitor.restoreAtStartup();
        heartbeat = scheduler.schedule(this::runScheduledCycle, context -> {
            var completed = context.lastCompletion();
            if (completed == null) return context.getClock().instant().plusMillis(backoff.initialDelayMs());
            return completed.plusMillis(Math.max(nextDelayMs, adminServerClient.retryAfterMillis()));
        });
    }

    @PreDestroy
    public void stop() {
        if (heartbeat != null) heartbeat.cancel(true);
        if (policyWorker instanceof ExecutorService service) service.shutdownNow();
    }

    private void runScheduledCycle() {
        try {
            performHeartbeatCycle();
        } catch (RuntimeException failure) {
            centralOnline = false;
            log.warn("Heartbeat cycle could not complete ({})", failure.getClass().getSimpleName());
        } finally {
            nextDelayMs = backoff.nextDelayMs(centralOnline);
        }
    }

    public void performHeartbeatCycle() {
        centralOnline = false;
        if (adminServerClient.retryAfterMillis() > 0) return;
        // 1. Đảm bảo Endpoint đã được đăng ký
        if (!endpointManager.ensureEnrolled()) {
            log.debug("Heartbeat skipped: endpoint enrollment is pending.");
            return;
        }

        EndpointRegistration registration;
        long localVersion;
        // EndpointManager holds its monitor until the applied-version write is committed or rolled back.
        synchronized (endpointManager) {
            registration = endpointManager.getCurrentRegistration();
            if (registration == null) return;
            Long applied = registration.getCurrentPolicyVersion();
            localVersion = applied == null ? 0 : applied;
        }
        if (trackedRegistration != registration) {
            trackedRegistration = registration;
            lastRequestedVersion = null;
            reconnectPending = false;
            synchronized (revisionPublication) {
                highestAdvertisedVersion = null;
                connectionEpoch++;
            }
        }
        String endpointId = registration.getEndpointId();
        String agentToken = registration.getAgentToken();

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
                .usbGuardStatus(healthProbe == null ? "UNKNOWN" : healthProbe.measure(recentVerification()))
                .fileMonitorStatus(fileMonitor == null ? null : fileMonitor.status())
                .build();

        Optional<HeartbeatResponse> responseOpt = adminServerClient.sendHeartbeat(request, agentToken);
        if (responseOpt.isEmpty()) {
            log.debug("Heartbeat response empty (Server unreachable).");
            recoverPolicy(registration);
            return;
        }

        HeartbeatResponse response = responseOpt.get();
        centralOnline = true;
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
        long floor = highestAdvertisedVersion == null ? localVersion : Math.max(localVersion, highestAdvertisedVersion);
        var checkpoint = registration.getPolicyCheckpoint();
        if (checkpoint != null) floor = Math.max(floor, checkpoint.version());
        if (desiredVersion == null || desiredVersion < floor) {
            log.error("Missing/stale server policy version; local enforcement not verified");
            recoverPolicy(registration);
        } else {
            synchronized (revisionPublication) {
                highestAdvertisedVersion = desiredVersion;
            }
            long now = monotonicTime.getAsLong();
            boolean newer = desiredVersion > localVersion
                    && (lastRequestedVersion == null || desiredVersion > lastRequestedVersion);
            var revoke = registration.getRevokeDelivery();
            boolean needsRetry = !recentVerification() || registration.getPendingAckVersion() != null
                    || (revoke != null && !revoke.pending().isEmpty())
                    || (registration.getAttachedAllows() != null && !registration.getAttachedAllows().isEmpty());
            long interval = needsRetry ? FAILURE_RETRY_NANOS : SUCCESS_VERIFY_NANOS;
            if (reconnectPending || newer || lastRequestedVersion == null || now - lastVerificationAttempt >= interval) {
                synchronizePolicy(registration, desiredVersion, currentUser, now);
            }
        }

        // 5. Nếu Server đang ONLINE, gửi bù các sự kiện cũ trong hàng đợi spool ngoại tuyến
        eventSenderService.requestOutboxDrain();
        if (fileActivity != null && "OK".equals(response.getStatus())) fileActivity.requestDrain(registration);
    }

    private boolean recentVerification() {
        var verified = lastVerification;
        return verified != null && verified.epoch() == connectionEpoch
                && monotonicTime.getAsLong() - verified.monotonicTime() <= SUCCESS_VERIFY_NANOS + FAILURE_RETRY_NANOS;
    }

    private void recoverPolicy(EndpointRegistration registration) {
        synchronized (revisionPublication) {
            if (!reconnectPending) connectionEpoch++;
        }
        reconnectPending = true;
        if (policyInProgress.compareAndSet(false, true)) {
            var fence = revisionFence(registration, connectionEpoch);
            submit(registration, () -> policySyncService.recoverOffline(registration, fence));
        }
    }

    private void synchronizePolicy(EndpointRegistration registration, long desired, String user, long now) {
        if (!policyInProgress.compareAndSet(false, true)) return;
        long epoch = connectionEpoch;
        boolean reconnect = reconnectPending;
        reconnectPending = false;
        lastRequestedVersion = desired;
        lastVerificationAttempt = now;
        submit(registration, () -> {
            if (reconnect) policySyncService.recheckRevokeAfterReconnect();
            var fence = revisionFence(registration, epoch);
            boolean verified = policySyncService.syncPolicy(registration, desired, user, fence);
            lastVerification = verified ? new Verification(epoch, monotonicTime.getAsLong()) : null;
        });
    }

    private PolicySyncService.RevisionFence revisionFence(EndpointRegistration registration, long epoch) {
        return new PolicySyncService.RevisionFence(revisionPublication, revision -> isCurrent(registration, epoch, revision));
    }

    private boolean isCurrent(EndpointRegistration registration, long epoch, long revision) {
        Long newest = highestAdvertisedVersion;
        return epoch == connectionEpoch && endpointManager.getCurrentRegistration() == registration
                && (newest == null || revision >= newest);
    }

    private void submit(EndpointRegistration registration, Runnable task) {
        long epoch = connectionEpoch;
        try {
            policyWorker.execute(() -> {
                try {
                    if (epoch == connectionEpoch && endpointManager.getCurrentRegistration() == registration) task.run();
                } catch (RuntimeException failure) {
                    lastVerification = null;
                    log.warn("Policy worker could not complete ({})", failure.getClass().getSimpleName());
                } finally {
                    policyInProgress.set(false);
                }
            });
        } catch (RejectedExecutionException shuttingDown) {
            policyInProgress.set(false);
        }
    }
}
