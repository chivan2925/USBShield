package com.group.usbshield.desktop;

import static com.group.usbshield.desktop.CentralData.*;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.regex.Pattern;

final class DesktopLabels {
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm:ss");
    private static final String UNNAMED_USB = "USB chưa có tên";
    private static final int AUDIT_HASH_PREFIX_LENGTH = 12;
    private static final Pattern AUDIT_NAME_SEPARATORS = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]+");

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
            case "POLICY_APPLIED", "POLICY_ALLOW_APPLIED" -> "Áp dụng Allow";
            case "POLICY_REVOKE_APPLIED" -> "Áp dụng Revoke";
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
        if (event.demoPolicy() != null) {
            return switch (event.demoPolicy().action()) {
                case ALLOW -> "Áp dụng Allow";
                case REVOKE -> "Áp dụng Revoke";
            };
        }
        if ("POLICY_APPLIED".equals(event.eventType()) && !"ALLOWED".equals(event.decision())) {
            return "Đổi trạng thái USB";
        }
        return status(event.eventType());
    }

    static String eventUser(Event event) {
        String user = event.linuxUsername();
        return "UNKNOWN".equals(user) ? "Chưa xác định" : user;
    }

    static String eventResult(Event event) {
        if ("DISCONNECTED".equals(event.eventType())) return "—";
        if (event.demoPolicy() != null) return event.demoPolicy().succeeded() ? "Thành công" : "Thất bại";
        return isPolicyApplication(event) ? "Thành công" : status(event.decision());
    }

    static boolean isPolicyApplication(Event event) {
        return "POLICY_APPLIED".equals(event.eventType()) || "POLICY_ALLOW_APPLIED".equals(event.eventType())
                || "POLICY_REVOKE_APPLIED".equals(event.eventType());
    }

    static String adminOutcome(String outcome) {
        return "FAILED".equals(outcome) ? "Thất bại" : "Thành công";
    }

    static String auditEndpointId(Audit audit) {
        if (hasText(audit.endpointId())) return audit.endpointId();
        String targetId = audit.targetId();
        if (!hasText(targetId) || "—".equals(targetId)) return null;
        return switch (audit.action()) {
            case "ENDPOINT_SLOT_CREATED", "ENROLLMENT_TICKET_ISSUED", "ENDPOINT_CREDENTIAL_REVOKED" -> targetId;
            case null, default -> null;
        };
    }

    static String auditWorkstation(Audit audit) {
        String name = singleLineAuditName(audit.endpointName());
        if (hasText(name)) return name;
        String endpointId = auditEndpointId(audit);
        return endpointId == null ? "—" : endpointId;
    }

    static String auditUsb(Audit audit) {
        String name = singleLineAuditName(audit.deviceName());
        if (hasText(name)) return name;
        String hash = audit.deviceHash();
        if (!hasText(hash)) return "—";
        String displayHash = hash.length() > AUDIT_HASH_PREFIX_LENGTH
                ? hash.substring(0, AUDIT_HASH_PREFIX_LENGTH) + "…" : hash;
        return UNNAMED_USB + " (" + displayHash + ")";
    }

    static String singleLineAuditName(String name) {
        return name == null ? null : AUDIT_NAME_SEPARATORS.matcher(name).replaceAll(" ");
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    static String usbModel(String vendor, String product) {
        return vendor == null && product == null ? "—"
                : (vendor == null || vendor.isBlank() ? "—" : vendor)
                + ":" + (product == null || product.isBlank() ? "—" : product);
    }
}
