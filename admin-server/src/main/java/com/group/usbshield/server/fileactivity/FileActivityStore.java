package com.group.usbshield.server.fileactivity;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
class FileActivityStore {
    private final JdbcTemplate db;

    record Row(String endpointId, OffsetDateTime receivedAt, String metadata) {}
    record Receipt(long sequence, String digest) {}

    long highestSequence(long workspaceId, String endpointId, long generation) {
        return db.queryForObject("""
                SELECT GREATEST(
                    COALESCE((SELECT sequence FROM file_activity_receipts WHERE workspace_id=? AND endpoint_id=?), 0),
                    COALESCE((SELECT sequence FROM file_monitor_states
                              WHERE workspace_id=? AND endpoint_id=? AND credential_generation=?), 0))
                """, Long.class, workspaceId, endpointId, workspaceId, endpointId, generation);
    }

    Optional<Receipt> receipt(long workspaceId, String endpointId) {
        return db.query("""
                SELECT sequence, payload_digest FROM file_activity_receipts WHERE workspace_id=? AND endpoint_id=?
                """, (rs, row) -> new Receipt(rs.getLong("sequence"), rs.getString("payload_digest")),
                workspaceId, endpointId).stream().findFirst();
    }

    void recordReceipt(long workspaceId, String endpointId, long sequence, String digest) {
        db.update("""
                INSERT INTO file_activity_receipts (workspace_id, endpoint_id, sequence, payload_digest)
                VALUES (?, ?, ?, ?) ON CONFLICT (workspace_id, endpoint_id) DO UPDATE
                SET sequence=EXCLUDED.sequence, payload_digest=EXCLUDED.payload_digest
                """, workspaceId, endpointId, sequence, digest);
    }

    int lockQuota(long workspaceId) {
        db.update("INSERT INTO file_activity_usage (workspace_id, entry_count) VALUES (?, 0) ON CONFLICT DO NOTHING", workspaceId);
        return db.queryForObject("SELECT entry_count FROM file_activity_usage WHERE workspace_id=? FOR UPDATE",
                Integer.class, workspaceId);
    }

    void adjustQuota(long workspaceId, int change) {
        db.update("UPDATE file_activity_usage SET entry_count=entry_count+? WHERE workspace_id=?", change, workspaceId);
    }

    boolean insert(long workspaceId, String endpointId, UUID id, OffsetDateTime receivedAt, String direction, String metadata) {
        return db.update("""
                INSERT INTO file_activity_events (workspace_id, endpoint_id, event_id, received_at, direction, metadata)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb)) ON CONFLICT DO NOTHING
                """, workspaceId, endpointId, id, receivedAt, direction, metadata) == 1;
    }

    int removeOldest(long workspaceId, int limit) {
        return db.update("""
                DELETE FROM file_activity_events a USING (
                    SELECT endpoint_id, event_id FROM file_activity_events WHERE workspace_id=?
                    ORDER BY arrival_order LIMIT ?
                ) oldest
                WHERE a.workspace_id=? AND a.endpoint_id=oldest.endpoint_id AND a.event_id=oldest.event_id
                """, workspaceId, limit, workspaceId);
    }

    List<Long> workspacesWithExpiredEvents(OffsetDateTime cutoff) {
        return db.queryForList("SELECT DISTINCT workspace_id FROM file_activity_events WHERE received_at<=?",
                Long.class, cutoff);
    }

    int removeExpired(long workspaceId, OffsetDateTime cutoff) {
        return db.update("DELETE FROM file_activity_events WHERE workspace_id=? AND received_at<=?", workspaceId, cutoff);
    }

