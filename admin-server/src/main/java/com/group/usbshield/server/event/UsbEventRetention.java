package com.group.usbshield.server.event;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
class UsbEventRetention {
    private static final Duration MAX_AGE = Duration.ofDays(30);
    private static final int WORKSPACE_CAP = 200_000;
    private static final int BATCH_SIZE = 5_000;
    private static final String DELETE_BATCH = """
            WITH candidates AS (
                SELECT e.id FROM usb_events e
                LEFT JOIN usb_devices d ON d.workspace_id = e.workspace_id AND d.id = e.usb_device_id
                WHERE e.workspace_id = :workspace %s
                  AND (d.device_hash IS NULL OR EXISTS (
                       SELECT 1 FROM usb_events newer
                       WHERE newer.workspace_id = e.workspace_id AND newer.endpoint_id = e.endpoint_id
                         AND newer.usb_device_id = e.usb_device_id
                         AND (newer.received_at, newer.ingest_order) > (e.received_at, e.ingest_order)))
                ORDER BY e.received_at, e.ingest_order LIMIT :limit
            ), deleted AS (
                DELETE FROM usb_events e USING candidates c WHERE e.id = c.id
                RETURNING e.workspace_id, e.endpoint_id, e.id
            ), deleted_states AS (
                DELETE FROM usb_device_states s USING deleted e
                WHERE s.workspace_id = e.workspace_id AND s.endpoint_id = e.endpoint_id
                  AND s.identity_key = CONCAT('event:', CAST(e.id AS VARCHAR))
            )
            SELECT COUNT(*) FROM deleted
            """;
    private static final String DELETE_EXPIRED = DELETE_BATCH.formatted("AND e.received_at < :before");
    private static final String DELETE_OLDEST = DELETE_BATCH.formatted("");

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    @Scheduled(cron = "0 0 2 * * *", zone = "Asia/Ho_Chi_Minh")
    void pruneDaily() {
        prune(WORKSPACE_CAP, BATCH_SIZE);
    }

    void prune(int cap, int batchSize) {
        var cutoff = clock.instant().minus(MAX_AGE).atOffset(ZoneOffset.UTC);
        var workspaces = jdbc.queryForList("SELECT id FROM workspaces ORDER BY id", Map.of(), Long.class);
        for (long workspace : workspaces) {
            try {
                long removed = pruneExpired(workspace, cutoff, batchSize) + pruneSurplus(workspace, cap, batchSize);
                if (removed > 0) log.info("USB event retention removed {} rows in workspace {}", removed, workspace);
            } catch (DataAccessException failure) {
                log.warn("USB event retention stopped for workspace {} after {}", workspace, failure.getClass().getSimpleName());
            }
        }
    }

    private long pruneExpired(long workspace, OffsetDateTime cutoff, int batchSize) {
        long removed = 0;
        int batch;
        do {
            batch = deleteBatch(DELETE_EXPIRED, parameters(workspace, batchSize).addValue("before", cutoff));
            removed += batch;
        } while (batch == batchSize);
        return removed;
    }

    private long pruneSurplus(long workspace, int cap, int batchSize) {
        long count = jdbc.queryForObject("SELECT COUNT(*) FROM usb_events WHERE workspace_id = :workspace",
                Map.of("workspace", workspace), Long.class);
        long removed = 0;
        while (count - removed > cap) {
            int limit = (int) Math.min(batchSize, count - removed - cap);
            int batch = deleteBatch(DELETE_OLDEST, parameters(workspace, limit));
            removed += batch;
            // The protected latest HASH observations may exceed the cap by themselves.
            if (batch < limit) break;
        }
        return removed;
    }

    private static MapSqlParameterSource parameters(long workspace, int limit) {
        return new MapSqlParameterSource("workspace", workspace).addValue("limit", limit);
    }

    private int deleteBatch(String sql, MapSqlParameterSource parameters) {
        // One PostgreSQL statement commits both deletes together before the next batch.
        return jdbc.queryForObject(sql, parameters, Integer.class);
    }
}
