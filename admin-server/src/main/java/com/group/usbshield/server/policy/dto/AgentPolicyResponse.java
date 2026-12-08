package com.group.usbshield.server.policy.dto;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.group.usbshield.server.policy.RevokeObligations.Obligation;
import com.group.usbshield.server.policy.PolicyEnforcementReports.Observation;
import lombok.*;
import java.util.List;
@Data @Builder @NoArgsConstructor @AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentPolicyResponse {
    private Long policyVersion;
    private List<WhitelistedDeviceDto> whitelistedDevices;
    private Integer revokeContract;
    private List<Obligation> revokeObligations;
    private Observation revokeObservation;
    private Integer fileMonitorContract;
    private Boolean fileMonitorEnabled;
}
