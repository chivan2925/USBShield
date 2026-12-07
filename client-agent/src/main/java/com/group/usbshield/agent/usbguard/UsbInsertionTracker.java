package com.group.usbshield.agent.usbguard;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Tracks Insert events only for hashes with active Revoke obligations. */
@Component
public class UsbInsertionTracker {
    private final Map<String, Long> versions = new HashMap<>();

    public synchronized void trackOnly(Collection<String> hashes) {
        versions.keySet().retainAll(hashes);
        hashes.forEach(hash -> versions.putIfAbsent(hash, 0L));
    }

    public synchronized void inserted(String hash) {
        if (hash != null) versions.computeIfPresent(hash, (key, version) -> version + 1);
    }

    public synchronized void watchInterrupted() {
        // A missed Remove and reused runtime ID can look like the same attachment.
        versions.replaceAll((hash, version) -> version + 1);
    }

    public synchronized long version(String hash) {
        return versions.getOrDefault(hash, 0L);
    }
}
