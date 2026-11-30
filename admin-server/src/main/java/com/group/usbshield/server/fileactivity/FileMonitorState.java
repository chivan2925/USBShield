package com.group.usbshield.server.fileactivity;

import com.group.usbshield.server.policy.UsbHashIdentity;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record FileMonitorState(@Positive long sequence, @NotNull Instant observedAt,
                               @NotNull Status status, @PositiveOrZero long gaps, Instant lastGapAt,
                               @NotNull @Size(max = 4) List<@NotNull @Valid Volume> volumes) {
    public enum Status { ACTIVE, IDLE, DEGRADED, BLOCKED_QUEUE_SCOPE, BLOCKED_DELIVERY, UNKNOWN }
    public enum Kind { FILE, DIRECTORY }

    public record Volume(@NotNull String usbHash, @NotNull @Pattern(regexp = "[A-Za-z0-9._:-]{1,100}") String volumeId,
                         @NotNull UUID mountGeneration, boolean partial,
                         @NotNull @Size(max = 64) List<@NotNull @Valid Item> items) {}

    public record Item(@NotNull @Size(min = 1, max = 1024) String relativePath,
                       @NotNull Kind kind, @PositiveOrZero Long size, @NotNull Instant modifiedAt) {}

    boolean validScope() {
        return (status != Status.ACTIVE || !volumes.isEmpty())
                && ((status != Status.IDLE && status != Status.BLOCKED_QUEUE_SCOPE) || volumes.isEmpty())
                && (gaps == 0) == (lastGapAt == null)
                && (lastGapAt == null || !lastGapAt.isAfter(observedAt))
                && volumes.stream().allMatch(volume -> UsbHashIdentity.valid(volume.usbHash)
                && volume.items.stream().allMatch(item -> (item.kind == Kind.FILE) == (item.size != null)
                && new FileActivityEvent.PathRef(FileActivityEvent.Side.USB, item.relativePath).valid()));
    }
}
