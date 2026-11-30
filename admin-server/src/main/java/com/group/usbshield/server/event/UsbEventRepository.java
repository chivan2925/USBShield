package com.group.usbshield.server.event;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface UsbEventRepository extends JpaRepository<UsbEvent, Long>, org.springframework.data.jpa.repository.JpaSpecificationExecutor<UsbEvent> {
    static Specification<UsbEvent> visibleToAdmins(long workspaceId) {
        return (root, query, cb) -> cb.and(cb.equal(root.get("workspaceId"), workspaceId),
                cb.notEqual(root.get("eventType"), UsbEvent.POLICY_APPLIED));
    }

    Optional<UsbEvent> findByWorkspaceIdAndEndpointIdAndEventId(long workspaceId, String endpointId, String eventId);
    boolean existsByWorkspaceIdAndEndpointIdAndUsbDeviceId(long workspaceId, String endpointId, Long usbDeviceId);
    List<UsbEvent> findByWorkspaceIdAndEndpointIdOrderByOccurredAtDesc(long workspaceId, String endpointId);
}
