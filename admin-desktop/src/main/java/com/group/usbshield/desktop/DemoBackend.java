package com.group.usbshield.desktop;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Predicate;

import static com.group.usbshield.desktop.CentralData.*;
import static com.group.usbshield.desktop.CentralData.DemoPolicyApplication.Action.ALLOW;
import static com.group.usbshield.desktop.CentralData.DemoPolicyApplication.Action.REVOKE;
import static com.group.usbshield.desktop.DesktopLabels.*;

/** All demo state belongs to this process and is partitioned by the signed-in fixture account. */
final class DemoBackend implements DesktopBackend {
    static final String PASSWORD = "USBShield-demo-2026";
    private final Map<String, Account> accounts = new LinkedHashMap<>();
    private final Clock clock;
    private Account session;

    DemoBackend() {
        this(Clock.systemUTC());
    }

    DemoBackend(Clock clock) {
        this.clock = clock;
        Instant seedTime = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        accounts.put("demo-admin", new Account("A", 5, 20, seedTime));
        accounts.put("demo-audit", new Account("B", 2, 4, seedTime));
    }

    private static final class Account {
        private final String prefix;
        private final Map<String, Endpoint> endpoints = new LinkedHashMap<>();
        private final List<Device> devices = new ArrayList<>();
        private final List<Rule> rules = new ArrayList<>();
        private final List<Event> events = new ArrayList<>();
        private final List<FileActivity> fileActivity;
        private Instant liveStarted;
        private final List<Audit> audits = new ArrayList<>();
        private final Map<String, List<Enforcement>> enforcement = new HashMap<>();
        private final Set<UUID> installations = new HashSet<>();
        private String username;
        private String password = PASSWORD;
        private long sequence = 1000;

