package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.endpoint.PolicyCheckpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class FileActivityLiveTest {
    @TempDir Path directory;

    @Test
    void publishesOnlyNewOrDueSnapshotsWhileMonitoringIsEnabled() throws Exception {
        var clock = mock(Clock.class);
        var start = Instant.parse("2026-12-07T00:00:00Z");
        when(clock.instant()).thenReturn(start);
        var endpoints = mock(EndpointManager.class);
        var registration = EndpointRegistration.builder().endpointId("fixture")
                .agentToken("test-token")
                .policyCheckpoint(new PolicyCheckpoint(2, "a".repeat(64), null, List.of(), null, true)).build();
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        var monitor = mock(FileMonitorState.class);
        when(monitor.status()).thenReturn("ON");
        var evidence = mock(FileActivityEvidence.class);
        when(evidence.hashForDevice(any(), any())).thenReturn("fixture-hash");
        when(evidence.currentDevices()).thenReturn(List.of());
        var server = mock(AdminServerClient.class);
        var json = new ObjectMapper();
        var generations = new java.util.ArrayList<Long>();
        when(server.sendFileActivityLive(eq("fixture"), eq("test-token"), any())).thenAnswer(call -> {
            var payload = json.readTree(call.<byte[]>getArgument(2));
            generations.add(payload.path("generation").longValue());
            if (!payload.path("items").isEmpty()) {
                assertThat(payload.path("items").get(0).path("deviceHash").asText()).isEqualTo("fixture-hash");
            }
            return true;
        });
        var snapshot = directory.resolve("live.json");
        Files.writeString(snapshot, """
                {"schema":1,"generation":3,"items":[{"transferId":"a0000000-0000-0000-0000-000000000001",
                "device":{"ambiguous":false},"direction":"USB_TO_HOST","bytesDone":12}]}
                """);
        var live = new FileActivityLive(server, endpoints, monitor, evidence, snapshot, clock,
                new HeartbeatBackoff(2_000, bound -> 0));

        live.tick();
        live.tick();
        when(clock.instant()).thenReturn(start.plusSeconds(10));
        live.tick();
        Files.writeString(snapshot, "{\"schema\":1,\"generation\":4,\"items\":[]}");
        live.tick();
        when(clock.instant()).thenReturn(start.plusSeconds(20));
        live.tick();
        Files.writeString(snapshot, "{not valid JSON");
        live.tick();
        Files.writeString(snapshot, "{\"schema\":1,\"generation\":5,\"items\":[]}");
        when(server.retryAfterMillis()).thenReturn(3_000L);
        live.tick();
        when(server.retryAfterMillis()).thenReturn(0L);
        when(monitor.status()).thenReturn("OFF");
        live.tick();
        assertThat(generations).containsExactly(3L, 3L, 4L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retriesTheSameGenerationAfterBackoffEvenWhenTheSnapshotIsEmpty(boolean hasItems) throws Exception {
        var clock = mock(Clock.class);
        var now = Instant.parse("2026-12-07T00:00:00Z");
        when(clock.instant()).thenReturn(now);
        var endpoints = mock(EndpointManager.class);
        when(endpoints.getCurrentRegistration()).thenReturn(EndpointRegistration.builder()
                .endpointId("fixture").agentToken("test-token")
                .policyCheckpoint(new PolicyCheckpoint(2, "a".repeat(64), null, List.of(), null, true)).build());
        var monitor = mock(FileMonitorState.class);
        when(monitor.status()).thenReturn("ON");
        var evidence = mock(FileActivityEvidence.class);
        when(evidence.hashForDevice(any(), any())).thenReturn("UNKNOWN");
        var server = mock(AdminServerClient.class);
        var uploads = new ArrayList<JsonNode>();
        var json = new ObjectMapper();
        when(server.sendFileActivityLive(eq("fixture"), eq("test-token"), any())).thenAnswer(call -> {
            uploads.add(json.readTree(call.<byte[]>getArgument(2)));
            return uploads.size() > 1;
        });
        var snapshot = directory.resolve("live.json");
        String items = hasItems ? """
                [{"transferId":"a0000000-0000-0000-0000-000000000001","device":{"ambiguous":false},
                  "direction":"USB_TO_HOST","bytesDone":12}]
                """ : "[]";
        Files.writeString(snapshot, "{\"schema\":1,\"generation\":7,\"items\":" + items + "}");
        var live = new FileActivityLive(server, endpoints, monitor, evidence, snapshot, clock,
                new HeartbeatBackoff(2_000, bound -> 1_000));

        live.tick();
        when(clock.instant()).thenReturn(now.plusMillis(999));
        live.tick();
        assertThat(uploads).hasSize(1);
        when(clock.instant()).thenReturn(now.plusSeconds(1));
        live.tick();
        live.tick();

        assertThat(uploads).hasSize(2);
        assertThat(uploads.get(0).path("generation").asLong()).isEqualTo(7);
        assertThat(uploads.get(0).path("items").size()).isEqualTo(hasItems ? 1 : 0);
        assertThat(uploads.get(1)).isEqualTo(uploads.get(0));
    }
}
