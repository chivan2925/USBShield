package com.group.usbshield.server.fileactivity;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class FileActivityRetention {
    private static final Duration MAX_AGE = Duration.ofDays(30);
    private static final int WORKSPACE_CAP = 200_000;
    private static final int BATCH = 5_000;
    private static final String ACTIVITY_DELETE = """
            WITH candidates AS (
                SELECT id FROM usb_file_activity WHERE workspace_id=:workspace %s
                ORDER BY received_at, id LIMIT :limit
            )
            DELETE FROM usb_file_activity a USING candidates c
            WHERE a.workspace_id=:workspace AND a.id=c.id
            """;
    private static final String EXPIRED = ACTIVITY_DELETE.formatted("AND received_at<:before");
    private static final String OLDEST = ACTIVITY_DELETE.formatted("");
    private static final String EXPIRED_RECEIPTS = """
            WITH candidates AS (
                SELECT endpoint_id, event_id FROM usb_file_activity_receipts
                WHERE workspace_id=:workspace AND received_at<:before
                ORDER BY received_at, endpoint_id, event_id LIMIT :limit
            )
            DELETE FROM usb_file_activity_receipts r USING candidates c
            WHERE r.workspace_id=:workspace AND r.endpoint_id=c.endpoint_id AND r.event_id=c.event_id
            """;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    @Scheduled(cron = "0 0 2 * * *", zone = "Asia/Ho_Chi_Minh")
    void pruneDaily() {
        prune(WORKSPACE_CAP, BATCH);
    }

    public void prune(int cap, int batchSize) {
        var cutoff = clock.instant().minus(MAX_AGE).atOffset(ZoneOffset.UTC);
        for (long workspace : jdbc.queryForList("SELECT id FROM workspaces ORDER BY id", Map.of(), Long.class)) {
            try {
                var params = new MapSqlParameterSource("workspace", workspace).addValue("before", cutoff)
                        .addValue("limit", batchSize);
                long removed = deleteBatches(EXPIRED, params, batchSize);
                long receipts = deleteBatches(EXPIRED_RECEIPTS, params, batchSize);
                long count = jdbc.queryForObject("SELECT count(*) FROM usb_file_activity WHERE workspace_id=:workspace",
                        params, Long.class);
                long surplus = Math.max(0, count - cap);
                while (surplus > 0) {
                    int limit = (int) Math.min(surplus, batchSize);
                    int deleted = jdbc.update(OLDEST, params.addValue("limit", limit));
                    removed += deleted;
                    surplus -= deleted;
                    if (deleted < limit) break;
                }
                if (removed > 0 || receipts > 0) {
                    log.info("File activity retention removed {} activity rows and {} receipts in workspace {}",
                            removed, receipts, workspace);
                }
            } catch (DataAccessException failure) {
                log.warn("File activity retention stopped for workspace {} after {}", workspace, failure.getClass().getSimpleName());
            }
        }
    }

    private long deleteBatches(String sql, MapSqlParameterSource params, int limit) {
        long total = 0;
        int removed;
        do {
            removed = jdbc.update(sql, params);
            total += removed;
        } while (removed == limit);
        return total;
    }
}
