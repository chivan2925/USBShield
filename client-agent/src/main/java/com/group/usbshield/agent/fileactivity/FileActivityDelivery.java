package com.group.usbshield.agent.fileactivity;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.sync.AdminServerClient;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Drains a collector-owned persist-before-send queue without putting calls on the policy scheduler. */
@Component
@ConditionalOnProperty(name = "usbshield.agent.file-activity-enabled", havingValue = "true")
class FileActivityDelivery {
    private static final Path EXCHANGE = Path.of("/var/lib/usbshield-file-activity/exchange");
    private static final Path BINDING = Path.of("/run/usbshield-agent/file-activity-binding");
    private static final Pattern EVENT = Pattern.compile("[0-9]{19}\\.json");
    private static final Pattern ENDPOINT = Pattern.compile("[a-zA-Z0-9_-]{1,100}");
    private static final Pattern NONCE = Pattern.compile("[a-f0-9]{32}");
    private static final int MAX_EVENT = 8192;
    private static final int MAX_STATUS = 650_000;
    private static final int MAX_BATCH = 64;
    private final EndpointManager endpoints;
    private final AdminServerClient server;
    private final ObjectMapper mapper;
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(Thread.ofPlatform()
            .name("file-activity-delivery").daemon().factory());

    FileActivityDelivery(EndpointManager endpoints, AdminServerClient server, ObjectMapper mapper) {
        this.endpoints = endpoints;
        this.server = server;
        this.mapper = mapper;
    }

    @Scheduled(fixedDelay = 2000)
    void schedule() {
        if (!scheduled.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                drain(EXCHANGE);
            } catch (IOException | RuntimeException unavailable) {
                // A missing collector or unavailable queue never interrupts USB enforcement.
            } finally {
                scheduled.set(false);
            }
        });
    }

    void drain(Path exchange) throws IOException {
        EndpointRegistration registration = endpoints.getCurrentRegistration();
        if (registration == null || registration.getEndpointId() == null
                || !ENDPOINT.matcher(registration.getEndpointId()).matches() || registration.getAgentToken() == null
                || registration.getAgentToken().isBlank() || !secureDirectory(exchange)) return;
        String revision = bindingRevision(registration.getAgentToken());
        var binding = mapper.createObjectNode().put("endpointId", registration.getEndpointId()).put("revision", revision);
        var bootstrap = collectorInput(exchange.resolve("bootstrap.json"), 128);
        String nonce = bootstrap == null ? "" : bootstrap.path("nonce").asText();
        if (NONCE.matcher(nonce).matches()) {
            server.fileActivityCheckpoint(registration.getEndpointId(), registration.getAgentToken())
                    .ifPresent(sequence -> binding.put("bootstrapNonce", nonce).put("sequenceFloor", sequence));
        }
        if (endpoints.getCurrentRegistration() != registration) return;
        bind(binding);
        syncDirectory(exchange);
        boolean blocked = drainEvents(exchange, registration);
        var snapshot = envelope(exchange.resolve("snapshot.json"), MAX_STATUS);
        if (snapshot != null && snapshot.endpointId().equals(registration.getEndpointId())
                && revision.equals(snapshot.revision())
                && endpoints.getCurrentRegistration() == registration) {
            var payload = snapshot.payload().deepCopy();
            if (blocked && !"BLOCKED_QUEUE_SCOPE".equals(payload.path("status").asText())) {
                payload.put("status", "BLOCKED_DELIVERY");
            }
            server.sendFileObservation(registration.getEndpointId(), registration.getAgentToken(),
                    snapshot.sequence(), payload, true);
        }
    }

    private boolean drainEvents(Path exchange, EndpointRegistration registration) throws IOException {
        try (var files = Files.list(exchange)) {
            var batch = files.filter(file -> EVENT.matcher(file.getFileName().toString()).matches())
                    .sorted(Comparator.naturalOrder()).toList();
            int delivered = 0;
            for (Path file : batch) {
                if (endpoints.getCurrentRegistration() != registration) return false;
                var event = envelope(file, MAX_EVENT);
                if (event == null) return true;
                if (!event.endpointId().equals(registration.getEndpointId())) continue;
                if (!file.getFileName().toString().equals(String.format(java.util.Locale.ROOT, "%019d.json", event.sequence()))) return true;
                var result = server.sendFileObservation(registration.getEndpointId(), registration.getAgentToken(),
                        event.sequence(), event.payload(), false);
                if (result != AdminServerClient.FileDelivery.ACKNOWLEDGED) {
                    return result == AdminServerClient.FileDelivery.REJECTED;
                }
                Files.delete(file);
                syncDirectory(exchange);
                if (++delivered >= MAX_BATCH) return false;
            }
        }
        return false;
    }

    private static boolean secureDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false;
        for (Path current = path; current != null; current = current.getParent()) {
            var attributes = Files.readAttributes(current, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || !attributes.owner().getName().equals("root")
                    || attributes.permissions().contains(PosixFilePermission.OTHERS_WRITE)
                    || !current.equals(path) && attributes.permissions().contains(PosixFilePermission.GROUP_WRITE)) return false;
        }
        return true;
    }

    private void bind(ObjectNode binding) throws IOException {
        var temp = Files.createTempFile(BINDING.getParent(), ".binding-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(temp, mapper.writeValueAsBytes(binding));
            Files.move(temp, BINDING, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String bindingRevision(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 unavailable", unavailable);
        }
    }

    private static void syncDirectory(Path path) throws IOException {
        try (var directory = FileChannel.open(path, StandardOpenOption.READ)) {
            directory.force(true);
        }
    }

    private Envelope envelope(Path file, int max) throws IOException {
        var node = collectorInput(file, max);
        if (node == null || !node.path("endpointId").isTextual()
                || !ENDPOINT.matcher(node.path("endpointId").asText()).matches()
                || !node.path("sequence").isIntegralNumber() || !node.path("sequence").canConvertToLong()
                || node.path("sequence").asLong() < 1
                || !(node.path("payload") instanceof ObjectNode payload)) return null;
        return new Envelope(node.path("endpointId").asText(), node.path("revision").asText(),
                node.path("sequence").asLong(), payload);
    }

    private JsonNode collectorInput(Path file, int max) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        var attributes = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !attributes.owner().getName().equals("root")
                || attributes.permissions().contains(PosixFilePermission.GROUP_WRITE)
                || attributes.permissions().contains(PosixFilePermission.OTHERS_WRITE) || attributes.size() > max) return null;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(max + 1);
            if (bytes.length > max) return null;
            return mapper.readTree(bytes);
        } catch (JsonProcessingException invalid) {
            return null;
        }
    }

    @PreDestroy
    void close() {
        worker.shutdownNow();
    }

    private record Envelope(String endpointId, String revision, long sequence, ObjectNode payload) {}
}
