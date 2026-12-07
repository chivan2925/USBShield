package com.group.usbshield.agent.usbguard;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

public class UsbGuardPolicySynchronizer {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UsbGuardPolicySynchronizer.class);
    private static final String MANAGED_LABEL = "label \"" + UsbGuardRuleBuilder.MARKER + "\"";

    private final UsbGuardCommandRunner runner;
    private final UsbGuardOutputParser parser;
    private final UsbGuardRuleBuilder builder;

    public UsbGuardPolicySynchronizer(UsbGuardCommandRunner runner, UsbGuardOutputParser parser,
            UsbGuardRuleBuilder builder) {
        this.runner = Objects.requireNonNull(runner);
        this.parser = Objects.requireNonNull(parser);
        this.builder = Objects.requireNonNull(builder);
    }

    public void reconcile(List<DeviceFingerprint> desiredWhitelist) {
        reconcile(desiredWhitelist, () -> true);
    }

    private synchronized void reconcile(List<DeviceFingerprint> desiredWhitelist, BooleanSupplier mayApply) {
        Objects.requireNonNull(desiredWhitelist, "desiredWhitelist");
        requireCurrent(mayApply);
        Map<String, DeviceFingerprint> desired = new LinkedHashMap<>();
        for (DeviceFingerprint fingerprint : desiredWhitelist) {
            String key = builder.key(fingerprint);
            DeviceFingerprint existing = desired.putIfAbsent(key, fingerprint);
            if (existing != null && !builder.allowRule(existing).equals(builder.allowRule(fingerprint))) {
                throw new IllegalArgumentException("Conflicting whitelist definitions for identity: " + key);
            }
        }

        requireBlockedDefault();
        List<UsbGuardRuleInfo> before = rules();
        requireBaseRule(before);
        requireSafeRuleOrder(before, desired);
        // The local daemon, not a rejected policy ACK, is the enforcement plane.
        // Remove unauthorized active ALLOW rules before reporting a successful
        // reconcile. Never remove the canonical non-storage base or managed rules.
        // Syntax/ordering validation above must pass BEFORE any mutation.
        removeForeignAllows();
        before = rules();
        requireBaseRule(before);
        Map<String, UsbGuardRuleInfo> current = managedRules(before);
        requireNoForeignConflict(before, desired.keySet(), current.keySet());
        requireSafeRuleOrder(before, desired);

        Set<String> appendAttempted = new LinkedHashSet<>();
        try {
            for (Map.Entry<String, UsbGuardRuleInfo> entry : current.entrySet()) {
                String key = entry.getKey();
                DeviceFingerprint wanted = desired.get(key);
                if (wanted != null && matchesDefinition(entry.getValue(), wanted)) {
                    continue;
                }
                List<UsbGuardRuleInfo> liveRules = rules();
                requireBaseRule(liveRules);
                UsbGuardRuleInfo live = managedRules(liveRules).get(key);
                if (live != null && (wanted == null || !matchesDefinition(live, wanted))) {
                    requireCurrent(mayApply);
                    requireSuccess(runner.run("remove-rule", Long.toString(live.ruleId())), "remove-rule");
                }
            }
            for (Map.Entry<String, DeviceFingerprint> entry : desired.entrySet()) {
                List<UsbGuardRuleInfo> liveRules = rules();
                requireBaseRule(liveRules);
                UsbGuardRuleInfo present = managedRules(liveRules).get(entry.getKey());
                if (present == null) {
                    String rule = builder.allowRule(entry.getValue());
                    requireCurrent(mayApply);
                    appendAttempted.add(entry.getKey());
                    requireSuccess(runner.run("append-rule", rule), "append-rule");
                    requireCurrent(mayApply);
                } else if (!matchesDefinition(present, entry.getValue())) {
                    throw new IllegalStateException("Managed USBGuard rule changed during reconciliation");
                }
            }

            requireBlockedDefault();
            List<UsbGuardRuleInfo> after = rules();
            requireBaseRule(after);
            Map<String, UsbGuardRuleInfo> actual = managedRules(after);
            if (!actual.keySet().equals(desired.keySet())) {
                throw new IllegalStateException("USBGuard reconcile verification failed");
            }
            for (Map.Entry<String, DeviceFingerprint> entry : desired.entrySet()) {
                if (!matchesDefinition(actual.get(entry.getKey()), entry.getValue())) {
                    throw new IllegalStateException("USBGuard rule differs from desired whitelist: " + entry.getKey());
                }
            }
            requireNoForeignConflict(after, desired.keySet(), actual.keySet());
            requireSafeRuleOrder(after, desired);
            requireCurrent(mayApply);
        } catch (RuntimeException failure) {
            if (!appendAttempted.isEmpty()) {
                try {
                    removeAttemptedManagedRules(appendAttempted);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    /**
     * Check local rules without requiring contact with Admin Server. A foreign
     * ALLOW would otherwise remain usable for the entire network outage.
     * Unlike reconcile(), this never touches managed grants or their desired
     * versions; only out-of-band ALLOW rules are withdrawn.
     */
    public synchronized void enforceLocalAllowOwnership() {
        requireBlockedDefault();
        List<UsbGuardRuleInfo> before = rules();
        requireBaseRule(before);
        requireSafeRuleOrder(before, Map.of());
        removeForeignAllows();
        requireBlockedDefault();
        List<UsbGuardRuleInfo> after = rules();
        requireBaseRule(after);
        requireNoForeignConflict(after, Set.of(), Set.of());
        requireSafeRuleOrder(after, Map.of());
    }

    public void reconcileLegacy(List<String> legacy) {
        reconcileLegacy(legacy, () -> true);
    }

    public void reconcileLegacy(List<String> legacy, BooleanSupplier mayApply) {
        Objects.requireNonNull(legacy, "legacy");
        reconcile(legacy.stream().map(builder::parseLegacy).toList(), mayApply);
    }

    private static void requireCurrent(BooleanSupplier mayApply) {
        if (!mayApply.getAsBoolean()) throw new CancellationException("USBGuard policy revision was superseded");
    }

    private void removeAttemptedManagedRules(Set<String> attemptedKeys) {
        for (String key : attemptedKeys) {
            List<UsbGuardRuleInfo> liveRules = rules();
            requireBaseRule(liveRules);
            UsbGuardRuleInfo live = managedRules(liveRules).get(key);
            if (live != null) {
                requireSuccess(runner.run("remove-rule", Long.toString(live.ruleId())), "rollback remove-rule");
            }
        }
    }

    private boolean matchesDefinition(UsbGuardRuleInfo current, DeviceFingerprint desired) {
        String raw = current.rawRule();
        if (raw == null || !raw.contains(":")) {
            return false;
        }
        String actualDefinition = raw.substring(raw.indexOf(':') + 1).strip().replaceAll("\\s+", " ");
        String desiredDefinition = builder.allowRule(desired).replaceAll("\\s+", " ");
        return actualDefinition.equals(desiredDefinition);
    }

    private void requireBlockedDefault() {
        CommandResult result = runner.run("get-parameter", "ImplicitPolicyTarget");
        requireSuccess(result, "get-parameter");
        if (!"block".equals(result.output().strip().toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException("ImplicitPolicyTarget must be exactly block; refusing policy changes");
        }
    }

    private void requireBaseRule(List<UsbGuardRuleInfo> rules) {
        if (rules.stream().noneMatch(UsbGuardRuleInfo::isBaseNonStorageRule)) {
            throw new IllegalStateException("USBGuard base non-storage rule missing; refusing policy changes");
        }
    }

    private Map<String, UsbGuardRuleInfo> managedRules(List<UsbGuardRuleInfo> rules) {
        Map<String, UsbGuardRuleInfo> managed = new LinkedHashMap<>();
        for (UsbGuardRuleInfo rule : rules) {
            if (!isManaged(rule)) {
                continue;
            }
            if (!"allow".equalsIgnoreCase(rule.target())) {
                throw new IllegalStateException("Unexpected USBShield-managed rule target");
            }
            String key = builder.key(new DeviceFingerprint(rule.vendorId(), rule.productId(), rule.serial(), rule.hash()));
            if (managed.putIfAbsent(key, rule) != null) {
                throw new IllegalStateException("Duplicate managed USBGuard rule; manual cleanup required");
            }
        }
        return managed;
    }

    private void removeForeignAllows() {
        // USBGuard rule IDs can be renumbered by a mutation. Re-list before
        // EACH removal instead of reusing numeric IDs from a stale snapshot.
        for (int attempt = 0; attempt < 1024; attempt++) {
            List<UsbGuardRuleInfo> live = rules();
            requireBaseRule(live);
            UsbGuardRuleInfo foreign = live.stream()
                    .filter(rule -> !isManaged(rule) && !rule.isBaseNonStorageRule()
                            && "allow".equalsIgnoreCase(rule.target()))
                    .findFirst().orElse(null);
            if (foreign == null) return;
            // Never log raw serial/identity material. This change intentionally
            // withdraws out-of-band grants rather than falsely accepting drift.
            log.warn("Removing unauthorized foreign USBGuard ALLOW rule id={} to restore fail-closed policy", foreign.ruleId());
            requireSuccess(runner.run("remove-rule", Long.toString(foreign.ruleId())),
                    "remove foreign Allow rule");
            List<UsbGuardRuleInfo> after = rules();
            requireBaseRule(after);
            if (after.stream().anyMatch(rule -> rule.ruleId() == foreign.ruleId()
                    && rule.rawRule().equals(foreign.rawRule()))) {
                throw new IllegalStateException("USBGuard reported successful removal but foreign ALLOW is still active");
            }
        }
        throw new IllegalStateException("Excessive USBGuard foreign Allow rules; refusing policy ACK");
    }

    private void requireNoForeignConflict(List<UsbGuardRuleInfo> rules, Set<String> desired,
            Set<String> currentManaged) {
        // Server-managed HASH whitelist must be the only mass-storage grant source.
        // A scoped foreign Allow for some other USB is still an unauthorized bypass.
        // A concurrent foreign insertion or unsuccessful removal must block ACK.
        for (UsbGuardRuleInfo rule : rules) {
            if (isManaged(rule) || rule.isBaseNonStorageRule() || !"allow".equalsIgnoreCase(rule.target())) {
                continue;
            }
            throw new IllegalStateException("Foreign USBGuard Allow rule is not centrally authorized: "
                    + rule.ruleId());
        }
    }

    private void requireSafeRuleOrder(List<UsbGuardRuleInfo> rules, Map<String, DeviceFingerprint> desired) {
        int baseIndex = -1;
        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).isBaseNonStorageRule()) {
                baseIndex = i;
                break;
            }
        }
        if (baseIndex < 0) {
            throw new IllegalStateException("USBGuard base non-storage rule missing");
        }
        for (int i = 0; i < baseIndex; i++) {
            if (isDeny(rules.get(i))) {
                throw new IllegalStateException("USBGuard deny rule precedes base non-storage allow rule: "
                        + rules.get(i).ruleId());
            }
        }
        for (Map.Entry<String, DeviceFingerprint> entry : desired.entrySet()) {
            int grantIndex = rules.size();
            for (int i = 0; i < rules.size(); i++) {
                UsbGuardRuleInfo candidate = rules.get(i);
                if (isManaged(candidate)
                        && entry.getKey().equals(builder.key(new DeviceFingerprint(
                                candidate.vendorId(), candidate.productId(), candidate.serial(), candidate.hash())))
                        && matchesDefinition(candidate, entry.getValue())) {
                    grantIndex = i;
                    break;
                }
            }
            for (int i = 0; i < grantIndex; i++) {
                UsbGuardRuleInfo candidate = rules.get(i);
                if (isDeny(candidate) && mightOverlap(candidate, entry.getValue())) {
                    throw new IllegalStateException("USBGuard deny rule may precede desired grant: "
                            + candidate.ruleId());
                }
            }
        }
    }

    private static boolean isDeny(UsbGuardRuleInfo rule) {
        return "block".equalsIgnoreCase(rule.target()) || "reject".equalsIgnoreCase(rule.target());
    }

    private static boolean mightOverlap(UsbGuardRuleInfo rule, DeviceFingerprint wanted) {
        if (hasValue(rule.vendorId()) && hasValue(rule.productId())
                && hasValue(wanted.vendorId()) && hasValue(wanted.productId())
                && (!rule.vendorId().equalsIgnoreCase(wanted.vendorId())
                        || !rule.productId().equalsIgnoreCase(wanted.productId()))) {
            return false;
        }
        if (hasValue(rule.hash()) && hasValue(wanted.hash()) && !rule.hash().equals(wanted.hash())) {
            return false;
        }
        if (hasValue(rule.serial()) && hasValue(wanted.serial()) && !rule.serial().equals(wanted.serial())) {
            return false;
        }
        return true;
    }

    private static boolean hasValue(String value) {
        return value != null && !value.isBlank();
    }

    private boolean isManaged(UsbGuardRuleInfo rule) {
        return rule.rawRule() != null && rule.rawRule().contains(MANAGED_LABEL);
    }

    private List<UsbGuardRuleInfo> rules() {
        CommandResult result = runner.run("list-rules");
        requireSuccess(result, "list-rules");
        List<UsbGuardRuleInfo> parsed = parser.parseRules(result.output());
        long rawManaged = result.output().lines().filter(line -> line.contains(MANAGED_LABEL)).count();
        long parsedManaged = parsed.stream().filter(this::isManaged).count();
        if (rawManaged != parsedManaged) {
            throw new IllegalStateException("Unparseable USBShield-managed rule; refusing policy changes");
        }
        long rawRuleHeaders = UsbGuardRuleSyntax.validateList(result.output());
        if (rawRuleHeaders != parsed.size()) {
            throw new IllegalStateException("Unparseable USBGuard rule; refusing policy changes");
        }
        return parsed;
    }

    private static void requireSuccess(CommandResult result, String action) {
        if (result == null || !result.success()) {
            String details = result == null ? "no response" : "exit=" + result.exitCode() + ": " + result.output();
            throw new IllegalStateException("USBGuard " + action + " failed (" + details + ")");
        }
        if (result.output() == null) {
            throw new IllegalStateException("USBGuard " + action + " returned no output");
        }
    }
}
