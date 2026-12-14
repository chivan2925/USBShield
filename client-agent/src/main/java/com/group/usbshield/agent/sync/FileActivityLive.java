package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.usbguard.UsbDeviceInfo;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Component
class FileActivityLive {
    private static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_ITEMS = 64;
    private static final Duration REFRESH = Duration.ofSeconds(10);
    private static final List<String> FIELDS = List.of("transferId", "direction", "fileName", "usbPath", "homePath",
            "bytesDone", "bytesTotal", "startedAt", "updatedAt", "program", "linuxUsername");
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final AdminServerClient server;
    private final EndpointManager endpoints;
    private final FileMonitorState monitor;
    private final FileActivityEvidence evidence;
    private final Path snapshot;
    private final Clock clock;
    private final HeartbeatBackoff backoff;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("usbshield-file-activity-live").factory());
    private EndpointRegistration previous;
    private long lastGeneration = -1;
    private Instant refreshAt = Instant.MIN;
    private Instant backoffUntil = Instant.MIN;

    @Autowired
    FileActivityLive(AdminServerClient server, EndpointManager endpoints, FileMonitorState monitor,
                     FileActivityEvidence evidence) {
        this(server, endpoints, monitor, evidence, Path.of("/run/usbshield-file-monitor/live.json"),
                Clock.systemUTC(), new HeartbeatBackoff(2_000, bound -> ThreadLocalRandom.current().nextLong(bound)));
    }

    FileActivityLive(AdminServerClient server, EndpointManager endpoints, FileMonitorState monitor,
                     FileActivityEvidence evidence, Path snapshot, Clock clock, HeartbeatBackoff backoff) {
        this.server = server;
        this.endpoints = endpoints;
        this.monitor = monitor;
        this.evidence = evidence;
        this.snapshot = snapshot;
        this.clock = clock;
        this.backoff = backoff;
    }

    @PostConstruct
    void start() {
        worker.scheduleWithFixedDelay(this::tick, 2, 2, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    void tick() {
        var registration = endpoints.getCurrentRegistration();
        if (!enabled(registration)) {
            previous = null;
            return;
        }
        var now = clock.instant();
        if (previous != registration) {
            previous = registration;
            lastGeneration = -1;
            backoffUntil = Instant.MIN;
            backoff.nextDelayMs(true);
        }
        if (now.isBefore(backoffUntil) || server.retryAfterMillis() > 0) return;
        try (var input = Files.newInputStream(snapshot, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) return;
            var source = JSON.readTree(bytes);
            if (source == null || source.path("schema").asInt(-1) != 1) return;
            var generation = source.path("generation");
            var items = source.path("items");
            if (!generation.isIntegralNumber() || !generation.canConvertToLong() || generation.longValue() < 0
                    || !items.isArray() || items.size() > MAX_ITEMS) return;
            long revision = generation.longValue();
            if (revision == lastGeneration && (items.isEmpty() || now.isBefore(refreshAt))) return;
            var body = JSON.createObjectNode().put("generation", revision);
            var outgoing = body.putArray("items");
            List<UsbDeviceInfo> devices = items.isEmpty() ? List.of() : evidence.currentDevices();
            for (var item : items) {
                if (!item.isObject() || !item.path("device").isObject()) return;
                var entry = outgoing.addObject();
                for (var field : FIELDS) {
                    if (item.has(field)) entry.set(field, item.get(field));
                }
                entry.put("deviceHash", evidence.hashForDevice(item.path("device"), devices));
            }
            byte[] payload = JSON.writeValueAsBytes(body);
            if (payload.length > MAX_BYTES || endpoints.getCurrentRegistration() != registration
                    || !enabled(registration) || Thread.currentThread().isInterrupted()) return;
            if (server.sendFileActivityLive(registration.getEndpointId(), registration.getAgentToken(), payload)) {
                lastGeneration = revision;
                refreshAt = now.plus(REFRESH);
                backoffUntil = Instant.MIN;
                backoff.nextDelayMs(true);
            } else {
                backoffUntil = clock.instant().plusMillis(backoff.nextDelayMs(false));
            }
        } catch (IOException | RuntimeException unavailable) {
            // The next tick reads the current atomic snapshot. There is no replay queue.
        }
    }

    private boolean enabled(EndpointRegistration registration) {
        if (registration == null || !"ON".equals(monitor.status())) return false;
        var checkpoint = registration.getPolicyCheckpoint();
        return checkpoint != null && Boolean.TRUE.equals(checkpoint.fileMonitorEnabled());
    }
}
