package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.group.usbshield.agent.config.AgentProperties;
import com.group.usbshield.agent.event.UsbEventPayload;
import com.group.usbshield.agent.sync.dto.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Optional;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.net.URI;
import java.net.HttpURLConnection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

@Slf4j
@Component
public class AdminServerClient {
    private static final String PROTOCOL_HEADER = "X-USBShield-Protocol";
    private static final String PROTOCOL_VERSION = "2";
    private static final Duration MAX_RETRY_AFTER = Duration.ofSeconds(60);
    private static final JsonMapper SYNC_JSON = syncJson();
    private static final ObjectReader HEARTBEAT_READER = SYNC_JSON.readerFor(HeartbeatResponse.class);
    private static final ObjectReader POLICY_READER = SYNC_JSON.readerFor(PolicyResponse.class);
    private static final com.fasterxml.jackson.databind.ObjectWriter EVENT_WRITER =
            new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()
                    .getObjectMapper().writerFor(UsbEventPayload.class);

    private final RestClient restClient;
    private final AgentProperties properties;
    private final Clock clock;
    private final AtomicReference<Instant> retryAt = new AtomicReference<>(Instant.MIN);
    private final AtomicInteger lastHeartbeatFailureStatus = new AtomicInteger();
    private final AtomicInteger lastPolicyFailureStatus = new AtomicInteger();
    // Same-thread status from the most recent sendEvent() call. Outbox invokes
    // sendEvent synchronously, so mock/test compatibility is preserved.
    private final ThreadLocal<Boolean> permanentEventRejection = ThreadLocal.withInitial(() -> false);

    private static JsonMapper syncJson() {
        var mapper = JsonMapper.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .build();
        mapper.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
        return mapper;
    }

