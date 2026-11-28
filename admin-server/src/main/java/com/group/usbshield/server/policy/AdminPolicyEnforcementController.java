package com.group.usbshield.server.policy;

import com.group.usbshield.server.auth.AdminIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequiredArgsConstructor
public class AdminPolicyEnforcementController {
    private final PolicyEnforcementReports enforcement;

    @GetMapping("/api/admin/endpoints/{endpointId}/policy-enforcement")
    public List<PolicyEnforcementReports.Status> activeStatus(@AuthenticationPrincipal AdminIdentity admin,
                                                              @PathVariable String endpointId) {
        return enforcement.activeStatus(admin.workspaceId(), endpointId);
    }
}
