package com.group.usbshield.agent.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.group.usbshield.agent.config.AgentProperties;
import com.group.usbshield.agent.event.UsbEventPayload;
import com.group.usbshield.agent.sync.AdminServerClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OutboxSpoolServiceTest {
    @Test
    void leavesEventsAfterTheDrainBudgetForTheNextCycle() {
        for (int i = 0; i < 201; i++) {
            assertTrue(outboxSpoolService.spool(UsbEventPayload.builder().endpointId("EP-01")
                    .eventType("CONNECTED").decision("BLOCKED").occurredAt(java.time.Instant.now()).build()));
        }
        when(adminServerClient.sendEvent(anyString(), anyString(), any(UsbEventPayload.class))).thenReturn(true);
        outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient);
        verify(adminServerClient, times(200)).sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class));
        outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient);
        verify(adminServerClient, times(201)).sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class));
    }

    @Test
    void leavesTheNextEventWhenItWouldExceedTheByteBudget() {
        for (int i = 0; i < 3; i++) {
            assertTrue(outboxSpoolService.spool(UsbEventPayload.builder().endpointId("EP-01")
                    .device(Map.of("name", "x".repeat(400_000))).build()));
        }
        when(adminServerClient.sendEvent(anyString(), anyString(), any(UsbEventPayload.class))).thenReturn(true);
        outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient);
        verify(adminServerClient, times(2)).sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class));
        outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient);
        verify(adminServerClient, times(3)).sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class));
    }

    @Test
    void startupCleansOnlyItsUnpublishedTemporaryEvents() throws Exception {
        Path spool = tempDir.resolve("spool");
        Path temp = spool.resolve(".event_1770000000000_11111111-2222-4333-8444-555555555555.json.tmp");
        Path unrelated = spool.resolve(".event_unrelated.json.tmp");
        Files.writeString(temp, "synthetic partial event");
        Files.writeString(unrelated, "unrelated");
        outboxSpoolService.init();
        assertFalse(Files.exists(temp));
        assertTrue(Files.isRegularFile(unrelated));
    }


    @TempDir
    Path tempDir;

    private OutboxSpoolService outboxSpoolService;
    private ObjectMapper objectMapper;
    private AdminServerClient adminServerClient;

    @BeforeEach
    void setUp() {
        AgentProperties properties = new AgentProperties();
        properties.setDataDir(tempDir.toString());

        objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());

        adminServerClient = mock(AdminServerClient.class);

        outboxSpoolService = new OutboxSpoolService(properties, objectMapper);
        outboxSpoolService.init();
    }

    @Test
    @DisplayName("spool should persist event payload to disk")
    void spoolPersistsFile() throws Exception {
        UsbEventPayload payload = UsbEventPayload.builder()
                .endpointId("EP-01")
                .hostname("ubuntu-test")
                .linuxUsername("student01")
                .eventType("CONNECTED")
                .decision("BLOCKED")
                .occurredAt(Instant.now())
                .device(Map.of("vendorId", "0951", "productId", "1666"))
                .build();

        outboxSpoolService.spool(payload);

        Path spoolDir = tempDir.resolve("spool");
        assertTrue(Files.exists(spoolDir));

        try (var stream = Files.list(spoolDir)) {
            List<Path> files = stream.toList();
            assertEquals(1, files.size());
            assertTrue(files.get(0).getFileName().toString().startsWith("event_"));
        }
    }

    @Test
    @DisplayName("drainOutbox should deliver spooled events in FIFO order and delete delivered files")
    void drainOutboxDeliversAndDeletes() {
        UsbEventPayload p1 = UsbEventPayload.builder()
                .endpointId("EP-01")
                .linuxUsername("user1")
                .occurredAt(Instant.now())
                .build();

        UsbEventPayload p2 = UsbEventPayload.builder()
                .endpointId("EP-01")
                .linuxUsername("user2")
                .occurredAt(Instant.now())
                .build();

        outboxSpoolService.spool(p1);
        try { Thread.sleep(30); } catch (InterruptedException ignored) {}
        outboxSpoolService.spool(p2);

        when(adminServerClient.sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class)))
                .thenReturn(true);

        outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient);

        ArgumentCaptor<UsbEventPayload> captor = ArgumentCaptor.forClass(UsbEventPayload.class);
        verify(adminServerClient, times(2)).sendEvent(eq("EP-01"), eq("token-1"), captor.capture());

        // Assert strictly FIFO order
        List<UsbEventPayload> delivered = captor.getAllValues();
        assertEquals("user1", delivered.get(0).getLinuxUsername(), "First spooled event must be delivered first (FIFO)");
        assertEquals("user2", delivered.get(1).getLinuxUsername(), "Second spooled event must be delivered second (FIFO)");

        Path spoolDir = tempDir.resolve("spool");
        try (var stream = Files.list(spoolDir)) {
            assertEquals(0, stream.count(), "All spooled files should have been removed after successful delivery");
        } catch (Exception e) {
            fail("Exception while reading spool dir: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("drainOutbox pauses on network false return without dropping files")
    void drainOutboxPausesOnNetworkError() {
        UsbEventPayload p1 = UsbEventPayload.builder()
                .endpointId("EP-01")
                .linuxUsername("user1")
                .occurredAt(Instant.now())
                .build();

        outboxSpoolService.spool(p1);

        when(adminServerClient.sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class)))
                .thenReturn(false);

        outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient);

        verify(adminServerClient, times(1)).sendEvent(any(), any(), any());

        Path spoolDir = tempDir.resolve("spool");
        try (var stream = Files.list(spoolDir)) {
            assertEquals(1, stream.count(), "Failed events must remain in spool for next retry cycle");
        } catch (Exception e) {
            fail("Exception while reading spool dir: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("drainOutbox preserves event files on disk when sendEvent throws network/runtime exception")
    void drainOutboxPreservesFileOnClientException() {
        UsbEventPayload p1 = UsbEventPayload.builder()
                .endpointId("EP-01")
                .linuxUsername("user-exc")
                .occurredAt(Instant.now())
                .build();

        outboxSpoolService.spool(p1);

        when(adminServerClient.sendEvent(anyString(), anyString(), any(UsbEventPayload.class)))
                .thenThrow(new RuntimeException("Simulated connection reset / network timeout"));

        // drainOutbox must catch the exception safely and NOT delete the event file
        assertDoesNotThrow(() -> outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient));

        Path spoolDir = tempDir.resolve("spool");
        try (var stream = Files.list(spoolDir)) {
            assertEquals(1, stream.count(), "Event file must NOT be deleted when sendEvent throws an exception");
        } catch (Exception e) {
            fail("Exception while checking spool directory: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("drainOutbox quarantines unparseable JSON and delivers remaining valid events")
    void drainOutboxHandlesCorruptedJsonFile() throws Exception {
        Path spoolDir = tempDir.resolve("spool");
        // Create an unparseable malformed JSON file
        Path corruptFile = spoolDir.resolve("event_1000000_corrupt.json");
        Files.writeString(corruptFile, "{ invalid json content !!!");

        // Create a valid payload
        UsbEventPayload validPayload = UsbEventPayload.builder()
                .endpointId("EP-01")
                .linuxUsername("valid-user")
                .occurredAt(Instant.now())
                .build();
        try { Thread.sleep(20); } catch (InterruptedException ignored) {}
        outboxSpoolService.spool(validPayload);

        when(adminServerClient.sendEvent(anyString(), anyString(), any(UsbEventPayload.class)))
                .thenReturn(true);

        outboxSpoolService.drainOutbox("EP-01", "token-1", adminServerClient);

        // File leaves the active FIFO but remains intact for investigation.
        assertFalse(Files.exists(corruptFile), "Corrupted file must leave active queue");
        Path evidence = spoolDir.resolve("quarantine").resolve(corruptFile.getFileName());
        assertTrue(Files.exists(evidence), "Do not discard corrupted audit evidence");
        assertEquals("{ invalid json content !!!", Files.readString(evidence));
        verify(adminServerClient, times(1)).sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class));

        try (var stream = Files.list(spoolDir)) {
            assertEquals(List.of(spoolDir.resolve("quarantine")), stream.toList(),
                    "Only the quarantine directory should remain");
        }
    }

    @Test
    @DisplayName("drainOutbox reloads and drains existing spool files across service restart")
    void drainOutboxSurvivesRestart() {
        UsbEventPayload p1 = UsbEventPayload.builder()
                .endpointId("EP-01")
                .linuxUsername("pre-restart-user")
                .occurredAt(Instant.now())
                .build();
        outboxSpoolService.spool(p1);

        // Simulate service restart by constructing a new OutboxSpoolService instance with the same dataDir
        AgentProperties restartProps = new AgentProperties();
        restartProps.setDataDir(tempDir.toString());
        OutboxSpoolService restartedService = new OutboxSpoolService(restartProps, objectMapper);
        restartedService.init();

        when(adminServerClient.sendEvent(eq("EP-01"), eq("token-1"), any(UsbEventPayload.class)))
                .thenReturn(true);

        restartedService.drainOutbox("EP-01", "token-1", adminServerClient);

        ArgumentCaptor<UsbEventPayload> captor = ArgumentCaptor.forClass(UsbEventPayload.class);
        verify(adminServerClient).sendEvent(eq("EP-01"), eq("token-1"), captor.capture());
        assertEquals("pre-restart-user", captor.getValue().getLinuxUsername());

        Path spoolDir = tempDir.resolve("spool");
        try (var stream = Files.list(spoolDir)) {
            assertEquals(0, stream.count(), "Spooled file must be drained after restart");
        } catch (Exception e) {
            fail("Exception: " + e.getMessage());
        }
    }

    @Test
    @DisplayName("events captured before enrollment are rebound to the newly enrolled endpoint")
    void drainOutboxRebindsPreEnrollmentIds() throws Exception {
        UsbEventPayload p1 = UsbEventPayload.builder()
                .endpointId("POC-UNENROLLED-ubuntu-test")
                .linuxUsername("student01")
                .eventType("CONNECTED")
                .decision("BLOCKED")
                .occurredAt(Instant.now())
                .build();
        UsbEventPayload p2 = UsbEventPayload.builder()
                .endpointId("UNENROLLED")
                .linuxUsername("student02")
                .eventType("DISCONNECTED")
                .decision("BLOCKED")
                .occurredAt(Instant.now())
                .build();
        assertTrue(outboxSpoolService.spool(p1));
        assertTrue(outboxSpoolService.spool(p2));
        when(adminServerClient.sendEvent(eq("EP-NEW"), eq("token-new"), any(UsbEventPayload.class)))
                .thenReturn(true);

        outboxSpoolService.drainOutbox("EP-NEW", "token-new", adminServerClient);

        ArgumentCaptor<UsbEventPayload> captor = ArgumentCaptor.forClass(UsbEventPayload.class);
        verify(adminServerClient, times(2))
                .sendEvent(eq("EP-NEW"), eq("token-new"), captor.capture());
        assertTrue(captor.getAllValues().stream().allMatch(e -> "EP-NEW".equals(e.getEndpointId())));
        assertTrue(captor.getAllValues().stream().anyMatch(e -> "student01".equals(e.getLinuxUsername())));
        try (var listing = Files.list(tempDir.resolve("spool"))) {
            assertEquals(0, listing.count());
        }
    }

    @Test
    @DisplayName("foreign endpoint evidence is quarantined without sending under new credentials")
    void drainOutboxRejectsDifferentRealEndpointIdentity() throws Exception {
        assertTrue(outboxSpoolService.spool(UsbEventPayload.builder()
                .endpointId("EP-OTHER")
                .linuxUsername("student01")
                .occurredAt(Instant.now())
                .build()));

        outboxSpoolService.drainOutbox("EP-NEW", "token-new", adminServerClient);

        verify(adminServerClient, never()).sendEvent(any(), any(), any());
        try (var quarantine = Files.list(tempDir.resolve("spool/quarantine"))) {
            assertEquals(1, quarantine.count(), "Foreign endpoint event bytes must be retained");
        }
        try (var listing = Files.list(tempDir.resolve("spool"))) {
            assertEquals(List.of(tempDir.resolve("spool/quarantine")), listing.toList(),
                    "Mismatched evidence must remain in quarantine for operator review");
        }
    }

    @Test
    @DisplayName("spooling publishes only complete .json files, without leftover temporary writes")
    void spoolPublishesAtomicJson() throws Exception {
        UsbEventPayload payload = UsbEventPayload.builder()
                .endpointId("EP-01")
                .eventType("CONNECTED")
                .decision("BLOCKED")
                .occurredAt(Instant.now())
                .build();
        assertTrue(outboxSpoolService.spool(payload));
        try (var listing = Files.list(tempDir.resolve("spool"))) {
            var names = listing.map(p -> p.getFileName().toString()).toList();
            assertEquals(1, names.size());
            assertTrue(names.getFirst().endsWith(".json"));
            assertFalse(names.getFirst().endsWith(".tmp"));
        }
    }

    @Test
    @DisplayName("spool returns false gracefully on disk write failure")
    void spoolHandlesDiskWriteFailure() {
        AgentProperties invalidProps = new AgentProperties();
        invalidProps.setDataDir("Z:\\non_existent_drive_path_xyz");
        OutboxSpoolService brokenService = new OutboxSpoolService(invalidProps, objectMapper);
        // Do not call init() or let init point to fallback, or point spoolPath to null
        assertFalse(brokenService.spool(UsbEventPayload.builder().endpointId("EP-01").build()));
    }
}
