package com.group.usbshield.server.policy;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.group.usbshield.server.endpoint.Endpoint;
import com.group.usbshield.server.endpoint.EndpointRepository;
import com.group.usbshield.server.event.UsbEvent;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.GONE;
import static org.springframework.http.HttpStatus.NOT_FOUND;

/** Receipt operations from Agent routes run under the authenticated endpoint lock. */
@Service
@RequiredArgsConstructor
public class PolicyEnforcementReports {
    private final JdbcTemplate db;
    private final EndpointRepository endpoints;

    public enum Outcome {
        CONFIRMED, NOT_PRESENT, FAILED;

        @JsonCreator
        public static Outcome read(String value) { return valueOf(value); }
    }

    public enum Failure {
        BACKEND_UNAVAILABLE, INCOMPLETE_VERIFICATION;

        @JsonCreator
        public static Failure read(String value) { return valueOf(value); }
    }

    public record Observation(UUID id, long credentialGeneration) {}

    public record Report(@NotNull UUID obligationId, @NotNull @Min(1) Long observedPolicyVersion,
                         @NotNull UUID observationWindowId, @NotNull @Min(1) Long sequence,
                         @NotNull Outcome outcome, @NotNull @Min(0) Integer matched,
                         @NotNull @Min(0) Integer verified, Failure failure, @Size(max = 100) String linuxUsername) {
        boolean consistent() {
            return verified <= matched && switch (outcome) {
                case CONFIRMED -> matched > 0 && matched.equals(verified) && failure == null;
                case NOT_PRESENT -> matched == 0 && failure == null;
                case FAILED -> failure != null && (matched == 0 || verified < matched);
            };
        }

        // Username is event metadata. Retries compare the persisted enforcement proof.
        Report proof() {
            return new Report(obligationId, observedPolicyVersion, observationWindowId, sequence,
                    outcome, matched, verified, failure, null);
        }
    }

    public record Status(UUID obligationId, String hash, long revokeRevision, String status,
                         Instant receivedAt, Instant validUntil, Integer matched, Integer verified, Failure failure) {}

    private record Window(UUID id, long generation, long revision, OffsetDateTime expiresAt) {}

    Observation openWindow(Endpoint endpoint) {
        var current = window(endpoint);
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        if (matchesEndpoint(current, endpoint) && current.expiresAt().isAfter(now.plusSeconds(60))) {
            return new Observation(current.id(), current.generation());
        }

        var id = UUID.randomUUID();
        db.update("""
                INSERT INTO policy_observation_windows
                    (workspace_id, endpoint_id, credential_generation, policy_version, window_id, expires_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (workspace_id, endpoint_id) DO UPDATE SET
                    credential_generation = EXCLUDED.credential_generation, policy_version = EXCLUDED.policy_version,
                    window_id = EXCLUDED.window_id, expires_at = EXCLUDED.expires_at
                """, endpoint.getWorkspaceId(), endpoint.getEndpointId(), endpoint.getCredentialGeneration(),
                endpoint.getPolicyVersion(), id, now.plusSeconds(120));
        return new Observation(id, endpoint.getCredentialGeneration());
    }

    void receive(Endpoint endpoint, Report report) {
        if (!report.consistent()) throw new ResponseStatusException(BAD_REQUEST, "Inconsistent enforcement result");
        var obligation = db.query("""
                SELECT superseded_revision IS NULL AS active FROM policy_revoke_obligations
                WHERE id = ? AND workspace_id = ? AND endpoint_id = ?
                """, (row, index) -> row.getBoolean("active"), report.obligationId(), endpoint.getWorkspaceId(),
                endpoint.getEndpointId()).stream().findFirst();
        if (obligation.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "Revoke obligation not found");

        var previous = receipt(report.obligationId(), endpoint.getCredentialGeneration());
        if (report.proof().equals(previous)) return;
        if (previous != null && report.sequence() <= previous.sequence()) throw stale();

        if (!obligation.get() || !endpoint.getPolicyVersion().equals(report.observedPolicyVersion())) throw stale();
        var window = window(endpoint);
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        if (!matchesEndpoint(window, endpoint) || !window.id().equals(report.observationWindowId())
                || !window.expiresAt().isAfter(now)) {
            throw new ResponseStatusException(GONE, "Enforcement observation window is no longer current");
        }

        db.update("""
                INSERT INTO policy_enforcement_receipts
                    (obligation_id, credential_generation, sequence, policy_version, window_id, outcome,
                     matched, verified, failure, received_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (obligation_id, credential_generation) DO UPDATE SET
                    sequence = EXCLUDED.sequence, policy_version = EXCLUDED.policy_version,
                    window_id = EXCLUDED.window_id, outcome = EXCLUDED.outcome, matched = EXCLUDED.matched,
                    verified = EXCLUDED.verified, failure = EXCLUDED.failure, received_at = EXCLUDED.received_at,
                    expires_at = EXCLUDED.expires_at
                """, report.obligationId(), endpoint.getCredentialGeneration(), report.sequence(),
                report.observedPolicyVersion(), report.observationWindowId(), report.outcome().name(), report.matched(),
                report.verified(), report.failure() == null ? null : report.failure().name(), now, window.expiresAt());
        if (report.outcome() == Outcome.CONFIRMED) {
            recordConfirmedRevoke(endpoint, report, now);
        }
    }

