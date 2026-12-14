package com.group.usbshield.server.fileactivity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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

    @Test
    void acceptsTwoHundredEndpointsAcrossWorkspacesAndReplacesExistingSnapshotsWhenFull() {
        var now = Instant.parse("2026-12-07T00:00:00Z");
        var store = new FileActivityLiveStore(Clock.fixed(now, ZoneOffset.UTC));
        var original = new FileActivityLiveStore.Item(UUID.randomUUID(), "USB_TO_HOST", "fixture", null, null,
                BigInteger.ONE, BigInteger.TEN, now, now, null, null, null);
        for (int index = 0; index < 200; index++) {
            store.replace(index % 2 + 1, "endpoint-" + index, 1, List.of(original));
        }
        assertThat(store.list(1, null)).hasSize(100);
        assertThat(store.list(2, null)).hasSize(100);

        store.replace(3, "overflow", 1, List.of(original));
        assertThat(store.list(3, null)).isEmpty();

        var updated = new FileActivityLiveStore.Item(original.transferId(), "USB_TO_HOST", "fixture", null, null,
                BigInteger.TWO, BigInteger.TEN, now, now, null, null, null);
        store.replace(2, "endpoint-199", 2, List.of(updated));
        assertThat(store.list(2, "endpoint-199")).containsExactly(new FileActivityLiveStore.Active("endpoint-199", updated));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void warnsAtMostOnceAMinuteAndCountsDroppedReplacementsAndCompletions(CapturedOutput output) {
        var now = Instant.parse("2026-12-07T00:00:00Z");
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(now);
        var store = new FileActivityLiveStore(clock);
        for (int index = 0; index < 200; index++) {
            store.replace(1, "endpoint-" + index, 1, List.of());
        }

        store.replace(2, "dropped", 1, List.of());
        store.complete(2, "dropped", List.of(UUID.randomUUID()));
        when(clock.instant()).thenReturn(now.plusSeconds(60));
        for (int index = 0; index < 200; index++) {
            store.replace(1, "endpoint-" + index, 2, List.of());
        }
        store.complete(2, "dropped", List.of(UUID.randomUUID()));

        String prefix = "File activity live snapshot dropped: endpoint limit 200 reached ";
        assertThat(output.getAll().lines().filter(line -> line.contains("WARN") && line.contains(prefix))
                .map(line -> line.substring(line.indexOf(prefix))).toList())
                .containsExactly(prefix + "(1 since last warning)", prefix + "(2 since last warning)");
    }
}
