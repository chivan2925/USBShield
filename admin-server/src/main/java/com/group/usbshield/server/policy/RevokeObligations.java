package com.group.usbshield.server.policy;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

/** Stores Revoke intent. The caller holds the workspace endpoint's policy lock. */
@Repository
@RequiredArgsConstructor
public class RevokeObligations {
    private final JdbcTemplate jdbc;

    public record Obligation(UUID id, String hash, long revokeRevision) {}

    void record(long workspaceId, String endpointId, String hash, long revision) {
        jdbc.update("""
                INSERT INTO policy_revoke_obligations (id, workspace_id, endpoint_id, device_hash, revoke_revision)
                VALUES (?, ?, ?, ?, ?)
                """, UUID.randomUUID(), workspaceId, endpointId, hash, revision);
    }

    void supersede(long workspaceId, String endpointId, String hash, long revision) {
        jdbc.update("""
                UPDATE policy_revoke_obligations SET superseded_revision = ?
                WHERE workspace_id = ? AND endpoint_id = ? AND device_hash = ? AND superseded_revision IS NULL
                """, revision, workspaceId, endpointId, hash);
    }

    List<Obligation> active(long workspaceId, String endpointId) {
        return jdbc.query("""
                SELECT id, device_hash, revoke_revision FROM policy_revoke_obligations
                WHERE workspace_id = ? AND endpoint_id = ? AND superseded_revision IS NULL
                ORDER BY device_hash
                """, (row, number) -> new Obligation(row.getObject("id", UUID.class),
                row.getString("device_hash"), row.getLong("revoke_revision")), workspaceId, endpointId);
    }
}
