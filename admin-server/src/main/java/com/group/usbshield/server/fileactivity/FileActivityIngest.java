package com.group.usbshield.server.fileactivity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.server.agentapi.AgentIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.springframework.http.HttpStatus.UNAUTHORIZED;

@Service
@RequiredArgsConstructor
class FileActivityIngest {
    enum Result { ACCEPTED, DUPLICATE, CONFLICT, INVALID }
    record Entry(UUID eventId, FileActivityRecord record, String digest, String hash, String cause) {}
    record Receipt(UUID eventId, Result result) {}

    private static final List<String> RECORD_METADATA = List.of("operation", "direction", "evidence", "state", "cause",
            "usb_path", "previous_usb_path", "home_path", "file_name", "size_bytes", "source_size_bytes", "linux_username", "program",
            "exe", "group_id", "file_count", "finished_at", "device_port", "device_vid_pid", "device_serial",
            "device_ambiguous", "truncated", "lossy_fields", "raw_b64");
    private static final String INSERT_RECEIPT = """
            INSERT INTO usb_file_activity_receipts (workspace_id, endpoint_id, event_id, payload_digest, received_at)
            VALUES (:workspace, :endpoint, :event, :digest, :received) ON CONFLICT DO NOTHING
            """;
    private static final String KEY = "workspace_id=:workspace AND endpoint_id=:endpoint AND record_key=:key";
    private static final String RECEIPT_KEY = "workspace_id=:workspace AND endpoint_id=:endpoint AND event_id=:event";
    private static final String INSERT_ROW = """
            INSERT INTO usb_file_activity AS stored
                (workspace_id, endpoint_id, record_key, record_type, device_hash, agent_cause, occurred_at, received_at, %s)
            VALUES (:workspace, :endpoint, :key, :type, :hash, :agentCause, :occurred, :received, %s)
            ON CONFLICT (workspace_id, endpoint_id, record_key) DO UPDATE SET
            """.formatted(String.join(", ", RECORD_METADATA), RECORD_METADATA.stream().map(column -> switch (column) {
                case "lossy_fields" -> "string_to_array(:lossy_fields, ',')";
                case "raw_b64" -> "CAST(:raw_b64 AS jsonb)";
                default -> ":" + column;
            }).collect(Collectors.joining(", ")));
    private static final String START_ROW = INSERT_ROW + """
            occurred_at = CASE WHEN stored.finished_at IS NOT NULL THEN excluded.occurred_at ELSE stored.occurred_at END,
            device_hash = COALESCE(stored.device_hash, excluded.device_hash)
            WHERE stored.record_type = excluded.record_type
            """;
    private static final String FINAL_ROW = INSERT_ROW + RECORD_METADATA.stream()
            .map(column -> column + " = excluded." + column).collect(Collectors.joining(", ")) + """
            , device_hash = COALESCE(stored.device_hash, excluded.device_hash),
            agent_cause = CASE WHEN excluded.state = 'INTERRUPTED' AND excluded.cause = 'UNKNOWN'
                               THEN COALESCE(stored.agent_cause, excluded.agent_cause) END
            WHERE stored.record_type = excluded.record_type
              AND NOT (excluded.cause = 'RESTART' AND stored.finished_at IS NOT NULL AND stored.cause <> 'RESTART')
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final FileActivityLiveStore live;

    @Transactional
    public List<Receipt> accept(AgentIdentity agent, List<Entry> entries) {
        // A child and its summary can be in separate uncommitted batches. The later transaction
        // takes a group lock so its update can see both rows.
        entries.stream().map(Entry::record).filter(java.util.Objects::nonNull)
                .map(record -> record.fields().get("groupId")).filter(java.util.Objects::nonNull)
                .distinct().sorted().forEach(group -> jdbc.queryForList(
                        "SELECT pg_advisory_xact_lock(hashtextextended(:groupKey, 0))",
                        java.util.Map.of("groupKey", "file-activity:" + agent.workspaceId() + ":" + agent.endpointId() + ":" + group)));
        // The credential could have changed while this batch waited for a group lock.
        var scope = new MapSqlParameterSource("workspace", agent.workspaceId()).addValue("endpoint", agent.endpointId());
        var current = jdbc.queryForList("""
                SELECT credential_generation FROM endpoints
                WHERE workspace_id=:workspace AND endpoint_id=:endpoint AND agent_token_hash IS NOT NULL
                """, scope, Long.class);
        if (current.size() != 1 || current.getFirst() != agent.generation()) {
            throw new ResponseStatusException(UNAUTHORIZED, "Invalid Agent credentials");
        }
        var receipts = new ArrayList<Receipt>(entries.size());
        var completed = new ArrayList<UUID>();
        for (var entry : entries) {
            var record = entry.record();
            var result = record == null ? Result.INVALID : apply(agent, entry);
            receipts.add(new Receipt(entry.eventId(), result));
            if ((result == Result.ACCEPTED || result == Result.DUPLICATE) && completesLive(record)) {
                completed.add(record.key());
            }
        }
        if (!completed.isEmpty()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    live.complete(agent.workspaceId(), agent.endpointId(), completed);
                }
            });
        }
        return List.copyOf(receipts);
    }

    private static boolean completesLive(FileActivityRecord record) {
        return record.finish() || ("OP".equals(record.type()) && "USB_TO_HOST".equals(record.direction())
                && "COPY".equals(record.operation()) && !record.key().equals(record.eventId()));
    }

    private Result apply(AgentIdentity agent, Entry entry) {
        var record = entry.record();
        var params = new MapSqlParameterSource("workspace", agent.workspaceId())
                .addValue("endpoint", agent.endpointId()).addValue("event", entry.eventId())
                .addValue("key", record.key()).addValue("type", record.rowType()).addValue("digest", entry.digest())
                .addValue("restart", "RESTART".equals(record.cause()))
                .addValue("hash", entry.hash(), java.sql.Types.VARCHAR)
                .addValue("agentCause", record.interrupted() ? entry.cause() : null, java.sql.Types.VARCHAR)
                .addValue("received", clock.instant().atOffset(ZoneOffset.UTC));
        if (jdbc.update(INSERT_RECEIPT, params) == 0) {
            String original = jdbc.queryForObject("SELECT payload_digest FROM usb_file_activity_receipts WHERE " + RECEIPT_KEY,
                    params, String.class);
            if (!entry.digest().equals(original)) return Result.CONFLICT;
            if (entry.hash() != null || record.interrupted() && entry.cause() != null) {
                if (applyEnrichment(params) > 0 && record.fields().containsKey("groupId")) resolveGroupHash(params);
            }
            return Result.DUPLICATE;
        }
        addMetadata(record, params);
        int updated = jdbc.update(record.start() ? START_ROW : FINAL_ROW, params);
        if (updated == 0) {
            var type = jdbc.queryForObject("SELECT record_type FROM usb_file_activity WHERE " + KEY, params, String.class);
            if (record.rowType().equals(type)) return Result.ACCEPTED; // Recovery FINISH after an observed FINISH.
            jdbc.update("DELETE FROM usb_file_activity_receipts WHERE " + RECEIPT_KEY, params);
            return Result.CONFLICT;
        }
        if (record.fields().containsKey("groupId")) resolveGroupHash(params);
        return Result.ACCEPTED;
    }

    private int applyEnrichment(MapSqlParameterSource params) {
        return jdbc.update("""
                UPDATE usb_file_activity SET device_hash = COALESCE(device_hash, :hash),
                    agent_cause = CASE WHEN state = 'INTERRUPTED' AND cause = 'UNKNOWN'
                                       THEN COALESCE(agent_cause, :agentCause) ELSE agent_cause END
                WHERE %s AND record_type=:type
                  AND NOT (:restart AND finished_at IS NOT NULL AND cause <> 'RESTART')
                  AND ((device_hash IS NULL AND :hash IS NOT NULL) OR
                       (agent_cause IS NULL AND state = 'INTERRUPTED' AND cause = 'UNKNOWN' AND :agentCause IS NOT NULL))
                """.formatted(KEY), params);
    }

    private void resolveGroupHash(MapSqlParameterSource params) {
        jdbc.update("""
                UPDATE usb_file_activity AS summary SET device_hash = (
                    SELECT part.device_hash FROM usb_file_activity part
                    WHERE part.workspace_id=summary.workspace_id AND part.endpoint_id=summary.endpoint_id
                      AND part.group_id=summary.group_id AND part.operation <> 'COPY_DIRECTORY' AND part.device_hash IS NOT NULL
                    ORDER BY part.occurred_at, part.id LIMIT 1)
                WHERE summary.workspace_id=:workspace AND summary.endpoint_id=:endpoint
                  AND summary.operation='COPY_DIRECTORY' AND summary.device_hash IS NULL
                  AND summary.group_id=(SELECT group_id FROM usb_file_activity WHERE %s)
                  AND EXISTS (SELECT 1 FROM usb_file_activity child
                              WHERE child.workspace_id=summary.workspace_id AND child.endpoint_id=summary.endpoint_id
                                AND child.group_id=summary.group_id AND child.operation <> 'COPY_DIRECTORY'
                                AND child.device_hash IS NOT NULL)
                """.formatted(KEY), params);
    }

    private void addMetadata(FileActivityRecord record, MapSqlParameterSource params) {
        var fields = record.fields();
        var time = record.occurredAt().atOffset(ZoneOffset.UTC);
        params.addValue("occurred", time).addValue("finished_at", record.finish() ? time : null)
                .addValue("operation", record.operation()).addValue("direction", record.direction())
                .addValue("evidence", record.evidence()).addValue("state", record.state()).addValue("cause", record.cause())
                .addValue("file_name", fields.get("fileName")).addValue("usb_path", fields.get("usbPath"))
                .addValue("previous_usb_path", fields.get("previousUsbPath"))
                .addValue("home_path", fields.get("homePath")).addValue("linux_username", fields.get("linuxUsername"))
                .addValue("program", fields.get("program")).addValue("exe", fields.get("exe"))
                .addValue("size_bytes", decimal(record.sizeBytes())).addValue("source_size_bytes", decimal(record.sourceSizeBytes()))
                .addValue("group_id", fields.get("groupId")).addValue("file_count", record.fileCount())
                .addValue("device_port", fields.get("device.port")).addValue("device_vid_pid", fields.get("device.vidPid"))
                .addValue("device_serial", fields.get("device.serial")).addValue("device_ambiguous", record.ambiguous())
                .addValue("truncated", record.truncated()).addValue("lossy_fields", String.join(",", record.rawB64().keySet()))
                .addValue("raw_b64", record.rawB64().isEmpty() ? null : json.valueToTree(record.rawB64()).toString());
    }

    private static BigDecimal decimal(BigInteger value) {
        return value == null ? null : new BigDecimal(value);
    }
}
