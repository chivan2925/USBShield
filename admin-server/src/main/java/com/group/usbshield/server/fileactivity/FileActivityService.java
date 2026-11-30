package com.group.usbshield.server.fileactivity;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.server.agentapi.AgentCredentialService;
import com.group.usbshield.server.agentapi.AgentIdentity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.time.Instant;
import java.time.ZoneOffset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

@Service
class FileActivityService {
    private static final Logger LOG = LoggerFactory.getLogger(FileActivityService.class);
    private static final int RETENTION_DAYS = 7;
    private static final int APPROVED_MAX_ROWS = 100_000;
    private static final Instant MINIMUM_OBSERVATION = Instant.parse("2000-01-01T00:00:00Z");

    private final FileActivityStore store;
    private final AgentCredentialService credentials;
    private final ObjectMapper mapper;
    private final int maxRows;

    FileActivityService(FileActivityStore store, AgentCredentialService credentials, ObjectMapper mapper,
                        @Value("${usbshield.file-activity.max-rows:100000}") int maxRows) {
        if (maxRows < 1 || maxRows > APPROVED_MAX_ROWS) throw new IllegalArgumentException("Invalid file activity retention");
        this.store = store;
        this.credentials = credentials;
        this.mapper = mapper;
        this.maxRows = maxRows;
    }

    record Entry(String endpointId, OffsetDateTime receivedAt,
                 FileActivityEvent.Direction direction, FileActivityEvent event) {}
    record Page(List<Entry> content, boolean hasMore) {}
    record MonitorView(FileMonitorState.Status status, long gaps, Instant lastGapAt,
                       OffsetDateTime receivedAt, FileMonitorState sample) {}
    record Filter(String endpointId, String usbHash, Long uid, FileActivityEvent.Direction direction,
                  FileActivityEvent.Result result, OffsetDateTime from, OffsetDateTime before, String search) {}

    @Transactional
    public long checkpoint(AgentIdentity agent) {
        credentials.lockCurrent(agent);
        return store.highestSequence(agent.workspaceId(), agent.endpointId(), agent.generation());
    }

    @Transactional
    public void accept(AgentIdentity agent, long sequence, FileActivityEvent event) {
        if (sequence < 1 || !event.hasValidScopeAndEvidence() || event.observedAt().isBefore(MINIMUM_OBSERVATION)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid file activity scope or evidence");
        }
        // Retention and ingestion serialize on the workspace quota before taking any endpoint lock.
        long workspaceId = agent.workspaceId();
        int count = store.lockQuota(workspaceId);
        credentials.lockCurrent(agent);
        String metadata = serialize(event);
        String digest = digest(metadata);
        var last = store.receipt(workspaceId, agent.endpointId());
        if (last.isPresent() && sequence <= last.get().sequence()) {
            if (sequence == last.get().sequence() && digest.equals(last.get().digest())) return;
            throw new ResponseStatusException(HttpStatus.CONFLICT, "File activity sequence was already used");
        }
        if (event.observedAt().isAfter(now().plusMinutes(5).toInstant())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "File activity timestamp exceeds allowed clock skew");
        }
        if (!store.insert(workspaceId, agent.endpointId(), event.eventId(), now(), event.direction().name(), metadata)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "File activity ID was already used");
        }
        store.recordReceipt(workspaceId, agent.endpointId(), sequence, digest);
        int excess = count + 1 - maxRows;
        int removed = excess > 0 ? store.removeOldest(workspaceId, excess) : 0;
        store.adjustQuota(workspaceId, 1 - removed);
        logPrune(workspaceId, removed, "workspace limit");
    }

    @Transactional(readOnly = true)
    public Page page(long workspaceId, Filter filter, int page, int size) {
        if (page < 0 || size < 1 || size > 100 || (long) page * size >= APPROVED_MAX_ROWS
                || filter.endpointId() != null && (filter.endpointId().isBlank() || filter.endpointId().length() > 100)
                || filter.usbHash() != null && !com.group.usbshield.server.policy.UsbHashIdentity.valid(filter.usbHash())
                || filter.uid() != null && (filter.uid() < 0 || filter.uid() >= 4294967295L)
                || filter.search() != null && filter.search().length() > 200
                || filter.from() != null && filter.before() != null && !filter.from().isBefore(filter.before())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid file activity pagination or endpoint");
        }
        var rows = store.page(workspaceId, filter, cutoff(), size + 1, page * size);
        return new Page(rows.stream().limit(size).map(this::entry).toList(), rows.size() > size);
    }

    @Transactional
    public void pruneWorkspace(long workspaceId, OffsetDateTime cutoff) {
        store.lockQuota(workspaceId);
        int removed = store.removeExpired(workspaceId, cutoff);
        store.adjustQuota(workspaceId, -removed);
        logPrune(workspaceId, removed, "retention age");
    }

    @Transactional
    public void reportState(AgentIdentity agent, FileMonitorState state) {
        OffsetDateTime time = now();
        if (!state.validScope() || state.observedAt().isAfter(time.plusSeconds(15).toInstant())
                || state.observedAt().isBefore(time.minusSeconds(45).toInstant())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid file monitor state");
        }
        credentials.lockCurrent(agent);
        store.reportState(agent.workspaceId(), agent.endpointId(), agent.generation(), state.sequence(), time, serialize(state));
    }

    @Transactional(readOnly = true)
    public MonitorView state(long workspaceId, String endpointId) {
        if (endpointId.isBlank() || endpointId.length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid endpoint");
        }
        var row = store.state(workspaceId, endpointId);
        if (row.isEmpty()) return new MonitorView(FileMonitorState.Status.UNKNOWN, 0, null, null, null);
        var stored = row.get();
        var sample = decode(stored.metadata(), FileMonitorState.class);
        var cutoff = now().minusSeconds(45);
        if (stored.receivedAt().isBefore(cutoff) || sample.observedAt().isBefore(cutoff.toInstant())) {
            return new MonitorView(FileMonitorState.Status.UNKNOWN, sample.gaps(), sample.lastGapAt(), stored.receivedAt(), null);
        }
        return new MonitorView(sample.status(), sample.gaps(), sample.lastGapAt(), stored.receivedAt(), sample);
    }

    static OffsetDateTime cutoff() {
        return now().minusDays(RETENTION_DAYS);
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private Entry entry(FileActivityStore.Row row) {
        FileActivityEvent event = decode(row.metadata(), FileActivityEvent.class);
        return new Entry(row.endpointId(), row.receivedAt(), event.direction(), event);
    }

    private <T> T decode(String metadata, Class<T> type) {
        try {
            return mapper.readValue(metadata, type);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot decode stored file activity");
        }
    }

    private String serialize(Object event) {
        try {
            return mapper.writeValueAsString(event);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("Cannot encode file activity");
        }
    }

    private static String digest(String metadata) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(metadata.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static void logPrune(long workspaceId, int count, String reason) {
        if (count > 0) LOG.info("Pruned {} file activity records in workspace {} ({})", count, workspaceId, reason);
    }
}
