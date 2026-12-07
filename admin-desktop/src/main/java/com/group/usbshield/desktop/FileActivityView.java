package com.group.usbshield.desktop;

import javafx.scene.control.TableView;

import java.math.BigInteger;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import static com.group.usbshield.desktop.CentralData.*;
import static com.group.usbshield.desktop.DesktopLabels.*;

final class FileActivityView {
    static final List<String> STATES = List.of("ACTIVE", "DONE", "INCOMPLETE", "INTERRUPTED", "UNKNOWN");
    static final List<String> DIRECTIONS = List.of("HOST_TO_USB", "USB_TO_HOST", "READ", "EXEC", "ON_USB");
    static final String SAFE_REMOVAL = "Chương trình đã ghi xong. Tháo USB an toàn để chắc dữ liệu đã lưu.";
    private static final String DONE = "Đã xong";
    private static final List<String> HEADINGS = List.of("Thời điểm", "Máy trạm", "USB", "Thao tác", "Tệp",
            "Dung lượng", "Người dùng", "Chương trình", "Trạng thái");
    private static final Map<String, String> LOSSY_LABELS = Map.of(
            "fileName", "Tệp", "usbPath", "Đường dẫn USB", "homePath", "Đường dẫn home", "program", "Chương trình",
            "linuxUsername", "Người dùng", "exe", "Tệp thực thi", "device.port", "Cổng USB",
            "device.vidPid", "VID:PID", "device.serial", "Serial USB", "groupId", "Nhóm");

    private FileActivityView() {}

    static boolean isMonitorAudit(String action) {
        return "FILE_MONITOR_ENABLED".equals(action) || "FILE_MONITOR_DISABLED".equals(action)
                || "FILE_MONITOR_CHANGE".equals(action);
    }

    static String auditDetail(Audit row) {
        var details = new StringBuilder(lines("Thao tác", status(row.action()), "Mã thao tác", row.action()));
        if (hasText(row.actorUsername())) details.append(field("Tài khoản", row.actorUsername()));
        if (hasText(row.occurredAt())) details.append(lines("Thời điểm", time(row.occurredAt())));
        if (hasText(row.outcome())) details.append(lines("Kết quả", adminOutcome(row.outcome())));
        if (hasText(row.reason())) details.append(field("Lý do", row.reason()));
        if (hasText(row.endpointName())) details.append(field("Máy trạm", row.endpointName()));
        String endpointId = auditEndpointId(row);
        if (hasText(endpointId)) details.append(lines("ID máy trạm", endpointId));
        if (row.policyVersion() != null) details.append(lines("Revision gửi", row.policyVersion()));
        return details.toString();
    }

    static String monitorNotice(Endpoint endpoint) {
        if (endpoint.fileMonitorEnabled() == null) return "";
        String reported = endpoint.fileMonitorReported();
        if ("UNAVAILABLE".equals(reported)) return "\nAgent không ghi được cờ cho helper";
        String desired = endpoint.fileMonitorEnabled() ? "ON" : "OFF";
        return desired.equals(reported) ? "" : "\nAgent chưa nhận thay đổi";
    }

    static Map<String, String> filters(String search, String endpointId, String deviceHash, String state,
                                       String direction, DateRange dates) {
        return Map.of("q", search.strip(), "endpointId", endpointId.strip(), "deviceHash", deviceHash.strip(), "state", state,
                "direction", direction, "from", iso(dates.from()),
                "to", dates.before() == null ? "" : iso(dates.before().minus(1, ChronoUnit.MICROS)));
    }

    static void show(TableView<DesktopTable.Row> table, List<FileActivity> rows, Consumer<Object> openDetails) {
        DesktopTable.show(table, rows, HEADINGS, FileActivityView::cells, openDetails, null,
                Map.of("Trạng thái", value -> DONE.equals(value) ? SAFE_REMOVAL : value));
    }

    static List<String> cells(FileActivity row) {
        return List.of(time(row.occurredAt()), name(workstation(row)), usb(row), operation(row), name(row.fileName()),
                size(row.sizeBytes()), name(row.linuxUsername()), name(row.program()), state(row.state(), row.agentCause()));
    }

    private static String workstation(FileActivity row) {
        return hasText(row.endpointName()) ? row.endpointName() : row.endpointId();
    }

    private static String usb(FileActivity row) {
        if (!hasText(row.deviceHash()) || row.deviceAmbiguous()) return "Không xác định USB";
        return name(hasText(row.deviceName()) ? row.deviceName() : row.deviceHash());
    }

