package com.group.usbshield.agent.sync;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;

final class FileActivityQueue {
    private static final int MAX_LINE = 16 * 1024;
    private static final Pattern SEGMENT = Pattern.compile("([0-9]{20})\\.jsonl");
    private static final Pattern CURSOR = Pattern.compile("([0-9]{20}) ([0-9]{1,20})\\n?");
    private static final String MAX_SEGMENT = "18446744073709551615";
    record Segment(String id, Path path) {}
    record Cursor(String id, long offset) {}
    record Line(long endOffset, byte[] content) {}

    private final Path segments;
    private final Path cursor;

    FileActivityQueue(Path root) {
        this.segments = root.resolve("queue");
        this.cursor = root.resolve("agent/cursor");
    }

    List<Segment> segments() throws IOException {
        try (var files = Files.list(segments)) {
            return files.filter(path -> Files.isRegularFile(path, NOFOLLOW_LINKS))
                    .map(path -> new Segment(path.getFileName().toString(), path))
                    .filter(segment -> SEGMENT.matcher(segment.id()).matches())
                    .map(segment -> new Segment(segment.id().substring(0, 20), segment.path()))
                    .filter(segment -> segment.id().compareTo(MAX_SEGMENT) <= 0)
                    .sorted(java.util.Comparator.comparing(Segment::id)).toList();
        } catch (NoSuchFileException absent) {
            return List.of();
        }
    }

    Cursor cursor() throws IOException {
        if (!Files.isRegularFile(cursor, NOFOLLOW_LINKS)) return null;
        try (var input = Files.newInputStream(cursor, READ, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(65);
            if (bytes.length > 64) return null;
            var matches = CURSOR.matcher(new String(bytes, StandardCharsets.US_ASCII));
            if (!matches.matches() || matches.group(1).compareTo(MAX_SEGMENT) > 0) return null;
            try {
                return new Cursor(matches.group(1), Long.parseLong(matches.group(2)));
            } catch (NumberFormatException overflow) {
                return new Cursor(matches.group(1), 0);
            }
        }
    }

    void save(String id, long offset) throws IOException {
        FileMonitorFiles.replace(cursor, id + " " + offset + "\n");
    }

    Reader open(Segment segment, long offset) throws IOException {
        var file = Files.newByteChannel(segment.path(), READ, NOFOLLOW_LINKS);
        try {
            return new Reader(file, verifiedOffset(file, offset));
        } catch (IOException | RuntimeException failure) {
            file.close();
            throw failure;
        }
    }

    private static long verifiedOffset(SeekableByteChannel file, long offset) throws IOException {
        if (offset == 0 || offset > file.size()) return 0;
        file.position(offset - 1);
        var previous = ByteBuffer.allocate(1);
        return file.read(previous) == 1 && previous.get(0) == '\n' ? offset : 0;
    }

    static final class Reader implements AutoCloseable {
        private final InputStream input;
        private final byte[] buffer = new byte[MAX_LINE - 1]; // The helper's line budget includes LF.
        private long offset;

        Reader(SeekableByteChannel file, long offset) throws IOException {
            this.offset = offset;
            file.position(offset);
            this.input = new BufferedInputStream(Channels.newInputStream(file));
        }
        long offset() { return offset; }

        Line read() throws IOException {
            int stored = 0;
            boolean oversized = false;
            for (int b; (b = input.read()) != -1;) {
                offset++;
                if (b == '\n') return new Line(offset, oversized ? null : java.util.Arrays.copyOf(buffer, stored));
                if (stored < buffer.length) buffer[stored++] = (byte) b;
                else oversized = true;
            }
            return null; // Unterminated tail is retried from the last committed newline.
        }

        @Override public void close() throws IOException { input.close(); }
    }
}
