package com.group.usbshield.server.event;

import com.group.usbshield.server.auth.AdminIdentity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.group.usbshield.server.device.*;
import com.group.usbshield.server.endpoint.*;
import com.group.usbshield.server.agentapi.dto.AgentUsbDeviceDto;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Root;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.Instant;
import java.util.*;
import static org.springframework.http.HttpStatus.*;
import static com.group.usbshield.server.event.UsbEvent.POLICY_APPLIED;
import static com.group.usbshield.server.event.UsbEvent.POLICY_ALLOW_APPLIED;
import static com.group.usbshield.server.event.UsbEvent.POLICY_ALLOW_VERIFIED;
import static com.group.usbshield.server.event.UsbEvent.POLICY_REVOKE_APPLIED;
@RestController @RequestMapping("/api/admin/events") @RequiredArgsConstructor
public class AdminEventController {
    private final UsbEventRepository events;
    private final UsbDeviceRepository devices;
    private final EndpointRepository endpoints;
    public record EventResponse(Long id,String endpointId,String hostname,String linuxUsername,Long linuxUid,String sessionId,String sessionType,String seat,Long usbDeviceId,AgentUsbDeviceDto device,String eventType,String decision,String decisionReason,Instant occurredAt,Instant receivedAt,String revokeRequestedBy,boolean revokeRuleAcknowledged){}
    public record EventPage(List<EventResponse> content,int page,int size,long totalElements,int totalPages){}
    private static AgentUsbDeviceDto deviceDto(UsbDevice d) {
        return AgentUsbDeviceDto.builder().vendorId(d.getVendorId()).productId(d.getProductId())
            .serial(d.getSerialNumber()).name(d.getDeviceName()).hash(d.getDeviceHash())
            .interfaceClass(d.getInterfaces()).build();
    }

    private EventResponse view(UsbEvent e, Map<Long, UsbDevice> byDevice,
                               Map<String, String> fallbackHostnames) {
        UsbDevice d = e.getUsbDeviceId() == null ? null : byDevice.get(e.getUsbDeviceId());
        String hostname = e.getHostname() == null ? fallbackHostnames.get(e.getEndpointId()) : e.getHostname();
        boolean revokeAck = POLICY_REVOKE_APPLIED.equals(e.getEventType())
                && e.getEventId() != null && e.getEventId().startsWith(UsbEvent.REVOKE_ACK_ID_PREFIX);
        return new EventResponse(e.getId(), e.getEndpointId(), hostname, e.getLinuxUsername(),
            e.getLinuxUid(), e.getSessionId(), e.getSessionType(), e.getSeat(),
            e.getUsbDeviceId(), d == null ? null : deviceDto(d), e.getEventType(),
            e.getDecision(), !revokeAck && "BLOCKED".equals(e.getDecision()) ? "USB_POLICY_BLOCKED" : null,
            e.getOccurredAt(), e.getReceivedAt(), e.getRevokeRequestedBy(), revokeAck);
    }

    // Batch metadata on one page: O(1) extra queries, not one lookup per event.
    private List<EventResponse> views(long workspaceId, List<UsbEvent> batch) {
        if (batch.isEmpty()) return List.of();
        Set<Long> deviceIds = new HashSet<>();
        Set<String> fallbackIds = new HashSet<>();
        for (UsbEvent e : batch) {
            if (e.getUsbDeviceId() != null) deviceIds.add(e.getUsbDeviceId());
            if (e.getHostname() == null) fallbackIds.add(e.getEndpointId());
        }
        Map<Long, UsbDevice> byDevice = new HashMap<>();
        if (!deviceIds.isEmpty()) devices.findByWorkspaceIdAndIdIn(workspaceId, deviceIds).forEach(d -> byDevice.put(d.getId(), d));
        Map<String, String> byHostname = new HashMap<>();
        if (!fallbackIds.isEmpty()) endpoints.findByWorkspaceIdAndEndpointIdIn(workspaceId, fallbackIds)
            .forEach(e -> byHostname.put(e.getEndpointId(), e.getHostname()));
        return batch.stream().map(e -> view(e, byDevice, byHostname)).toList();
    }

