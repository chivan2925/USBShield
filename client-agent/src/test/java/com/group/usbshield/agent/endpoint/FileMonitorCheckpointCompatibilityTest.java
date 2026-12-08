package com.group.usbshield.agent.endpoint;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FileMonitorCheckpointCompatibilityTest {
    @Test
    void learnsTheFirstValueAtSameRevisionThenPinsIt() {
        var legacy = saved(9, null);
        var off = saved(9, false);
        assertThat(legacy.accepts(off)).isTrue();
        assertThat(off.accepts(saved(9, true))).isFalse();
        assertThat(off.accepts(saved(9, null))).isFalse();
        assertThat(off.accepts(saved(10, null))).isFalse();
        assertThat(off.accepts(saved(10, true))).isTrue();
    }

    private static PolicyCheckpoint saved(long revision, Boolean enabled) {
        return new PolicyCheckpoint(revision, "a".repeat(64), null, List.of(), null, enabled);
    }
}
