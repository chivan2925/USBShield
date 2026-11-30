package com.group.usbshield.desktop;

import static com.group.usbshield.desktop.CentralData.*;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

final class DesktopLabels {
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");

    private DesktopLabels() {}

    static String time(String value) {
        if (value == null || value.isBlank()) return "—";
        try {
            return LOCAL.format(Instant.parse(value).atZone(ZoneId.systemDefault()));
        } catch (DateTimeParseException invalid) {
            return "Không rõ thời điểm";
        }
    }

    static String status(String value) {
        if (value == null) return "—";
        return switch (value.toUpperCase(Locale.ROOT)) {
            case "ONLINE" -> "Trực tuyến";
            case "OFFLINE" -> "Ngoại tuyến";
            case "ALLOWED" -> "Được phép";
            case "BLOCKED" -> "Bị chặn";
            case "DETECTED" -> "Đã phát hiện";
            case "CONNECTED" -> "Đã cắm";
            case "DISCONNECTED" -> "Đã rút";
            case "POLICY_APPLIED" -> "Áp dụng policy";
            case "READY", "HEALTHY", "OK" -> "Hoạt động";
            case "DEGRADED" -> "Suy giảm";
            case "UNAVAILABLE" -> "Không khả dụng";
            case "UNKNOWN" -> "Chưa xác định";
            case "POLICY_ALLOW" -> "Cấp quyền USB";
            case "POLICY_REVOKE" -> "Thu hồi quyền USB";
            case "ADMIN_CREATED" -> "Tạo tài khoản";
            case "ADMIN_CREDENTIAL_CHANGED", "ADMIN_CREDENTIALS_CHANGED" -> "Đổi thông tin đăng nhập";
            case "ADMIN_USERNAME_CHANGED" -> "Đổi tên đăng nhập";
            case "ADMIN_PASSWORD_CHANGED" -> "Đổi mật khẩu";
            case "ADMIN_PASSWORD_RESET" -> "Đặt lại mật khẩu";
            case "ENDPOINT_SLOT_CREATED" -> "Tạo slot đăng ký";
            case "ENROLLMENT_TICKET_ISSUED" -> "Cấp vé đăng ký";
            case "ENDPOINT_CREDENTIAL_REVOKED" -> "Thu hồi thông tin xác thực Agent";
            default -> value;
        };
    }

    static String enforcement(String value) {
        if (value == null) return "Chưa có bằng chứng";
        return switch (value) {
            case "CONFIRMED" -> "Đã xác minh chặn";
            case "NOT_PRESENT" -> "USB không còn hiện diện";
            case "FAILED" -> "Chặn thất bại hoặc chưa xác minh được";
            case "PENDING" -> "Đang chờ bằng chứng";
            default -> value;
        };
    }

    static String eventType(Event event) {
        if (event.demoPolicy() == null) return status(event.eventType());
        return switch (event.demoPolicy().action()) {
            case ALLOW -> "Áp dụng Allow";
            case REVOKE -> "Áp dụng Revoke";
        };
    }

    static String eventResult(Event event) {
        if ("DISCONNECTED".equals(event.eventType())) return "—";
        if ("POLICY_APPLIED".equals(event.eventType()) && event.demoPolicy() == null) return "Thành công";
        return event.demoPolicy() == null ? status(event.decision())
                : event.demoPolicy().succeeded() ? "Thành công" : "Thất bại";
    }

    static String adminOutcome(String outcome) {
        return "FAILED".equals(outcome) ? "Thất bại" : "Thành công";
    }

    static String fileOperation(String value) {
        return switch (value) {
            case "OPEN_READ" -> "Mở để đọc";
            case "OPEN_WRITE" -> "Mở để ghi";
            case "CREATE" -> "Tạo";
            case "DELETE" -> "Xóa";
            case "RENAME" -> "Đổi tên";
            case "MODIFY" -> "Sửa";
            case "COPY" -> "Chép";
            case "MOVE" -> "Di chuyển";
            default -> "Chưa xác định";
        };
    }

    static String fileDirection(String value) {
        return switch (value) {
            case "HOST_TO_USB" -> "Ubuntu → USB";
            case "USB_TO_HOST" -> "USB → Ubuntu";
            case "NOT_APPLICABLE" -> "Không áp dụng";
            default -> "Chưa xác định";
        };
    }

    static String filePath(FilePath path) {
        return path == null ? "Chưa ghi nhận"
                : ("USB".equals(path.side()) ? "USB: /" : "Ubuntu: /") + path.relativePath();
    }

    static String fileTransfer(FileEvent event) {
        return filePath(event.source()) + " → " + filePath(event.destination());
    }

    static String usbModel(String vendor, String product) {
        return vendor == null && product == null ? "—"
                : (vendor == null || vendor.isBlank() ? "—" : vendor)
                + ":" + (product == null || product.isBlank() ? "—" : product);
    }
}
