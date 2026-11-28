package com.group.usbshield.server.auth;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class WorkspaceAudit {
    private final JdbcTemplate jdbc;

    public enum PolicyAction { POLICY_ALLOW, POLICY_REVOKE }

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
        jdbc.update("""
            INSERT INTO admin_audit (workspace_id, actor_admin_id, actor_username, action, target_id,
                                    endpoint_id, device_hash, policy_version, reason, occurred_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, statement_timestamp())
            """, identity.workspaceId(), identity.adminUserId(), identity.username(), action.name(),
                Long.toString(entryId), endpointId, hash, revision, reason);
    }
}