    /** Only HTTP 400/409/413/422 are permanently invalid for the same payload.
     * Auth failures, rate limits, server failures and transport errors remain retryable. */
    public boolean lastEventWasPermanentlyRejected() {
        return permanentEventRejection.get();
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AdminServerClient(AgentProperties properties, org.springframework.core.env.Environment environment) {
        // The active 'live' profile always enforces HTTPS even if external
        // property sources attempt to override require-https=false.
        this(properties, productionRestClient(properties,
                environment.acceptsProfiles(org.springframework.core.env.Profiles.of("live"))));
    }

    /** Standalone construction for non-Spring development/test harnesses. */
    public AdminServerClient(AgentProperties properties) {
        this(properties, productionRestClient(properties, false));
    }

    /** Fail before any HTTP request if the live Agent was misconfigured. */
    static void validateTransport(AgentProperties properties, boolean live) {
        String value = properties.getServerUrl();
        try {
            if (value == null || value.isBlank()) throw new IllegalArgumentException("missing URL");
            URI uri = new URI(value).parseServerAuthority();
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null ||
                    uri.getRawQuery() != null ||
                    (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath())) ||
                    !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())))
                throw new IllegalArgumentException("expected bare HTTP(S) server origin");
            if ((properties.isRequireHttps() || live) && !"https".equalsIgnoreCase(uri.getScheme()))
                throw new IllegalArgumentException("live Agent requires HTTPS; HTTP fallback is forbidden");
            if (properties.getTlsCaCertificate() != null && !properties.getTlsCaCertificate().isBlank() &&
                    !"https".equalsIgnoreCase(uri.getScheme()))
                throw new IllegalArgumentException("custom CA requires HTTPS");
        } catch (Exception invalid) {
            throw new IllegalStateException("Invalid USBShield Agent transport configuration: " + invalid.getMessage(), invalid);
        }
    }

    /** Custom CA is trusted through PKIX; HttpsURLConnection's default hostname verifier stays active. */
    private static javax.net.ssl.SSLSocketFactory pinnedCaSocketFactory(AgentProperties properties) {
        String caFile = properties.getTlsCaCertificate();
        if (caFile == null || caFile.isBlank()) return null; // JVM default trust roots + hostname validation
        try {
            Path path = Path.of(caFile);
            if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.isSymbolicLink(path))
                throw new IllegalArgumentException("CA path must be an absolute regular PEM file");
            var certificateFactory = CertificateFactory.getInstance("X.509");
            java.util.Collection<? extends java.security.cert.Certificate> certificates;
            try (var input = Files.newInputStream(path)) {
                certificates = certificateFactory.generateCertificates(input);
            }
            if (certificates.isEmpty()) throw new IllegalArgumentException("No X.509 CA certificates in PEM");
            var store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            int index = 0;
            for (var cert : certificates) store.setCertificateEntry("usbshield-ca-" + index++, cert);
            var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            var context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), new SecureRandom());
            return context.getSocketFactory();
        } catch (Exception invalid) {
            throw new IllegalStateException("Unable to configure HTTPS CA certificate: " + invalid.getMessage(), invalid);
        }
    }

    private static RestClient productionRestClient(AgentProperties properties, boolean live) {
        validateTransport(properties, live);
        var sslSocketFactory = pinnedCaSocketFactory(properties);
        var factory = new org.springframework.http.client.SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                super.prepareConnection(connection, httpMethod);
                // Never forward Agent credentials across redirects or a scheme downgrade.
                connection.setInstanceFollowRedirects(false);
                if (sslSocketFactory != null) {
                    if (!(connection instanceof HttpsURLConnection tls))
                        throw new IOException("CA configured for a non-HTTPS request");
                    tls.setSSLSocketFactory(sslSocketFactory);
                    // Intentionally never call setHostnameVerifier or disable certificate checks.
                }
            }
        };
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(5_000);
        return RestClient.builder()
                .requestFactory(factory)
                .baseUrl(properties.getServerUrl())
                .build();
    }

    public AdminServerClient(AgentProperties properties, RestClient restClient) {
        this(properties, restClient, Clock.systemUTC());
    }

    AdminServerClient(AgentProperties properties, RestClient restClient, Clock clock) {
        this.properties = properties;
        this.restClient = restClient;
        this.clock = clock;
    }

    public long retryAfterMillis() {
        Instant remaining = retryAt.get();
        Instant now = clock.instant();
        return remaining.isAfter(now) ? Duration.between(now, remaining).toMillis() : 0;
    }

    private void observeRetryAfter(String value) {
        Instant now = clock.instant();
        Instant next = retryDeadline(value, now);
        if (next != null) {
            retryAt.accumulateAndGet(next, (prior, incoming) -> prior.isAfter(incoming) ? prior : incoming);
        }
    }

    private static Instant retryDeadline(String value, Instant now) {
        if (value == null || value.isBlank()) return null;
        try {
            String header = value.trim();
            Duration delay;
            if (header.matches("[0-9]+")) {
                try {
                    delay = Duration.ofSeconds(Long.parseLong(header));
                } catch (NumberFormatException tooLarge) {
                    // A valid delay-seconds value may exceed the numeric range of a long.
                    delay = MAX_RETRY_AFTER;
                }
            } else {
                Instant date = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                delay = Duration.between(now, date);
            }
            if (!delay.isPositive()) return null;
            return now.plus(delay.compareTo(MAX_RETRY_AFTER) > 0 ? MAX_RETRY_AFTER : delay);
        } catch (java.time.DateTimeException | ArithmeticException invalid) {
            return null;
        }
    }

    public static byte[] eventBody(UsbEventPayload payload) throws IOException {
        return EVENT_WRITER.writeValueAsBytes(payload);
    }

    public String getServerUrl() { return properties.getServerUrl(); }

    /**
     * Đăng ký Endpoint mới với Admin Server (POST /api/agent/enroll)
     */
    public Optional<EnrollmentResponse> enroll(EnrollmentRequest request) {
        if (retryAfterMillis() > 0) return Optional.empty();
        try {
            log.info("Sending enrollment request to {} for host: {}", properties.getServerUrl(), request.getHostname());
            EnrollmentResponse response = restClient.post()
                    .uri("/api/agent/enroll")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(EnrollmentResponse.class);
            return Optional.ofNullable(response);
        } catch (Exception e) {
            if (e instanceof org.springframework.web.client.RestClientResponseException rejected
                    && rejected.getResponseHeaders() != null) {
                observeRetryAfter(rejected.getResponseHeaders().getFirst("Retry-After"));
            }
            log.warn("Enrollment failed ({})", e instanceof org.springframework.web.client.RestClientResponseException rejected
                    ? "HTTP " + rejected.getStatusCode().value() : e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Gửi Heartbeat định kỳ (POST /api/agent/heartbeat)
     */
    public Optional<HeartbeatResponse> sendHeartbeat(HeartbeatRequest request, String agentToken) {
        if (retryAfterMillis() > 0) return Optional.empty();
        try {
            var requestSpec = restClient.post()
                    .uri("/api/agent/heartbeat")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .header("X-Endpoint-Id", request.getEndpointId())
                    .header("X-Agent-Token", agentToken != null ? agentToken : "")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request);
            return readSyncResponse(requestSpec, HEARTBEAT_READER, "heartbeat", lastHeartbeatFailureStatus);
        } catch (Exception e) {
            log.debug("Heartbeat response unavailable or invalid ({})", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * Kéo danh sách Whitelist cho chính endpoint này (GET /api/agent/policy)
     */
    public Optional<PolicyResponse> fetchPolicy(String endpointId, String agentToken) {
        if (retryAfterMillis() > 0) return Optional.empty();
        try {
            log.info("Fetching latest policy for endpoint {}", endpointId);
            var requestSpec = restClient.get()
                    .uri("/api/agent/policy")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .header("X-USBShield-Revoke", "1")
                    .header("X-USBShield-Enforcement", "1")
                    .header("X-Endpoint-Id", endpointId)
                    .header("X-Agent-Token", agentToken != null ? agentToken : "")
                    .accept(MediaType.APPLICATION_JSON);
            return readSyncResponse(requestSpec, POLICY_READER, "policy", lastPolicyFailureStatus);
        } catch (Exception e) {
            log.warn("Policy response unavailable or invalid ({})", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private <T> Optional<T> readSyncResponse(RestClient.RequestHeadersSpec<?> request, ObjectReader reader,
                                             String route, AtomicInteger lastFailureStatus) {
        T decoded = request.exchange((sent, response) -> {
            var status = response.getStatusCode();
            if (status.is2xxSuccessful()) {
                lastFailureStatus.set(0);
                return reader.readValue(response.getBody());
            }
            observeRetryAfter(response.getHeaders().getFirst("Retry-After"));
            int code = status.value();
            if (lastFailureStatus.getAndSet(code) != code) {
                log.warn("Central returned HTTP {} for {}", code, route);
            } else {
                log.debug("Central returned HTTP {} for {}", code, route);
            }
            return null;
        });
        return Optional.ofNullable(decoded);
    }

    public record Acknowledgment(boolean canActivateAttachedUsb) {}

    /** A successful HTTP acknowledgment and permission to open an attached USB are distinct. */
    public Optional<Acknowledgment> acknowledgePolicy(String endpointId, String agentToken, PolicyAckRequest request) {
        if (retryAfterMillis() > 0) return Optional.empty();
        try {
            return restClient.post()
                    .uri("/api/agent/policy/ack")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .header("X-Endpoint-Id", endpointId)
                    .header("X-Agent-Token", agentToken != null ? agentToken : "")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .exchange((sent, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            observeRetryAfter(response.getHeaders().getFirst("Retry-After"));
                            log.warn("Policy ACK not confirmed (HTTP {})", response.getStatusCode().value());
                            return Optional.empty();
                        }
                        try {
                            var body = SYNC_JSON.readTree(response.getBody());
                            return Optional.of(new Acknowledgment(currentAllowAck(body, request.getAppliedPolicyVersion())));
                        } catch (IOException unsupportedResponse) {
                            // Older servers acknowledged rules with an empty body.
                            return Optional.of(new Acknowledgment(false));
                        }
                    });
        } catch (Exception e) {
            log.warn("Policy ACK unavailable ({})", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static boolean currentAllowAck(com.fasterxml.jackson.databind.JsonNode body, long version) {
        if (body == null || !body.path("acknowledged").isBoolean() || !body.path("acknowledged").booleanValue()) return false;
        var capable = body.path("attachedAllowSupported");
        var applied = body.path("appliedPolicyVersion");
        var desired = body.path("desiredPolicyVersion");
        return capable.isBoolean() && capable.booleanValue()
                && applied.isIntegralNumber() && applied.canConvertToLong() && applied.longValue() == version
                && desired.isIntegralNumber() && desired.canConvertToLong() && desired.longValue() == version;
    }

    public enum EnforcementDelivery { ACCEPTED, REJECTED, WINDOW_EXPIRED, RETRY }

    enum FileResult { ACCEPTED, DUPLICATE, CONFLICT, INVALID }
    record FileReceipt(String eventId, FileResult result) {}
    record FileActivityReply(java.util.List<FileReceipt> receipts) {
        static final FileActivityReply RETRY = new FileActivityReply(java.util.List.of());
        static final FileActivityReply SPLIT = new FileActivityReply(java.util.List.of());
    }

    FileActivityReply sendFileActivity(String endpointId, String agentToken, byte[] encoded) {
        if (retryAfterMillis() > 0) return FileActivityReply.RETRY;
        try {
            return restClient.post().uri("/api/agent/file-activity")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .header("X-Endpoint-Id", endpointId)
                    .header("X-Agent-Token", agentToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(encoded).exchange((sent, response) -> {
                        observeRetryAfter(response.getHeaders().getFirst("Retry-After"));
                        return switch (response.getStatusCode().value()) {
                            case 200 -> fileReceipts(response.getBody().readNBytes(64 * 1024));
                            case 413, 422 -> FileActivityReply.SPLIT;
                            default -> FileActivityReply.RETRY;
                        };
                    });
        } catch (RuntimeException unavailable) {
            return FileActivityReply.RETRY;
        }
    }

    boolean sendFileActivityLive(String endpointId, String agentToken, byte[] encoded) {
        if (retryAfterMillis() > 0) return false;
        try {
            return restClient.post().uri("/api/agent/file-activity/live")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .header("X-Endpoint-Id", endpointId)
                    .header("X-Agent-Token", agentToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(encoded).exchange((sent, response) -> {
                        observeRetryAfter(response.getHeaders().getFirst("Retry-After"));
                        return response.getStatusCode().value() == 204;
                    });
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static FileActivityReply fileReceipts(byte[] bytes) throws IOException {
        if (bytes.length == 64 * 1024) return FileActivityReply.RETRY;
        var receipts = SYNC_JSON.readerForListOf(FileReceipt.class).<java.util.List<FileReceipt>>readValue(bytes);
        if (receipts == null || receipts.stream().anyMatch(r -> r == null || r.eventId() == null || r.result() == null)) {
            return FileActivityReply.RETRY;
        }
        return new FileActivityReply(receipts);
    }

    public EnforcementDelivery reportEnforcement(String endpointId, String agentToken, EnforcementReport report) {
        if (retryAfterMillis() > 0) return EnforcementDelivery.RETRY;
        try {
            return restClient.post().uri("/api/agent/policy/enforcement")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .header("X-Endpoint-Id", endpointId)
                    .header("X-Agent-Token", agentToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(report)
                    .exchange((sent, response) -> {
                        observeRetryAfter(response.getHeaders().getFirst("Retry-After"));
                        return switch (response.getStatusCode().value()) {
                            case 204 -> EnforcementDelivery.ACCEPTED;
                            case 400, 404, 409, 422 -> EnforcementDelivery.REJECTED;
                            case 410 -> EnforcementDelivery.WINDOW_EXPIRED;
                            default -> EnforcementDelivery.RETRY;
                        };
                    });
        } catch (RuntimeException unavailable) {
            return EnforcementDelivery.RETRY;
        }
    }

    /**
     * Gửi sự kiện cắm/rút USB (POST /api/agent/events)
     */
    public boolean sendEvent(String endpointId, String agentToken, UsbEventPayload payload) {
        permanentEventRejection.set(false);
        if (retryAfterMillis() > 0) return false;
        try {
            var result = restClient.post()
                    .uri("/api/agent/events")
                    .header(PROTOCOL_HEADER, PROTOCOL_VERSION)
                    .header("X-Endpoint-Id", endpointId)
                    .header("X-Agent-Token", agentToken != null ? agentToken : "")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(eventBody(payload))
                    .retrieve()
                    .toBodilessEntity();
            if (result.getStatusCode().value() != 200) {
                log.warn("Unexpected USB event response (HTTP {}); keeping event for retry", result.getStatusCode().value());
                return false;
            }
            log.info("Successfully sent USB event type={} to Admin Server", payload.getEventType());
            return true;
        } catch (org.springframework.web.client.RestClientResponseException rejected) {
            if (rejected.getResponseHeaders() != null) {
                observeRetryAfter(rejected.getResponseHeaders().getFirst("Retry-After"));
            }
            int code = rejected.getStatusCode().value();
            boolean futureSkew = code == 400 && rejected.getResponseBodyAsString()
                    .contains("future clock skew");
            permanentEventRejection.set((code == 400 && !futureSkew) || code == 409 || code == 413 || code == 422);
            log.warn("Admin Server rejected USB event (HTTP {}); audit bytes stay on disk if undelivered", code);
            return false;
        } catch (Exception e) {
            log.warn("Failed to send USB event to server: {}", e.getMessage());
            return false;
        }
    }
}
