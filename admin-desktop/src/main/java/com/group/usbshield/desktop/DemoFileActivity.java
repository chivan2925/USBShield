package com.group.usbshield.desktop;

import com.group.usbshield.desktop.CentralData.Device;
import com.group.usbshield.desktop.CentralData.FileActivity;
import com.group.usbshield.desktop.CentralData.LiveFileActivity;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class DemoFileActivity {
    private static final long TRANSFER_SECONDS = 20;
    private static final String INCOMING_NAME = "bản nhận từ USB.iso";

    private DemoFileActivity() {}

    static List<FileActivity> samples(List<Device> devices, Instant now) {
        var usb = devices.getFirst();
        var other = devices.get(1);
        var rows = new ArrayList<FileActivity>();
        var group = "fixture-folder";
        var started = now.minusSeconds(20);
        var children = List.of(
                row(101, usb, "COPY", "HOST_TO_USB", "DONE", "", null, "kế hoạch.txt", started, group, List.of(), List.of()),
                row(102, usb, "COPY", "HOST_TO_USB", "DONE", "", null, "dữ liệu�.csv", started, group, List.of("fileName"), List.of()),
                row(103, usb, "COPY", "HOST_TO_USB", "DONE", "", null, "tóm tắt.txt", started, group, List.of(), List.of()));
        rows.add(row(1, usb, "COPY", "HOST_TO_USB", "ACTIVE", "", null, "bản sao lưu.tar", now, null, List.of(), List.of()));
        rows.add(row(2, usb, "COPY", "HOST_TO_USB", "DONE", "", null, "báo cáo\u202e.pdf", now.minusSeconds(5), null, List.of(), List.of()));
        rows.add(row(3, usb, "COPY_DIRECTORY", "HOST_TO_USB", "DONE", "", null, "Hồ sơ bàn giao", started, group, List.of(), children));
        rows.add(row(4, other, "COPY", "USB_TO_HOST", "DONE", "", null, "thống kê.csv", now.minusSeconds(25), null, List.of(), List.of()));
        rows.add(row(5, usb, "COPY", "HOST_TO_USB", "INCOMPLETE", "", null, "bản ghi.avi", now.minusSeconds(30), null, List.of(), List.of()));
        rows.add(row(6, usb, "COPY", "HOST_TO_USB", "INTERRUPTED", "UNKNOWN", "REVOKED", "ảnh đĩa.img", now.minusSeconds(40), null, List.of(), List.of()));
        rows.add(row(7, other, "COPY", "HOST_TO_USB", "INTERRUPTED", "UNKNOWN", "UNPLUGGED", "sao lưu.zip", now.minusSeconds(50), null, List.of(), List.of()));
        rows.add(row(8, usb, "COPY", "HOST_TO_USB", "UNKNOWN", "RESTART", null, "tệp nguyên bản.dat", now.minusSeconds(60), null, List.of(), List.of()));
        rows.add(row(9, usb, "READ", "READ", "DONE", "", null, "ghi chú.txt", now.minusSeconds(70), null, List.of(), List.of()));
        rows.add(row(10, usb, "EXEC", "EXEC", "DONE", "", null, "công cụ kiểm tra", now.minusSeconds(80), null, List.of(), List.of()));
        rows.add(row(11, usb, "RENAME", "ON_USB", "DONE", "", null, "ảnh mới.png", now.minusSeconds(90),
                null, List.of(), List.of(), "bàn-giao/ảnh cũ.png"));
        rows.add(row(12, usb, "DELETE", "ON_USB", "DONE", "", null, "ảnh cũ.png", now.minusSeconds(100), null, List.of(), List.of()));
        rows.add(row(13, usb, "CREATE_DIRECTORY", "ON_USB", "DONE", "", null, "Bản lưu", now.minusSeconds(110), null, List.of(), List.of()));
        rows.add(row(14, usb, "queue", "", "", "QUEUE_FULL", null, null, now.minusSeconds(120), null, List.of(), List.of()));
        rows.add(row(15, other, "UNSUPPORTED_FILESYSTEM", "", "", "", null, null, now.minusSeconds(130), null, List.of(), List.of()));
        rows.add(row(16, other, "READ", "READ", "DONE", "", null, "tài liệu.pdf", now.minusSeconds(140), null, List.of(), List.of()));
        return List.copyOf(rows);
    }

    static List<FileActivity> history(List<FileActivity> initial, List<Device> devices, Instant started, Instant now) {
        if (Duration.between(started, now).toSeconds() < TRANSFER_SECONDS) return initial;
        var rows = new ArrayList<>(initial);
        rows.set(0, row(1, devices.getFirst(), "COPY", "HOST_TO_USB", "DONE", "", null,
                "bản sao lưu.tar", started, null, List.of(), List.of()));
        rows.add(row(17, devices.get(1), "COPY", "USB_TO_HOST", "DONE", "", null,
                INCOMING_NAME, started.plusSeconds(1), null, List.of(), List.of()));
        return rows;
    }

    static List<LiveFileActivity> live(List<Device> devices, Instant started, Instant now) {
        long elapsed = Math.max(0, Duration.between(started, now).toSeconds());
        if (elapsed >= TRANSFER_SECONDS) return List.of();
        return List.of(progress(1, devices.getFirst(), "HOST_TO_USB", "bản sao lưu.tar", started, now, elapsed),
                progress(17, devices.get(1), "USB_TO_HOST", INCOMING_NAME, started, now, elapsed));
    }

    private static LiveFileActivity progress(long id, Device usb, String direction, String name, Instant started,
                                             Instant now, long elapsed) {
        return new LiveFileActivity(key(id, usb), usb.endpointId(), usb.endpointName(), usb.hash(), usb.name(),
                direction, name, "bàn-giao/" + name, "/home/lab-user/" + name,
                BigInteger.valueOf(elapsed * 1_000_000), BigInteger.valueOf(TRANSFER_SECONDS * 1_000_000),
                started.toString(), now.toString(), "nautilus", "lab-user");
    }

    private static String key(long id, Device usb) {
        return UUID.nameUUIDFromBytes((usb.endpointId() + "/" + id).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static FileActivity row(long id, Device usb, String operation, String direction, String state,
                                    String cause, String agentCause, String name, Instant time, String group,
                                    List<String> lossy, List<FileActivity> children) {
        return row(id, usb, operation, direction, state, cause, agentCause, name, time, group, lossy, children, null);
    }

    private static FileActivity row(long id, Device usb, String operation, String direction, String state,
                                    String cause, String agentCause, String name, Instant time, String group,
                                    List<String> lossy, List<FileActivity> children, String previousUsbPath) {
        boolean copying = direction.equals("HOST_TO_USB") || direction.equals("USB_TO_HOST");
        boolean absent = direction.isEmpty();
        String recordType = operation.equals("queue") ? "GAP" : absent ? "UNSUPPORTED" : copying
                && operation.equals("COPY") && direction.equals("HOST_TO_USB") ? "TRANSFER" : "OP";
        boolean unknown = absent || id == 16;
        long bytes = id == 1 || id == 17 ? ("DONE".equals(state) ? TRANSFER_SECONDS * 1_000_000 : 0) : 4096L * id;
        return new FileActivity(id, recordType, usb.endpointId(), usb.endpointName(), unknown ? null : usb.hash(),
                unknown ? null : usb.name(), operation, direction, absent ? null : copying ? "INFERRED" : "OBSERVED",
                state, cause, agentCause, name == null ? null : "bàn-giao/" + name, previousUsbPath,
                copying ? "/home/lab-user/" + name : null, name, name == null ? null : BigInteger.valueOf(bytes),
                absent ? null : "lab-user", absent ? null : copying ? "nautilus" : "cp",
                absent ? null : copying ? "/usr/bin/nautilus" : "/usr/bin/cp", group,
                children.isEmpty() ? null : (long) children.size(), time.toString(), lossy, false, false,
                absent ? null : usb.vendorId() + ":" + usb.productId(), absent ? null : "1-2",
                absent ? null : usb.serialNumber(), lossy.isEmpty() ? Map.of() : Map.of("fileName", "Yf8="), children, key(id, usb));
    }
}
