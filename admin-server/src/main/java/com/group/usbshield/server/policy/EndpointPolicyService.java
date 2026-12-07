package com.group.usbshield.server.policy;
import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.auth.WorkspaceAudit;
import com.group.usbshield.server.endpoint.*;
import com.group.usbshield.server.device.*;
import com.group.usbshield.server.event.UsbEventRepository;
import com.group.usbshield.server.policy.dto.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import java.time.Instant;
import java.util.regex.Pattern;
import static org.springframework.http.HttpStatus.*;
@Service @RequiredArgsConstructor
public class EndpointPolicyService {
    private static final Pattern REASON_EDGE_SPACES = Pattern.compile("(?U)^\\s+|\\s+$");
    private final EndpointRepository endpoints;
    private final EndpointWhitelistEntryRepository entries;
    private final UsbDeviceRepository devices;
    private final UsbEventRepository events;
    private final RevokeObligations revocations;
    private final WorkspaceAudit audit;
    private final PolicyCommandReceipts receipts;
    private final PolicyApplicationEvents applications;
    public record AllowRequest(Long usbDeviceId, String reason, Long expectedRevision, UUID operationId) {}
    public record RevokeRequest(String reason, Long expectedRevision, UUID operationId) {}
    public record FileMonitorRequest(Boolean enabled, String reason, Long expectedRevision, UUID operationId) {}
    public record FileMonitorResponse(boolean fileMonitorEnabled, long policyVersion) {}
    public record EntryResponse(Long id,String endpointId,Long usbDeviceId,String fingerprintType,String fingerprintValue,Boolean enabled,String name,String vendorId,String productId,String serial,Instant createdAt){}
    private EntryResponse view(EndpointWhitelistEntry e, UsbDevice device){
        return new EntryResponse(e.getId(),e.getEndpointId(),e.getUsbDeviceId(),e.getFingerprintType(),e.getFingerprintValue(),e.getEnabled(),
                device == null ? null : device.getDeviceName(),device == null ? null : device.getVendorId(),
                device == null ? null : device.getProductId(),device == null ? null : device.getSerialNumber(),e.getCreatedAt());
    }
    private EntryResponse view(EndpointWhitelistEntry e){
        return view(e, e.getUsbDeviceId() == null ? null : devices.findByWorkspaceIdAndId(e.getWorkspaceId(), e.getUsbDeviceId()).orElse(null));
    }
    private Map<Long, UsbDevice> loadDevices(long workspaceId, List<EndpointWhitelistEntry> whitelist){
        var ids = whitelist.stream().map(EndpointWhitelistEntry::getUsbDeviceId)
                .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        Map<Long, UsbDevice> result = new HashMap<>();
        devices.findByWorkspaceIdAndIdIn(workspaceId, ids).forEach(d -> result.put(d.getId(), d));
        return result;
    }
    private Endpoint endpoint(long workspaceId, String id){return endpoints.findByWorkspaceIdAndEndpointId(workspaceId, id).orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Endpoint not found"));}
    private Endpoint lock(long workspaceId, String id){return endpoints.lockByWorkspaceIdAndEndpointId(workspaceId, id).orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Endpoint not found"));}
    @Transactional(readOnly=true) public List<EntryResponse> list(long workspaceId, String id){
        endpoint(workspaceId, id);
        var whitelist = entries.findByWorkspaceIdAndEndpointIdAndEnabledTrue(workspaceId, id);
        var byId = loadDevices(workspaceId, whitelist);
        return whitelist.stream().map(e -> view(e, e.getUsbDeviceId() == null ? null : byId.get(e.getUsbDeviceId()))).toList();
    }
    @Transactional public EntryResponse allow(AdminIdentity admin, String id, AllowRequest request){
        long workspaceId = admin.workspaceId();
        String reason = normalizeReason(request.reason());
        var endpoint=lock(workspaceId, id);
        var command = command("ALLOW", request.usbDeviceId(), request.expectedRevision(), request.operationId(), reason);
        var previous = receipts.replay(workspaceId, id, command);
        if (previous.isPresent()) return receipts.response(previous.get());
        checkRevision(endpoint, command);
        var device=devices.findByWorkspaceIdAndId(workspaceId, request.usbDeviceId()).orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Device not found"));
        // Explicit contract: this endpoint must have actually reported this USB.
        if (!events.existsByWorkspaceIdAndEndpointIdAndUsbDeviceId(workspaceId, id, device.getId())) {
            throw new ResponseStatusException(CONFLICT,
                    "USB has not been observed on this endpoint; pre-authorization is unsupported");
        }
        // Week 2 uses USBGuard HASH only; never broaden identity to a model/name.
        if (!UsbHashIdentity.valid(device.getDeviceHash()))
            throw new ResponseStatusException(CONFLICT,"Invalid USBGuard HASH identity; manual review required");
        var entry=entries.findByWorkspaceIdAndEndpointIdAndFingerprintValue(workspaceId, id,device.getDeviceHash()).orElse(null);
        if (entry != null && Boolean.TRUE.equals(entry.getEnabled())) {
            var result = view(entry);
            receipts.save(workspaceId, id, command, result);
            return result;
        }
        if(entry==null)entry=EndpointWhitelistEntry.builder().workspaceId(workspaceId).endpointId(id).usbDeviceId(device.getId()).fingerprintType("HASH").fingerprintValue(device.getDeviceHash()).build();
        long revision = endpoint.getPolicyVersion() + 1;
        entry.setEnabled(true);
        entries.save(entry);
        revocations.supersede(workspaceId, id, entry.getFingerprintValue(), revision);
        endpoint.setPolicyVersion(revision);
        audit.recordPolicy(admin, WorkspaceAudit.PolicyAction.POLICY_ALLOW, id, entry.getId(), entry.getFingerprintValue(),
                revision, reason);
        var result = view(entry);
        receipts.save(workspaceId, id, command, result);
        return result;
    }
    @Transactional public void revoke(AdminIdentity admin, String id, Long entryId, RevokeRequest request){
        long workspaceId = admin.workspaceId();
        String reason = normalizeReason(request.reason());
        var endpoint=lock(workspaceId, id);
        var command = command("REVOKE", entryId, request.expectedRevision(), request.operationId(), reason);
        if (receipts.replay(workspaceId, id, command).isPresent()) return;
        checkRevision(endpoint, command);
        var e=entries.findByWorkspaceIdAndEndpointIdAndId(workspaceId, id, entryId).orElseThrow(()->new ResponseStatusException(NOT_FOUND,"Whitelist entry not found"));
        if (Boolean.TRUE.equals(e.getEnabled())) {
            long revision = endpoint.getPolicyVersion() + 1;
            e.setEnabled(false);
            revocations.record(workspaceId, id, e.getFingerprintValue(), revision);
            endpoint.setPolicyVersion(revision);
            audit.recordPolicy(admin, WorkspaceAudit.PolicyAction.POLICY_REVOKE, id, entryId, e.getFingerprintValue(),
                    revision, reason);
        }
        receipts.save(workspaceId, id, command, null);
    }

    @Transactional
    public FileMonitorResponse setFileMonitor(AdminIdentity admin, String id, FileMonitorRequest request) {
        long workspace = admin.workspaceId();
        String reason = normalizeReason(request.reason());
        Boolean enabled = request.enabled();
        if (enabled == null) throw new ResponseStatusException(BAD_REQUEST, "File monitor requires enabled");
        var cmd = command("FILE_MONITOR", enabled ? 1L : 2L, request.expectedRevision(), request.operationId(), reason);
        var endpoint = lock(workspace, id);
        var replay = receipts.replay(workspace, id, cmd);
        if (replay.isPresent()) return receipts.response(replay.get(), FileMonitorResponse.class);
        checkRevision(endpoint, cmd);
        if (endpoint.isFileMonitorEnabled() != enabled) {
            long revision = endpoint.getPolicyVersion() + 1;
            endpoint.setFileMonitorEnabled(enabled);
            endpoint.setPolicyVersion(revision);
            var action = enabled ? WorkspaceAudit.PolicyAction.FILE_MONITOR_ENABLED : WorkspaceAudit.PolicyAction.FILE_MONITOR_DISABLED;
            audit.recordPolicy(admin, action, id, id, null, revision, reason);
        }
        var result = new FileMonitorResponse(enabled, endpoint.getPolicyVersion());
        receipts.save(workspace, id, cmd, result);
        return result;
    }

    private static String normalizeReason(String raw) {
        String reason = raw == null ? "" : REASON_EDGE_SPACES.matcher(raw).replaceAll("");
        if (reason.isEmpty() || reason.length() > 240 || raw.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(BAD_REQUEST, "Policy reason must have 1–240 printable characters");
        }
        return reason;
    }

    private static PolicyCommandReceipts.Command command(String action, Long target, Long revision, UUID id, String reason) {
        if (target == null || target < 1 || revision == null || revision < 0 || id == null) {
            throw new ResponseStatusException(BAD_REQUEST, "Policy command requires target, expectedRevision and operationId");
        }
        return new PolicyCommandReceipts.Command(id, action, target, revision, reason);
    }

    private static void checkRevision(Endpoint endpoint, PolicyCommandReceipts.Command command) {
        if (endpoint.getPolicyVersion() != command.revision()) {
            throw new ResponseStatusException(CONFLICT, "Policy revision has changed");
        }
    }
    @Transactional public AgentPolicyResponse policy(long workspaceId, String id){
        return policy(workspaceId, id, false);
    }
    @Transactional public AgentPolicyResponse policy(long workspaceId, String id, boolean includeRevokes){
        var endpoint=lock(workspaceId, id);
        var whitelist = entries.findByWorkspaceIdAndEndpointIdAndEnabledTrue(workspaceId, id);
        var byId = loadDevices(workspaceId, whitelist);
        var rules=whitelist.stream().map(e->{
            var b=WhitelistedDeviceDto.builder().fingerprintType(e.getFingerprintType()).fingerprintValue(e.getFingerprintValue());
            if ("HASH".equals(e.getFingerprintType())) {
                if (!UsbHashIdentity.valid(e.getFingerprintValue()))
                    throw new ResponseStatusException(CONFLICT,"Stored whitelist has invalid USBGuard HASH identity");
                b.deviceHash(e.getFingerprintValue());
            }
            else throw new ResponseStatusException(CONFLICT,"Legacy whitelist requires HASH identity review");
            var device = e.getUsbDeviceId() == null ? null : byId.get(e.getUsbDeviceId());
            if (device != null) b.vendorId(device.getVendorId()).productId(device.getProductId())
                    .serialNumber(device.getSerialNumber()).deviceName(device.getDeviceName());
            return b.build();
        }).toList();
        var response = AgentPolicyResponse.builder().policyVersion(endpoint.getPolicyVersion()).whitelistedDevices(rules)
                .fileMonitorContract(1).fileMonitorEnabled(endpoint.isFileMonitorEnabled());
        if (includeRevokes) response.revokeContract(1).revokeObligations(revocations.active(workspaceId, id));
        return response.build();
    }
    @Transactional public Map<String,Object> ack(long workspaceId, String id,long version, String linuxUsername){
        var e=lock(workspaceId, id);
        if(version<0)throw new ResponseStatusException(BAD_REQUEST,"Version must be nonnegative");
        if(version>e.getPolicyVersion() || version<e.getAppliedPolicyVersion())throw new ResponseStatusException(CONFLICT,"Future or stale policy ACK");
        if (version > e.getAppliedPolicyVersion()) applications.recordAcknowledged(e, version, linuxUsername);
        e.setAppliedPolicyVersion(version);
        return Map.of("acknowledged", true, "appliedPolicyVersion", version,
                "desiredPolicyVersion", e.getPolicyVersion(), "attachedAllowSupported", true);
    }
}
