package com.group.usbshield.server.fileactivity;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.springframework.http.HttpStatus.NOT_FOUND;

@Repository
@RequiredArgsConstructor
class AdminFileActivityQuery {
    private static final String ACTIVITY = " FROM usb_file_activity a ";
    private static final String JOINED = ACTIVITY + """
            LEFT JOIN endpoints ep ON ep.workspace_id=a.workspace_id AND ep.endpoint_id=a.endpoint_id
            LEFT JOIN usb_devices d ON d.workspace_id=a.workspace_id AND d.device_hash=a.device_hash
            """;
    private static final String SAME_GROUP = """
            a.workspace_id=member.workspace_id AND a.endpoint_id=member.endpoint_id AND a.group_id=member.group_id
            """;
    private static final String VISIBLE = """
            AND (a.group_id IS NULL OR a.operation='COPY_DIRECTORY' OR NOT EXISTS (
                SELECT 1 FROM usb_file_activity member WHERE %s AND member.operation='COPY_DIRECTORY'))
            """.formatted(SAME_GROUP);
    private static final String SEARCH = """
            AND (lower(a.file_name) LIKE :q ESCAPE '!' OR lower(a.linux_username) LIKE :q ESCAPE '!'
              OR lower(ep.hostname) LIKE :q ESCAPE '!' OR lower(a.endpoint_id) LIKE :q ESCAPE '!'
              OR lower(d.device_name) LIKE :q ESCAPE '!' OR (a.operation='COPY_DIRECTORY' AND EXISTS (
                SELECT 1 FROM usb_file_activity member WHERE %s AND member.operation<>'COPY_DIRECTORY'
                    AND lower(member.file_name) LIKE :q ESCAPE '!')))
            """.formatted(SAME_GROUP);
    private static final String SELECT = """
            SELECT a.*, ep.hostname AS endpoint_name, d.device_name
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    record Filter(int page, int size, Instant from, Instant to, String endpointId, String deviceHash,
                  String direction, String state, String q) {}
    record Page(List<Row> content, int page, int size, long totalElements, long totalPages) {}
    record Row(long id, String recordType, String endpointId, String endpointName, String deviceHash, String deviceName,
               String operation, String direction, String evidence, String state, String cause, String agentCause,
               String usbPath, @JsonInclude(JsonInclude.Include.NON_NULL) String previousUsbPath, String homePath,
               String fileName, BigDecimal sizeBytes, BigDecimal sourceSizeBytes,
               String linuxUsername, String program, String exe, String groupId, Long fileCount,
               Instant occurredAt, Instant finishedAt, Instant receivedAt, List<String> lossyFields,
               boolean truncated, boolean deviceAmbiguous, String deviceVidPid, UUID recordKey) {}
    record Detail(@JsonUnwrapped Row activity, Map<String, String> rawBytesB64, String devicePort,
                  String deviceSerial, List<Row> children) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long workspace, Filter filter) {
        var params = new MapSqlParameterSource("workspace", workspace)
                .addValue("limit", filter.size()).addValue("offset", (long) filter.page() * filter.size());
        var where = new StringBuilder("WHERE a.workspace_id=:workspace ").append(VISIBLE);
        if (filter.from() != null) {
            params.addValue("from", filter.from().atOffset(ZoneOffset.UTC));
            where.append(" AND a.occurred_at>=:from");
        }
        if (filter.to() != null) {
            params.addValue("to", filter.to().atOffset(ZoneOffset.UTC));
            where.append(" AND a.occurred_at<=:to");
        }
        equal(where, params, "endpoint_id", filter.endpointId());
        if ("UNKNOWN".equals(filter.deviceHash())) where.append(" AND a.device_hash IS NULL");
        else equal(where, params, "device_hash", filter.deviceHash());
        equal(where, params, "direction", filter.direction());
        equal(where, params, "state", filter.state());
        boolean searching = filter.q() != null && !filter.q().isBlank();
        if (searching) {
            params.addValue("q", "%" + filter.q().strip().toLowerCase(Locale.ROOT)
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
            where.append(' ').append(SEARCH);
        }
        long count = jdbc.queryForObject("SELECT count(*) " + (searching ? JOINED : ACTIVITY) + where, params, Long.class);
        List<Row> rows = jdbc.query(SELECT + JOINED + where + " ORDER BY a.occurred_at DESC, a.id DESC LIMIT :limit OFFSET :offset",
                params, AdminFileActivityQuery::row);
        return new Page(rows, filter.page(), filter.size(), count, (count + filter.size() - 1) / filter.size());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(long workspace, long id) {
        var params = new MapSqlParameterSource("workspace", workspace).addValue("id", id);
        RowMapper<Detail> mapper = (rs, n) -> new Detail(row(rs, n), rawBytes(rs.getString("raw_b64")),
                rs.getString("device_port"), rs.getString("device_serial"), List.of());
        var result = jdbc.query(SELECT + JOINED + "WHERE a.workspace_id=:workspace AND a.id=:id", params, mapper);
        if (result.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "File activity not found");
        Detail detail = result.getFirst();
        Row activity = detail.activity();
        if (!"COPY_DIRECTORY".equals(activity.operation()) || activity.groupId() == null) return detail;
        params.addValue("endpoint", activity.endpointId()).addValue("group", activity.groupId());
        var children = jdbc.query(SELECT + JOINED + """
                WHERE a.workspace_id=:workspace AND a.endpoint_id=:endpoint AND a.group_id=:group
                  AND a.operation<>'COPY_DIRECTORY' ORDER BY a.occurred_at, a.id
                """, params, AdminFileActivityQuery::row);
        return new Detail(activity, detail.rawBytesB64(), detail.devicePort(), detail.deviceSerial(), children);
    }

    private static Row row(ResultSet rs, int number) throws SQLException {
        var finished = rs.getTimestamp("finished_at");
        return new Row(rs.getLong("id"), rs.getString("record_type"), rs.getString("endpoint_id"),
                rs.getString("endpoint_name"), rs.getString("device_hash"), rs.getString("device_name"),
                rs.getString("operation"), rs.getString("direction"), rs.getString("evidence"), rs.getString("state"),
                rs.getString("cause"), rs.getString("agent_cause"), rs.getString("usb_path"),
                rs.getString("previous_usb_path"), rs.getString("home_path"),
                rs.getString("file_name"), rs.getBigDecimal("size_bytes"), rs.getBigDecimal("source_size_bytes"),
                rs.getString("linux_username"), rs.getString("program"), rs.getString("exe"), rs.getString("group_id"),
                rs.getObject("file_count", Long.class), rs.getTimestamp("occurred_at").toInstant(),
                finished == null ? null : finished.toInstant(), rs.getTimestamp("received_at").toInstant(),
                List.of((String[]) rs.getArray("lossy_fields").getArray()), rs.getBoolean("truncated"),
                rs.getBoolean("device_ambiguous"), rs.getString("device_vid_pid"), rs.getObject("record_key", UUID.class));
    }

    private Map<String, String> rawBytes(String raw) {
        if (raw == null) return Map.of();
        try {
            return json.readValue(raw, new TypeReference<>() {});
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Invalid saved raw bytes");
        }
    }

    private static void equal(StringBuilder sql, MapSqlParameterSource params, String column, String value) {
        if (value == null) return;
        sql.append(" AND a.").append(column).append("=:").append(column);
        params.addValue(column, value);
    }
}
