package com.group.usbshield.agent.sync.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class PolicyResponse {
    private Long policyVersion;
    private List<WhitelistedDeviceDto> whitelistedDevices;
    @JsonSetter(nulls = Nulls.FAIL)
    private Integer revokeContract;
    @JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
    private List<RevokeObligation> revokeObligations;
    @JsonSetter(nulls = Nulls.FAIL)
    private RevokeObservation revokeObservation;
    @JsonSetter(nulls = Nulls.FAIL)
    private Integer fileMonitorContract;
    @JsonSetter(nulls = Nulls.FAIL)
    private Boolean fileMonitorEnabled;
    @JsonIgnore
    private boolean whitelistReceived;

    public record RevokeObligation(String id, String hash, Long revokeRevision) {}
    public record RevokeObservation(String id, Long credentialGeneration) {}

    @JsonSetter("whitelistedDevices")
    @JsonAlias("allowedDevices")
    public void setWhitelistedDevices(List<WhitelistedDeviceDto> devices) {
        if (whitelistReceived) throw new IllegalArgumentException("Policy contains more than one whitelist");
        whitelistReceived = true;
        whitelistedDevices = devices;
    }
}
