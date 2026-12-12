package com.group.usbshield.agent.sync;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueuedFileActivityTest {
    @Test
    void validatesOptionalPreviousUsbPathInBytes() {
        var rename = JsonNodeFactory.instance.objectNode().put("schema", 1)
                .put("eventId", UUID.randomUUID().toString()).put("occurredAt", "2026-12-07T00:00:00Z")
                .put("type", "OP").put("transferId", "").put("operation", "RENAME")
                .put("direction", "ON_USB").put("evidence", "OBSERVED").put("state", "DONE").put("cause", "");
        rename.putObject("device").put("ambiguous", false);

        assertDoesNotThrow(() -> QueuedFileActivity.validate(rename));
        rename.put("previousUsbPath", "é".repeat(2048));
        assertDoesNotThrow(() -> QueuedFileActivity.validate(rename));
        rename.put("previousUsbPath", rename.path("previousUsbPath").asText() + "x");
        assertThrows(IllegalArgumentException.class, () -> QueuedFileActivity.validate(rename));
    }
}
