package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class QueuedFileActivity {
    private static final Map<String, Integer> TOP = Map.of(
            "fileName", 255, "program", 256, "exe", 256, "linuxUsername", 256,
            "groupId", 64, "usbPath", 4096, "previousUsbPath", 4096, "homePath", 4096);
    private static final Map<String, Integer> DEVICE = Map.of("port", 255, "vidPid", 9, "serial", 255);
    private static final Set<String> TYPES = Set.of("START", "FINISH", "OP", "GAP", "UNSUPPORTED");
    private static final Set<String> REQUIRED_TEXT = Set.of("operation", "direction", "evidence", "state", "cause");

    private QueuedFileActivity() {}

    static void validate(JsonNode record) {
        require(record != null && record.isObject() && record.path("schema").isIntegralNumber()
                && record.path("schema").bigIntegerValue().equals(java.math.BigInteger.ONE));
        var event = record.path("eventId").asText("");
        require(isUuid(event));
        var type = record.path("type").asText("");
        require(TYPES.contains(type));
        require(record.path("occurredAt").isTextual());
        Instant.parse(record.path("occurredAt").asText());
        require(record.path("transferId").isTextual());
        var transfer = record.path("transferId").asText();
        boolean transferEvent = "START".equals(type) || "FINISH".equals(type);
        boolean incomingCopy = "OP".equals(type) && "COPY".equals(record.path("operation").asText())
                && "USB_TO_HOST".equals(record.path("direction").asText());
        boolean hasTransfer = transferEvent || (incomingCopy && !transfer.isEmpty());
        require(hasTransfer ? isUuid(transfer) : transfer.isEmpty());
        for (String field : REQUIRED_TEXT) require(record.path(field).isTextual());
        var device = record.path("device");
        require(device.isObject() && device.path("ambiguous").isBoolean());
        validateTexts(record, TOP);
        validateTexts(device, DEVICE);
        require(!record.has("truncated") || record.path("truncated").isBoolean());
    }

    private static boolean isUuid(String value) {
        return value.length() == 36 && UUID.fromString(value).toString().equalsIgnoreCase(value);
    }

    private static void validateTexts(JsonNode parent, Map<String, Integer> limits) {
        limits.forEach((field, limit) -> {
            if (parent.has(field)) {
                var node = parent.path(field);
                require(node.isTextual());
                String value = node.textValue();
                require(value.getBytes(StandardCharsets.UTF_8).length <= limit
                        && StandardCharsets.UTF_8.newEncoder().canEncode(value) && value.indexOf(0) < 0);
            }
            if (parent.has(field + "Lossy") || parent.has(field + "B64")) {
                var lossy = parent.path(field + "Lossy");
                var raw = parent.path(field + "B64");
                require(parent.has(field) && lossy.isBoolean() && lossy.asBoolean() && raw.isTextual());
                require(Base64.getDecoder().decode(raw.textValue()).length <= limit);
            }
        });
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid activity queue record");
    }
}
