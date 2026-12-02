package com.group.usbshield.agent.endpoint;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class EndpointRegistration {
    private String endpointId;
    @lombok.ToString.Exclude
    private String agentToken;
    private Long currentPolicyVersion;
    private Long pendingAckVersion;
    private PolicyCheckpoint policyCheckpoint;
    private RevokeDeliveryState revokeDelivery;
    private List<AttachedAllowAttempt> attachedAllows;
}
