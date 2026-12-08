package com.group.usbshield.agent.sync;

import java.util.function.LongUnaryOperator;

final class HeartbeatBackoff {
    private static final long[] FAILURE_LIMIT_MS = {5_000, 10_000, 20_000, 40_000, 60_000};
    private final long heartbeatMs;
    private final LongUnaryOperator randomBelow;
    private int failures;

    HeartbeatBackoff(long heartbeatMs, LongUnaryOperator randomBelow) {
        if (heartbeatMs <= 0) throw new IllegalArgumentException("heartbeat interval must be positive");
        this.heartbeatMs = heartbeatMs;
        this.randomBelow = randomBelow;
    }

    long initialDelayMs() {
        return randomBelow.applyAsLong(5_001);
    }

    long nextDelayMs(boolean online) {
        if (online) {
            failures = 0;
            return heartbeatMs;
        }
        long limit = FAILURE_LIMIT_MS[failures];
        if (failures < FAILURE_LIMIT_MS.length - 1) failures++;
        return randomBelow.applyAsLong(limit + 1);
    }
}
