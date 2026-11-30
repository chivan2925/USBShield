package com.group.usbshield.agent.usbguard;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.group.usbshield.agent.usbguard.AttachedStorageRevoke.*;
import static org.junit.jupiter.api.Assertions.*;

class UnixRevokeClientTest {
    @TempDir Path directory;

    @Test void springOnlyBindsNativeHelperWhenExplicitlyEnabled() {
        for (boolean enabled : new boolean[]{false, true}) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("fixture",
                        Map.of("usbshield.agent.native-revoke-enabled", Boolean.toString(enabled))));
                context.register(AttachedStorageRevoke.class, UnixRevokeClient.class);
                context.refresh();
                assertEquals(enabled, context.getBeanProvider(NativeOperation.class).getIfAvailable() != null);
                assertNotNull(context.getBean(AttachedStorageRevoke.class));
            }
        }
    }

    @Test void rejectsIncompleteOrInconsistentEvidence() throws Exception {
        assertEquals(new Result(Outcome.CONFIRMED, 2, 2, null), UnixRevokeClient.decode("REVOKE1 CONFIRMED 2 2 -\n"));
        assertEquals(new Result(Outcome.FAILED, 1, 0, Failure.INCOMPLETE_VERIFICATION),
                UnixRevokeClient.decode("REVOKE1 FAILED 1 0 INCOMPLETE_VERIFICATION\n"));
        for (var wrong : new String[]{"REVOKE1 CONFIRMED 0 0 -\n", "REVOKE1 CONFIRMED 2 1 -\n",
                "REVOKE1 NOT_PRESENT 0 1 -\n", "REVOKE1 FAILED 1 1 BACKEND_UNAVAILABLE\n",
                "REVOKE1 FAILED 1 0 -\n", "REVOKE1 NOT_PRESENT 0 0 -\nextra", "REVOKE1 NOT_PRESENT 0 0 -"}) {
            assertThrows(IOException.class, () -> UnixRevokeClient.decode(wrong));
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void sendsOneHashThenHalfClosesTheRequest() throws Exception {
        var path = directory.resolve("helper.sock");
        try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
             var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            listener.bind(UnixDomainSocketAddress.of(path));
            var exchange = worker.submit(() -> {
                try (var connection = listener.accept()) {
                    String request = new String(Channels.newInputStream(connection).readAllBytes(), StandardCharsets.US_ASCII);
                    assertEquals("REVOKE1 ExactHash\n", request);
                    var reply = ByteBuffer.wrap("REVOKE1 CONFIRMED 1 1 -\n".getBytes(StandardCharsets.US_ASCII));
                    while (reply.hasRemaining()) connection.write(reply);
                }
                return true;
            });
            assertEquals(new Result(Outcome.CONFIRMED, 1, 1, null),
                    new UnixRevokeClient(path, Duration.ofSeconds(2)).block("ExactHash"));
            assertTrue(exchange.get(2, TimeUnit.SECONDS));
        }
    }

    @Test @EnabledOnOs(OS.LINUX)
    void timesOutWhenHelperKeepsSocketOpenWithoutReply() throws Exception {
        var path = directory.resolve("idle.sock");
        try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            listener.bind(UnixDomainSocketAddress.of(path));
            var client = new UnixRevokeClient(path, Duration.ofMillis(150));
            assertTimeout(Duration.ofSeconds(2), () -> assertThrows(IOException.class, () -> client.block("ExactHash")));
        }
    }
}
