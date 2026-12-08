package com.group.usbshield.agent.usbguard;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Tracks Insert events only for hashes with active Revoke obligations. */
@Component
public class UsbInsertionTracker {
    private record Attachment(long insertionVersion, Object evidenceStamp) {
        Attachment(long insertionVersion) { this(insertionVersion, new Object()); }
    }
    private final Map<String, Attachment> versions = new HashMap<>();

    public synchronized void trackOnly(Collection<String> hashes) {
        versions.keySet().retainAll(hashes);
        hashes.forEach(hash -> versions.computeIfAbsent(hash, ignored -> new Attachment(0)));
    }

    public synchronized void inserted(String hash) {
        if (hash != null) versions.computeIfPresent(hash, (key, value) -> new Attachment(value.insertionVersion() + 1));
    }

    public synchronized void removed(String hash) {
        if (hash != null) versions.computeIfPresent(hash, (key, value) -> new Attachment(value.insertionVersion()));
    }

    public synchronized void watchInterrupted() {
        // A missed Remove and reused runtime ID can look like the same attachment.
        versions.replaceAll((hash, value) -> new Attachment(value.insertionVersion() + 1));
    }

    public synchronized long version(String hash) {
        var value = versions.get(hash);
        return value == null ? 0L : value.insertionVersion();
    }

    /** Identity token for deferred attribution. Untracking a HASH invalidates outstanding tokens. */
    public synchronized Object attachmentStamp(String hash) {
        var value = versions.get(hash);
        return value == null ? null : value.evidenceStamp();
    }
}
