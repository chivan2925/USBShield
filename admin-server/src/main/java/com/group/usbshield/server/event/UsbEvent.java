package com.group.usbshield.server.event;

import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.Formula;

import java.time.Instant;

@Entity
@Table(name = "usb_events", indexes = {
    @Index(name = "idx_event_endpoint_time", columnList = "endpointId, occurredAt"),
    @Index(name = "idx_event_decision", columnList = "decision"),
    @Index(name = "idx_event_user", columnList = "linuxUsername")
}, uniqueConstraints = {
    @UniqueConstraint(name = "uk_endpoint_event_key", columnNames = {"workspaceId", "endpointId", "eventId"})
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UsbEvent {

    public static final String POLICY_APPLIED = "POLICY_APPLIED";
    public static final String POLICY_ALLOW_APPLIED = "POLICY_ALLOW_APPLIED";
    public static final String POLICY_ALLOW_VERIFIED = "POLICY_ALLOW_VERIFIED";
    public static final String POLICY_REVOKE_APPLIED = "POLICY_REVOKE_APPLIED";
    public static final String REVOKE_ACK_ID_PREFIX = "revoke-ack:";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(insertable = false, updatable = false)
    private Long ingestOrder;

    @Column(nullable = false, updatable = false)
    private long workspaceId;

    @Column(nullable = false, length = 100)
    private String endpointId;

    /** Null only for legacy clients; unique together with the authenticated endpoint. */
    @Column(length = 36)
    private String eventId;

    /** SHA-256 of the complete canonical Agent event payload (excluding the event ID). */
    @Column(length = 64)
    private String payloadDigest;

    private Long usbDeviceId;

    @Column(length = 150)
    private String hostname;

    @Column(nullable = false, length = 100)
    @Builder.Default
    private String linuxUsername = "UNKNOWN";

    @Setter(AccessLevel.NONE)
    @Formula("""
        (SELECT audit.actor_username
           FROM policy_revoke_obligations obligation
           JOIN admin_audit audit ON audit.workspace_id = obligation.workspace_id
               AND audit.endpoint_id = obligation.endpoint_id AND audit.device_hash = obligation.device_hash
               AND audit.policy_version = obligation.revoke_revision AND audit.action = 'POLICY_REVOKE'
               AND audit.outcome = 'SUCCEEDED'
          WHERE obligation.id = revoke_obligation_id AND obligation.workspace_id = workspace_id
               AND obligation.endpoint_id = endpoint_id AND event_type = 'POLICY_REVOKE_APPLIED')
        """)
    private String revokeRequestedBy;

    private Long linuxUid;

    @Column(length = 50)
    private String sessionId;

    @Column(length = 50)
    private String sessionType;

    @Column(length = 50)
    private String seat;

    @Column(nullable = false, length = 50)
    private String eventType;

    @Column(nullable = false, length = 50)
    private String decision;

    @Column(nullable = false)
    private Instant occurredAt;

    @Column(nullable = false, updatable = false)
    @Builder.Default
    private Instant receivedAt = Instant.now();

    @PrePersist
    public void prePersist() {
        if (this.receivedAt == null) {
            this.receivedAt = Instant.now();
        }
        if (this.linuxUsername == null || this.linuxUsername.isBlank()) {
            this.linuxUsername = "UNKNOWN";
        }
    }
}
