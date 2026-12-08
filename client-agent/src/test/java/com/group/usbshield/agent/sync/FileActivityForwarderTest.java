package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.endpoint.PolicyCheckpoint;
import com.group.usbshield.agent.sync.AdminServerClient.FileActivityReply;
import com.group.usbshield.agent.sync.AdminServerClient.FileReceipt;
import com.group.usbshield.agent.sync.AdminServerClient.FileResult;
import com.group.usbshield.agent.usbguard.UsbGuardGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static java.nio.file.StandardOpenOption.APPEND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class FileActivityForwarderTest {
    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC);
    private final EndpointManager endpoints = mock(EndpointManager.class);
    private final AdminServerClient server = mock(AdminServerClient.class);
    private final EndpointRegistration registration = EndpointRegistration.builder().endpointId("fixture")
            .agentToken("test-token").policyCheckpoint(new PolicyCheckpoint(2, "a".repeat(64), null, List.of(), null, true)).build();
    private final List<Integer> batchSizes = new ArrayList<>();
    private final List<String> received = new ArrayList<>();
    private FileActivityForwarder forwarder;
    private boolean split;
    private boolean retry;

    @BeforeEach
    void initialize() throws Exception {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"), "The helper expects Agent files with POSIX modes");
        Files.createDirectory(root.resolve("queue"));
        Files.createDirectory(root.resolve("agent"));
        when(endpoints.getCurrentRegistration()).thenReturn(registration);
        when(server.sendFileActivity(eq("fixture"), eq("test-token"), any())).thenAnswer(call -> {
            var body = json.readTree(call.<byte[]>getArgument(2));
            batchSizes.add(body.size());
            if (retry) return FileActivityReply.RETRY;
            if (split && body.size() > 1) return FileActivityReply.SPLIT;
            var results = new ArrayList<FileReceipt>();
            for (var item : body) {
                var id = item.path("record").path("eventId").asText();
                received.add(id);
                results.add(new FileReceipt(id, split ? FileResult.CONFLICT : FileResult.ACCEPTED));
            }
            return new FileActivityReply(results);
        });
        forwarder = new FileActivityForwarder(server, endpoints,
                new FileActivityEvidence(mock(UsbGuardGateway.class), clock, Runnable::run), root, clock, Runnable::run,
                new HeartbeatBackoff(10_000, bound -> 0));
    }

    @Test
    void waitsForLineFeedAndPersistsExactCursorFormat() throws Exception {
        var first = row();
        var second = row();
        Path path = segment(1, first + "\n" + second);
        Files.writeString(root.resolve("queue/.usbshield-new"), "");
        forwarder.requestDrain(registration);
        assertThat(received).containsExactly(id(first));
        assertThat(Files.readString(cursor())).isEqualTo("00000000000000000001 " + (first.length() + 1) + "\n");
        assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(cursor())))
                .isEqualTo("rw-r-----");
        Files.writeString(path, "\n", APPEND);
        forwarder.requestDrain(registration);
        assertThat(received).containsExactly(id(first), id(second));
    }

    @Test
    void ignoresLowerSegmentsAndRestartsFromZeroWithTruncatedOrMisalignedCursor() throws Exception {
        var first = row();
        var second = row();
        segment(1, row() + "\n");
        segment(3, first + "\n");
        Files.writeString(cursor(), "00000000000000000002 13\n");
        forwarder.requestDrain(registration);
        assertThat(received).containsExactly(id(first));
        segment(3, second + "\n");
        for (long offset : List.of(3L, 99_999L)) {
            Files.writeString(cursor(), "00000000000000000003 " + offset + "\n");
            forwarder.requestDrain(registration);
        }
        assertThat(received).containsExactly(id(first), id(second), id(second));
    }

    @Test
    void retriesTransportFailureAndCommitsAfterSplittingAndDiscardingConflicts() throws Exception {
        var first = row();
        var second = row();
        var complete = first + "\n" + second + "\n";
        segment(1, complete);
        retry = true;
        forwarder.requestDrain(registration);
        assertThat(cursor()).doesNotExist();
        retry = false;
        split = true;
        forwarder.requestDrain(registration);
        assertThat(batchSizes).containsExactly(2, 2, 1, 1);
        assertThat(received).containsExactly(id(first), id(second));
        assertThat(Files.readString(cursor())).isEqualTo("00000000000000000001 " + complete.length() + "\n");
        forwarder.requestDrain(registration);
        assertThat(batchSizes).containsExactly(2, 2, 1, 1);
    }

    @Test
    void discardsOversizedAndMalformedLinesWithNoLossOfFollowingRows() throws Exception {
        var valid = row();
        var complete = "x".repeat(17 * 1024) + "\n" + "{\"schema\":1,\"schema\":1}\n" + valid + "\n";
        segment(1, complete);
        forwarder.requestDrain(registration);
        assertThat(received).containsExactly(id(valid));
        assertThat(Files.readString(cursor())).isEqualTo("00000000000000000001 " + complete.length() + "\n");
    }

    private Path cursor() { return root.resolve("agent/cursor"); }

    private Path segment(int id, String contents) throws Exception {
        return Files.writeString(root.resolve("queue").resolve(String.format(java.util.Locale.ROOT, "%020d.jsonl", id)), contents);
    }

    private static String row() {
        var row = JsonNodeFactory.instance.objectNode().put("schema", 1).put("eventId", UUID.randomUUID().toString())
                .put("type", "GAP").put("transferId", "").put("occurredAt", "2026-12-07T00:00:00Z")
                .put("operation", "queue").put("direction", "").put("evidence", "").put("state", "")
                .put("cause", "QUEUE_FULL");
        row.putObject("device").put("ambiguous", false);
        return row.toString();
    }

    private String id(String row) throws Exception {
        return json.readTree(row).path("eventId").asText();
    }
}
