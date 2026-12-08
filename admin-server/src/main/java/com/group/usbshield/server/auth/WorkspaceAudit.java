package com.group.usbshield.server.auth;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
@Slf4j
public class WorkspaceAudit {
    private static final String REJECTION_RECORDED = WorkspaceAudit.class.getName() + ".rejectionRecorded";
    private final JdbcTemplate jdbc;

    public enum PolicyAction { POLICY_ALLOW, POLICY_REVOKE, FILE_MONITOR_ENABLED, FILE_MONITOR_DISABLED }

    public void record(AdminIdentity identity, String action, String target) {
        record(identity.workspaceId(), identity.adminUserId(), identity.username(), action, target);
    }

    public void record(long workspaceId, long ownerId, String action, String target) {
        record(workspaceId, ownerId, null, action, target);
    }

    private void record(long workspaceId, long ownerId, String actorName, String action, String target) {
        jdbc.update("""
            INSERT INTO admin_audit (workspace_id, actor_admin_id, actor_username, action, target_id, occurred_at)
            VALUES (?, ?, COALESCE(?, (SELECT username FROM admin_users WHERE id = ?)), ?, ?, CURRENT_TIMESTAMP)
            """, workspaceId, ownerId, actorName, ownerId, action, target);
    }

    public void recordPolicy(AdminIdentity identity, PolicyAction action, String endpointId, long entryId,
                             String hash, long revision, String reason) {
        recordPolicy(identity, action, endpointId, Long.toString(entryId), hash, revision, reason);
    }

    public void recordPolicy(AdminIdentity identity, PolicyAction action, String endpointId, String targetId,
                             String hash, long revision, String reason) {
        jdbc.update("""
            INSERT INTO admin_audit (workspace_id, actor_admin_id, actor_username, action, target_id,
                                    endpoint_id, device_hash, policy_version, reason, occurred_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, statement_timestamp())
            """, identity.workspaceId(), identity.adminUserId(), identity.username(), action.name(),
                targetId, endpointId, hash, revision, reason);
    }

    /** Call from a controller after the mutation's transaction has rolled back on a known rejection. */
    public <T> T trackRejection(AdminIdentity admin, String action, Supplier<T> command) {
        try {
            return command.get();
        } catch (ResponseStatusException rejection) {
            int status = rejection.getStatusCode().value();
            if (status >= 400 && status < 500 && status != 401 && status != 403) recordRejection(admin, action);
            throw rejection;
        } catch (DataIntegrityViolationException conflict) {
            recordRejection(admin, action);
            throw conflict;
        }
    }

    public void trackRejection(AdminIdentity admin, String action, Runnable command) {
        trackRejection(admin, action, () -> { command.run(); return null; });
    }

    public void recordRejection(AdminIdentity admin, String action) {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request != null && request.getAttribute(REJECTION_RECORDED, RequestAttributes.SCOPE_REQUEST) != null) {
            return;
        }
        // Capture the authenticated actor and operation, never unchecked target IDs or submitted secrets.
        try {
            jdbc.update("""
                INSERT INTO admin_audit (workspace_id, actor_admin_id, actor_username, action, target_id, occurred_at, outcome)
                VALUES (?, ?, ?, ?, '—', statement_timestamp(), 'FAILED')
                """, admin.workspaceId(), admin.adminUserId(), admin.username(), action);
            if (request != null) request.setAttribute(REJECTION_RECORDED, true, RequestAttributes.SCOPE_REQUEST);
        } catch (DataAccessException failure) {
            log.warn("Could not persist rejected admin action of type {}", action);
        }
    }
}
