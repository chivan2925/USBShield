package com.group.usbshield.server.agentapi;

import org.springframework.stereotype.Component;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Component
final class EnrollmentRateLimit {
    private static final long WINDOW_NANOS = Duration.ofMinutes(1).toNanos();
    private static final int MAX_REQUESTS = 240;
    private static final int MAX_TICKET_REQUESTS = 12;
    private static final int MAX_UNKNOWN_PER_SOURCE = 12;
    private static final int MAX_SOURCES = 1024;
    private final Map<UUID, Integer> attempts = new HashMap<>();
    private final Map<String, Integer> unknown = new LinkedHashMap<>(16, 0.75f, true);
    private long windowStart = System.nanoTime();
    private int count;

    synchronized boolean allowKnown(UUID ticket) {
        rollover();
        if (count >= MAX_REQUESTS || attempts.getOrDefault(ticket, 0) >= MAX_TICKET_REQUESTS) return false;
        attempts.merge(ticket, 1, Integer::sum);
        count++;
        return true;
    }

    synchronized boolean allowUnknown(String source) {
        rollover();
        int prior = unknown.getOrDefault(source, 0);
        if (prior >= MAX_UNKNOWN_PER_SOURCE) return false;
        unknown.put(source, prior + 1);
        if (unknown.size() > MAX_SOURCES) unknown.remove(unknown.keySet().iterator().next());
        return true;
    }

    private void rollover() {
        long now = System.nanoTime();
        if (now - windowStart >= WINDOW_NANOS) {
            windowStart = now;
            count = 0;
            attempts.clear();
            unknown.clear();
        }
    }
}
