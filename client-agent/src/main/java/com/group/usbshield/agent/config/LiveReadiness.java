package com.group.usbshield.agent.config;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

@Component
@Profile("live")
public final class LiveReadiness {
    @EventListener(ApplicationReadyEvent.class)
    void ready() throws IOException {
        marker("ready", "ready");
    }

    public static void heartbeat(String endpointId) throws IOException {
        marker("online", endpointId);
    }

    private static void marker(String filename, String value) throws IOException {
        String runtimeDirectory = System.getenv("RUNTIME_DIRECTORY");
        if ("/run/usbshield-agent".equals(runtimeDirectory)) {
            Files.writeString(Path.of(runtimeDirectory, filename), value + "\n");
        }
    }
}