    List<Row> page(long workspaceId, FileActivityService.Filter filter, OffsetDateTime cutoff, int limit, int offset) {
        var sql = new StringBuilder("""
                SELECT endpoint_id, received_at, metadata FROM file_activity_events WHERE workspace_id=? AND received_at>?
                """);
        var args = new ArrayList<>(List.<Object>of(workspaceId, cutoff));
        addFilter(sql, args, "endpoint_id=?", filter.endpointId());
        addFilter(sql, args, "metadata->>'usbHash'=?", filter.usbHash());
        addFilter(sql, args, "metadata->>'uid'=?", filter.uid() == null ? null : filter.uid().toString());
        addFilter(sql, args, "direction=?", filter.direction() == null ? null : filter.direction().name());
        addFilter(sql, args, "metadata->>'result'=?", filter.result() == null ? null : filter.result().name());
        addFilter(sql, args, "(metadata->>'observedAt')::timestamptz>=?", filter.from());
        addFilter(sql, args, "(metadata->>'observedAt')::timestamptz<?", filter.before());
        if (filter.search() != null && !filter.search().isBlank()) {
            sql.append("""
                     AND LOWER(CONCAT_WS(' ', endpoint_id, metadata->>'usbHash', metadata->>'uid', metadata->>'operation',
                         CASE metadata->>'operation' WHEN 'COPY' THEN 'chép' WHEN 'MOVE' THEN 'di chuyển'
                              WHEN 'OPEN_READ' THEN 'mở để đọc' WHEN 'OPEN_WRITE' THEN 'mở để ghi'
                              WHEN 'CREATE' THEN 'tạo' WHEN 'DELETE' THEN 'xóa' WHEN 'RENAME' THEN 'đổi tên'
                              WHEN 'MODIFY' THEN 'sửa' END,
                         CASE direction WHEN 'HOST_TO_USB' THEN 'ubuntu → usb' WHEN 'USB_TO_HOST' THEN 'usb → ubuntu'
                              WHEN 'NOT_APPLICABLE' THEN 'không áp dụng' WHEN 'UNKNOWN' THEN 'chưa xác định' END,
                         CONCAT(
                           COALESCE((CASE metadata #>> '{source,side}' WHEN 'USB' THEN 'usb: /' ELSE 'ubuntu: /' END)
                                    || (metadata #>> '{source,relativePath}'), 'chưa ghi nhận'),
                           ' → ',
                           COALESCE((CASE metadata #>> '{destination,side}' WHEN 'USB' THEN 'usb: /' ELSE 'ubuntu: /' END)
                                    || (metadata #>> '{destination,relativePath}'), 'chưa ghi nhận'))))
                     LIKE ANY (ARRAY[CAST(? AS text), LOWER(CAST(? AS text))])
                    """);
            // The locale-aware SQL pattern preserves exact pasted filenames when C locale leaves letters such as Đ unchanged.
            String search = filter.search().strip();
            args.add(containsPattern(search.toLowerCase(Locale.ROOT)));
            args.add(containsPattern(search));
        }
        sql.append(" ORDER BY arrival_order DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return db.query(sql.toString(), (rs, row) -> new Row(rs.getString("endpoint_id"),
                rs.getObject("received_at", OffsetDateTime.class), rs.getString("metadata")),
                args.toArray());
    }

    private static String containsPattern(String value) {
        // PostgreSQL LIKE uses backslash as the default escape character, including in LIKE ANY.
        return "%" + value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private static void addFilter(StringBuilder sql, List<Object> args, String constraint, Object value) {
        if (value == null) return;
        sql.append(" AND ").append(constraint);
        args.add(value);
    }

    Optional<Row> state(long workspaceId, String endpointId) {
        return db.query("""
                SELECT s.endpoint_id, s.received_at, s.metadata FROM file_monitor_states s
                JOIN endpoints e ON e.workspace_id=s.workspace_id AND e.endpoint_id=s.endpoint_id
                WHERE s.workspace_id=? AND s.endpoint_id=? AND e.credential_generation=s.credential_generation
                AND e.agent_token_hash IS NOT NULL
                """, (rs, row) -> new Row(rs.getString("endpoint_id"),
                rs.getObject("received_at", OffsetDateTime.class), rs.getString("metadata")),
                workspaceId, endpointId).stream().findFirst();
    }

    void reportState(long workspaceId, String endpointId, long generation, long sequence,
                     OffsetDateTime receivedAt, String metadata) {
        db.update("""
                INSERT INTO file_monitor_states (workspace_id, endpoint_id, credential_generation, sequence, received_at, metadata)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb)) ON CONFLICT (workspace_id, endpoint_id) DO UPDATE
                SET credential_generation=EXCLUDED.credential_generation, sequence=EXCLUDED.sequence,
                    received_at=EXCLUDED.received_at, metadata=EXCLUDED.metadata
                WHERE file_monitor_states.credential_generation<>EXCLUDED.credential_generation
                    OR file_monitor_states.sequence<EXCLUDED.sequence
                """, workspaceId, endpointId, generation, sequence, receivedAt, metadata);
    }

    void removeExpiredStates(OffsetDateTime cutoff) {
        db.update("DELETE FROM file_monitor_states WHERE received_at<=?", cutoff);
    }
}
