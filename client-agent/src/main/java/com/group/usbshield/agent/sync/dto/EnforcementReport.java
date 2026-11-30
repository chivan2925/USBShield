package com.group.usbshield.agent.sync.dto;

import com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Failure;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Outcome;

import java.util.UUID;

public record EnforcementReport(UUID obligationId, long observedPolicyVersion, UUID observationWindowId,
                                long sequence, Outcome outcome, int matched, int verified, Failure failure,
                                String linuxUsername) {}
