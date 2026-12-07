package com.group.usbshield.agent.endpoint;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;

@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class EndpointRegistration {
    private String endpointId;
    @lombok.ToString.Exclude
    private String agentToken;
    private volatile Long currentPolicyVersion;
    private volatile Long pendingAckVersion;
    private volatile PolicyCheckpoint policyCheckpoint;
    private volatile RevokeDeliveryState revokeDelivery;
    private volatile List<AttachedAllowAttempt> attachedAllows;
}
