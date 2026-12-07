package com.group.usbshield.server.policy;

import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.auth.AuditedAdminAction;
import com.group.usbshield.server.auth.WorkspaceAudit;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;
@RestController @RequestMapping("/api/admin/endpoints/{endpointId}/whitelist") @RequiredArgsConstructor
public class AdminEndpointWhitelistController {
    private final EndpointPolicyService service;
    private final WorkspaceAudit audit;
    @GetMapping public List<EndpointPolicyService.EntryResponse> list(@AuthenticationPrincipal AdminIdentity admin, @PathVariable String endpointId){return service.list(admin.workspaceId(), endpointId);}
    @AuditedAdminAction("POLICY_ALLOW")
    @PostMapping public EndpointPolicyService.EntryResponse allow(@AuthenticationPrincipal AdminIdentity admin,
            @PathVariable String endpointId, @RequestBody EndpointPolicyService.AllowRequest request) {
        return audit.trackRejection(admin, WorkspaceAudit.PolicyAction.POLICY_ALLOW.name(),
                () -> service.allow(admin, endpointId, request));
    }
    @AuditedAdminAction("POLICY_REVOKE")
    @DeleteMapping("/{entryId}") @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal AdminIdentity admin, @PathVariable String endpointId,
                       @PathVariable Long entryId, @RequestBody EndpointPolicyService.RevokeRequest request) {
        audit.trackRejection(admin, WorkspaceAudit.PolicyAction.POLICY_REVOKE.name(),
                () -> service.revoke(admin, endpointId, entryId, request));
    }
}
