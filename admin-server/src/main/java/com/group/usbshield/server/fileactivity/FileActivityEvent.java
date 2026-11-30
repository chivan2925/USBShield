package com.group.usbshield.server.fileactivity;

import com.group.usbshield.server.policy.UsbHashIdentity;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

public record FileActivityEvent(
        @NotNull UUID eventId,
        @NotNull Instant observedAt,
        @NotNull @Size(max = 255) String usbHash,
        @NotNull @Pattern(regexp = "[A-Za-z0-9._:-]{1,100}") String volumeId,
        @NotNull UUID mountGeneration,
        @PositiveOrZero @Max(4294967294L) Long uid,
        @PositiveOrZero @Max(4294967294L) Long auditUid,
        @Valid ProcessIdentity process,
        @NotNull Operation operation,
        @NotNull Result result,
        @NotNull Evidence evidence,
        @Valid PathRef source,
        @Valid PathRef destination,
        UUID correlationId) {

    public enum Operation { OPEN_READ, OPEN_WRITE, CREATE, MODIFY, DELETE, RENAME, COPY, MOVE }
    public enum Result { SUCCEEDED, FAILED, UNKNOWN }
    public enum Evidence { OBSERVED, INFERRED, UNKNOWN }
    public enum Side { USB, HOST }
    public enum Direction { HOST_TO_USB, USB_TO_HOST, UNKNOWN, NOT_APPLICABLE }

    public record ProcessIdentity(@NotNull @Positive Integer pid, @Positive Long startTicks) {}

    public record PathRef(@NotNull Side side, @NotNull @Size(min = 1, max = 1024) String relativePath) {
        private static final java.util.regex.Pattern DRIVE_PREFIX = java.util.regex.Pattern.compile("[A-Za-z]:");

        boolean valid() {
            return relativePath != null && !relativePath.contains("\\")
                    && !DRIVE_PREFIX.matcher(relativePath).lookingAt()
                    && relativePath.codePoints().noneMatch(cp -> Character.isISOControl(cp)
                    || cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE)
                    && Arrays.stream(relativePath.split("/", -1))
                    .noneMatch(component -> component.isEmpty() || component.equals(".") || component.equals(".."));
        }
    }

    Direction direction() {
        if (!transfer()) return Direction.NOT_APPLICABLE;
        if (evidence != Evidence.INFERRED || !crossesScope()) return Direction.UNKNOWN;
        return source.side == Side.USB ? Direction.USB_TO_HOST : Direction.HOST_TO_USB;
    }

    boolean hasValidScopeAndEvidence() {
        if (!UsbHashIdentity.valid(usbHash) || (source != null && !source.valid())
                || (destination != null && !destination.valid()) || (!isUsb(source) && !isUsb(destination))) {
            return false;
        }
        if (transfer()) {
            return result == Result.UNKNOWN && (evidence == Evidence.UNKNOWN
                    || evidence == Evidence.INFERRED && crossesScope() && correlationId != null && process != null
                    && process.startTicks != null);
        }
        if (operation != Operation.RENAME && source != null && destination != null) return false;
        if (operation == Operation.RENAME && crossesScope() && result == Result.SUCCEEDED) return false;
        return evidence == Evidence.OBSERVED || evidence == Evidence.UNKNOWN && result == Result.UNKNOWN;
    }

    private boolean crossesScope() {
        return source != null && destination != null && source.side != destination.side;
    }

    private boolean transfer() {
        return operation == Operation.COPY || operation == Operation.MOVE;
    }

    private static boolean isUsb(PathRef path) {
        return path != null && path.side == Side.USB;
    }
}
