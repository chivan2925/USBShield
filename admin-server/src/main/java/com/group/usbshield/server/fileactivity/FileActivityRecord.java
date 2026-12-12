package com.group.usbshield.server.fileactivity;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

record FileActivityRecord(UUID eventId, UUID key, String type, String operation, String direction,
                          String evidence, String state, String cause, Instant occurredAt,
                          Map<String, String> fields, Map<String, String> rawB64, boolean ambiguous,
                          boolean truncated, BigInteger sizeBytes, BigInteger sourceSizeBytes, Long fileCount) {
    private static final Map<String, Integer> TEXT_LIMITS = Map.ofEntries(
            Map.entry("fileName", 255), Map.entry("program", 256), Map.entry("exe", 256),
            Map.entry("linuxUsername", 256), Map.entry("groupId", 64),
            Map.entry("usbPath", 4096), Map.entry("previousUsbPath", 4096), Map.entry("homePath", 4096),
            Map.entry("device.port", 255), Map.entry("device.vidPid", 9), Map.entry("device.serial", 255));
    private static final Set<String> TRANSFER_CAUSES = Set.of("RESTART", "DISABLED", "OVERFLOW", "STALE");
    private static final Set<String> DIRECTORY_CAUSES = Set.of("OVERFLOW", "STALE");
    private static final Set<String> USB_OPERATIONS = Set.of("CREATE_DIRECTORY", "DELETE", "MOVE_TO", "MOVE_FROM", "MOVE", "RENAME");
    private static final BigInteger UINT64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    private static final Instant STORAGE_MIN = Instant.parse("-004712-01-01T00:00:00Z");
    private static final Instant STORAGE_END = Instant.parse("+294277-01-01T00:00:00Z");

    static FileActivityRecord parse(JsonNode json) {
        require(json.isObject() && json.path("schema").isIntegralNumber() && BigInteger.ONE.equals(json.path("schema").bigIntegerValue()));
        UUID id = uuid(text(json, "eventId"));
        String transfer = text(json, "transferId");
        String type = text(json, "type");
        String operation = text(json, "operation");
        String direction = text(json, "direction");
        String evidence = text(json, "evidence");
        String state = text(json, "state");
        String cause = text(json, "cause");
        boolean isTransfer = type.equals("START") || type.equals("FINISH");
        boolean incomingCopy = type.equals("OP") && operation.equals("COPY") && direction.equals("USB_TO_HOST");
        require(isTransfer || incomingCopy || transfer.isEmpty());
        UUID key = isTransfer || !transfer.isEmpty() ? uuid(transfer) : id;
        boolean summary = operation.equals("COPY_DIRECTORY");
        switch (type) {
            case "START" -> require(operation.equals("COPY") && direction.equals("HOST_TO_USB") &&
                    inferredOrUnknown(evidence) && state.equals("ACTIVE") && cause.isEmpty());
            case "FINISH" -> require(operation.equals("COPY") && direction.equals("HOST_TO_USB") &&
                    inferredOrUnknown(evidence) && finalState(state, cause, TRANSFER_CAUSES));
            case "OP" -> {
                if (summary) {
                    require((direction.equals("HOST_TO_USB") || direction.equals("USB_TO_HOST")) &&
                            inferredOrUnknown(evidence) && finalState(state, cause, DIRECTORY_CAUSES));
                } else if (operation.equals("COPY")) {
                    require(direction.equals("USB_TO_HOST") && evidence.equals("INFERRED") && completed(state) && cause.isEmpty());
                } else {
                    require((USB_OPERATIONS.contains(operation) ? direction.equals("ON_USB") :
                            (operation.equals("READ") || operation.equals("EXEC")) && direction.equals(operation)) &&
                            evidence.equals("OBSERVED") && state.equals("DONE") && cause.isEmpty());
                }
            }
            case "GAP" -> require(direction.isEmpty() && evidence.isEmpty() && state.isEmpty() &&
                    (operation.equals("queue") && cause.equals("QUEUE_FULL") ||
                            (operation.equals("usb") || operation.equals("home")) && cause.equals("OVERFLOW")));
            case "UNSUPPORTED" -> require(direction.isEmpty() && evidence.isEmpty() && state.isEmpty() &&
                    cause.isEmpty() && (operation.equals("UNSUPPORTED_FILESYSTEM") || operation.equals("UNSUPPORTED_FANOTIFY_MARK")));
            default -> throw invalid();
        }
        var device = json.path("device");
        require(device.isObject() && device.path("ambiguous").isBoolean());
        boolean ambiguous = device.path("ambiguous").asBoolean();
        var fields = new LinkedHashMap<String, String>();
        var raw = new LinkedHashMap<String, String>();
        TEXT_LIMITS.forEach((qualified, limit) -> {
            boolean nested = qualified.startsWith("device.");
            var parent = nested ? device : json;
            String field = nested ? qualified.substring(7) : qualified;
            if (parent.has(field)) {
                String value = text(parent, field);
                require(value.getBytes(StandardCharsets.UTF_8).length <= limit && value.indexOf(0) < 0 &&
                        StandardCharsets.UTF_8.newEncoder().canEncode(value));
                fields.put(qualified, value);
            }
            if (parent.has(field + "Lossy") || parent.has(field + "B64")) {
                require(parent.path(field + "Lossy").isBoolean() && parent.path(field + "Lossy").asBoolean() &&
                        fields.containsKey(qualified));
                String base64 = text(parent, field + "B64");
                byte[] decoded = Base64.getDecoder().decode(base64);
                require(decoded.length > 0 && decoded.length <= limit && Base64.getEncoder().encodeToString(decoded).equals(base64));
                raw.put(qualified, base64);
            }
        });
        boolean gap = type.equals("GAP");
        if (gap || type.equals("UNSUPPORTED")) {
            require(fields.keySet().stream().allMatch(keyName -> !gap && keyName.startsWith("device.")));
            require(!json.has("sizeBytes") && !json.has("sourceSizeBytes"));
            if (gap) require(!ambiguous && device.size() == 1);
        }
        if (json.has("truncated")) require(json.path("truncated").isBoolean());
        var count = optionalUnsigned(json.get("fileCount"), BigInteger.valueOf(0xffff_ffffL));
        require(summary ? count != null && count.compareTo(BigInteger.TWO) >= 0 : count == null);
        Instant occurred;
        try {
            occurred = Instant.parse(text(json, "occurredAt"));
        } catch (DateTimeParseException error) {
            throw invalid();
        }
        // PostgreSQL timestamps have microsecond precision. Leave room for rounding at the upper bound.
        require(!occurred.isBefore(STORAGE_MIN) && occurred.isBefore(STORAGE_END.minusNanos(500)));
        return new FileActivityRecord(id, key, type, operation, direction, evidence, state, cause, occurred,
                fields, raw, ambiguous, json.path("truncated").asBoolean(false),
                optionalUnsigned(json.get("sizeBytes"), UINT64_MAX), optionalUnsigned(json.get("sourceSizeBytes"), UINT64_MAX),
                count == null ? null : count.longValueExact());
    }

    private static boolean inferredOrUnknown(String value) { return value.equals("INFERRED") || value.equals("UNKNOWN"); }
    private static boolean completed(String state) { return state.equals("DONE") || state.equals("INCOMPLETE"); }

    private static boolean finalState(String state, String cause, Set<String> unknownCauses) {
        return completed(state) && cause.isEmpty() || state.equals("INTERRUPTED") && cause.equals("UNKNOWN") ||
                state.equals("UNKNOWN") && unknownCauses.contains(cause);
    }

    private static BigInteger optionalUnsigned(JsonNode value, BigInteger max) {
        if (value == null) return null;
        require(value.isIntegralNumber());
        var number = value.bigIntegerValue();
        require(number.signum() >= 0 && number.compareTo(max) <= 0);
        return number;
    }

    static String text(JsonNode json, String field) {
        var value = json.path(field);
        require(value.isTextual());
        return value.textValue();
    }

    static UUID uuid(String value) {
        var id = UUID.fromString(value);
        require(id.toString().equalsIgnoreCase(value));
        return id;
    }

    static void require(boolean condition) { if (!condition) throw invalid(); }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid file activity record"); }

    String rowType() { return type.equals("START") || type.equals("FINISH") ? "TRANSFER" : type; }
    boolean start() { return type.equals("START"); }
    boolean finish() { return type.equals("FINISH"); }
    boolean interrupted() { return state.equals("INTERRUPTED") && cause.equals("UNKNOWN"); }
}
