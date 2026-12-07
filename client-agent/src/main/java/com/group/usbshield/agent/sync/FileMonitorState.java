package com.group.usbshield.agent.sync;

import com.group.usbshield.agent.endpoint.EndpointManager;
import com.group.usbshield.agent.endpoint.EndpointRegistration;
import com.group.usbshield.agent.endpoint.PolicyCheckpoint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;

@Component
@Slf4j
class FileMonitorState {
    private final EndpointManager endpoints;
    private final Path enabledFile;
    private volatile String status = "UNKNOWN";
    private long writeFailures;

    @Autowired
    FileMonitorState(EndpointManager endpoints) {
        this(endpoints, FileMonitorFiles.ROOT.resolve("agent/enabled"));
    }

    FileMonitorState(EndpointManager endpoints, Path enabledFile) {
        this.endpoints = endpoints;
        this.enabledFile = enabledFile;
    }

    void restoreAtStartup() {
        var registration = endpoints.getCurrentRegistration();
        if (registration == null) return;
        var checkpoint = registration.getPolicyCheckpoint();
        if (checkpoint == null || checkpoint.fileMonitorEnabled() == null) return;
        long applied = registration.getCurrentPolicyVersion() == null ? 0 : registration.getCurrentPolicyVersion();
        try {
            PolicySnapshot.restore(registration.getEndpointId(), checkpoint, applied);
            if (endpoints.preparePolicy(registration, checkpoint)) publish(registration, checkpoint);
        } catch (RuntimeException failure) {
            log.warn("File monitor startup checkpoint could not be restored ({})", failure.getClass().getSimpleName());
        }
    }

    void publish(EndpointRegistration registration, PolicyCheckpoint checkpoint) {
        publish(registration, checkpoint, () -> true, this);
    }

    synchronized void publish(EndpointRegistration registration, PolicyCheckpoint checkpoint, BooleanSupplier mayApply,
                              Object publicationLock) {
        if (checkpoint == null || checkpoint.fileMonitorEnabled() == null
                || endpoints.getCurrentRegistration() != registration
                || !checkpoint.equals(registration.getPolicyCheckpoint())) return;
        boolean enabled = checkpoint.fileMonitorEnabled();
        try {
            boolean saved = FileMonitorFiles.replace(enabledFile, enabled ? "1\n" : "0\n",
                    () -> mayApply.getAsBoolean() && endpoints.getCurrentRegistration() == registration
                            && checkpoint.equals(registration.getPolicyCheckpoint()), publicationLock);
            if (saved) status = enabled ? "ON" : "OFF";
        } catch (IOException | RuntimeException failure) {
            status = "UNAVAILABLE";
            log.warn("File monitor flag write failed ({}, count {})", failure.getClass().getSimpleName(), ++writeFailures);
        }
    }

    String status() {
        return status;
    }

    boolean needsPublish(PolicyCheckpoint checkpoint) {
        Boolean desired = checkpoint.fileMonitorEnabled();
        return desired != null && !(desired ? "ON" : "OFF").equals(status);
    }
}