    @Transactional(readOnly = true)
    @GetMapping public EventPage list(@AuthenticationPrincipal AdminIdentity admin, @RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,
        @RequestParam(required=false) String endpointId,@RequestParam(required=false) String linuxUsername,
        @RequestParam(required=false) String decision,@RequestParam(required=false) String eventType,
        @RequestParam(required=false) Long deviceId,@RequestParam(required=false) Instant from,@RequestParam(required=false) Instant to,
        @RequestParam(required=false) String endpoint,@RequestParam(required=false) String device,
        @RequestParam(required=false) String username, @RequestParam(required=false) String q,
        @RequestParam(required=false) String outcome){
        if (page < 0 || page > 100_000 || size < 1 || size > 100 ||
                (from != null && to != null && from.isAfter(to)) ||
                (decision != null && !Set.of("ALLOWED", "BLOCKED", "DETECTED").contains(decision)) ||
                (outcome != null && !Set.of("ALLOWED", "BLOCKED", "DETECTED", "SUCCEEDED").contains(outcome)) ||
                (eventType != null && !Set.of("CONNECTED", "DISCONNECTED", POLICY_APPLIED,
                        POLICY_ALLOW_APPLIED, POLICY_ALLOW_VERIFIED, POLICY_REVOKE_APPLIED).contains(eventType)) ||
                exceedsFilterLimit(endpointId, 100) || exceedsFilterLimit(linuxUsername, 100) ||
                exceedsFilterLimit(endpoint, 200) || exceedsFilterLimit(device, 200) ||
                exceedsFilterLimit(username, 200) || exceedsFilterLimit(q, 200)) {
            throw new ResponseStatusException(BAD_REQUEST, "Invalid query range, enum or filter length");
        }
        var result=events.findAll(UsbEventRepository.visibleToAdmins(admin.workspaceId()).and((root,query,cb)->{
            List<Predicate> p=new ArrayList<>();
            if(endpointId!=null)p.add(cb.equal(root.get("endpointId"),endpointId));
            if(linuxUsername!=null)p.add(cb.equal(root.get("linuxUsername"),linuxUsername));
            if(username!=null && !username.isBlank()) {
                p.add(cb.like(cb.lower(root.get("linuxUsername")), containsPattern(username), '\\'));
            }
            if(decision!=null)p.add(cb.equal(root.get("decision"),decision));
            if (outcome != null) {
                p.add("SUCCEEDED".equals(outcome) ? root.get("eventType").in(POLICY_ALLOW_APPLIED, POLICY_REVOKE_APPLIED)
                        : cb.and(cb.equal(root.get("eventType"), "CONNECTED"), cb.equal(root.get("decision"), outcome)));
            }
            if(eventType!=null)p.add(cb.equal(root.get("eventType"),eventType));
            if(deviceId!=null)p.add(cb.equal(root.get("usbDeviceId"),deviceId));
            if(endpoint!=null && !endpoint.isBlank()) {
                p.add(workstationMatch(root, query, cb, admin.workspaceId(), containsPattern(endpoint)));
            }
            if(device!=null && !device.isBlank()) {
                p.add(deviceMatch(root, query, cb, admin.workspaceId(), device, containsPattern(device)));
            }
            if (q != null && !q.isBlank()) {
                String pattern = containsPattern(q);
                var applied = cb.equal(root.get("eventType"), POLICY_ALLOW_APPLIED);
                var kindLabel = cb.<String>selectCase()
                        .when(cb.equal(root.get("eventType"), "CONNECTED"), "đã cắm")
                        .when(cb.equal(root.get("eventType"), "DISCONNECTED"), "đã rút")
                        .when(cb.equal(root.get("eventType"), POLICY_REVOKE_APPLIED), "áp dụng revoke")
                        .when(applied, "áp dụng allow")
                        .otherwise("");
                p.add(cb.or(workstationMatch(root, query, cb, admin.workspaceId(), pattern),
                        deviceMatch(root, query, cb, admin.workspaceId(), q, pattern),
                        userMatch(root, cb, pattern),
                        cb.like(cb.lower(root.get("eventType")), pattern, '\\'), cb.like(kindLabel, pattern, '\\'),
                        cb.and(applied, cb.like(cb.literal("áp dụng policy"), pattern, '\\'))));
            }
            if(from!=null)p.add(cb.greaterThanOrEqualTo(root.get("occurredAt"),from));
            if(to!=null)p.add(cb.lessThanOrEqualTo(root.get("occurredAt"),to));
            return cb.and(p.toArray(Predicate[]::new));
        }),PageRequest.of(page,size,Sort.by(Sort.Direction.DESC,"occurredAt","ingestOrder")));
        return new EventPage(views(admin.workspaceId(), result.getContent()),page,size,result.getTotalElements(),result.getTotalPages());
    }