        private Account(String prefix, int endpointCount, int deviceCount, Instant now) {
            this.prefix = prefix;
            username = "A".equals(prefix) ? "demo-admin" : "demo-audit";
            for (int i = 0; i < endpointCount; i++) {
                var endpoint = new Endpoint(id(i), "ubuntu-" + prefix.toLowerCase(Locale.ROOT) + "-" + (i + 1),
                        "192.0.2." + (20 + i), "Ubuntu 24.04 LTS", i < 3 ? "lab-user" : null,
                        i < 3 ? "ONLINE" : "OFFLINE", now.minusSeconds(i < 3 ? i * 5L : 3600L * i).toString(),
                        7L, switch (i) { case 0, 2 -> 7L; case 1, 4 -> 6L; default -> 5L; },
                        switch (i) { case 0, 3 -> "READY"; case 1, 4 -> "DEGRADED"; default -> "UNAVAILABLE"; },
                        now.minusSeconds(i * 30L).toString(), i >= 3, true, i == 1 ? "UNAVAILABLE" : "ON");
                endpoints.put(endpoint.endpointId(), endpoint);
            }
            for (int i = 0; i < deviceCount; i++) {
                var endpoint = endpoints.get(id(i % endpointCount));
                boolean granted = i < 8;
                var device = new Device((long) i + 1, "fixture-" + prefix + "-usb-" + (i + 1),
                        "USB mẫu " + (i + 1), endpoint.endpointId(), endpoint.hostname(), "0951", "1665",
                        prefix + "-DEMO-" + (i + 1), granted ? "allowed" : (i == 11 || i == 15) ? "disconnected" : "blocked",
                        now.minusSeconds(i * 75L).toString(), granted ? "ALLOWED" : "BLOCKED", granted);
                devices.add(device);
                if (granted) rules.add(rule(device, i + 1L, now.minusSeconds(6300)));
            }
            fileActivity = DemoFileActivity.samples(devices, now);
            for (int i = 0; i < deviceCount * 4; i++) {
                var usb = devices.get(i % deviceCount);
                int generation = i / deviceCount;
                var kind = switch (generation) {
                    case 0 -> "disconnected".equals(usb.status()) ? "DISCONNECTED" : "POLICY_APPLIED";
                    case 2 -> "DISCONNECTED";
                    default -> "CONNECTED";
                };
                var time = now.minusSeconds(75L * i);
                if ("POLICY_APPLIED".equals(kind)) {
                    var action = i < 8 || i == 12 ? ALLOW : REVOKE;
                    events.add(policyEvent(usb, i + 1L, usb.decision(), time, action, i != 9 && i != 12));
                } else {
                    events.add(usbEvent(usb, i + 1L, kind, usb.decision(), time));
                }
            }
            int revokeSamples = Math.min(4, Math.max(0, deviceCount - 8));
            var outcomes = List.of("PENDING", "FAILED", "CONFIRMED", "NOT_PRESENT");
            for (int i = 0; i < revokeSamples; i++) {
                var usb = devices.get(8 + i);
                var outcome = outcomes.get(i);
                var evidence = enforcement(usb.hash(), 6L, outcome, now);
                enforcement.computeIfAbsent(usb.endpointId(), ignored -> new ArrayList<>()).add(evidence);
                audits.add(audit(usb.endpointId(), usb.hash(), 6L, "POLICY_REVOKE",
                        "Ví dụ kiểm tra trạng thái áp dụng", now.minusSeconds(20L + i)));
            }
            for (var rule : rules) {
                audits.add(audit(rule.endpointId(), rule.fingerprintValue(), 3L + rule.id() / endpointCount,
                        "POLICY_ALLOW", "Ví dụ cấp quyền cho USB thử", Instant.parse(rule.createdAt())));
            }
            audits.add(failedAudit("POLICY_ALLOW", now.minusSeconds(600)));
            if (deviceCount >= 20) {
                audits.add(audit(id(0), "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                        5L, "POLICY_ALLOW", "Ví dụ USB không còn trong danh mục", now.minusSeconds(700)));
            }
            for (int i = audits.size(); i < (deviceCount >= 20 ? 35 : 6); i++) {
                var target = id(i % endpointCount);
                var action = i % 2 == 0 ? "ENROLLMENT_TICKET_ISSUED" : "ENDPOINT_SLOT_CREATED";
                audits.add(audit(null, target, null, action, null, now.minusSeconds(9000 + i * 35L)));
            }
        }

        private String id(int index) { return "EP-DEMO-" + prefix + "-" + (index + 1); }
        private Audit audit(String endpoint, String subject, Long version, String action, String reason, Instant time) {
            return new Audit(username, action, subject, time.toString(), endpoint, version == null ? null : subject,
                    version, reason, null, null, null, null, null, null, "SUCCEEDED", null, null);
        }

        private Audit failedAudit(String action, Instant time) {
            return new Audit(username, action, "—", time.toString(), null, null, null, null,
                    null, null, null, null, null, null, "FAILED", null, null);
        }
    }

    @Override public Session login(String username, String password) throws DesktopBackend.RequestFailure {
        session = null;
        var account = accounts.get(username);
        if (account == null || !account.password.equals(password)) throw reject(401);
        session = account;
        return new Session(username);
    }

    @Override public void logout() { session = null; }
    @Override public void discardSession() { logout(); }

    @Override public void changeCredentials(CredentialChange change) throws DesktopBackend.RequestFailure {
        var account = signedIn();
        if (!account.password.equals(change.currentPassword())) throw reject(422);
        String username = Objects.requireNonNullElse(change.newUsername(), account.username);
        String password = Objects.requireNonNullElse(change.newPassword(), account.password);
        boolean rename = !username.equals(account.username);
        if (change.newUsername() != null && (username.isBlank() || !username.equals(username.strip())
                || username.length() > 100 || username.codePoints().anyMatch(Character::isISOControl))) throw reject(400);
        if (change.newPassword() != null && (password.isBlank() || password.equals(account.password)
                || password.codePointCount(0, password.length()) < 12
                || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72
                || password.codePoints().anyMatch(Character::isISOControl))) throw reject(400);
        if (!rename && change.newPassword() == null) throw reject(400);
        if (rename && accounts.containsKey(username)) throw reject(409);
        accounts.remove(account.username);
        account.username = username;
        account.password = password;
        accounts.put(username, account);
        logout();
    }

    @Override public Dashboard dashboard(Instant from, Instant to) throws DesktopBackend.RequestFailure {
        var account = signedIn();
        long online = account.endpoints.values().stream().filter(e -> "ONLINE".equals(e.status())).count();
        var summary = new Summary(account.devices.size(), count(account.devices, d -> "blocked".equals(d.status())),
                count(account.devices, d -> "allowed".equals(d.status())), account.events.size(),
                count(account.devices, d -> "blocked".equals(d.status()) && within(d.detectedAt(), from, to, false)));
        return new Dashboard(summary, new EndpointCounts(online, account.endpoints.size() - online),
                events(0, Map.of()).content());
    }

    @Override public Page<Endpoint> endpoints(int page, String search, String status, DateRange dates) throws DesktopBackend.RequestFailure {
        return page(page, signedIn().endpoints.values().stream()
                .filter(e -> equal(status, e.status().toLowerCase(Locale.ROOT)))
                .filter(e -> within(e.lastSeen(), dates))
                .filter(e -> matches(search, e.hostname(), e.endpointId(), e.ipAddress(),
                        e.operatingSystem(), e.currentUser())).toList());
    }

    @Override public Endpoint endpoint(String id) throws DesktopBackend.RequestFailure {
        var endpoint = signedIn().endpoints.get(id);
        if (endpoint == null) throw reject(404);
        return endpoint;
    }

    @Override public EndpointDetail endpointDetail(String id) throws DesktopBackend.RequestFailure {
        var endpoint = endpoint(id);
        var revisions = new LinkedHashMap<String, Enforcement>();
        for (var report : session.enforcement.getOrDefault(id, List.of())) revisions.put(report.hash(), report);
        for (var rule : session.rules) {
            if (id.equals(rule.endpointId())) revisions.remove(rule.fingerprintValue());
        }
        return new EndpointDetail(endpoint, List.copyOf(revisions.values()));
    }

    @Override public Page<Device> devices(int page, String search, String endpoint, String status, Long deviceId, DateRange dates)
            throws DesktopBackend.RequestFailure {
        var account = signedIn();
        return page(page, account.devices.stream()
                .filter(d -> equal(endpoint, d.endpointId()) && equal(status, d.status()))
                .filter(d -> deviceId == null || deviceId.equals(d.usbDeviceId()))
                .filter(d -> within(d.detectedAt(), dates))
                .filter(d -> matches(search, searchableColumns(d.name(), d.vendorId(), d.productId(),
                        modelKey(d.vendorId(), d.productId()), d.serialNumber(), d.endpointId(), d.endpointName(), d.hash())))
                .sorted(Comparator.comparing((Device d) -> Instant.parse(d.detectedAt())).reversed()).toList());
    }

    @Override public Page<Rule> whitelist(int page, String search, String endpoint, String hash, DateRange dates)
            throws DesktopBackend.RequestFailure {
        var account = signedIn();
        return page(page, account.rules.stream().filter(r -> equal(endpoint, r.endpointId()))
                .filter(r -> hash.isEmpty() || hash.equals(r.fingerprintValue()))
                .filter(r -> within(r.createdAt(), dates))
                .filter(r -> matches(search, searchableColumns(r.name(), r.endpointId(), r.endpointName(),
                        r.fingerprintValue(), r.vendorId(), r.productId(), modelKey(r.vendorId(), r.productId()), r.serial())))
                .sorted(Comparator.comparing((Rule r) -> Instant.parse(r.createdAt())).reversed()).toList());
    }

    @Override public Page<Event> events(int page, Map<String, String> filters) throws DesktopBackend.RequestFailure {
        return page(page, signedIn().events.stream()
                .filter(e -> equal(get(filters, "endpointId"), e.endpointId()))
                .filter(e -> matches(get(filters, "endpoint"), e.endpointId(), e.hostname()))
                .filter(e -> get(filters, "deviceId").isEmpty() || matchesDeviceId(get(filters, "deviceId"), e))
                .filter(e -> matchesEventDevice(get(filters, "device"), e))
                .filter(e -> equal(get(filters, "linuxUsername"), e.linuxUsername()))
                .filter(e -> matches(get(filters, "username"), e.linuxUsername()))
                .filter(e -> matchesEventSearch(get(filters, "q"), e))
                .filter(e -> matchesEventType(get(filters, "eventType"), e))
                .filter(e -> matchesEventResult(get(filters, "outcome"), e) && equal(get(filters, "decision"), e.decision()))
                .filter(e -> within(e.occurredAt(), instant(filters, "from"), instant(filters, "to"), true))
                .sorted(Comparator.comparing((Event e) -> Instant.parse(e.occurredAt())).thenComparing(Event::id).reversed()).toList());
    }

    @Override public Event event(long id) throws DesktopBackend.RequestFailure {
        return signedIn().events.stream().filter(e -> e.id() == id).findFirst().orElseThrow(() -> reject(404));
    }

    @Override public Page<FileActivity> fileActivity(int page, Map<String, String> filters) throws DesktopBackend.RequestFailure {
        var account = signedIn();
        String query = get(filters, "q");
        String hash = get(filters, "deviceHash");
        Instant from = instant(filters, "from");
        Instant to = instant(filters, "to");
        return page(page, fileActivityHistory(account).stream()
                .filter(r -> equal(get(filters, "endpointId"), r.endpointId()))
                .filter(r -> "UNKNOWN".equals(hash) ? r.deviceHash() == null : equal(hash, r.deviceHash()))
                .filter(r -> equal(get(filters, "direction"), r.direction()))
                .filter(r -> equal(get(filters, "state"), r.state()))
                .filter(r -> within(r.occurredAt(), from, to, true))
                .filter(r -> matches(query, r.fileName(), r.endpointId(), r.endpointName(), r.deviceName(), r.linuxUsername())
                        || r.children().stream().anyMatch(child -> matches(query, child.fileName())))
                .sorted(Comparator.comparing((FileActivity r) -> Instant.parse(r.occurredAt()))
                        .thenComparing(FileActivity::id).reversed()).toList());
    }

    @Override public FileActivity fileActivityDetail(long id) throws DesktopBackend.RequestFailure {
        return fileActivityHistory(signedIn()).stream().filter(r -> r.id() == id).findFirst().orElseThrow(() -> reject(404));
    }

    @Override public List<LiveFileActivity> fileActivityLive(String endpointId) throws DesktopBackend.RequestFailure {
        var account = signedIn();
        var now = clock.instant();
        return DemoFileActivity.live(account.devices, liveStarted(account, now), now).stream()
                .filter(item -> equal(endpointId, item.endpointId())).toList();
    }

    private List<FileActivity> fileActivityHistory(Account account) {
        var now = clock.instant();
        return DemoFileActivity.history(account.fileActivity, account.devices, liveStarted(account, now), now);
    }

    private static Instant liveStarted(Account account, Instant now) {
        if (account.liveStarted == null) account.liveStarted = now;
        return account.liveStarted;
    }

    @Override public FileMonitorRevision setFileMonitor(String id, boolean enabled, String reason, long revision, UUID operation)
            throws DesktopBackend.RequestFailure {
        String action = enabled ? "FILE_MONITOR_ENABLED" : "FILE_MONITOR_DISABLED";
        var e = forMutation(id, revision, action);
        if (Boolean.valueOf(enabled).equals(e.fileMonitorEnabled())) return new FileMonitorRevision(enabled, revision);
        long next = revision + 1;
        session.endpoints.put(id, new Endpoint(id, e.hostname(), e.ipAddress(), e.operatingSystem(),
                e.currentUser(), e.status(), e.lastSeen(), next, e.appliedPolicyVersion(), e.usbGuardStatus(),
                e.usbGuardCheckedAt(), e.usbGuardStale(), enabled, e.fileMonitorReported()));
        session.audits.add(new Audit(session.username, action, id, clock.instant().toString(), id, null, next, reason,
                null, null, null, null, null, null, "SUCCEEDED", e.hostname(), null));
        return new FileMonitorRevision(enabled, next);
    }

    @Override public Page<Audit> audit(int page) throws DesktopBackend.RequestFailure {
        var account = signedIn();
        return page(page, account.audits.stream().sorted(Comparator.comparing((Audit a) -> Instant.parse(a.occurredAt())).reversed()).map(a -> {
            var endpoint = account.endpoints.get(auditEndpointId(a));
            String deviceName = a.deviceHash() == null ? null : account.devices.stream()
                    .filter(d -> a.deviceHash().equals(d.hash()))
                    .map(Device::name).filter(Objects::nonNull)
                    .findFirst().orElse(null);
            var result = account.enforcement.getOrDefault(a.endpointId(), List.of()).stream()
                    .filter(e -> Objects.equals(a.policyVersion(), e.revokeRevision()) && e.hash().equals(a.deviceHash()))
                    .findFirst().orElse(null);
            return new Audit(a.actorUsername(), a.action(), a.targetId(), a.occurredAt(), a.endpointId(), a.deviceHash(),
                    a.policyVersion(), a.reason(),
                    a.policyVersion() == null || endpoint == null || a.action().startsWith("FILE_MONITOR_")
                            ? null : endpoint.appliedPolicyVersion(),
                    result == null ? null : result.status(), result == null ? null : result.receivedAt(),
                    result == null ? null : result.matched(), result == null ? null : result.verified(),
                    result == null ? null : result.failure(), a.outcome(),
                    endpoint == null ? null : endpoint.hostname(), deviceName);
        }).toList());
    }

    @Override public void allow(String endpointId, long deviceId, String reason, long revision, UUID operation)
            throws DesktopBackend.RequestFailure {
        var endpoint = forMutation(endpointId, revision, "POLICY_ALLOW");
        var device = device(endpointId, deviceId);
        if (Boolean.TRUE.equals(device.whitelisted())) return;
        var now = clock.instant();
        session.rules.add(rule(device, ++session.sequence, now));
        replaceDevice(device, device.status(), device.decision(), true, device.detectedAt());
        boolean applied = usbGuardAvailable(endpoint);
        advance(endpoint, applied);
        if ("ONLINE".equals(endpoint.status())) {
            session.events.add(policyEvent(device, ++session.sequence, device.decision(), now, ALLOW, applied));
        }
        session.audits.add(session.audit(endpointId, device.hash(), revision + 1, "POLICY_ALLOW", reason, now));
    }

    @Override public void revoke(String endpointId, long ruleId, String reason, long revision, UUID operation)
            throws DesktopBackend.RequestFailure {
        var endpoint = forMutation(endpointId, revision, "POLICY_REVOKE");
        var rule = session.rules.stream().filter(r -> r.id() == ruleId && endpointId.equals(r.endpointId()))
                .findFirst().orElseThrow(() -> reject(404));
        var device = session.devices.stream().filter(d -> endpointId.equals(d.endpointId())
                && rule.fingerprintValue().equals(d.hash())).findFirst().orElseThrow(() -> reject(404));
        session.rules.remove(rule);
        var now = clock.instant();
        boolean online = "ONLINE".equals(endpoint.status());
        boolean applied = usbGuardAvailable(endpoint);
        boolean present = !"disconnected".equals(device.status());
        boolean confirmed = applied && present;
        String decision = confirmed ? "BLOCKED" : device.decision();
        replaceDevice(device, confirmed ? "blocked" : device.status(), decision,
                false, confirmed ? now.toString() : device.detectedAt());
        if (online) session.events.add(policyEvent(device, ++session.sequence, decision, now, REVOKE, applied));
        String outcome = !online ? "PENDING" : !applied ? "FAILED" : present ? "CONFIRMED" : "NOT_PRESENT";
        session.enforcement.computeIfAbsent(endpointId, ignored -> new ArrayList<>()).add(enforcement(
                device.hash(), revision + 1, outcome, now));
        advance(endpoint, applied);
        session.audits.add(session.audit(endpointId, device.hash(), revision + 1, "POLICY_REVOKE", reason, now));
    }

    @Override public Slot allocateSlot(UUID installation, String hostname) throws DesktopBackend.RequestFailure {
        var account = signedIn();
        if (!account.installations.add(installation)) throw reject(409);
        String id = account.id(account.endpoints.size());
        account.endpoints.put(id, new Endpoint(id, hostname, null, null, null, "OFFLINE",
                null, 1L, 0L, null, null, true, true, null));
        account.audits.add(account.audit(null, id, null, "ENDPOINT_SLOT_CREATED", null, clock.instant()));
        return new Slot(id);
    }

    @Override public Ticket issueTicket(String id) throws DesktopBackend.RequestFailure {
        endpoint(id);
        session.audits.add(session.audit(null, id, null, "ENROLLMENT_TICKET_ISSUED", null, clock.instant()));
        return new Ticket(clock.instant().plusSeconds(900).toString(), "DEMO-ONLY");
    }

    @Override public void revokeCredential(String id) throws DesktopBackend.RequestFailure {
        var endpoint = endpoint(id);
        session.endpoints.put(id, new Endpoint(id, endpoint.hostname(), endpoint.ipAddress(), endpoint.operatingSystem(),
                null, "OFFLINE", endpoint.lastSeen(), endpoint.policyVersion(), 0L, endpoint.usbGuardStatus(),
                endpoint.usbGuardCheckedAt(), true, endpoint.fileMonitorEnabled(), null));
        session.audits.add(session.audit(null, id, null, "ENDPOINT_CREDENTIAL_REVOKED", null, clock.instant()));
    }

    private Account signedIn() throws DesktopBackend.RequestFailure {
        if (session == null) throw reject(401);
        return session;
    }

    private Endpoint forMutation(String id, long revision, String action) throws DesktopBackend.RequestFailure {
        var endpoint = endpoint(id);
        if (endpoint.policyVersion() != revision) {
            session.audits.add(session.failedAudit(action, clock.instant()));
            throw reject(409);
        }
        return endpoint;
    }

    private Device device(String endpoint, long id) throws DesktopBackend.RequestFailure {
        return session.devices.stream().filter(d -> endpoint.equals(d.endpointId()) && d.usbDeviceId() == id)
                .findFirst().orElseThrow(() -> reject(404));
    }

    static boolean usbGuardAvailable(Endpoint endpoint) {
        return "ONLINE".equals(endpoint.status()) && !endpoint.usbGuardStale()
                && ("READY".equals(endpoint.usbGuardStatus()) || "HEALTHY".equals(endpoint.usbGuardStatus())
                || "OK".equals(endpoint.usbGuardStatus()));
    }

    private void advance(Endpoint e, boolean applied) {
        long revision = e.policyVersion() + 1;
        session.endpoints.put(e.endpointId(), new Endpoint(e.endpointId(), e.hostname(), e.ipAddress(), e.operatingSystem(),
                e.currentUser(), e.status(), e.lastSeen(), revision, applied ? revision : e.appliedPolicyVersion(),
                e.usbGuardStatus(), e.usbGuardCheckedAt(), e.usbGuardStale(), e.fileMonitorEnabled(), e.fileMonitorReported()));
    }

    private void replaceDevice(Device before, String status, String decision, Boolean granted, String time) {
        session.devices.set(session.devices.indexOf(before), new Device(before.usbDeviceId(), before.hash(), before.name(),
                before.endpointId(), before.endpointName(), before.vendorId(), before.productId(), before.serialNumber(),
                status, time, decision, granted));
    }

    private static Rule rule(Device d, long id, Instant when) {
        return new Rule(id, d.endpointId(), d.endpointName(), d.hash(), d.name(), d.vendorId(), d.productId(),
                d.serialNumber(), when.toString());
    }

    private static Event usbEvent(Device d, long id, String kind, String decision, Instant time) {
        return usbEvent(d, id, kind, decision, time, null);
    }

    private static Event policyEvent(Device d, long id, String decision, Instant time,
                                     DemoPolicyApplication.Action action, boolean succeeded) {
        return usbEvent(d, id, "POLICY_APPLIED", decision, time, new DemoPolicyApplication(action, succeeded));
    }

    private static Event usbEvent(Device d, long id, String kind, String decision, Instant time,
                                  DemoPolicyApplication demoPolicy) {
        return new Event(id, d.endpointId(), d.endpointName(), "lab-user", 1000L, "demo-session", "wayland", "seat0",
                new EventDevice(d.name(), d.hash(), d.vendorId(), d.productId(), d.serialNumber()), kind, decision,
                "BLOCKED".equals(decision) && demoPolicy == null ? "USB_POLICY_BLOCKED" : null,
                time.toString(), time.toString(), d.usbDeviceId(), null, false, demoPolicy);
    }

    private static Enforcement enforcement(String hash, long revision, String outcome, Instant time) {
        boolean pending = "PENDING".equals(outcome);
        boolean confirmed = "CONFIRMED".equals(outcome);
        return new Enforcement(hash, revision, outcome, pending ? null : time.toString(),
                pending ? null : time.plusSeconds(120).toString(), pending ? null : confirmed ? 1 : 0,
                pending ? null : confirmed ? 1 : 0, "FAILED".equals(outcome) ? "BACKEND_UNAVAILABLE" : null);
    }

    private static DesktopBackend.RequestFailure reject(int status) { return new DesktopBackend.RequestFailure(status); }
    private static <T> long count(List<T> values, Predicate<T> predicate) { return values.stream().filter(predicate).count(); }
    private static String get(Map<String, String> filters, String name) { return filters.getOrDefault(name, ""); }
    private static Instant instant(Map<String, String> filters, String name) {
        String value = get(filters, name);
        return value.isEmpty() ? null : Instant.parse(value);
    }
    private static boolean within(String timestamp, Instant from, Instant to, boolean inclusiveEnd) {
        var observed = Instant.parse(timestamp);
        return (from == null || !observed.isBefore(from)) && (to == null || observed.isBefore(to) || inclusiveEnd && observed.equals(to));
    }

    private static boolean within(String timestamp, DateRange dates) {
        if (dates.from() == null && dates.before() == null) return true;
        return timestamp != null && within(timestamp, dates.from(), dates.before(), false);
    }
    private static boolean equal(String filter, String value) { return filter.isEmpty() || filter.equals(value); }

    private static String searchableColumns(String... values) {
        var columns = new StringJoiner(" ");
        for (String value : values) columns.add(Objects.toString(value, ""));
        return columns.toString();
    }

    private static String modelKey(String vendor, String product) {
        return Objects.toString(vendor, "") + ":" + Objects.toString(product, "");
    }

    private static boolean matchesDeviceId(String filter, Event event) {
        try {
            long id = Long.parseLong(filter.strip());
            return id > 0 && Long.valueOf(id).equals(event.usbDeviceId());
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static boolean matchesEventDevice(String filter, Event event) {
        return matches(filter, event.device() == null ? null : event.device().name()) || matchesDeviceId(filter, event);
    }

    private static boolean matchesEventSearch(String filter, Event event) {
        String user = "UNKNOWN".equals(event.linuxUsername()) ? "Chưa xác định" : event.linuxUsername();
        String code = visibleEventCode(event);
        return matches(filter, event.endpointId(), event.hostname(), user, eventType(event), code)
                || matchesEventDevice(filter, event)
                || "POLICY_ALLOW_APPLIED".equals(code) && matches(filter, "Áp dụng Policy");
    }
    private static boolean matchesEventType(String filter, Event event) {
        return switch (filter) {
            case "DEMO_ALLOW" -> event.demoPolicy() != null && event.demoPolicy().action() == ALLOW;
            case "DEMO_REVOKE" -> event.demoPolicy() != null && event.demoPolicy().action() == REVOKE;
            default -> equal(filter, visibleEventCode(event));
        };
    }

    private static String visibleEventCode(Event event) {
        var policy = event.demoPolicy();
        if (policy == null) return event.eventType();
        if (!policy.succeeded()) return null;
        return switch (policy.action()) {
            case ALLOW -> "POLICY_ALLOW_APPLIED";
            case REVOKE -> "POLICY_REVOKE_APPLIED";
        };
    }

    private static boolean matchesEventResult(String filter, Event event) {
        if (filter.isEmpty()) return true;
        return event.demoPolicy() == null ? "CONNECTED".equals(event.eventType()) && filter.equals(event.decision())
                : filter.equals(event.demoPolicy().succeeded() ? "SUCCEEDED" : "FAILED");
    }

    private static boolean matches(String filter, String... values) {
        return filter.isBlank() || Arrays.stream(values).filter(Objects::nonNull)
                .anyMatch(v -> v.toLowerCase(Locale.ROOT).contains(filter.strip().toLowerCase(Locale.ROOT)));
    }
    private static <T> Page<T> page(int index, List<T> rows) {
        int start = (int) Math.min((long) index * PAGE_SIZE, rows.size());
        return new Page<>(rows.subList(start, Math.min(start + PAGE_SIZE, rows.size())), index, PAGE_SIZE, rows.size());
    }
    @Override public void close() { logout(); }
}
