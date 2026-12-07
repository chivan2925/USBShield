package com.group.usbshield.desktop;

import com.group.usbshield.desktop.CentralData.Device;
import com.group.usbshield.desktop.CentralData.FileActivity;

import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class DemoFileActivity {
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
        rows.add(row(11, usb, "RENAME", "ON_USB", "DONE", "", null, "ảnh mới.png", now.minusSeconds(90), null, List.of(), List.of()));
        rows.add(row(12, usb, "DELETE", "ON_USB", "DONE", "", null, "ảnh cũ.png", now.minusSeconds(100), null, List.of(), List.of()));
        rows.add(row(13, usb, "CREATE_DIRECTORY", "ON_USB", "DONE", "", null, "Bản lưu", now.minusSeconds(110), null, List.of(), List.of()));
        rows.add(row(14, usb, "queue", "", "", "QUEUE_FULL", null, null, now.minusSeconds(120), null, List.of(), List.of()));
        rows.add(row(15, other, "UNSUPPORTED_FILESYSTEM", "", "", "", null, null, now.minusSeconds(130), null, List.of(), List.of()));
        rows.add(row(16, other, "READ", "READ", "DONE", "", null, "tài liệu.pdf", now.minusSeconds(140), null, List.of(), List.of()));
        return List.copyOf(rows);
    }

    private static FileActivity row(long id, Device usb, String operation, String direction, String state,
                                    String cause, String agentCause, String name, Instant time, String group,
                                    List<String> lossy, List<FileActivity> children) {
        boolean copying = direction.equals("HOST_TO_USB") || direction.equals("USB_TO_HOST");
        boolean absent = direction.isEmpty();
        String recordType = operation.equals("queue") ? "GAP" : absent ? "UNSUPPORTED" : copying
                && operation.equals("COPY") && direction.equals("HOST_TO_USB") ? "TRANSFER" : "OP";
        boolean unknown = absent || id == 16;
        return new FileActivity(id, recordType, usb.endpointId(), usb.endpointName(), unknown ? null : usb.hash(),
                unknown ? null : usb.name(), operation, direction, absent ? null : copying ? "INFERRED" : "OBSERVED",
                state, cause, agentCause, name == null ? null : "bàn-giao/" + name,
                copying ? "/home/lab-user/" + name : null, name, name == null ? null : BigInteger.valueOf(4096L * id),
                absent ? null : "lab-user", absent ? null : copying ? "nautilus" : "cp",
                absent ? null : copying ? "/usr/bin/nautilus" : "/usr/bin/cp", group,
                children.isEmpty() ? null : (long) children.size(), time.toString(), lossy, false, false,
                absent ? null : usb.vendorId() + ":" + usb.productId(), absent ? null : "1-2",
                absent ? null : usb.serialNumber(), lossy.isEmpty() ? Map.of() : Map.of("fileName", "Yf8="), children);
    }
}