    private static String operation(FileActivity row) {
        return switch (Objects.toString(row.operation(), "")) {
            case "COPY" -> direction(row.direction());
            case "COPY_DIRECTORY" -> "Chép thư mục (" + text(row.fileCount()) + " tệp)";
            case "READ" -> "Đọc trên USB";
            case "EXEC" -> "Chạy trên USB";
            case "CREATE_DIRECTORY" -> "Tạo thư mục";
            case "DELETE" -> "Xóa";
            case "RENAME", "MOVE", "MOVE_TO", "MOVE_FROM" -> "Đổi tên/di chuyển";
            case "UNSUPPORTED_FILESYSTEM" -> "Không hỗ trợ filesystem";
            case "UNSUPPORTED_FANOTIFY_MARK" -> "Không theo dõi được USB";
            default -> "GAP".equals(row.recordType()) ? "Mất bản ghi · " + cause(row.cause()) : "—";
        };
    }

    static String direction(String direction) {
        return switch (Objects.toString(direction, "")) {
            case "HOST_TO_USB" -> "Chép Máy → USB";
            case "USB_TO_HOST" -> "Chép USB → Máy";
            case "READ" -> "Đọc trên USB";
            case "EXEC" -> "Chạy trên USB";
            case "ON_USB" -> "Thao tác trên USB";
            default -> text(direction);
        };
    }

    static String state(String state, String agentCause) {
        return switch (Objects.toString(state, "")) {
            case "ACTIVE" -> "Đang chép";
            case "DONE" -> DONE;
            case "INCOMPLETE" -> "Không đầy đủ";
            case "INTERRUPTED" -> hasText(agentCause) ? "Bị gián đoạn · " + cause(agentCause) : "Bị gián đoạn";
            case "UNKNOWN" -> "Không rõ";
            default -> text(state);
        };
    }

    static String detail(FileActivity row) {
        var details = new StringBuilder(lines("Thời điểm", time(row.occurredAt()), "Thao tác", operation(row),
                "USB", usb(row), "Trạng thái", state(row.state(), row.agentCause())))
                .append(field("Máy trạm", workstation(row)))
                .append(field("Tệp", row.fileName()))
                .append(field("Đường dẫn USB", row.usbPath()))
                .append(field("Đường dẫn home", row.homePath()))
                .append(field("Người dùng", row.linuxUsername()))
                .append(field("Chương trình", row.program()))
                .append(field("Tệp thực thi", row.exe()));
        if (row.sizeBytes() != null) details.append(lines("Dung lượng", size(row.sizeBytes())));
        if (hasText(row.evidence())) details.append(lines("Mức bằng chứng", evidence(row.evidence())));
        if (hasText(row.cause())) details.append(lines("Nguyên nhân", cause(row.cause())));
        if (hasText(row.agentCause())) details.append(lines("Nguyên nhân Agent suy ra", cause(row.agentCause())));
        if (hasText(row.deviceVidPid())) details.append(field("VID:PID", row.deviceVidPid()));
        if (hasText(row.devicePort())) details.append(field("Cổng USB", row.devicePort()));
        if (hasText(row.deviceSerial())) details.append(field("Serial USB", row.deviceSerial()));
        for (String name : row.lossyFields()) {
            String label = LOSSY_LABELS.get(name);
            if (label != null) details.append(lines("Cảnh báo", "Tên chứa byte không hợp lệ (" + label + ")"));
        }
        if (row.truncated()) details.append(lines("Cảnh báo", "Metadata đã bị cắt theo giới hạn của helper."));
        if ("DONE".equals(row.state())) details.append('\n').append(SAFE_REMOVAL).append('\n');
        if (!row.children().isEmpty()) {
            details.append("\nTệp con\n");
            boolean warn = false;
            for (var child : row.children()) {
                details.append("• ").append(name(child.fileName())).append(" · ")
                        .append(size(child.sizeBytes())).append(" · ").append(state(child.state(), child.agentCause())).append('\n');
                warn |= !child.lossyFields().isEmpty() || hasHiddenControls(child.fileName());
            }
            if (warn) details.append(lines("Cảnh báo", "Tên chứa byte không hợp lệ hoặc ký tự điều khiển (tệp con)"));
        }
        return details.toString();
    }

    private static String evidence(String value) {
        return switch (value) {
            case "OBSERVED" -> "Quan sát trực tiếp";
            case "INFERRED" -> "Suy luận";
            default -> "Không rõ";
        };
    }

    private static String cause(String value) {
        return switch (Objects.toString(value, "")) {
            case "REVOKED" -> "Thu hồi quyền";
            case "UNPLUGGED" -> "Đã rút USB";
            case "RESTART" -> "Helper khởi động lại";
            case "DISABLED" -> "Đã tắt theo dõi";
            case "OVERFLOW" -> "Hàng đợi sự kiện bị tràn";
            case "QUEUE_FULL" -> "Hàng đợi bản ghi đã đầy";
            case "STALE" -> "Hết thời gian chờ";
            default -> "Không rõ";
        };
    }

    private static String size(BigInteger bytes) {
        return bytes == null ? "—" : NumberFormat.getIntegerInstance(Locale.forLanguageTag("vi-VN")).format(bytes) + " B";
    }

    private static String name(String value) { return text(displayName(value)); }
    private static boolean hasText(String value) { return value != null && !value.isBlank(); }
    private static String iso(Instant value) { return value == null ? "" : value.toString(); }
}
