package com.group.usbshield.agent.usbguard;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The helper's one HASH-only operation. The native session is a separate boundary. */
@Component
public final class AttachedStorageRevoke {
    public enum Outcome { CONFIRMED, NOT_PRESENT, FAILED }
    public enum Failure { BACKEND_UNAVAILABLE, INCOMPLETE_VERIFICATION }
    public enum StorageClass { MASS_STORAGE, OTHER, UNKNOWN }

    public record Result(Outcome outcome, int matched, int verified, Failure failure) {}

    /** The identity names one physical attachment and must change on every reconnect, even at the same port. */
    public record Attachment(String connectionIdentity, String hash, StorageClass storageClass, boolean verifiedBlocked) {}

    public interface Backend {
        Session open() throws IOException;
    }

    /** A separate helper owns the full select, block and verify operation. */
    public interface NativeOperation {
        Result block(String hash) throws IOException;
    }

    public interface Session extends AutoCloseable {
        /**
         * Returns a complete live sample with explicit interface classification and identities that
         * are never reused for another attachment within the session. Throws if the backend cannot
         * establish continuity, including after losing its daemon connection. Blocked evidence
         * requires both daemon and kernel observations for that attachment.
         */
        List<Attachment> observe() throws IOException;

        /** Uses the observed attachment on this session. Fails if it cannot bind mutation to that exact instance. */
        void block(Attachment observed) throws IOException;

        @Override void close() throws IOException;
    }

    private final Backend backend;
    private final NativeOperation nativeOperation;

    @Autowired
    AttachedStorageRevoke(ObjectProvider<Backend> backends, ObjectProvider<NativeOperation> nativeOperations) {
        this(backends.getIfAvailable(() -> () -> { throw new IOException("USB block backend unavailable"); }),
                nativeOperations.getIfAvailable());
    }

    public AttachedStorageRevoke(Backend backend) {
        this(backend, null);
    }

    private AttachedStorageRevoke(Backend backend, NativeOperation nativeOperation) {
        this.backend = backend;
        this.nativeOperation = nativeOperation;
    }

    public Result block(String hash) {
        if (!UsbGuardHash.valid(hash)) throw new IllegalArgumentException("Invalid USBGuard HASH");

        if (nativeOperation != null) {
            try {
                return nativeOperation.block(hash);
            } catch (IOException unavailable) {
                return new Result(Outcome.FAILED, 0, 0, Failure.BACKEND_UNAVAILABLE);
            }
        }

        int matched = 0;
        try (var session = backend.open()) {
            var before = matchingStorage(session.observe(), hash);
            matched = before.size();
            if (before.isEmpty()) return new Result(Outcome.NOT_PRESENT, 0, 0, null);

            for (var device : before.values()) {
                if (!device.verifiedBlocked()) session.block(device);
            }

            var after = matchingStorage(session.observe(), hash);
            var observed = new HashSet<>(before.keySet());
            observed.addAll(after.keySet());
            matched = observed.size();
            int verified = (int) before.keySet().stream().map(after::get)
                    .filter(device -> device != null && device.verifiedBlocked()).count();
            if (verified == matched) return new Result(Outcome.CONFIRMED, matched, verified, null);
            return new Result(Outcome.FAILED, matched, verified, Failure.INCOMPLETE_VERIFICATION);
        } catch (IOException unavailable) {
            return new Result(Outcome.FAILED, matched, 0, Failure.BACKEND_UNAVAILABLE);
        }
    }

    private static Map<String, Attachment> matchingStorage(List<Attachment> devices, String hash) throws IOException {
        if (devices == null) throw new IOException("Missing live observation");
        var allIdentities = new HashSet<String>();
        var matching = new LinkedHashMap<String, Attachment>();
        for (var device : devices) {
            if (device == null || device.storageClass() == null || device.storageClass() == StorageClass.UNKNOWN) {
                throw new IOException("Incomplete USB interface classification");
            }
            String identity = device.connectionIdentity();
            if (identity == null || identity.isBlank() || !allIdentities.add(identity)) {
                throw new IOException("Backend did not supply distinct attachment identities");
            }
            if (device.storageClass() == StorageClass.OTHER) continue;
            if (!UsbGuardHash.valid(device.hash())) throw new IOException("Missing or invalid attachment HASH");
            if (hash.equals(device.hash())) matching.put(identity, device);
        }
        return matching;
    }
}
