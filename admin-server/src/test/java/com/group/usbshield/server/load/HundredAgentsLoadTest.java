package com.group.usbshield.server.load;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.group.usbshield.server.IsolatedPostgresDb;
import com.group.usbshield.server.TestPostgresSchemas;
import com.group.usbshield.server.UsbShieldServerApplication;
import com.group.usbshield.server.WorkspaceTestData;
import com.group.usbshield.server.agentapi.EnrollmentService;
import com.group.usbshield.server.agentapi.dto.AgentEnrollmentRequest;
import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.auth.AdminProvisioningService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

@Tag("load")
@EnabledIfSystemProperty(named = "usbshield.load", matches = "true")
@IsolatedPostgresDb
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HundredAgentsLoadTest {
    private static final int AGENTS = 100;
    private static final int USB_PER_AGENT = 20;
    private static final int HISTORY_EVENTS = 200_000;
    private static final int REPLAY_PER_AGENT = 500;
    private static final long DURATION = SECONDS.toNanos(120);
    private static final long STOP_MUTATIONS = SECONDS.toNanos(100);
    private static final long RESTART_AT = SECONDS.toNanos(30);
    private static final long RECOVERY_GRACE = SECONDS.toNanos(30);
    private static final long HEARTBEAT = SECONDS.toNanos(5);
    private static final long VERIFY_POLICY = SECONDS.toNanos(60);
    private static final long CAPTURE_EVENT = SECONDS.toNanos(10);
    private static final int ACTIVITY_BATCH = 20;
    private static final long LIVE_INTERVAL = SECONDS.toNanos(2);
    private static final String LIVE_ROUTE = "/file-activity/live";
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(5);
    private static final String EVENT_PREFIX = "f5000000-";
    private static final String USER = "scale-test-admin";

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        TestPostgresSchemas.register(registry, HundredAgentsLoadTest.class);
        registry.add("server.address", () -> "127.0.0.1");
        registry.add("logging.level.com.group.usbshield.server", () -> "WARN");
    }

    @Autowired ServletWebServerApplicationContext central;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AdminProvisioningService provisioning;
    @Autowired EnrollmentService enrollment;

    private final ConcurrentLinkedQueue<Long> heartbeatTimes = new ConcurrentLinkedQueue<>();
    private final Map<String, ConcurrentLinkedQueue<Long>> adminTimes = Map.of(
            "/device-states", new ConcurrentLinkedQueue<>(),
            "/dashboard/summary", new ConcurrentLinkedQueue<>(),
            "/events", new ConcurrentLinkedQueue<>(),
            "/file-activity", new ConcurrentLinkedQueue<>(),
            LIVE_ROUTE, new ConcurrentLinkedQueue<>());
    private final Set<String> generated = ConcurrentHashMap.newKeySet();
    private final Set<String> accepted = ConcurrentHashMap.newKeySet();
    private final Set<UUID> generatedActivity = ConcurrentHashMap.newKeySet();
    private final Set<UUID> acceptedActivity = ConcurrentHashMap.newKeySet();
    private final Map<String, LongAdder> adminRecoverySamples = new ConcurrentHashMap<>();
    private final Set<String> liveAgents = ConcurrentHashMap.newKeySet();
    private final AtomicInteger peakLiveItems = new AtomicInteger();
    private final Map<String, Long> acknowledgedBeforeDeadline = new ConcurrentHashMap<>();
    private final LongAdder agentRequests = new LongAdder();
    private final LongAdder unavailable = new LongAdder();
    private final LongAdder invalidStatuses = new LongAdder();
    private final LongAdder failedTransports = new LongAdder();
    private final LongAdder allows = new LongAdder();
    private final LongAdder revokes = new LongAdder();
    private final ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean outage = new AtomicBoolean();
    private final AtomicInteger restartGeneration = new AtomicInteger();
    private volatile long resumedAt = Long.MIN_VALUE;
    private URI origin;
    private long startedAt;

    @Test
    void hundredAgentsMaintainTelemetryAndConvergeAfterCentralRestart() throws Exception {
        String password = WorkspaceTestData.digest(UUID.randomUUID().toString());
        provisioning.create(USER, password);
        AdminIdentity admin = adminIdentity();
        List<Agent> agents = enroll(admin);
        seedHistory(admin.workspaceId(), agents);
        // Start at the current schema for JPA. Use the same observation view and order as the V12 backfill.
        jdbc.update("""
                INSERT INTO usb_device_states (workspace_id, endpoint_id, identity_key, usb_device_id,
                    event_type, decision, occurred_at, ingest_order, event_hostname)
                SELECT DISTINCT ON (workspace_id, endpoint_id, identity_key)
                    workspace_id, endpoint_id, identity_key, usb_device_id,
                    event_type, decision, occurred_at, ingest_order, event_hostname
                FROM usb_device_observations WHERE workspace_id=?
                ORDER BY workspace_id, endpoint_id, identity_key, occurred_at DESC, ingest_order DESC
                """, admin.workspaceId());
        jdbc.execute("ANALYZE usb_device_states");
        ObjectNode fileActivityTemplate;
        try (var records = new java.io.BufferedReader(new java.io.InputStreamReader(
                getClass().getResourceAsStream("/file-activity/helper-records.jsonl"), java.nio.charset.StandardCharsets.UTF_8))) {
            fileActivityTemplate = (ObjectNode) json.readTree(records.lines().skip(5).findFirst().orElseThrow());
        }

        Map<String, Object> restartedProperties = restartedProperties();
        ServletWebServerApplicationContext live = startServer(restartedProperties);
        int port = live.getWebServer().getPort();
        origin = URI.create("http://127.0.0.1:" + port);
        var workers = Executors.newVirtualThreadPerTaskExecutor();
        List<Future<?>> tasks = new ArrayList<>();
        ServletWebServerApplicationContext restarted = null;
        try (var agentHttp = http(false); var adminHttp = http(true)) {
            var operator = new Operator(adminHttp, password);
            operator.signIn();
            startedAt = System.nanoTime();
            for (Agent agent : agents) {
                tasks.add(workers.submit(() -> runAgent(agentHttp, agent)));
                tasks.add(workers.submit(() -> runFileActivity(agentHttp, agent, fileActivityTemplate)));
                tasks.add(workers.submit(() -> runLiveActivity(agentHttp, agent)));
            }
            tasks.add(workers.submit(() -> operate(operator, agents)));

            sleepUntil(startedAt + RESTART_AT);
            outage.set(true);
            live.close();
            Thread.sleep(Duration.ofSeconds(10));
            restartedProperties.put("server.port", port);
            restarted = startServer(restartedProperties);
            resumedAt = System.nanoTime();
            restartGeneration.incrementAndGet();
            outage.set(false);
            for (var task : tasks) task.get(140, TimeUnit.SECONDS);

            JdbcTemplate current = restarted.getBean(JdbcTemplate.class);
            assertAcceptance(current, admin.workspaceId());
        } finally {
            workers.shutdownNow();
            workers.awaitTermination(10, TimeUnit.SECONDS);
            if (restarted != null) restarted.close();
            if (live.isActive()) live.close();
        }
    }

    private static ServletWebServerApplicationContext startServer(Map<String, Object> properties) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(UsbShieldServerApplication.class)
                .initializers(context -> context.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("scale100Measured", Map.copyOf(properties))))
                .run("--logging.level.com.group.usbshield.server=WARN");
    }

    private Map<String, Object> restartedProperties() {
        Map<String, Object> values = new HashMap<>();
        for (String key : List.of("spring.datasource.url", "spring.datasource.hikari.jdbc-url",
                "spring.datasource.username", "spring.datasource.hikari.username", "spring.datasource.password",
                "spring.datasource.hikari.password", "spring.datasource.hikari.schema",
                "spring.jpa.properties.hibernate.default_schema", "spring.flyway.url", "spring.flyway.user",
                "spring.flyway.password", "spring.flyway.default-schema", "spring.flyway.schemas")) {
            values.put(key, central.getEnvironment().getRequiredProperty(key));
        }
        values.put("server.address", "127.0.0.1");
        values.put("server.port", 0);
        values.put("spring.flyway.create-schemas", false);
        values.put("logging.level.com.group.usbshield.server", "WARN");
        return values;
    }

    private AdminIdentity adminIdentity() {
        return jdbc.queryForObject("""
                SELECT a.id, w.id AS workspace_id FROM admin_users a JOIN workspaces w ON w.owner_admin_id = a.id
                WHERE a.username = ?
                """, (rs, row) -> new AdminIdentity(rs.getLong("id"), rs.getLong("workspace_id"), USER), USER);
    }

    private List<Agent> enroll(AdminIdentity admin) {
        List<Agent> result = new ArrayList<>();
        for (int i = 0; i < AGENTS; i++) {
            String hostname = "scale-test-" + i;
            UUID installation = UUID.randomUUID();
            var slot = enrollment.createSlot(admin, installation, hostname);
            var ticket = enrollment.issue(admin, slot.endpointId());
            var claim = enrollment.claim(AgentEnrollmentRequest.builder().hostname(hostname)
                    .installationId(installation).machineId(UUID.randomUUID().toString()).requestId(UUID.randomUUID())
                    .enrollmentToken(ticket.enrollmentToken()).agentToken(WorkspaceTestData.digest(UUID.randomUUID().toString()))
                    .build());
            result.add(new Agent(i, claim.getEndpointId(), claim.getAgentToken(), hostname));
        }
        return result;
    }

    private void seedHistory(long workspace, List<Agent> agents) {
        List<Object[]> usb = new ArrayList<>();
        for (int i = 0; i < AGENTS * USB_PER_AGENT; i++) usb.add(new Object[]{workspace, hash(i)});
        jdbc.batchUpdate("""
                INSERT INTO usb_devices (workspace_id, device_hash, vendor_id, product_id, device_name, created_at)
                VALUES (?, ?, '0951', '1665', 'Synthetic load USB', current_timestamp)
                """, usb);
        for (Agent agent : agents) {
            int first = agent.index * USB_PER_AGENT;
            agent.deviceId = jdbc.queryForObject("SELECT id FROM usb_devices WHERE workspace_id = ? AND device_hash = ?",
                    Long.class, workspace, hash(first));
            jdbc.update("""
                    INSERT INTO usb_events (workspace_id, endpoint_id, event_id, usb_device_id, linux_username,
                        event_type, decision, occurred_at, received_at)
                    SELECT ?, ?, md5(? || ':' || row_number)::uuid::text, d.id, 'UNKNOWN', 'CONNECTED', 'BLOCKED',
                        current_timestamp - make_interval(secs => 3600 + row_number), current_timestamp
                    FROM generate_series(0, ? - 1) AS row_number
                    JOIN usb_devices d ON d.workspace_id = ? AND
                        d.device_hash = 'scale-usb-' || (? + mod(row_number, ?))
                    """, workspace, agent.id, agent.hostname, HISTORY_EVENTS / AGENTS, workspace, first, USB_PER_AGENT);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM usb_events WHERE workspace_id = ?", Long.class, workspace))
                .isEqualTo(HISTORY_EVENTS);
    }

    private void runAgent(HttpClient client, Agent agent) {
        var random = new SplittableRandom(agent.index);
        long offset = TimeUnit.MILLISECONDS.toNanos(random.nextLong(5_001));
        long heartbeatAt = startedAt + offset;
        long captureAt = startedAt + offset + CAPTURE_EVENT;
        long lastPull = startedAt - VERIFY_POLICY;
        long revision = 0;
        long nextSend = heartbeatAt;
        int failures = 0;
        int drainCount = 0;
        int sequence = 0;
        boolean replayAdded = false;
        ArrayDeque<Telemetry> spool = new ArrayDeque<>();
        try {
            while (System.nanoTime() - startedAt < DURATION) {
                long now = System.nanoTime();
                if (!replayAdded && now - startedAt >= RESTART_AT) {
                    for (int n = 0; n < REPLAY_PER_AGENT; n++) enqueue(agent, ++sequence, spool);
                    replayAdded = true;
                }
                while (now >= captureAt) {
                    enqueue(agent, ++sequence, spool);
                    captureAt += CAPTURE_EVENT;
                }
                if (now >= Math.max(heartbeatAt, agent.retryNotBefore.get())) {
                    var reply = agentRequest(client, agent, "POST", "/heartbeat",
                            Map.of("endpointId", agent.id, "currentPolicyVersion", revision), true);
                    if (reply.ok()) {
                        failures = 0;
                        drainCount = 0;
                        heartbeatAt = System.nanoTime() + HEARTBEAT;
                        long desired = reply.body().path("serverPolicyVersion").asLong();
                        if (desired > revision || !acknowledgedBeforeDeadline.containsKey(agent.id)
                                || now - lastPull >= VERIFY_POLICY) {
                            var policy = agentRequest(client, agent, "GET", "/policy", null, false);
                            if (policy.ok()) {
                                long version = policy.body().path("policyVersion").asLong();
                                if (version != revision || !acknowledgedBeforeDeadline.containsKey(agent.id)) {
                                    var ack = agentRequest(client, agent, "POST", "/policy/ack",
                                            Map.of("appliedPolicyVersion", version), false);
                                    if (ack.ok() && withinWorkload(System.nanoTime())) {
                                        revision = version;
                                        acknowledgedBeforeDeadline.put(agent.id, version);
                                    }
                                }
                                lastPull = now;
                            }
                        }
                    } else {
                        long maxMillis = Math.min(60_000, 5_000L << Math.min(failures++, 4));
                        long jitter = TimeUnit.MILLISECONDS.toNanos(random.nextLong(maxMillis + 1));
                        long delay = Math.max(jitter, reply.retryAfter());
                        heartbeatAt = System.nanoTime() + delay;
                        nextSend = heartbeatAt;
                    }
                }
                boolean canDrain = !spool.isEmpty() && drainCount < 200;
                long sendAt = Math.max(nextSend, agent.retryNotBefore.get());
                long nextHeartbeat = Math.max(heartbeatAt, agent.retryNotBefore.get());
                if (canDrain && System.nanoTime() >= sendAt && System.nanoTime() < nextHeartbeat) {
                    var head = spool.getFirst();
                    drainCount++;
                    var reply = agentRequest(client, agent, "POST", "/events", head.body(), false);
                    if (reply.ok()) {
                        accepted.add(head.id());
                        spool.removeFirst();
                    } else {
                        nextSend = Math.max(heartbeatAt, System.nanoTime() + reply.retryAfter());
                    }
                } else {
                    sleepUntil(Math.min(Math.min(captureAt, nextHeartbeat), canDrain ? sendAt : Long.MAX_VALUE));
                }
            }
        } catch (Exception failure) {
            errors.add("Agent workload exception: " + failure.getClass().getSimpleName());
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private void runFileActivity(HttpClient client, Agent agent, ObjectNode template) {
        long spread = TimeUnit.MILLISECONDS.toNanos(new SplittableRandom(agent.index).nextLong(5_001));
        long captureAt = startedAt + spread + CAPTURE_EVENT;
        long sendAt = captureAt;
        long sequence = 0;
        var pending = new ArrayDeque<com.fasterxml.jackson.databind.node.ArrayNode>();
        try {
            while (withinWorkload(System.nanoTime())) {
                long now = System.nanoTime();
                while (captureAt <= now && captureAt - startedAt < DURATION) {
                    var batch = json.createArrayNode();
                    for (int i = 0; i < ACTIVITY_BATCH; i++) {
                        UUID id = new UUID(0xf510000000000000L + agent.index, ++sequence);
                        var entry = batch.addObject().put("deviceHash", hash(agent.index * USB_PER_AGENT));
                        entry.set("record", template.deepCopy().put("eventId", id.toString())
                                .put("occurredAt", Instant.now().toString()));
                        generatedActivity.add(id);
                    }
                    pending.addLast(batch);
                    captureAt += CAPTURE_EVENT;
                }
                if (pending.isEmpty()) {
                    if (captureAt - startedAt >= DURATION) return;
                    sleepUntil(captureAt);
                    continue;
                }
                long next = Math.max(sendAt, agent.retryNotBefore.get());
                if (now < next) {
                    sleepUntil(Math.min(Math.min(next, captureAt > now ? captureAt : Long.MAX_VALUE), startedAt + DURATION));
                    continue;
                }
                var batch = pending.getFirst();
                var reply = agentRequest(client, agent, "POST", "/file-activity", batch, false);
                if (reply.ok()) {
                    if (reply.body().size() != ACTIVITY_BATCH) throw new IOException("Invalid file activity response size");
                    for (int i = 0; i < ACTIVITY_BATCH; i++) {
                        var receipt = reply.body().get(i);
                        var id = batch.get(i).path("record").path("eventId").asText();
                        if (!id.equals(receipt.path("eventId").asText()) ||
                                !Set.of("ACCEPTED", "DUPLICATE").contains(receipt.path("result").asText())) {
                            throw new IOException("File activity record was not accepted");
                        }
                        acceptedActivity.add(UUID.fromString(id));
                    }
                    pending.removeFirst();
                } else {
                    sendAt = System.nanoTime() + Math.max(reply.retryAfter(), SECONDS.toNanos(1));
                }
            }
        } catch (Exception failure) {
            errors.add("File activity workload exception: " + failure.getClass().getSimpleName());
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private void enqueue(Agent agent, int seq, ArrayDeque<Telemetry> spool) {
        String id = new UUID(0xf500000000000000L + agent.index, seq).toString();
        var device = Map.of("hash", hash(agent.index * USB_PER_AGENT), "vendorId", "0951",
                "productId", "1665", "name", "Synthetic load USB");
        spool.addLast(new Telemetry(id, Map.of("endpointId", agent.id, "eventId", id, "eventType", "CONNECTED",
                "decision", "BLOCKED", "occurredAt", Instant.now().toString(), "device", device)));
        generated.add(id);
    }

    private void runLiveActivity(HttpClient client, Agent agent) {
        long spread = new SplittableRandom(agent.index).nextLong(LIVE_INTERVAL);
        var started = Instant.now();
        try {
            for (long tick = spread; tick < DURATION; tick += LIVE_INTERVAL) {
                sleepUntil(startedAt + tick);
                if (!withinWorkload(System.nanoTime())) break;
                if (outage.get()) continue;
                long generation = 1 + tick / LIVE_INTERVAL;
                var body = json.createObjectNode().put("generation", generation);
                var items = body.putArray("items");
                for (int index = 0; index <= agent.index % 2; index++) {
                    items.addObject()
                            .put("transferId", new UUID(0x2a5b000000000000L + agent.index, index + 1).toString())
                            .put("direction", index == 0 ? "HOST_TO_USB" : "USB_TO_HOST")
                            .put("fileName", "synthetic-copy-" + index).put("bytesDone", generation * 10_000)
                            .put("bytesTotal", 1_000_000).put("startedAt", started.toString())
                            .put("updatedAt", Instant.now().toString()).put("deviceHash", hash(agent.index * USB_PER_AGENT));
                }
                if (agentRequest(client, agent, "POST", LIVE_ROUTE, body, false).ok()) liveAgents.add(agent.id);
            }
        } catch (Exception failure) {
            errors.add("Live file activity workload exception: " + failure.getClass().getSimpleName());
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private Reply agentRequest(HttpClient client, Agent agent, String method, String route,
                               Object body, boolean heartbeat) throws InterruptedException {
        long began = System.nanoTime();
        if (!withinWorkload(began) || began < agent.retryNotBefore.get()) return new Reply(false, null, 0);
        boolean plannedInterruption = outage.get();
        agentRequests.increment();
        try {
            var request = request("/api/agent" + route, method, body)
                    .header("X-USBShield-Protocol", "2")
                    .header("X-Endpoint-Id", agent.id).header("X-Agent-Token", agent.token);
            if ("GET".equals(method) && "/policy".equals(route)) {
                request.header("X-USBShield-Revoke", "1").header("X-USBShield-Enforcement", "1");
            }
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (LIVE_ROUTE.equals(route) && response.statusCode() == 204) return new Reply(true, null, 0);
            if (!LIVE_ROUTE.equals(route) && response.statusCode() == 200) {
                if (heartbeat && measured(began, plannedInterruption)) heartbeatTimes.add(System.nanoTime() - began);
                return new Reply(true, json.readTree(response.body()), 0);
            }
            long retry = retryAfter(response);
            if (retry > 0) agent.retryNotBefore.accumulateAndGet(System.nanoTime() + retry, Math::max);
            if (response.statusCode() == 503 && retry >= 0) {
                unavailable.increment();
                if (!inRecovery(began)) invalidStatuses.increment();
            } else {
                invalidStatuses.increment();
            }
            return new Reply(false, null, Math.max(0, retry));
        } catch (IOException failure) {
            if (!plannedInterruption && !outage.get() && !inRecovery(began)) failedTransports.increment();
            return new Reply(false, null, 0);
        }
    }

    private boolean measured(long began, boolean plannedInterruption) {
        return !plannedInterruption && !inRecovery(began);
    }

    private boolean withinWorkload(long now) {
        return now - startedAt < DURATION;
    }

    private boolean inRecovery(long began) {
        long resumed = resumedAt;
        return resumed != Long.MIN_VALUE && began >= resumed && began - resumed < RECOVERY_GRACE;
    }

    private static long retryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After").map(value -> {
            try {
                String header = value.trim();
                if (header.matches("[0-9]+")) return Duration.ofSeconds(Long.parseLong(header)).toNanos();
                Instant date = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                return Math.max(0, Duration.between(Instant.now(), date).toNanos());
            } catch (java.time.DateTimeException | NumberFormatException | ArithmeticException invalid) {
                return -1L;
            }
        }).orElse(-1L);
    }

    private void operate(Operator operator, List<Agent> agents) {
        int generation = 0;
        int cursor = 0;
        try {
            for (long tick = 0; tick < DURATION; tick += SECONDS.toNanos(2)) {
                sleepUntil(startedAt + tick);
                if (!withinWorkload(System.nanoTime())) break;
                if (outage.get()) continue;
                try {
                    if (generation != restartGeneration.get()) {
                        operator.signIn();
                        generation = restartGeneration.get();
                    }
                    if (System.nanoTime() - startedAt < STOP_MUTATIONS) {
                        Agent agent = agents.get((cursor++ / 2) % agents.size());
                        operator.change(agent);
                    }
                    operator.read("/device-states");
                    var day = Instant.now().minus(Duration.ofDays(1));
                    operator.read("/dashboard/summary?from=" + day + "&to=" + day.plus(Duration.ofDays(2)));
                    operator.read("/events");
                    operator.read("/file-activity");
                    operator.read(LIVE_ROUTE);
                } catch (IOException failure) {
                    if (!outage.get() && generation == restartGeneration.get()) failedTransports.increment();
                }
            }
        } catch (Exception failure) {
            errors.add("Admin workload exception: " + failure.getClass().getSimpleName());
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private final class Operator {
        private final HttpClient client;
        private final String password;
        private String csrf;
        private final Map<String, Long> entries = new HashMap<>();
        private final Map<String, Long> revisions = new HashMap<>();

        Operator(HttpClient client, String password) { this.client = client; this.password = password; }

        void signIn() throws IOException, InterruptedException {
            refreshCsrf();
            var request = request("/api/auth/login", "POST", Map.of("username", USER, "password", password));
            send(request.header("X-CSRF-TOKEN", csrf), 200);
            refreshCsrf();
        }

        private void refreshCsrf() throws IOException, InterruptedException {
            csrf = send(request("/api/auth/csrf", "GET", null), 200).path("token").asText();
        }

        void change(Agent agent) throws IOException, InterruptedException {
            String route = "/api/admin/endpoints/" + agent.id + "/whitelist";
            long revision = revisions.getOrDefault(agent.id, 1L);
            Long entry = entries.get(agent.id);
            Map<String, Object> command = new HashMap<>(Map.of("expectedRevision", revision,
                    "operationId", UUID.randomUUID(), "reason", "Synthetic scale policy"));
            if (entry == null) {
                command.put("usbDeviceId", agent.deviceId);
                var result = mutate(route, "POST", command, 200);
                entries.put(agent.id, result.path("id").asLong());
                allows.increment();
            } else {
                mutate(route + "/" + entry, "DELETE", command, 204);
                entries.remove(agent.id);
                revokes.increment();
            }
            revisions.put(agent.id, revision + 1);
        }

        private JsonNode mutate(String route, String method, Map<String, ?> command, int status)
                throws IOException, InterruptedException {
            return send(request(route, method, command).header("X-CSRF-TOKEN", csrf), status);
        }

        void read(String route) throws IOException, InterruptedException {
            long began = System.nanoTime();
            if (!withinWorkload(began)) return;
            var result = send(request("/api/admin" + route, "GET", null), 200);
            String resource = route.split("\\?", 2)[0];
            if (inRecovery(began)) {
                adminRecoverySamples.computeIfAbsent(resource, ignored -> new LongAdder()).increment();
            } else {
                adminTimes.get(resource).add(System.nanoTime() - began);
            }
            if (LIVE_ROUTE.equals(resource) && result.isArray()) peakLiveItems.accumulateAndGet(result.size(), Math::max);
        }

        private JsonNode send(HttpRequest.Builder request, int status) throws IOException, InterruptedException {
            var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != status) {
                invalidStatuses.increment();
                throw new IOException("Unexpected Admin status");
            }
            return json.readTree(response.body());
        }
    }

    private void assertAcceptance(JdbcTemplate current, long workspace) {
        List<String> persisted = current.queryForList("""
                SELECT event_id FROM usb_events WHERE workspace_id = ? AND event_id LIKE ?
                """, String.class, workspace, EVENT_PREFIX + "%");
        long notAcknowledged = current.queryForObject("""
                SELECT count(*) FROM endpoints WHERE workspace_id = ? AND applied_policy_version <> policy_version
                """, Long.class, workspace);
        var finalRevisions = current.query("""
                SELECT endpoint_id, policy_version FROM endpoints WHERE workspace_id = ?
                """, rows -> {
            Map<String, Long> versions = new HashMap<>();
            while (rows.next()) versions.put(rows.getString("endpoint_id"), rows.getLong("policy_version"));
            return versions;
        }, workspace);
        long missingTimelyAck = finalRevisions.entrySet().stream()
                .filter(entry -> !entry.getValue().equals(acknowledgedBeforeDeadline.get(entry.getKey()))).count();
        double p95Heartbeat = percentileMs(heartbeatTimes, 0.95);
        double p99Heartbeat = percentileMs(heartbeatTimes, 0.99);
        var p95Admin = adminTimes.entrySet().stream().collect(java.util.stream.Collectors.toMap(
                Map.Entry::getKey, e -> percentileMs(e.getValue(), 0.95)));
        var skippedAdmin = new java.util.TreeMap<String, Long>();
        adminTimes.keySet().forEach(route -> {
            var samples = adminRecoverySamples.get(route);
            skippedAdmin.put(route, samples == null ? 0L : samples.sum());
        });
        double retryRate = 100d * unavailable.sum() / Math.max(1L, agentRequests.sum());
        List<UUID> activity = current.queryForList("SELECT record_key FROM usb_file_activity WHERE workspace_id=?",
                UUID.class, workspace);
        System.out.printf("file-activity: generated=%d accepted=%d stored=%d%n",
                generatedActivity.size(), acceptedActivity.size(), activity.size());
        System.out.printf("file-activity-live: reportingAgents=%d peakItems=%d adminReads=%d%n",
                liveAgents.size(), peakLiveItems.get(), adminTimes.get(LIVE_ROUTE).size());
        System.out.printf(java.util.Locale.ROOT,
                "scale-100: heartbeat p95=%.1fms p99=%.1fms (%d), admin p95ms=%s, admin recovery samples skipped=%s, 503=%d/%d (%.2f%%), "
                        + "invalid=%d transport=%d allows=%d revokes=%d events generated=%d accepted=%d stored=%d "
                        + "pendingAck=%d missingTimelyAck=%d%n",
                p95Heartbeat, p99Heartbeat, heartbeatTimes.size(), p95Admin, skippedAdmin,
                unavailable.sum(), agentRequests.sum(), retryRate, invalidStatuses.sum(), failedTransports.sum(),
                allows.sum(), revokes.sum(),
                generated.size(), accepted.size(), persisted.size(), notAcknowledged, missingTimelyAck);
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertThat(errors).isEmpty(),
                () -> assertThat(invalidStatuses.sum()).isZero(),
                () -> assertThat(failedTransports.sum()).isZero(),
                () -> assertThat(retryRate).isLessThanOrEqualTo(1d),
                () -> assertThat(p95Heartbeat).isLessThan(500d),
                () -> assertThat(p99Heartbeat).isLessThan(2000d),
                () -> assertThat(p95Admin).allSatisfy((route, value) -> assertThat(value).as(route)
                        .isLessThan(LIVE_ROUTE.equals(route) ? 300d : 1000d)),
                () -> assertThat(liveAgents).hasSize(AGENTS),
                () -> assertThat(peakLiveItems.get()).isPositive(),
                () -> assertThat(allows.sum()).isPositive(),
                () -> assertThat(revokes.sum()).isPositive(),
                () -> assertThat(generated).hasSizeGreaterThanOrEqualTo(AGENTS * REPLAY_PER_AGENT),
                () -> assertThat(accepted.size()).isEqualTo(generated.size()),
                () -> assertThat(new HashSet<>(persisted).equals(generated)).as("stored event IDs").isTrue(),
                () -> assertThat(persisted).hasSize(generated.size()),
                () -> assertThat(generatedActivity).hasSize(AGENTS * ACTIVITY_BATCH * ((int) (DURATION / CAPTURE_EVENT) - 1)),
                () -> assertThat(acceptedActivity.equals(generatedActivity)).as("accepted file activity IDs").isTrue(),
                () -> assertThat(new HashSet<>(activity).equals(generatedActivity)).as("stored file activity IDs").isTrue(),
                () -> assertThat(activity).hasSize(generatedActivity.size()),
                () -> assertThat(finalRevisions).hasSize(AGENTS),
                () -> assertThat(notAcknowledged).isZero(),
                () -> assertThat(missingTimelyAck).as("final revision ACKs received by second 120").isZero());
    }

    private HttpRequest.Builder request(String path, String method, Object body) throws IOException {
        return HttpRequest.newBuilder(origin.resolve(path)).timeout(HTTP_TIMEOUT)
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
    }

    private static HttpClient http(boolean admin) {
        var builder = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2));
        if (admin) builder.cookieHandler(new CookieManager());
        return builder.build();
    }

    private static double percentileMs(ConcurrentLinkedQueue<Long> samples, double percentile) {
        var sorted = samples.stream().sorted().toList();
        if (sorted.isEmpty()) return Double.POSITIVE_INFINITY;
        return sorted.get((int) Math.ceil(sorted.size() * percentile) - 1) / 1_000_000d;
    }

    private static void sleepUntil(long time) throws InterruptedException {
        long remaining = time - System.nanoTime();
        if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining);
    }

    private static String hash(int index) { return "scale-usb-" + index; }

    private static final class Agent {
        private final int index;
        private final String id;
        private final String token;
        private final String hostname;
        private long deviceId;
        private final AtomicLong retryNotBefore = new AtomicLong(Long.MIN_VALUE);

        Agent(int index, String id, String token, String hostname) {
            this.index = index;
            this.id = id;
            this.token = token;
            this.hostname = hostname;
        }
    }

    private record Telemetry(String id, Map<String, ?> body) {}
    private record Reply(boolean ok, JsonNode body, long retryAfter) {}
}
