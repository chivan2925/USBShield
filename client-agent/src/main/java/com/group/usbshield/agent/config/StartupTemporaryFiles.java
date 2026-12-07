package com.group.usbshield.agent.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public final class StartupTemporaryFiles {
    public static final String UUID_FILENAME = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private StartupTemporaryFiles() {}

    public static void removeUnpublished(Path directory, Pattern ownName) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        try (var entries = Files.newDirectoryStream(directory, entry ->
                ownName.matcher(entry.getFileName().toString()).matches())) {
            for (Path entry : entries) {
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    Files.deleteIfExists(entry);
                } catch (IOException | SecurityException failure) {
                    log.warn("Could not remove an unpublished temporary file");
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException | SecurityException failure) {
            log.warn("Could not inspect unpublished temporary files");
        }
    }
}
