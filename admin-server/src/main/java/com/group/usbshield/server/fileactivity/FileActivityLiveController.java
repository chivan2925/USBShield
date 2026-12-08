package com.group.usbshield.server.fileactivity;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.server.agentapi.AgentIdentity;
import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.policy.UsbHashIdentity;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NO_CONTENT;
import static org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE;

@RestController
@RequiredArgsConstructor
class FileActivityLiveController {
    private static final int MAX_BYTES = 256 * 1024;
    private static final BigInteger MAX_SIZE = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    private final ObjectMapper mapper;
    private final FileActivityLiveStore store;
    private final NamedParameterJdbcTemplate jdbc;

    record Row(String endpointId, String endpointName, String deviceName, @JsonUnwrapped FileActivityLiveStore.Item item) {}

    @PostMapping(path = "/api/agent/file-activity/live", consumes = "application/json")
    @ResponseStatus(NO_CONTENT)
    void replace(HttpServletRequest request, @AuthenticationPrincipal AgentIdentity agent) throws IOException {
        var bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new ResponseStatusException(PAYLOAD_TOO_LARGE);
        try {
            var root = mapper.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            if (root == null || !root.isObject()) throw invalid();
            var generation = root.path("generation");
            var items = root.path("items");
            if (!generation.isIntegralNumber() || !generation.canConvertToLong() || generation.longValue() < 0
                    || !items.isArray()) throw invalid();
            if (items.size() > FileActivityLiveStore.MAX_ITEMS) throw new ResponseStatusException(PAYLOAD_TOO_LARGE);
            var parsed = new ArrayList<FileActivityLiveStore.Item>(items.size());
            var ids = new HashSet<UUID>();
            for (var item : items) {
                var value = read(item);
                if (!ids.add(value.transferId())) throw invalid();
                parsed.add(value);
            }
            store.replace(agent.workspaceId(), agent.endpointId(), generation.longValue(), parsed);
        } catch (JsonProcessingException | IllegalArgumentException | DateTimeParseException malformed) {
            throw invalid();
        }
    }

    @GetMapping("/api/admin/file-activity/live")
    List<Row> list(@AuthenticationPrincipal AdminIdentity admin, @RequestParam(required = false) String endpointId) {
        if (endpointId != null && endpointId.length() > 100) throw invalid();
        var items = store.list(admin.workspaceId(), endpointId);
        if (items.isEmpty()) return List.of();
        var endpoints = items.stream().map(FileActivityLiveStore.Active::endpointId).toArray();
        var hashes = items.stream().map(value -> value.item().deviceHash()).toArray();
        return jdbc.query("""
                SELECT input.idx, ep.hostname, usb.device_name
                FROM unnest(:endpoints, :hashes) WITH ORDINALITY AS input(endpoint_id, device_hash, idx)
                LEFT JOIN endpoints ep ON ep.workspace_id=:workspace AND ep.endpoint_id=input.endpoint_id
                LEFT JOIN usb_devices usb ON usb.workspace_id=:workspace AND usb.device_hash=input.device_hash
                """, new MapSqlParameterSource("workspace", admin.workspaceId())
                        .addValue("endpoints", new SqlArrayValue("text", endpoints))
                        .addValue("hashes", new SqlArrayValue("text", hashes)),
                (rs, ignored) -> {
                    var item = items.get(rs.getInt("idx") - 1);
                    return new Row(item.endpointId(), rs.getString("hostname"), rs.getString("device_name"), item.item());
                });
    }

    private static FileActivityLiveStore.Item read(JsonNode node) {
        if (!node.isObject()) throw invalid();
        String key = text(node, "transferId", 36);
        String direction = text(node, "direction", 16);
        String hash = text(node, "deviceHash", 255);
        String updatedAt = text(node, "updatedAt", 40);
        String startedAt = text(node, "startedAt", 40);
        if (key == null || hash == null || !UsbHashIdentity.valid(hash) || updatedAt == null || startedAt == null
                || !("HOST_TO_USB".equals(direction) || "USB_TO_HOST".equals(direction))) throw invalid();
        UUID transferId = UUID.fromString(key);
        if (!transferId.toString().equals(key)) throw invalid();
        return new FileActivityLiveStore.Item(transferId, direction, text(node, "fileName", 255),
                text(node, "usbPath", 4096), text(node, "homePath", 4096),
                size(node.path("bytesDone"), false), size(node.path("bytesTotal"), true),
                Instant.parse(startedAt), Instant.parse(updatedAt), text(node, "program", 256),
                text(node, "linuxUsername", 256), "UNKNOWN".equals(hash) ? null : hash);
    }

    private static String text(JsonNode node, String field, int limit) {
        var value = node.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isTextual() || value.textValue().getBytes(StandardCharsets.UTF_8).length > limit
                || value.textValue().indexOf(0) >= 0) throw invalid();
        return value.textValue();
    }

    private static BigInteger size(JsonNode value, boolean optional) {
        if (optional && (value.isMissingNode() || value.isNull())) return null;
        if (!value.isIntegralNumber()) throw invalid();
        var bytes = value.bigIntegerValue();
        if (bytes.signum() < 0 || bytes.compareTo(MAX_SIZE) > 0) throw invalid();
        return bytes;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(BAD_REQUEST, "Invalid file activity snapshot");
    }
}
