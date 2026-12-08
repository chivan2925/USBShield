package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.PolicyCheckpoint;
import com.group.usbshield.agent.sync.dto.PolicyResponse;
import com.group.usbshield.agent.sync.dto.WhitelistedDeviceDto;
import com.group.usbshield.agent.usbguard.UsbGuardHash;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/** Canonical enforcement inputs. Descriptive USB metadata may change within a revision. */
record PolicySnapshot(PolicyCheckpoint checkpoint, List<String> hashes,
                      List<PolicyResponse.RevokeObligation> obligations, Observation observation) {
    record Observation(UUID id, long generation) {}

    static PolicySnapshot read(String endpointId, PolicyResponse response, long minimumVersion) {
        Long version = response.getPolicyVersion();
        if (version == null || version < minimumVersion || response.getWhitelistedDevices() == null) {
            throw new IllegalArgumentException("Missing rules or stale policy revision");
        }
        var hashes = new TreeSet<String>();
        for (var device : response.getWhitelistedDevices()) {
            if (device == null || (device.getFingerprintType() != null && !"HASH".equals(device.getFingerprintType()))) {
                throw new IllegalArgumentException("Invalid policy rule type");
            }
            String mirrored = device.getDeviceHash();
            String hash = device.getFingerprintValue() != null ? device.getFingerprintValue() : mirrored;
            if (!UsbGuardHash.valid(hash) || (mirrored != null && !mirrored.equals(hash)) || !hashes.add(hash)) {
                throw new IllegalArgumentException("Invalid, conflicting or duplicate policy HASH");
            }
        }
        List<String> ordered = List.copyOf(hashes);
        // HASHes cannot contain line feeds. The endpoint length separates it from the rule set.
        String canonical = "usbshield-rules-v2\n" + endpointId.length() + ":" + endpointId + "\n"
                + version + "\n" + String.join("\n", ordered);
        var obligations = readObligations(response, version, hashes);
        String revokeDigest = obligations == null ? null : revokeDigest(obligations);
        var window = response.getRevokeObservation();
        Observation observation = null;
        if (window != null) {
            if (obligations == null || window.credentialGeneration() == null || window.credentialGeneration() < 1) {
                throw new IllegalArgumentException("Invalid Revoke observation envelope");
            }
            observation = new Observation(canonicalId(window.id()), window.credentialGeneration());
        }
        Boolean enabled = response.getFileMonitorEnabled();
        Integer monitorContract = response.getFileMonitorContract();
        if ((monitorContract != null || enabled != null) && (!Integer.valueOf(1).equals(monitorContract) || enabled == null)) {
            throw new IllegalArgumentException("Missing or unsupported file monitor contract");
        }
        return new PolicySnapshot(new PolicyCheckpoint(version, digest(canonical), revokeDigest, ordered, obligations, enabled), ordered,
                obligations == null ? List.of() : obligations, observation);
    }

    static PolicySnapshot restore(String endpointId, PolicyCheckpoint saved, long appliedVersion) {
        if (saved.hashes() == null) throw new IllegalArgumentException("Legacy checkpoint lacks recovery data");
        var response = PolicyResponse.builder().policyVersion(saved.version())
                .whitelistedDevices(saved.hashes().stream()
                        .map(hash -> WhitelistedDeviceDto.builder().deviceHash(hash).build()).toList())
                .revokeContract(saved.obligations() == null ? null : 1)
                .revokeObligations(saved.obligations())
                .fileMonitorContract(saved.fileMonitorEnabled() == null ? null : 1)
                .fileMonitorEnabled(saved.fileMonitorEnabled()).build();
        var snapshot = read(endpointId, response, appliedVersion);
        if (!saved.equals(snapshot.checkpoint())) throw new IllegalArgumentException("Invalid durable policy recovery data");
        return snapshot;
    }

    private static List<PolicyResponse.RevokeObligation> readObligations(PolicyResponse response, long version,
                                                                        Set<String> allowed) {
        var obligations = response.getRevokeObligations();
        Integer contract = response.getRevokeContract();
        if (contract == null && obligations == null) return null;
        if (!Integer.valueOf(1).equals(contract) || obligations == null) {
            throw new IllegalArgumentException("Missing or unsupported Revoke contract");
        }

        var byHash = new TreeMap<String, PolicyResponse.RevokeObligation>();
        var ids = new HashSet<UUID>();
        for (var item : obligations) {
            if (item == null || !UsbGuardHash.valid(item.hash()) || allowed.contains(item.hash())
                    || item.revokeRevision() == null || item.revokeRevision() < 1 || item.revokeRevision() > version
                    || byHash.putIfAbsent(item.hash(), item) != null) {
                throw new IllegalArgumentException("Invalid or conflicting Revoke obligation");
            }
            if (!ids.add(canonicalId(item.id()))) throw new IllegalArgumentException("Duplicate Revoke obligation ID");
        }
        return List.copyOf(byHash.values());
    }

    private static UUID canonicalId(String value) {
        if (value == null) throw new IllegalArgumentException("Missing Revoke ID");
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Noncanonical Revoke ID");
        return id;
    }

    private static String revokeDigest(List<PolicyResponse.RevokeObligation> obligations) {
        var canonical = new StringBuilder("usbshield-revoke-v1\n");
        obligations.forEach(item -> canonical.append(item.id()).append('\n').append(item.hash()).append('\n')
                .append(item.revokeRevision()).append('\n'));
        return digest(canonical.toString());
    }

    private static String digest(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }
}
