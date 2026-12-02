package com.group.usbshield.agent.usbguard;

import com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Failure;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Outcome;
import com.group.usbshield.agent.usbguard.AttachedStorageRevoke.Result;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** The Linux helper runs separately with its own USBGuard permissions. */
@Component
@ConditionalOnProperty(prefix = "usbshield.agent", name = "native-revoke-enabled", havingValue = "true")
final class UnixRevokeClient implements AttachedStorageRevoke.NativeOperation, AttachedStorageAllow.NativeOperation {
    private static final Pattern REPLY = Pattern.compile("REVOKE1 ([A-Z_]+) ([0-9]{1,7}) ([0-9]{1,7}) ([A-Z_]+|-)\n");
    private static final Pattern ALLOW_REPLY = Pattern.compile("ALLOW1 CONFIRMED ([1-9][0-9]{0,9}) ([1-9][0-9]{0,14})\n");
    private final UnixDomainSocketAddress address;
    private final Duration timeout;

    UnixRevokeClient() {
        this(Path.of("/run/usbshield-revoke.sock"), Duration.ofSeconds(8));
    }

    UnixRevokeClient(Path socket, Duration timeout) {
        this.address = UnixDomainSocketAddress.of(socket);
        this.timeout = timeout;
    }

    @Override
    public Result block(String hash) throws IOException {
        return decode(exchange("REVOKE1 ", hash));
    }

    @Override
    public Optional<AttachedStorageAllow.Confirmation> activate(String hash) throws IOException {
        String response = exchange("ALLOW1 ", hash);
        if ("ALLOW1 UNVERIFIED\n".equals(response)) return Optional.empty();
        var fields = ALLOW_REPLY.matcher(response);
        if (fields.matches()) {
            try {
                return Optional.of(new AttachedStorageAllow.Confirmation(Integer.parseInt(fields.group(1)),
                        Instant.ofEpochMilli(Long.parseLong(fields.group(2)))));
            } catch (NumberFormatException invalidId) {
                throw new IOException("Invalid Allow device ID", invalidId);
            }
        }
        throw new IOException("Malformed Allow helper reply");
    }

    private String exchange(String prefix, String hash) throws IOException {
        if (!UsbGuardHash.valid(hash)) throw new IllegalArgumentException("Invalid USBGuard HASH");
        long deadline = System.nanoTime() + timeout.toNanos();
        try (var socket = SocketChannel.open(StandardProtocolFamily.UNIX); var selector = Selector.open()) {
            socket.configureBlocking(false);
            var key = socket.register(selector, 0);
            if (!socket.connect(address)) {
                while (!socket.finishConnect()) await(selector, key, SelectionKey.OP_CONNECT, deadline);
            }
            var request = StandardCharsets.US_ASCII.encode(prefix + hash + "\n");
            while (request.hasRemaining()) {
                if (socket.write(request) == 0) await(selector, key, SelectionKey.OP_WRITE, deadline);
            }
            socket.shutdownOutput();

            var reply = ByteBuffer.allocate(128);
            while (reply.hasRemaining()) {
                int read = socket.read(reply);
                if (read < 0) return StandardCharsets.US_ASCII.decode(reply.flip()).toString();
                if (read == 0) await(selector, key, SelectionKey.OP_READ, deadline);
            }
            throw new IOException("USB helper reply exceeds its limit");
        } catch (UnsupportedOperationException unavailable) {
            throw new IOException("Unix sockets unavailable", unavailable);
        }
    }

    private static void await(Selector selector, SelectionKey key, int operation, long deadline) throws IOException {
        key.interestOps(operation);
        while (!Thread.currentThread().isInterrupted()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("USB helper timed out");
            if (selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))) > 0) {
                selector.selectedKeys().clear();
                return;
            }
        }
        throw new IOException("USB helper request interrupted");
    }

    static Result decode(String response) throws IOException {
        var fields = REPLY.matcher(response);
        if (!fields.matches()) throw new IOException("Malformed USB helper reply");
        try {
            var outcome = Outcome.valueOf(fields.group(1));
            int matched = Integer.parseInt(fields.group(2));
            int verified = Integer.parseInt(fields.group(3));
            var failure = "-".equals(fields.group(4)) ? null : Failure.valueOf(fields.group(4));
            boolean valid = verified <= matched && switch (outcome) {
                case CONFIRMED -> matched > 0 && matched == verified && failure == null;
                case NOT_PRESENT -> matched == 0 && failure == null;
                case FAILED -> failure != null && (matched == 0 || verified < matched);
            };
            if (valid) return new Result(outcome, matched, verified, failure);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid USB helper result fields", malformed);
        }
        throw new IOException("Inconsistent USB helper result");
    }
}
