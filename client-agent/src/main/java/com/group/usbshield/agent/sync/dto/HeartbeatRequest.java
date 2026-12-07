package com.group.usbshield.agent.sync.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HeartbeatRequest {
    private String endpointId;
    private Long currentPolicyVersion;
    private String ipAddress;
    private String operatingSystem;
    private String currentUser;
    /** HEALTHY, DEGRADED, UNAVAILABLE, UNKNOWN. No raw daemon error or credentials. */
    private String usbGuardStatus;
    private String fileMonitorStatus;
}
