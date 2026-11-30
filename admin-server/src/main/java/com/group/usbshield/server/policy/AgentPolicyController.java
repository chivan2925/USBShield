package com.group.usbshield.server.policy;

import com.group.usbshield.server.agentapi.AgentCredentialService;
import com.group.usbshield.server.agentapi.AgentIdentity;
import com.group.usbshield.server.policy.dto.AgentPolicyResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.Map;

@RestController
@RequestMapping("/api/agent/policy")
@RequiredArgsConstructor
@Transactional
public class AgentPolicyController {
    private final EndpointPolicyService service;
    private final AgentCredentialService credentials;
    private final PolicyEnforcementReports enforcement;

    public record Ack(@NotNull @Min(0) Long appliedPolicyVersion, Instant appliedAt, @Min(0) Integer ruleCount,
                      @Size(max = 100) String linuxUsername) {}

    @GetMapping
    public AgentPolicyResponse policy(@AuthenticationPrincipal AgentIdentity agent,
                                      @RequestParam(required = false) String endpointId,
                                      @RequestHeader(value = "X-USBShield-Revoke", required = false) String capability,
                                      @RequestHeader(value = "X-USBShield-Enforcement", required = false) String reporting) {
        AgentCredentialService.bind(agent.endpointId(), endpointId);
        var endpoint = credentials.lockCurrent(agent);
        var response = service.policy(agent.workspaceId(), agent.endpointId(), "1".equals(capability));
        if (Integer.valueOf(1).equals(response.getRevokeContract()) && "1".equals(reporting)) {
            response.setRevokeObservation(enforcement.openWindow(endpoint));
        }
        return response;
    }

    @PostMapping("/ack")
    public Map<String, Object> ack(@AuthenticationPrincipal AgentIdentity agent, @Valid @RequestBody Ack body) {
        credentials.lockCurrent(agent);
        return service.ack(agent.workspaceId(), agent.endpointId(), body.appliedPolicyVersion(), body.linuxUsername());
    }

    @PostMapping("/enforcement")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void report(@AuthenticationPrincipal AgentIdentity agent,
                       @Valid @RequestBody PolicyEnforcementReports.Report body) {
        enforcement.receive(credentials.lockCurrent(agent), body);
    }
}