    private static Predicate userMatch(Root<UsbEvent> root, CriteriaBuilder cb, String pattern) {
        var linuxUser = root.<String>get("linuxUsername");
        var displayedUser = cb.<String>selectCase()
                .when(cb.equal(linuxUser, "UNKNOWN"), "Chưa xác định")
                .otherwise(linuxUser);
        return cb.like(cb.lower(displayedUser), pattern, '\\');
    }

    private static Predicate workstationMatch(Root<UsbEvent> root, CriteriaQuery<?> query, CriteriaBuilder cb,
                                              long workspaceId, String pattern) {
        var registeredName = query.subquery(Integer.class);
        var registered = registeredName.from(Endpoint.class);
        registeredName.select(cb.literal(1)).where(
                cb.equal(registered.get("workspaceId"), workspaceId),
                cb.equal(registered.get("endpointId"), root.get("endpointId")),
                cb.like(cb.lower(registered.get("hostname")), pattern, '\\'));
        return cb.or(cb.like(cb.lower(root.get("endpointId")), pattern, '\\'),
                cb.like(cb.lower(root.get("hostname")), pattern, '\\'),
                cb.and(cb.isNull(root.get("hostname")), cb.exists(registeredName)));
    }

    private static Predicate deviceMatch(Root<UsbEvent> root, CriteriaQuery<?> query, CriteriaBuilder cb,
                                         long workspaceId, String search, String pattern) {
        var matchingDevice = query.subquery(Integer.class);
        var usb = matchingDevice.from(UsbDevice.class);
        matchingDevice.select(cb.literal(1)).where(cb.equal(usb.get("workspaceId"), workspaceId),
                cb.equal(usb.get("id"), root.get("usbDeviceId")),
                cb.like(cb.lower(usb.get("deviceName")), pattern, '\\'));
        Long id = numericDeviceId(search);
        return id == null ? cb.exists(matchingDevice)
                : cb.or(cb.exists(matchingDevice), cb.equal(root.get("usbDeviceId"), id));
    }
    private static boolean exceedsFilterLimit(String value, int limit) {
        return value != null && value.length() > limit;
    }
    private static String containsPattern(String value) {
        return "%" + value.strip().toLowerCase(Locale.ROOT)
            .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }
    private static Long numericDeviceId(String value) {
        try {
            long id = Long.parseLong(value.strip());
            return id > 0 ? id : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
    @Transactional(readOnly = true)
    @GetMapping("/{id}") public EventResponse detail(@AuthenticationPrincipal AdminIdentity admin, @PathVariable Long id){
        var visible = UsbEventRepository.visibleToAdmins(admin.workspaceId());
        return views(admin.workspaceId(), List.of(events.findOne(visible.and((root, query, cb) ->
                cb.equal(root.get("id"), id))).orElseThrow(() ->
            new ResponseStatusException(NOT_FOUND, "Event not found")))).get(0);
    }
}
