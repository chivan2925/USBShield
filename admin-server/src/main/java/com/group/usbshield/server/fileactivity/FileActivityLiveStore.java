package com.group.usbshield.server.fileactivity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
class FileActivityLiveStore {
    private static final Logger log = LoggerFactory.getLogger(FileActivityLiveStore.class);
    static final int MAX_ITEMS = 64;
    private static final int MAX_ENDPOINTS = 200;
    private static final Duration TTL = Duration.ofSeconds(30);
    private static final Duration DROP_WARNING_INTERVAL = Duration.ofSeconds(60);

    record Item(UUID transferId, String direction, String fileName, String usbPath, String homePath,
                BigInteger bytesDone, BigInteger bytesTotal, Instant startedAt, Instant updatedAt,
                String program, String linuxUsername, String deviceHash) {}
    record Active(String endpointId, Item item) {}

    private record Endpoint(long workspace, String id) {}
    private record Snapshot(long generation, Instant received, List<Item> items, Map<UUID, Instant> completed) {
        boolean expired(Instant now) {
            return !received.plus(TTL).isAfter(now);
        }
    }

    private final Clock clock;
    private final Map<Endpoint, Snapshot> snapshots = new ConcurrentHashMap<>();
    private long droppedSnapshots;
    private Instant nextDropWarning = Instant.MIN;

    FileActivityLiveStore(Clock clock) {
        this.clock = clock;
    }

    synchronized void replace(long workspace, String endpoint, long generation, List<Item> items) {
        var key = new Endpoint(workspace, endpoint);
        var now = clock.instant();
        if (!hasRoom(key, now)) {
            snapshotDropped(now);
            return;
        }
        var previous = snapshots.get(key);
        if (previous != null && !previous.expired(now) && generation < previous.generation()) return;
        var completed = previous == null ? Map.<UUID, Instant>of() : recentCompletions(previous, now);
        snapshots.put(key, new Snapshot(generation, now, withoutCompleted(items, completed), completed));
    }

    synchronized void complete(long workspace, String endpoint, Collection<UUID> keys) {
        if (keys.isEmpty()) return;
        var key = new Endpoint(workspace, endpoint);
        var now = clock.instant();
        if (!hasRoom(key, now)) {
            snapshotDropped(now);
            return;
        }
        var previous = snapshots.get(key);
        // Keep completion fences even if durable ingestion beat the first snapshot.
        if (previous == null || previous.expired(now)) {
            previous = new Snapshot(-1, now, List.of(), Map.of());
        }
        var completed = recentCompletions(previous, now);
        var finished = Set.copyOf(keys);
        var remaining = previous.items().stream().filter(item -> !finished.contains(item.transferId())).toList();
        for (var transfer : keys) {
            completed.remove(transfer);
            completed.put(transfer, now);
            if (completed.size() > MAX_ITEMS) completed.pollFirstEntry();
        }
        snapshots.put(key, new Snapshot(previous.generation(), previous.received(), remaining, completed));
    }

    List<Active> list(long workspace, String endpoint) {
        Instant now = clock.instant();
        snapshots.entrySet().removeIf(entry -> entry.getValue().expired(now));
        return snapshots.entrySet().stream()
                .filter(entry -> entry.getKey().workspace() == workspace
                        && (endpoint == null || endpoint.equals(entry.getKey().id())))
                .flatMap(entry -> entry.getValue().items().stream().map(item -> new Active(entry.getKey().id(), item)))
                .toList();
    }

    private boolean hasRoom(Endpoint key, Instant now) {
        if (snapshots.containsKey(key) || snapshots.size() < MAX_ENDPOINTS) return true;
        snapshots.entrySet().removeIf(entry -> entry.getValue().expired(now));
        return snapshots.size() < MAX_ENDPOINTS;
    }

    private void snapshotDropped(Instant now) {
        droppedSnapshots++;
        if (now.isBefore(nextDropWarning)) return;
        log.warn("File activity live snapshot dropped: endpoint limit {} reached ({} since last warning)",
                MAX_ENDPOINTS, droppedSnapshots);
        droppedSnapshots = 0;
        nextDropWarning = now.plus(DROP_WARNING_INTERVAL);
    }

    private static LinkedHashMap<UUID, Instant> recentCompletions(Snapshot snapshot, Instant now) {
        var result = new LinkedHashMap<UUID, Instant>();
        snapshot.completed().forEach((key, at) -> {
            if (at.plus(TTL).isAfter(now)) result.put(key, at);
        });
        return result;
    }

    private static List<Item> withoutCompleted(List<Item> items, Map<UUID, Instant> completed) {
        return items.stream().filter(item -> !completed.containsKey(item.transferId())).toList();
    }
}
