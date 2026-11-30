package com.group.usbshield.desktop;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.time.Instant;
import java.util.List;

/** Representations of the Admin API. Policy enforcement stays on Central and Agent. */
final class CentralData {
    private CentralData() {}

    record Session(String username) {}
    record CredentialChange(String currentPassword, String newUsername, String newPassword) {
        @Override public String toString() { return "CredentialChange[redacted]"; }
    }
    record Page<T>(List<T> content, int page, int size, long totalElements) {
        Page {
            content = List.copyOf(content);
            if (page < 0 || size <= 0 || totalElements < 0) {
                throw new IllegalArgumentException("Invalid Central page");
            }
        }
        boolean hasNext() { return (page + 1L) * size < totalElements; }
    }
    record Summary(long totalDevices, long blockedDevices, long allowedDevices, long recentEvents, long blockedToday) {}
    record EndpointCounts(long onlineEndpoints, long offlineEndpoints) {}
    record DateRange(Instant from, Instant before) {
        static final DateRange ALL = new DateRange(null, null);
    }
    record Dashboard(Summary summary, EndpointCounts endpoints, List<Event> recent) {}
    record Endpoint(String endpointId, String hostname, String ipAddress, String operatingSystem,
                    String currentUser, String status, String lastSeen, Long policyVersion, Long appliedPolicyVersion,
                    String usbGuardStatus, String usbGuardCheckedAt, boolean usbGuardStale) {}
    record Enforcement(String hash, long revokeRevision, String status, String receivedAt,
                       String validUntil, Integer matched, Integer verified, String failure) {}
    record EndpointDetail(Endpoint endpoint, List<Enforcement> enforcement) {}
    record Device(Long usbDeviceId, String hash, String name, String endpointId, String endpointName,
                  String vendorId, String productId, String serialNumber, String status, String detectedAt,
                  String decision, Boolean whitelisted) {
        Device(Long usbDeviceId, String hash, String name, String endpointId, String endpointName,
               String vendorId, String productId, String serialNumber, String status, String detectedAt) {
            this(usbDeviceId, hash, name, endpointId, endpointName, vendorId, productId, serialNumber,
                    status, detectedAt, null, null);
        }
    }
    record Rule(Long id, String endpointId, String fingerprintValue, String name,
                String vendorId, String productId, String serial, String createdAt) {}
    record EventDevice(String name, String hash, String vendorId, String productId, String serial) {}
    record Event(Long id, String endpointId, String hostname, String linuxUsername, Long linuxUid,
                 String sessionId, String sessionType, String seat, EventDevice device, String eventType,
                 String decision, String decisionReason, String occurredAt, String receivedAt, Long usbDeviceId,
                 @JsonIgnore DemoPolicyApplication demoPolicy) {}
    record DemoPolicyApplication(Action action, boolean succeeded) {
        enum Action { ALLOW, REVOKE }
    }
    record Audit(String actorUsername, String action, String targetId, String occurredAt,
                 String endpointId, String deviceHash, Long policyVersion, String reason, Long currentAppliedRevision,
                 String enforcementOutcome, String enforcementReceivedAt, Integer enforcementMatched,
                 Integer enforcementVerified, String enforcementFailure, String outcome) {}
    record ActivityPage(List<FileActivity> content, boolean hasMore) {}
    record FileActivity(String endpointId, String receivedAt, String direction, FileEvent event) {}
    record FileEvent(String observedAt, String usbHash, String volumeId, Long uid, Long auditUid, String operation,
                     String result, String evidence, FilePath source, FilePath destination) {}
    record FilePath(String side, String relativePath) {}
    record FileMonitor(String status, long gaps, String lastGapAt, String receivedAt, InventorySample sample) {}
    record InventorySample(String observedAt, List<InventoryVolume> volumes) {}
    record InventoryVolume(String usbHash, String volumeId, boolean partial, List<InventoryItem> items) {}
    record InventoryItem(String relativePath, String kind, Long size, String modifiedAt) {}
    record Slot(String endpointId) {}
    record Ticket(String expiresAt, String enrollmentToken) {
        @Override public String toString() { return "Ticket[expiresAt=" + expiresAt + "]"; }
    }
}
