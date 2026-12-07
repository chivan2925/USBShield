package com.group.usbshield.agent.sync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.BooleanSupplier;

final class FileMonitorFiles {
    static final Path ROOT = Path.of("/var/lib/usbshield-file-monitor");

    private FileMonitorFiles() {}

    static void replace(Path destination, String text) throws IOException {
        replace(destination, text, () -> true, FileMonitorFiles.class);
    }

    static boolean replace(Path destination, String text, BooleanSupplier isCurrent, Object publicationLock)
            throws IOException {
        var directory = destination.getParent();
        var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-r-----"));
        Path temporary = Files.createTempFile(directory, ".usbshield-agent-", ".tmp", mode);
        try {
            Files.writeString(temporary, text, StandardCharsets.US_ASCII);
            synchronized (publicationLock) {
                if (!isCurrent.getAsBoolean()) return false;
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return true;
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
