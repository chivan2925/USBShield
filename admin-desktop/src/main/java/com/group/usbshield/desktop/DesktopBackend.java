package com.group.usbshield.desktop;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.group.usbshield.desktop.CentralData.*;

/** Operations shared by the live Desktop and the offline demo. */
interface DesktopBackend extends AutoCloseable {
    int PAGE_SIZE = 15;

    Session login(String username, String password) throws IOException, InterruptedException;
    void logout() throws IOException, InterruptedException;
    void changeCredentials(CredentialChange change) throws IOException, InterruptedException;
    Dashboard dashboard(Instant from, Instant to) throws IOException, InterruptedException;
    Page<Endpoint> endpoints(int page, String search, String status, DateRange dates) throws IOException, InterruptedException;
    Endpoint endpoint(String id) throws IOException, InterruptedException;
    EndpointDetail endpointDetail(String id) throws IOException, InterruptedException;
    Page<Device> devices(int page, String search, String endpoint, String status, Long deviceId, DateRange dates) throws IOException, InterruptedException;
    Page<Rule> whitelist(int page, String search, String endpoint, String hash, DateRange dates) throws IOException, InterruptedException;
    Page<Event> events(int page, Map<String, String> filters) throws IOException, InterruptedException;
    Event event(long id) throws IOException, InterruptedException;
    Page<FileActivity> fileActivity(int page, Map<String, String> filters) throws IOException, InterruptedException;
    FileActivity fileActivityDetail(long id) throws IOException, InterruptedException;
    List<LiveFileActivity> fileActivityLive(String endpointId) throws IOException, InterruptedException;
    FileMonitorRevision setFileMonitor(String endpoint, boolean enabled, String reason, long revision, UUID operation)
            throws IOException, InterruptedException;
    Page<Audit> audit(int page) throws IOException, InterruptedException;
    void allow(String endpoint, long device, String reason, long revision, UUID operation) throws IOException, InterruptedException;
    void revoke(String endpoint, long rule, String reason, long revision, UUID operation) throws IOException, InterruptedException;
    Slot allocateSlot(UUID installation, String hostname) throws IOException, InterruptedException;
    Ticket issueTicket(String endpoint) throws IOException, InterruptedException;
    void revokeCredential(String endpoint) throws IOException, InterruptedException;
    void discardSession();

    default Page<Endpoint> endpoints(int page, String search, String status) throws IOException, InterruptedException {
        return endpoints(page, search, status, DateRange.ALL);
    }

    default Page<Device> devices(int page, String search, String endpoint, String status)
            throws IOException, InterruptedException {
        return devices(page, search, endpoint, status, null);
    }

    default Page<Device> devices(int page, String search, String endpoint, String status, Long deviceId)
            throws IOException, InterruptedException {
        return devices(page, search, endpoint, status, deviceId, DateRange.ALL);
    }

    default Page<Rule> whitelist(int page, String search, String endpoint) throws IOException, InterruptedException {
        return whitelist(page, search, endpoint, "");
    }

    default Page<Rule> whitelist(int page, String search, String endpoint, String hash) throws IOException, InterruptedException {
        return whitelist(page, search, endpoint, hash, DateRange.ALL);
    }

    @Override void close();

    final class RequestFailure extends IOException {
        private final int status;
        RequestFailure(int status) {
            super("HTTP " + status);
            this.status = status;
        }
        int status() { return status; }
    }
}
