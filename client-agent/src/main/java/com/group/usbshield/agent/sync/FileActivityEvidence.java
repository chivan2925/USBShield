package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke;
import com.group.usbshield.agent.usbguard.UsbDeviceInfo;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import com.group.usbshield.agent.usbguard.UsbGuardHash;
import com.group.usbshield.agent.usbguard.UsbInsertionTracker;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

@Component
@Slf4j
public class FileActivityEvidence {
    private static final Duration MAX_AGE = Duration.ofMinutes(10);
    static final String UNKNOWN = "UNKNOWN";
    private record Device(String port, String vidPid, String serial) {
        static Device observed(UsbDeviceInfo info) {
            String port = info.physicalPort();
            if (port.isEmpty() || info.vendorId() == null || info.productId() == null) return null;
            return new Device(port, (info.vendorId() + ":" + info.productId()).toLowerCase(Locale.ROOT),
                    info.serial() == null ? "" : info.serial());
        }

        static Device reported(JsonNode device) {
            var port = device.path("port").asText("");
            var vidPid = device.path("vidPid").asText("");
            if (device.path("ambiguous").asBoolean() || port.isEmpty() || vidPid.isEmpty()
                    || device.path("serialLossy").asBoolean() || device.path("portLossy").asBoolean()
                    || device.path("vidPidLossy").asBoolean()) return null;
            return new Device(port, vidPid.toLowerCase(Locale.ROOT), device.path("serial").asText(""));
        }
    }

    private enum Cause { UNPLUGGED, REVOKED }
    private record Observation(String hash, Device device, Cause cause) {}
    private record Transfer(String hash, Instant seen) {}
    record BlockStart(Instant at, Object attachmentStamp) {}
    record Attribution(String hash, String cause) {}

    private final UsbGuardGateway guard;
    private final Clock clock;
    private final Executor snapshotWorker;
    private final AtomicLong failures = new AtomicLong();
    private final Map<Observation, Instant> journal = new LinkedHashMap<>();
    private final Map<String, Transfer> transfers = new LinkedHashMap<>();

