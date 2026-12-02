package com.group.usbshield.server.agentapi.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.group.usbshield.server.event.UsbEvent;
import com.group.usbshield.server.policy.UsbHashIdentity;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.*;

import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class AgentEventRequest {

    // Optional to retain compatibility with previously enrolled Agent binaries.
    @jakarta.validation.constraints.Pattern(regexp = "[0-9a-fA-F-]{36}")
    private String eventId;

    @NotBlank(message = "endpointId is required")
    @jakarta.validation.constraints.Size(max=100)
    private String endpointId;

    @jakarta.validation.constraints.Size(max=150)
    private String hostname;

    @Builder.Default
    @jakarta.validation.constraints.Size(max=100)
    private String linuxUsername = "UNKNOWN";

    @jakarta.validation.constraints.PositiveOrZero
    private Long linuxUid;

    @jakarta.validation.constraints.Size(max=50)
    private String sessionId;

    @jakarta.validation.constraints.Size(max=50)
    private String sessionType;

    @jakarta.validation.constraints.Size(max=50)
    private String seat;

    @NotNull @jakarta.validation.Valid
    private AgentUsbDeviceDto device;

    @NotBlank(message = "eventType is required (e.g. CONNECTED, DISCONNECTED)")
    @jakarta.validation.constraints.Pattern(regexp="CONNECTED|DISCONNECTED|POLICY_APPLIED|" + UsbEvent.POLICY_ALLOW_VERIFIED)
    private String eventType;

    @NotBlank(message = "decision is required (ALLOWED, BLOCKED, or DETECTED)")
    @jakarta.validation.constraints.Pattern(regexp="ALLOWED|BLOCKED|DETECTED")
    private String decision;

    @NotNull(message = "occurredAt is required")
    private Instant occurredAt;

    @AssertTrue(message = "DETECTED is only valid for CONNECTED events")
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isDetectionDecisionValid() {
        return !"DETECTED".equals(decision) || "CONNECTED".equals(eventType);
    }

    @AssertTrue(message = "Verified Allow requires an event ID, an allowed decision and a USB HASH")
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isVerifiedAllowValid() {
        return !UsbEvent.POLICY_ALLOW_VERIFIED.equals(eventType)
                || ("ALLOWED".equals(decision) && eventId != null && device != null
                    && UsbHashIdentity.valid(device.getHash()));
    }

    public String getLinuxUsername() {
        if (linuxUsername == null || linuxUsername.isBlank()) {
            return "UNKNOWN";
        }
        return linuxUsername;
    }
}
