package com.group.usbshield.server.policy;

import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.config.AdminDateRange;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;

/** One bounded query for workspace whitelist; avoids one HTTP/database lookup per Endpoint. */
@RestController
@RequestMapping("/api/admin/whitelist")
@RequiredArgsConstructor
public class AdminWhitelistPageController {
    private final NamedParameterJdbcTemplate jdbc;
    public record WhitelistPage(List<WhitelistRow> content,
                                int page, int size, long totalElements, int totalPages) {}
    public record WhitelistRow(Long id, String endpointId, String endpointName, Long usbDeviceId,
                               String fingerprintType, String fingerprintValue, boolean enabled,
                               String name, String vendorId, String productId, String serial, Instant createdAt) {}

    private static WhitelistRow row(ResultSet rs, int index) throws SQLException {
        var stamp = rs.getTimestamp("created_at");
        return new WhitelistRow(rs.getLong("id"), rs.getString("endpoint_id"), rs.getString("endpoint_name"),
                rs.getObject("usb_device_id", Long.class), rs.getString("fingerprint_type"),
                rs.getString("fingerprint_value"), true, rs.getString("device_name"),
                rs.getString("vendor_id"), rs.getString("product_id"),
                rs.getString("serial_number"), stamp == null ? null : stamp.toInstant());
    }

    @GetMapping("/page")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WhitelistPage page(@AuthenticationPrincipal AdminIdentity admin, @RequestParam(defaultValue = "0") int page,
                              @RequestParam(defaultValue = "20") int size,
                              @RequestParam(required = false) String endpointId,
                              @RequestParam(required = false) String q,
                              @RequestParam(required = false) String hash,
                              @RequestParam(required = false) Instant from,
                              @RequestParam(required = false) Instant before) {
        AdminDateRange.validate(from, before);
        if (page < 0 || page > 100_000 || size < 1 || size > 100)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid whitelist pagination");
        if (q != null && q.length() > 200)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Whitelist search too long");
        if (endpointId != null && (endpointId.isBlank() || endpointId.length() > 100))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid endpoint ID");
        if (hash != null && (endpointId == null || hash.isBlank() || hash.length() > 255))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Exact whitelist lookup requires an endpoint and valid HASH");

        var where = new StringBuilder(" WHERE w.workspace_id = :workspaceId AND w.enabled = TRUE");
        var values = new MapSqlParameterSource().addValue("workspaceId", admin.workspaceId())
                .addValue("size", size).addValue("offset", page * size);
        if (endpointId != null) {
            where.append(" AND w.endpoint_id = :endpointId");
            values.addValue("endpointId", endpointId);
        }
        if (hash != null) {
            where.append(" AND w.fingerprint_type = 'HASH' AND w.fingerprint_value = :hash");
            values.addValue("hash", hash);
        }
        if (from != null) {
            where.append(" AND w.created_at >= :from");
            values.addValue("from", from.atOffset(ZoneOffset.UTC));
        }
        if (before != null) {
            where.append(" AND w.created_at < :before");
            values.addValue("before", before.atOffset(ZoneOffset.UTC));
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND LOWER(CONCAT(COALESCE(d.device_name, ''), ' ', w.endpoint_id, ' ', ep.hostname, ' ', ")
                    .append("w.fingerprint_value, ' ', COALESCE(d.vendor_id, ''), ' ', ")
                    .append("COALESCE(d.product_id, ''), ' ', d.vendor_id, ':', d.product_id, ' ', d.serial_number)) ")
                    .append("LIKE :pattern ESCAPE '!'");
            values.addValue("pattern", "%" + q.strip().toLowerCase(Locale.ROOT)
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        String tables = """
                 FROM endpoint_whitelist_entries w
                 LEFT JOIN usb_devices d ON d.workspace_id = w.workspace_id AND d.id = w.usb_device_id
                 JOIN endpoints ep ON ep.workspace_id = w.workspace_id AND ep.endpoint_id = w.endpoint_id
                """;
        long total = jdbc.queryForObject("SELECT COUNT(*)" + tables + where, values, Long.class);
        String select = "SELECT w.id, w.endpoint_id, ep.hostname AS endpoint_name, w.usb_device_id, w.fingerprint_type, "
                + "w.fingerprint_value, w.created_at, d.device_name, d.vendor_id, "
                + "d.product_id, d.serial_number" + tables + where
                + " ORDER BY w.created_at DESC, w.id DESC LIMIT :size OFFSET :offset";
        var content = jdbc.query(select, values, AdminWhitelistPageController::row);
        return new WhitelistPage(content, page, size, total, (int) ((total + size - 1) / size));
    }
}