    private void recordConfirmedRevoke(Endpoint endpoint, Report report, OffsetDateTime now) {
        db.update("""
                INSERT INTO usb_events (workspace_id, endpoint_id, hostname, usb_device_id, linux_username,
                                        event_type, decision, occurred_at, received_at, revoke_obligation_id)
                SELECT obligation.workspace_id, obligation.endpoint_id, ?, entry.usb_device_id,
                       COALESCE(NULLIF(BTRIM(?), ''), 'UNKNOWN'),
                       ?, 'BLOCKED', ?, ?, obligation.id
                FROM policy_revoke_obligations obligation
                JOIN endpoint_whitelist_entries entry ON entry.workspace_id = obligation.workspace_id
                    AND entry.endpoint_id = obligation.endpoint_id AND entry.fingerprint_value = obligation.device_hash
                WHERE obligation.id = ? AND obligation.workspace_id = ? AND obligation.endpoint_id = ?
                ON CONFLICT (revoke_obligation_id) DO NOTHING
                """, endpoint.getHostname(), report.linuxUsername(), UsbEvent.POLICY_REVOKE_APPLIED, now, now,
                report.obligationId(), endpoint.getWorkspaceId(), endpoint.getEndpointId());
    }

    @Transactional
    public List<Status> activeStatus(long workspaceId, String endpointId) {
        var endpoint = endpoints.lockByWorkspaceIdAndEndpointId(workspaceId, endpointId)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Endpoint not found"));
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        return db.query("""
                SELECT o.id, o.device_hash, o.revoke_revision, r.outcome, r.received_at, r.expires_at,
                       r.matched, r.verified, r.failure
                FROM policy_revoke_obligations o
                LEFT JOIN policy_enforcement_receipts r ON r.obligation_id = o.id AND r.credential_generation = ?
                    AND r.policy_version = ? AND r.expires_at > ?
                WHERE o.workspace_id = ? AND o.endpoint_id = ? AND o.superseded_revision IS NULL
                ORDER BY o.device_hash
                """, (row, index) -> {
            UUID id = row.getObject("id", UUID.class);
            String hash = row.getString("device_hash");
            long revision = row.getLong("revoke_revision");
            String outcome = row.getString("outcome");
            if (outcome == null || endpoint.getAgentTokenHash() == null) {
                return new Status(id, hash, revision, "PENDING", null, null, null, null, null);
            }
            return new Status(id, hash, revision, outcome,
                    row.getObject("received_at", OffsetDateTime.class).toInstant(),
                    row.getObject("expires_at", OffsetDateTime.class).toInstant(),
                    row.getInt("matched"), row.getInt("verified"), failure(row.getString("failure")));
        }, endpoint.getCredentialGeneration(), endpoint.getPolicyVersion(), now, workspaceId, endpointId);
    }

    private Window window(Endpoint endpoint) {
        return db.query("""
                SELECT window_id, credential_generation, policy_version, expires_at
                FROM policy_observation_windows WHERE workspace_id = ? AND endpoint_id = ?
                """, (row, index) -> new Window(row.getObject("window_id", UUID.class),
                row.getLong("credential_generation"), row.getLong("policy_version"),
                row.getObject("expires_at", OffsetDateTime.class)), endpoint.getWorkspaceId(), endpoint.getEndpointId())
                .stream().findFirst().orElse(null);
    }

    private Report receipt(UUID obligationId, long generation) {
        return db.query("""
                SELECT policy_version, window_id, sequence, outcome, matched, verified, failure
                FROM policy_enforcement_receipts WHERE obligation_id = ? AND credential_generation = ?
                """, (row, index) -> new Report(obligationId, row.getLong("policy_version"),
                row.getObject("window_id", UUID.class), row.getLong("sequence"), Outcome.valueOf(row.getString("outcome")),
                row.getInt("matched"), row.getInt("verified"), failure(row.getString("failure")), null), obligationId, generation)
                .stream().findFirst().orElse(null);
    }

    private static boolean matchesEndpoint(Window window, Endpoint endpoint) {
        return window != null && window.generation() == endpoint.getCredentialGeneration()
                && window.revision() == endpoint.getPolicyVersion();
    }

    private static Failure failure(String value) {
        return value == null ? null : Failure.valueOf(value);
    }

    private static ResponseStatusException stale() {
        return new ResponseStatusException(CONFLICT, "Stale or conflicting enforcement result");
    }
}
