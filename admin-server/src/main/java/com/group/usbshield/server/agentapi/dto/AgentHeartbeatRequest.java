package com.group.usbshield.server.agentapi.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import lombok.*;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class AgentHeartbeatRequest {
    @NotBlank(message = "endpointId must not be blank")
    @jakarta.validation.constraints.Size(max=100)
    private String endpointId;

    @jakarta.validation.constraints.Size(max=150)
    private String hostname;

    private String agentVersion;
    private Long currentPolicyVersion;

    @jakarta.validation.constraints.Size(max=50)
    private String ipAddress;
    @jakarta.validation.constraints.Size(max=100)
    private String operatingSystem;
    @jakarta.validation.constraints.Size(max=100)
    private String currentUser;

    /** Optional for older Agent versions; validated and recorded at SERVER receive time. */
    @jakarta.validation.constraints.Pattern(regexp = "HEALTHY|DEGRADED|UNAVAILABLE|UNKNOWN")
    private String usbGuardStatus;

    @jakarta.validation.constraints.Pattern(regexp = "ON|OFF|UNAVAILABLE|UNKNOWN")
    private String fileMonitorStatus;
}