    @Autowired
    public FileActivityEvidence(UsbGuardGateway guard) {
        this(guard, Clock.systemUTC(), new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), Thread.ofPlatform().daemon().name("usbshield-revoke-evidence").factory()));
    }

    FileActivityEvidence(UsbGuardGateway guard, Clock clock, Executor snapshotWorker) {
        this.guard = guard;
        this.clock = clock;
        this.snapshotWorker = snapshotWorker;
    }

    @PreDestroy
    void stop() {
        if (snapshotWorker instanceof ExecutorService service) service.shutdownNow();
    }

    public void unplugged(UsbDeviceInfo info, Instant seen) {
        try {
            remember(info, Cause.UNPLUGGED, seen);
        } catch (RuntimeException failure) {
            failed(failure);
        }
    }

    /** Only one serialized policy pass writes this instance. USBGuard inspection runs on its own worker. */
    final class RevokePass {
        private final UsbInsertionTracker insertions;
        private final BooleanSupplier isCurrent;
        private final Map<String, BlockStart> confirmed = new LinkedHashMap<>();

        private RevokePass(UsbInsertionTracker insertions, BooleanSupplier isCurrent) {
            this.insertions = insertions;
            this.isCurrent = isCurrent;
        }

        BlockStart starting(String hash) {
            try {
                return new BlockStart(clock.instant(), insertions.attachmentStamp(hash));
            } catch (RuntimeException failure) {
                failed(failure);
                return null;
            }
        }

        void blocked(String hash, BlockStart started, AttachedStorageRevoke.Result result) {
            try {
                if (started != null && result.outcome() == AttachedStorageRevoke.Outcome.CONFIRMED
                        && sameAttachment(hash, started)) {
                    confirmed.put(hash, started);
                }
            } catch (RuntimeException failure) {
                failed(failure);
            }
        }

        void passFinished() {
            if (confirmed.isEmpty()) return;
            try {
                var blocks = Map.copyOf(confirmed);
                snapshotWorker.execute(() -> {
                    try {
                        if (!isCurrent.getAsBoolean() || blocks.entrySet().stream()
                                .noneMatch(e -> sameAttachment(e.getKey(), e.getValue()))) return;
                        for (var device : guard.listDevices()) {
                            if (device == null || device.hash() == null) continue;
                            var started = blocks.get(device.hash());
                            if (started != null && "block".equals(device.state()) && isCurrent.getAsBoolean()
                                    && sameAttachment(device.hash(), started)) remember(device, Cause.REVOKED, started.at());
                        }
                    } catch (RuntimeException failure) {
                        failed(failure);
                    }
                });
            } catch (RuntimeException failure) {
                failed(failure);
            }
        }

        private boolean sameAttachment(String hash, BlockStart started) {
            return started.attachmentStamp() != null && started.attachmentStamp() == insertions.attachmentStamp(hash);
        }
    }

    RevokePass revokePass(UsbInsertionTracker insertions, BooleanSupplier isCurrent) {
        return new RevokePass(insertions, isCurrent);
    }

    List<UsbDeviceInfo> currentDevices() {
        try {
            var devices = guard.listDevices();
            return devices == null ? List.of() : devices;
        } catch (RuntimeException failure) {
            failed(failure);
            return List.of();
        }
    }

    synchronized Attribution attribute(JsonNode record, Collection<UsbDeviceInfo> live) {
        var now = clock.instant();
        expire(now);
        var device = Device.reported(record.path("device"));
        var type = record.path("type").asText();
        var transferId = record.path("transferId").asText();
        var time = Instant.parse(record.path("occurredAt").asText());
        String hash = UNKNOWN;
        if (record.path("device").path("ambiguous").asBoolean()) return new Attribution(hash, null);
        var known = "FINISH".equals(type) ? transfers.get(transferId) : null;
        if (known != null) hash = known.hash();
        else if (device != null) {
            var match = hashMatch(device, live);
            if (match.ambiguousLiveDevice()) return new Attribution(UNKNOWN, null);
            hash = match.hash();
        }
        if ("START".equals(type) && !UNKNOWN.equals(hash)) {
            if (!transfers.containsKey(transferId) && transfers.size() >= 4096) transfers.remove(transfers.keySet().iterator().next());
            transfers.putIfAbsent(transferId, new Transfer(hash, now));
        }
        String cause = null;
        if ("INTERRUPTED".equals(record.path("state").asText()) && UNKNOWN.equals(record.path("cause").asText())) {
            cause = atInterruption(device, hash, time);
        }
        return new Attribution(hash, cause);
    }

    synchronized void delivered(JsonNode record) {
        if ("FINISH".equals(record.path("type").asText())) transfers.remove(record.path("transferId").asText());
    }

    synchronized void clear() {
        transfers.clear();
        journal.clear();
    }

    synchronized String hashForDevice(JsonNode identity, Collection<UsbDeviceInfo> devices) {
        expire(clock.instant());
        var device = Device.reported(identity);
        return device == null || identity.path("ambiguous").asBoolean() ? UNKNOWN : hashMatch(device, devices).hash();
    }

    private record HashMatch(String hash, boolean ambiguousLiveDevice) {}

    private HashMatch hashMatch(Device device, Collection<UsbDeviceInfo> devices) {
        String observed = fromLive(device, devices);
        return new HashMatch(observed == null ? fromJournal(device) : observed, UNKNOWN.equals(observed));
    }

    private static String fromLive(Device target, Collection<UsbDeviceInfo> devices) {
        String hash = null;
        for (var info : devices) {
            if (info == null || !info.massStorage() || !target.equals(Device.observed(info))) continue;
            if (hash != null) return UNKNOWN;
            hash = UsbGuardHash.valid(info.hash()) ? info.hash() : UNKNOWN;
        }
        return hash;
    }

    private String fromJournal(Device device) {
        String hash = null;
        for (Observation seen : journal.keySet()) {
            if (!device.equals(seen.device())) continue;
            if (hash != null && !hash.equals(seen.hash())) return UNKNOWN;
            hash = seen.hash();
        }
        return hash == null ? UNKNOWN : hash;
    }

    private String atInterruption(Device device, String hash, Instant time) {
        Cause cause = null;
        for (var entry : journal.entrySet()) {
            Observation seen = entry.getKey();
            if (!(UNKNOWN.equals(hash) ? device != null && device.equals(seen.device()) : hash.equals(seen.hash()))) continue;
            Instant second = entry.getValue().truncatedTo(ChronoUnit.SECONDS);
            if (time.isBefore(second.minusSeconds(5)) || time.isAfter(second.plusSeconds(30))) continue;
            if (seen.cause() == Cause.REVOKED) return Cause.REVOKED.name();
            cause = seen.cause();
        }
        return cause == null ? null : cause.name();
    }

    private synchronized void remember(UsbDeviceInfo info, Cause cause, Instant seen) {
        if (!info.massStorage() || !UsbGuardHash.valid(info.hash())) return;
        var device = Device.observed(info);
        if (device == null) return;
        expire(clock.instant());
        // Renew the same cause/hash/port without consuming another entry.
        var previous = journal.keySet().stream().filter(o -> o.cause() == cause && o.hash().equals(info.hash())
                && o.device().port().equals(device.port())).findFirst().orElse(null);
        if (previous != null && journal.get(previous).isAfter(seen)) return;
        if (previous != null) journal.remove(previous);
        if (journal.size() >= 256) journal.remove(journal.keySet().iterator().next());
        journal.put(new Observation(info.hash(), device, cause), seen);
    }

    private void expire(Instant now) {
        Instant before = now.minus(MAX_AGE);
        journal.values().removeIf(seen -> seen.isBefore(before));
        transfers.values().removeIf(transfer -> transfer.seen().isBefore(before));
    }

    private void failed(RuntimeException failure) {
        log.warn("File activity USB observation failed ({}, count {})", failure.getClass().getSimpleName(), failures.incrementAndGet());
    }
}
