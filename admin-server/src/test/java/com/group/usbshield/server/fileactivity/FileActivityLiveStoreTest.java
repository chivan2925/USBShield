package com.group.usbshield.server.fileactivity;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FileActivityLiveStoreTest {
    @Test
    void removesActiveKeysBeforeCappingCompletionFences() {
        var now = Instant.parse("2026-12-07T00:00:00Z");
        var store = new FileActivityLiveStore(Clock.fixed(now, java.time.ZoneOffset.UTC));
        var active = new FileActivityLiveStore.Item(UUID.randomUUID(), "HOST_TO_USB", "fixture", null, null,
                BigInteger.ONE, BigInteger.TEN, now, now, null, null, null);
        store.replace(1, "endpoint", 10, List.of(active));
        var batch = new java.util.ArrayList<UUID>();
        batch.add(active.transferId());
        for (int index = 0; index < FileActivityLiveStore.MAX_ITEMS; index++) batch.add(UUID.randomUUID());
        store.complete(1, "endpoint", batch);
        assertThat(store.list(1, "endpoint")).isEmpty();
    }

    @Test
    void expiresAfterThirtySecondsAndAllowsARebootedGeneration() {
        var initial = Instant.parse("2026-12-07T00:00:00Z");
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(initial);
        var store = new FileActivityLiveStore(clock);
        var item = new FileActivityLiveStore.Item(UUID.randomUUID(), "HOST_TO_USB", "fixture", null, null,
                BigInteger.ONE, BigInteger.TEN, initial, initial, null, null, null);
        store.replace(1, "endpoint", 10, List.of(item));
        store.replace(1, "endpoint", 9, List.of());
        when(clock.instant()).thenReturn(initial.plusSeconds(29));
        assertThat(store.list(1, "endpoint")).hasSize(1);
        assertThat(store.list(2, "endpoint")).isEmpty();
        when(clock.instant()).thenReturn(initial.plusSeconds(30));
        assertThat(store.list(1, "endpoint")).isEmpty();
        store.replace(1, "endpoint", 1, List.of(item));
        assertThat(store.list(1, "endpoint")).hasSize(1);
    }
}
