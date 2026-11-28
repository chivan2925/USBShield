package com.group.usbshield.agent.endpoint;

/** Highest authenticated policy revision, saved before applying it. */
public record PolicyCheckpoint(long version, String digest, String revokeDigest) {
    public PolicyCheckpoint(long version, String digest) {
        this(version, digest, null);
    }

    public PolicyCheckpoint {
        if (version < 0 || digest == null || !digest.matches("[0-9a-f]{64}")
                || (revokeDigest != null && !revokeDigest.matches("[0-9a-f]{64}"))) {
            throw new IllegalArgumentException("Invalid policy checkpoint");
        }
    }

    boolean accepts(PolicyCheckpoint incoming) {
        if (incoming.version < version || (revokeDigest != null && incoming.revokeDigest == null)) return false;
        return incoming.version > version || (digest.equals(incoming.digest)
                && (revokeDigest == null || revokeDigest.equals(incoming.revokeDigest)));
    }
}
