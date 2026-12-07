package com.group.usbshield.agent.endpoint;

import com.group.usbshield.agent.sync.dto.PolicyResponse.RevokeObligation;

import java.util.List;

/** Highest authenticated policy revision, saved before applying it. */
public record PolicyCheckpoint(long version, String digest, String revokeDigest,
                               List<String> hashes, List<RevokeObligation> obligations, Boolean fileMonitorEnabled) {
    public PolicyCheckpoint(long version, String digest) {
        this(version, digest, null, null, null, null);
    }

    public PolicyCheckpoint {
        if (version < 0 || digest == null || !digest.matches("[0-9a-f]{64}")
                || (revokeDigest != null && !revokeDigest.matches("[0-9a-f]{64}"))) {
            throw new IllegalArgumentException("Invalid policy checkpoint");
        }
        if (hashes != null) hashes = List.copyOf(hashes);
        if (obligations != null) obligations = List.copyOf(obligations);
    }

    boolean accepts(PolicyCheckpoint incoming) {
        if (incoming.version < version || (revokeDigest != null && incoming.revokeDigest == null)
                || (fileMonitorEnabled != null && incoming.fileMonitorEnabled == null)) return false;
        return incoming.version > version || (digest.equals(incoming.digest)
                && (revokeDigest == null || revokeDigest.equals(incoming.revokeDigest))
                && (fileMonitorEnabled == null || fileMonitorEnabled.equals(incoming.fileMonitorEnabled)));
    }
}
