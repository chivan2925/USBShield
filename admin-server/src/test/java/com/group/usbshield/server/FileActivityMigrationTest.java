package com.group.usbshield.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(TestPostgresSchemaCleanup.class)
class FileActivityMigrationTest {
    @Test void upgradePreservesPolicyAuditAndRequiresAnEndpointForSuccessfulFileMonitorAudit() {
        var previous = TestPostgresSchemas.flywayFor(getClass()).target("12").load();
        previous.migrate();
        var db = new JdbcTemplate(previous.getConfiguration().getDataSource());
        db.update("insert into admin_users (id, username, password_hash, created_at) values (10, 'fixture', 'synthetic', now())");
        db.update("insert into workspaces (id, owner_admin_id) values (20, 10)");
        db.update("""
                insert into endpoints (workspace_id, endpoint_id, installation_id, hostname, status,
                                       policy_version, applied_policy_version, credential_generation)
                values (20, 'ep', gen_random_uuid(), 'host', 'OFFLINE', 3, 0, 1)
                """);
        var device = db.queryForObject("""
                insert into usb_devices (workspace_id, vendor_id, product_id, device_hash, created_at)
                values (20, '0951', '1666', 'FixtureHash', now()) returning id
                """, Long.class);
        db.update("""
                insert into endpoint_whitelist_entries (workspace_id, endpoint_id, usb_device_id, fingerprint_type,
                                                        fingerprint_value, enabled, created_at)
                values (20, 'ep', ?, 'HASH', 'FixtureHash', true, now())
                """, device);
        audit(db, "POLICY_ALLOW", "SUCCEEDED", "ep", "FixtureHash", 2, "reason");

        assertThat(TestPostgresSchemas.flywayFor(getClass()).target("13").load().migrate().migrationsExecuted).isEqualTo(1);
        assertThat(db.queryForObject("select file_monitor_enabled from endpoints where endpoint_id = 'ep'", Boolean.class)).isTrue();
        assertThat(db.queryForObject("select count(*) from usb_file_activity", Long.class)).isZero();
        assertThat(db.queryForObject("select count(*) from usb_file_activity_receipts", Long.class)).isZero();
        audit(db, "FILE_MONITOR_DISABLED", "SUCCEEDED", "ep", null, 3, "privacy");
        audit(db, "FILE_MONITOR_ENABLED", "FAILED", null, null, null, null);
        assertThatThrownBy(() -> audit(db, "FILE_MONITOR_ENABLED", "SUCCEEDED", null, null, null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> audit(db, "FILE_MONITOR_ENABLED", "SUCCEEDED", "ep", null, 4, " \u00a0 "))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(db.queryForList("select action from admin_audit", String.class))
                .containsExactlyInAnyOrder("POLICY_ALLOW", "FILE_MONITOR_DISABLED", "FILE_MONITOR_ENABLED");

        db.update("""
                insert into usb_file_activity (workspace_id, endpoint_id, record_key, record_type, operation,
                                               direction, evidence, state, cause, usb_path, occurred_at, received_at,
                                               device_ambiguous)
                values (20, 'ep', gen_random_uuid(), 'OP', 'RENAME', 'ON_USB', 'OBSERVED', 'DONE', '',
                        'abc-moi.txt', now(), now(), false)
                """);
        assertThat(TestPostgresSchemas.flywayFor(getClass()).load().migrate().migrationsExecuted).isEqualTo(1);
        assertThat(db.queryForObject("select previous_usb_path from usb_file_activity", String.class)).isNull();
        assertThat(db.queryForObject("select usb_path from usb_file_activity", String.class)).isEqualTo("abc-moi.txt");
    }

    private static void audit(JdbcTemplate db, String action, String outcome, String endpoint,
                              String hash, Integer version, String reason) {
        db.update("""
                insert into admin_audit (workspace_id, actor_admin_id, actor_username, action, outcome,
                                         target_id, occurred_at, endpoint_id, device_hash, policy_version, reason)
                values (20, 10, 'fixture', ?, ?, 'ep', now(), ?, ?, ?, ?)
                """, action, outcome, endpoint, hash, version, reason);
    }
}
