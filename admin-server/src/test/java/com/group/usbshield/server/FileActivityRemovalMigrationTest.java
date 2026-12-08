package com.group.usbshield.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(TestPostgresSchemaCleanup.class)
class FileActivityRemovalMigrationTest {
    @Test void upgradeRemovesPopulatedFileTablesAndPreservesUsbEvents() {
        var previous = TestPostgresSchemas.flywayFor(getClass()).target("9").load();
        assertThat(previous.migrate().migrationsExecuted).isEqualTo(9);
        var db = new JdbcTemplate(previous.getConfiguration().getDataSource());

        var adminId = db.queryForObject("""
                insert into admin_users (username, password_hash, created_at)
                values ('synthetic-owner', 'synthetic-hash', now()) returning id
                """, Long.class);
        var workspace = db.queryForObject("insert into workspaces (owner_admin_id) values (?) returning id",
                Long.class, adminId);
        db.update("""
                insert into endpoints (endpoint_id, hostname, status, policy_version, applied_policy_version,
                                       workspace_id, installation_id)
                values ('synthetic-endpoint', 'synthetic-host', 'OFFLINE', 1, 0, ?, gen_random_uuid())
                """, workspace);
        db.update("""
                insert into usb_events (workspace_id, endpoint_id, linux_username, event_type, decision,
                                       occurred_at, received_at)
                values (?, 'synthetic-endpoint', 'synthetic-user', 'CONNECTED', 'BLOCKED', now(), now())
                """, workspace);
        db.update("""
                insert into file_activity_events (workspace_id, endpoint_id, event_id, received_at, direction, metadata)
                values (?, 'synthetic-endpoint', gen_random_uuid(), now(), 'HOST_TO_USB', '{}'::jsonb)
                """, workspace);
        db.update("insert into file_activity_usage (workspace_id, entry_count) values (?, 1)", workspace);
        db.update("""
                insert into file_activity_receipts (workspace_id, endpoint_id, sequence, payload_digest)
                values (?, 'synthetic-endpoint', 1, 'synthetic-digest')
                """, workspace);
        db.update("""
                insert into file_monitor_states (workspace_id, endpoint_id, sequence, credential_generation,
                                                 received_at, metadata)
                values (?, 'synthetic-endpoint', 1, 1, now(), '{}'::jsonb)
                """, workspace);

        var upgrade = TestPostgresSchemas.flywayFor(getClass()).load();
        // V13 adds the new helper-backed activity model without resurrecting the V9 tables.
        assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(4);
        assertThat(upgrade.validateWithResult().validationSuccessful).isTrue();
        assertThat(db.queryForList("""
                select table_name from information_schema.tables where table_schema = current_schema()
                """, String.class)).contains("workspaces", "endpoints", "usb_events", "admin_audit",
                        "endpoint_whitelist_entries", "policy_command_receipts")
                .doesNotContain("file_activity_events", "file_activity_usage", "file_activity_receipts", "file_monitor_states");
        assertThat(db.queryForObject("select hostname from endpoints where workspace_id = ?", String.class, workspace))
                .isEqualTo("synthetic-host");
        assertThat(db.queryForObject("select decision from usb_events where workspace_id = ?", String.class, workspace))
                .isEqualTo("BLOCKED");
    }
}
