package com.group.usbshield.server.fileactivity;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.usbshield.server.agentapi.AgentIdentity;
import com.group.usbshield.server.policy.UsbHashIdentity;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;

import static org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE;
import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;

@RestController
@RequiredArgsConstructor
class AgentFileActivityController {
    private static final int MAX_BYTES = 512 * 1024;
    private final ObjectMapper mapper;
    private final FileActivityIngest ingest;

    @PostMapping(path = "/api/agent/file-activity", consumes = "application/json")
    public List<FileActivityIngest.Receipt> accept(HttpServletRequest request, @AuthenticationPrincipal AgentIdentity agent)
            throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES);
        if (bytes.length == MAX_BYTES) throw new ResponseStatusException(PAYLOAD_TOO_LARGE);
        JsonNode batch;
        try {
            batch = mapper.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        } catch (JsonProcessingException badJson) {
            throw badBatch();
        }
        if (batch == null || !batch.isArray()) throw badBatch();
        if (batch.size() > 200) throw new ResponseStatusException(PAYLOAD_TOO_LARGE);
        var entries = new ArrayList<FileActivityIngest.Entry>(batch.size());
        for (var entry : batch) {
            var record = entry.path("record");
            var cause = entry.path("agentCause");
            if (!entry.isObject() || !record.isObject() || !entry.path("deviceHash").isTextual() ||
                    !(cause.isMissingNode() || cause.isNull() || cause.isTextual()) ||
                    entry.size() != (cause.isMissingNode() ? 2 : 3)) throw badBatch();
            entries.add(normalize(record, entry.path("deviceHash").textValue(), cause.textValue()));
        }
        return ingest.accept(agent, entries);
    }

    private FileActivityIngest.Entry normalize(JsonNode raw, String hash, String cause) throws JsonProcessingException {
        UUID event = null;
        try {
            event = FileActivityRecord.uuid(FileActivityRecord.text(raw, "eventId"));
            if ("UNKNOWN".equals(hash)) hash = null;
            else FileActivityRecord.require(UsbHashIdentity.valid(hash));
            FileActivityRecord.require(cause == null || cause.equals("REVOKED") || cause.equals("UNPLUGGED"));
            var record = FileActivityRecord.parse(raw);
            return new FileActivityIngest.Entry(event, record, digest(mapper.writeValueAsBytes(sorted(raw))), hash, cause);
        } catch (IllegalArgumentException invalid) {
            return new FileActivityIngest.Entry(event, null, null, null, null);
        }
    }

    private JsonNode sorted(JsonNode node) {
        if (node.isObject()) {
            var ordered = mapper.createObjectNode();
            var fields = new TreeMap<String, JsonNode>();
            node.fields().forEachRemaining(f -> fields.put(f.getKey(), f.getValue()));
            fields.forEach((key, value) -> ordered.set(key, sorted(value)));
            return ordered;
        }
        if (node.isArray()) {
            var ordered = mapper.createArrayNode();
            node.forEach(value -> ordered.add(sorted(value)));
            return ordered;
        }
        return node;
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static ResponseStatusException badBatch() {
        return new ResponseStatusException(UNPROCESSABLE_ENTITY, "Invalid file activity batch");
    }
}
