package com.group.usbshield.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(TestPostgresSchemaCleanup.class)
class PolicyAuditMigrationTest {
    @Test void v6PreservesPolicyHistoryAndRejectsContradictoryEvidenceAndReferences() {
        var legacy = TestPostgresSchemas.flywayFor(getClass()).target("5").load();
        assertThat(legacy.migrate().migrationsExecuted).isEqualTo(5);
        var db = new JdbcTemplate(legacy.getConfiguration().getDataSource());
        db.update("insert into admin_users (id, username, password_hash, created_at) values (10,'v5-fixture','synthetic',now())");
        db.update("insert into workspaces (id, owner_admin_id) values (20,10)");
        db.update("""
                insert into endpoints (workspace_id, endpoint_id, installation_id, hostname, status, policy_version,
                                       applied_policy_version, credential_generation)
                values (20, 'ep-v5', ?, 'v5-host', 'OFFLINE', 3, 2, 1)
                """, UUID.randomUUID());
        var device = db.queryForObject("""
                insert into usb_devices (workspace_id, vendor_id, product_id, device_hash, created_at)
                values (20, '0951', '1666', 'V5FixtureHash', now()) returning id
                """, Long.class);
        db.update("""
                insert into endpoint_whitelist_entries (workspace_id, endpoint_id, usb_device_id, fingerprint_type,
                                                        fingerprint_value, enabled, created_at)
                values (20, 'ep-v5', ?, 'HASH', 'V5FixtureHash', false, now())
                """, device);
        var obligation = UUID.randomUUID();
        db.update("""
                insert into policy_revoke_obligations (id, workspace_id, endpoint_id, device_hash, revoke_revision)
                values (?, 20, 'ep-v5', 'V5FixtureHash', 3)
                """, obligation);
        db.update("""
                insert into policy_enforcement_receipts (obligation_id, credential_generation, sequence, policy_version,
                    window_id, outcome, matched, verified, received_at, expires_at)
                values (?, 1, 1, 3, ?, 'CONFIRMED', 2, 2, now(), now() + interval '1 minute')
                """, obligation, UUID.randomUUID());
        db.update("""
                insert into admin_audit (workspace_id, actor_admin_id, action, target_id, occurred_at)
                values (20, 10, 'ENDPOINT_SLOT_CREATED', 'ep-v5', now())
                """);

        assertThat(TestPostgresSchemas.flywayFor(getClass()).target("6").load().migrate().migrationsExecuted).isEqualTo(1);
        assertThat(db.queryForObject("select enabled from endpoint_whitelist_entries", Boolean.class)).isFalse();
        assertThat(db.queryForObject("select outcome from policy_enforcement_receipts", String.class)).isEqualTo("CONFIRMED");
        assertThat(db.queryForObject("select actor_username from admin_audit", String.class)).isNull();
        assertThat(db.queryForObject("select reason from admin_audit", String.class)).isNull();
        assertThatThrownBy(() -> db.update("update endpoints set applied_policy_version=4"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update("update policy_enforcement_receipts set verified=1"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update("update policy_revoke_obligations set device_hash='UnknownHash'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> db.update("""
                insert into admin_audit (workspace_id, actor_admin_id, actor_username, action, target_id, occurred_at,
                                         endpoint_id, device_hash, policy_version, reason)
                values (20, 10, 'v5-fixture', 'POLICY_REVOKE', 'test', now(), 'ep-v5', 'V5FixtureHash', 3, ?)
                """, " \u00A0\u202F ")).isInstanceOf(DataIntegrityViolationException.class);
    }
}
