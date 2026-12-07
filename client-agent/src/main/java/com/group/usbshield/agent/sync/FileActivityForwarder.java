package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.sync.AdminServerClient.FileActivityReply;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@Slf4j
class FileActivityForwarder {
    private static final int MAX_ITEMS = 200;
    private static final int BODY_LIMIT = 512 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private record Row(JsonNode record, FileActivityEvidence.Attribution attribution) {}

    private final AdminServerClient server;
    private final EndpointManager endpoints;
    private final FileActivityEvidence evidence;
    private final FileActivityQueue queue;
    private final Clock clock;
    private final Executor worker;
    private final HeartbeatBackoff backoff;
    private final AtomicBoolean running = new AtomicBoolean();
    private EndpointRegistration previous;
    private Instant retryAt = Instant.MIN;
    private long discarded;
    private long failures;

    @Autowired
    FileActivityForwarder(AdminServerClient server, EndpointManager endpoints, FileActivityEvidence evidence) {
        this(server, endpoints, evidence, FileMonitorFiles.ROOT, Clock.systemUTC(),
                Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("usbshield-file-activity").factory()),
                new HeartbeatBackoff(1, bound -> ThreadLocalRandom.current().nextLong(bound)));
    }

    FileActivityForwarder(AdminServerClient server, EndpointManager endpoints, FileActivityEvidence evidence,
                          Path root, Clock clock, Executor worker, HeartbeatBackoff backoff) {
        this.server = server;
        this.endpoints = endpoints;
        this.evidence = evidence;
        this.queue = new FileActivityQueue(root);
        this.clock = clock;
        this.worker = worker;
        this.backoff = backoff;
    }

    void requestDrain(EndpointRegistration registration) {
        if (!running.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try {
                    if (ready(registration)) {
                        if (previous != null && previous != registration) evidence.clear();
                        previous = registration;
                        retryAt = drain(registration) ? recovered() : delayed();
                    }
                } catch (IOException | RuntimeException failure) {
                    retryAt = delayed();
                    log.warn("File activity drain failed ({}, count {})", failure.getClass().getSimpleName(), ++failures);
                } finally {
                    running.set(false);
                }
            });
        } catch (RejectedExecutionException stopping) {
            running.set(false);
        }
    }

    private boolean ready(EndpointRegistration registration) {
        var checkpoint = registration.getPolicyCheckpoint();
        return checkpoint != null && checkpoint.fileMonitorEnabled() != null
                && endpoints.getCurrentRegistration() == registration
                && retryAt.compareTo(clock.instant()) <= 0 && server.retryAfterMillis() == 0;
    }

    private Instant recovered() {
        backoff.nextDelayMs(true);
        return Instant.MIN;
    }

    private Instant delayed() {
        return clock.instant().plusMillis(backoff.nextDelayMs(false));
    }

    @PreDestroy
    void stop() {
        if (worker instanceof ExecutorService service) service.shutdownNow();
    }

    private boolean drain(EndpointRegistration registration) throws IOException {
        var segments = queue.segments();
        if (segments.isEmpty()) return true;
        var saved = queue.cursor();
        for (var segment : segments) {
            int comparison = saved == null ? 1 : segment.id().compareTo(saved.id());
            if (comparison < 0) continue;
            if (!sendSegment(registration, segment, comparison == 0 ? saved.offset() : 0)) return false;
        }
        return true;
    }

    private boolean sendSegment(EndpointRegistration registration, FileActivityQueue.Segment segment, long offset)
            throws IOException {
        FileActivityQueue.Reader reader;
        try {
            reader = queue.open(segment, offset);
        } catch (NoSuchFileException removed) {
            return true;
        }
        try (reader) {
            boolean end = false;
            while (!end && Files.exists(segment.path())) {
                if (endpoints.getCurrentRegistration() != registration || Thread.currentThread().isInterrupted()) return false;
                var records = new ArrayList<JsonNode>();
                long start = reader.offset();
                long consumed = start;
                for (int i = 0; i < MAX_ITEMS; i++) {
                    var line = reader.read();
                    if (line == null) {
                        end = true;
                        break;
                    }
                    consumed = line.endOffset();
                    JsonNode record = parse(line.content());
                    if (record != null) records.add(record);
                }
                if (consumed == start) break;
                if (!Files.exists(segment.path())) return true;
                if (!records.isEmpty() && !send(registration, enrich(records))) return false;
                if (endpoints.getCurrentRegistration() != registration) return false;
                queue.save(segment.id(), consumed);
                records.forEach(evidence::delivered);
            }
        }
        return true;
    }

    private List<Row> enrich(List<JsonNode> records) {
        boolean mightIdentifyDevice = records.stream().anyMatch(record -> record.path("device").has("port"));
        var live = mightIdentifyDevice ? evidence.currentDevices() : List.<com.group.usbshield.agent.usbguard.UsbDeviceInfo>of();
        return records.stream().map(record -> new Row(record, evidence.attribute(record, live))).toList();
    }

    private JsonNode parse(byte[] bytes) {
        if (bytes == null) {
            discard(null, "oversized line");
            return null;
        }
        try {
            var record = JSON.readTree(bytes);
            QueuedFileActivity.validate(record);
            return record;
        } catch (IOException | IllegalArgumentException | java.time.DateTimeException invalid) {
            discard(null, "invalid queue record");
            return null;
        }
    }

    private boolean send(EndpointRegistration registration, List<Row> rows) throws IOException {
        if (endpoints.getCurrentRegistration() != registration || Thread.currentThread().isInterrupted()) return false;
        var body = JSON.createArrayNode();
        for (var row : rows) {
            var item = body.addObject();
            item.set("record", row.record());
            item.put("deviceHash", row.attribution().hash());
            item.put("agentCause", row.attribution().cause());
        }
        byte[] payload = JSON.writeValueAsBytes(body);
        var reply = payload.length >= BODY_LIMIT ? FileActivityReply.SPLIT
                : server.sendFileActivity(registration.getEndpointId(), registration.getAgentToken(), payload);
        if (reply == null || reply == FileActivityReply.RETRY) return false;
        if (reply == FileActivityReply.SPLIT) {
            if (rows.size() == 1) {
                discard(eventId(rows.getFirst()), "batch rejection");
                return true;
            }
            int middle = rows.size() / 2;
            return send(registration, rows.subList(0, middle)) && send(registration, rows.subList(middle, rows.size()));
        }
        if (reply.receipts().size() != rows.size()) return false;
        for (int i = 0; i < rows.size(); i++) {
            var receipt = reply.receipts().get(i);
            if (!eventId(rows.get(i)).equalsIgnoreCase(receipt.eventId())) return false;
        }
        for (var receipt : reply.receipts()) {
            switch (receipt.result()) {
                case ACCEPTED, DUPLICATE -> { }
                case CONFLICT, INVALID -> discard(receipt.eventId(), receipt.result().name());
            }
        }
        return true;
    }

    private static String eventId(Row row) {
        return row.record().path("eventId").asText();
    }

    private void discard(String eventId, String reason) {
        discarded++;
        // Log each rejected event ID. Bound logging when no ID can be decoded.
        if (eventId != null || discarded == 1 || discarded % 100 == 0) {
            log.warn("Discarded file activity (eventId={}, reason={}, count={})", eventId, reason, discarded);
        }
    }
}
