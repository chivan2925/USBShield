package com.group.usbshield.server.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/admin/audit")
@RequiredArgsConstructor
public class AdminAuditController {
    private final JdbcTemplate jdbc;

    public record AuditRow(long id, String actorUsername, String action, String targetId, Instant occurredAt,
                           String endpointId, String deviceHash, Long policyVersion, String reason,
                           Long currentAppliedRevision, String enforcementOutcome, Instant enforcementReceivedAt,
                           Integer enforcementMatched, Integer enforcementVerified, String enforcementFailure, String outcome) {}
    public record AuditPage(List<AuditRow> content, int page, int size, long totalElements) {}

    @GetMapping
    @org.springframework.transaction.annotation.Transactional(readOnly = true,
            isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public AuditPage list(@AuthenticationPrincipal AdminIdentity admin,
                          @RequestParam(defaultValue = "0") int page,
                          @RequestParam(defaultValue = "20") int size) {
        if (page < 0 || page > 100_000 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid audit pagination");
        }
        long total = jdbc.queryForObject("SELECT count(*) FROM admin_audit WHERE workspace_id = ?", Long.class, admin.workspaceId());
        var rows = jdbc.query("""
                SELECT audit.id, COALESCE(audit.actor_username, actor.username) AS username,
                       audit.action, audit.target_id, audit.occurred_at,
                       audit.endpoint_id, audit.device_hash, audit.policy_version, audit.reason,
                       ep.applied_policy_version, receipt.outcome, receipt.received_at,
                       receipt.matched, receipt.verified, receipt.failure, audit.outcome AS admin_outcome
                FROM admin_audit audit JOIN admin_users actor ON actor.id = audit.actor_admin_id
                LEFT JOIN endpoints ep ON ep.workspace_id = audit.workspace_id AND ep.endpoint_id = audit.endpoint_id
                LEFT JOIN policy_revoke_obligations obligation ON audit.action = 'POLICY_REVOKE'
                    AND obligation.workspace_id = audit.workspace_id AND obligation.endpoint_id = audit.endpoint_id
                    AND obligation.device_hash = audit.device_hash AND obligation.revoke_revision = audit.policy_version
                LEFT JOIN LATERAL (
                    SELECT r.outcome, r.received_at, r.matched, r.verified, r.failure
                    FROM policy_enforcement_receipts r WHERE r.obligation_id = obligation.id
                    ORDER BY r.credential_generation DESC LIMIT 1
                ) receipt ON TRUE
                WHERE audit.workspace_id = ?
                ORDER BY audit.occurred_at DESC, audit.id DESC LIMIT ? OFFSET ?
                """, (rs, rowNum) -> new AuditRow(rs.getLong("id"), rs.getString("username"),
                rs.getString("action"), rs.getString("target_id"), rs.getTimestamp("occurred_at").toInstant(),
                rs.getString("endpoint_id"), rs.getString("device_hash"), rs.getObject("policy_version", Long.class),
                rs.getString("reason"), rs.getObject("applied_policy_version", Long.class), rs.getString("outcome"),
                rs.getTimestamp("received_at") == null ? null : rs.getTimestamp("received_at").toInstant(),
                rs.getObject("matched", Integer.class), rs.getObject("verified", Integer.class), rs.getString("failure"),
                rs.getString("admin_outcome")),
                admin.workspaceId(), size, page * size);
        return new AuditPage(rows, page, size, total);
    }
}
