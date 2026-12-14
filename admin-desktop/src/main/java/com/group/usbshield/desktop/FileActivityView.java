package com.group.usbshield.desktop;

import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.skin.VirtualFlow;
import javafx.scene.layout.VBox;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
    private static final String USB_PATH_LABEL = "Đường dẫn trên USB";
    private static final String PREVIOUS_USB_PATH_LABEL = "Đường dẫn cũ trên USB";
    private static final String NEW_USB_PATH_LABEL = "Đường dẫn mới trên USB";
    private static final String HOST_PATH_LABEL = "Đường dẫn trên máy";
    private static final BigDecimal BYTES_PER_UNIT = BigDecimal.valueOf(1024);
    private static final List<String> SIZE_UNITS = List.of("B", "KB", "MB", "GB", "TB");
    private static final Map<String, String> LOSSY_LABELS = Map.ofEntries(
            Map.entry("fileName", "Tệp"), Map.entry("usbPath", USB_PATH_LABEL),
            Map.entry("previousUsbPath", PREVIOUS_USB_PATH_LABEL), Map.entry("homePath", HOST_PATH_LABEL),
            Map.entry("program", "Chương trình"), Map.entry("linuxUsername", "Người dùng"),
            Map.entry("exe", "Chương trình"), Map.entry("device.port", "Cổng USB"),
            Map.entry("device.vidPid", "VID:PID"), Map.entry("device.serial", "Serial USB"),
            Map.entry("groupId", "Nhóm"));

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

    record Key(String endpointId, String transferOrRow) {}
    record Entry(FileActivity history, LiveFileActivity live, boolean awaitingHistory) {
        Entry(FileActivity history, LiveFileActivity live) { this(history, live, false); }

        Key key() {
            if (history == null) return new Key(live.endpointId(), live.transferId());
            return new Key(history.endpointId(), history.recordKey() == null ? "row-" + history.id() : history.recordKey());
        }
    }

    static final class LiveRows {
        private static final int MAX_REMEMBERED = 100 * 64;
        private static final long HISTORY_GRACE_SECONDS = 10;
        private record Observed(LiveFileActivity item, Instant expiresAt) {}

        private final LinkedHashMap<Key, Observed> recent = new LinkedHashMap<>();

        List<Entry> reconcile(List<FileActivity> history, List<LiveFileActivity> live, boolean includeNew, Instant now) {
            var current = merge(history, live, includeNew);
            if (!includeNew) {
                clear();
                return current;
            }
            var visible = new HashSet<Key>();
            for (var row : current) {
                var key = row.key();
                visible.add(key);
                if (row.history() == null) {
                    recent.putLast(key, new Observed(row.live(), now.plusSeconds(HISTORY_GRACE_SECONDS)));
                } else {
                    recent.remove(key);
                }
            }
            recent.values().removeIf(observed -> !observed.expiresAt().isAfter(now));
            while (recent.size() > MAX_REMEMBERED) recent.pollFirstEntry();

            var rows = new ArrayList<Entry>();
            recent.forEach((key, observed) -> {
                if (!visible.contains(key)) rows.add(new Entry(null, observed.item(), true));
            });
            rows.addAll(current);
            return rows;
        }

        void clear() { recent.clear(); }
    }

    private static List<Entry> merge(List<FileActivity> rows, List<LiveFileActivity> live, boolean includeNew) {
        var active = new LinkedHashMap<Key, LiveFileActivity>();
        for (var item : live) active.put(new Key(item.endpointId(), item.transferId()), item);
        var history = new ArrayList<Entry>(rows.size());
        for (var row : rows) {
            var key = new Entry(row, null).key();
            var progress = active.remove(key);
            history.add(new Entry(row, "ACTIVE".equals(row.state()) ? progress : null));
        }
        if (!includeNew || active.isEmpty()) return history;
        var result = new ArrayList<Entry>(history.size() + active.size());
        active.values().stream()
                .sorted(java.util.Comparator.comparing(LiveFileActivity::startedAt,
                                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder()))
                        .thenComparing(LiveFileActivity::endpointId).thenComparing(LiveFileActivity::transferId))
                .forEach(item -> result.add(new Entry(null, item)));
        result.addAll(history);
        return result;
    }

    static void show(TableView<DesktopTable.Row> table, List<FileActivity> rows, Consumer<Object> openDetails) {
        DesktopTable.showRows(table, tableRows(merge(rows, List.of(), false)), HEADINGS, openDetails, null, Map.of());
        @SuppressWarnings("unchecked")
        var column = (TableColumn<DesktopTable.Row, String>) table.getColumns().getLast();
        column.setPrefWidth(205);
        column.setMinWidth(185);
        column.setCellFactory(ignored -> new StatusCell());
    }

    static void update(TableView<DesktopTable.Row> table, List<Entry> entries) {
        var visible = table.getItems();
        var updated = tableRows(entries);
        var selected = key(table.getSelectionModel().getSelectedItem());
        int anchorIndex = table.lookup(".virtual-flow") instanceof VirtualFlow<?> flow && flow.getFirstVisibleCell() != null
                ? flow.getFirstVisibleCell().getIndex() : -1;
        var anchor = anchorIndex >= 0 && anchorIndex < visible.size() ? key(visible.get(anchorIndex)) : null;
        boolean sameOrder = visible.size() == updated.size();
        for (int i = 0; sameOrder && i < updated.size(); i++) {
            sameOrder = key(updated.get(i)).equals(key(visible.get(i)));
        }
        if (sameOrder) {
            for (int i = 0; i < updated.size(); i++) {
                if (!updated.get(i).equals(visible.get(i))) visible.set(i, updated.get(i));
            }
        } else {
            visible.setAll(updated);
        }
        int selectedIndex = index(updated, selected);
        if (selectedIndex >= 0 && !selected.equals(key(table.getSelectionModel().getSelectedItem()))) {
            table.getSelectionModel().select(selectedIndex);
        } else if (!sameOrder && selected != null && selectedIndex < 0) {
            table.getSelectionModel().clearSelection();
        }
        int updatedAnchor = index(updated, anchor);
        if (!sameOrder && anchorIndex > 0 && updatedAnchor >= 0 && updatedAnchor != anchorIndex) table.scrollTo(updatedAnchor);
    }

    private static Key key(DesktopTable.Row row) {
        return row == null ? null : ((Entry) row.source()).key();
    }

    private static int index(List<DesktopTable.Row> rows, Key key) {
        if (key != null) {
            for (int i = 0; i < rows.size(); i++) if (key.equals(key(rows.get(i)))) return i;
        }
        return -1;
    }

    private static List<DesktopTable.Row> tableRows(List<Entry> entries) {
        return entries.stream().map(entry -> {
            var live = entry.live();
            var history = entry.history();
            if (live == null) return new DesktopTable.Row(entry, cells(history));
            if (history != null) {
                var cells = new ArrayList<>(cells(history));
                cells.set(5, size(live.bytesDone()));
                cells.set(cells.size() - 1, progressLabel(live));
                return new DesktopTable.Row(entry, cells);
            }
            String host = hasText(live.endpointName()) ? live.endpointName() : live.endpointId();
            String usb = !hasText(live.deviceHash()) ? "Không xác định USB"
                    : name(hasText(live.deviceName()) ? live.deviceName() : live.deviceHash());
            return new DesktopTable.Row(entry, List.of(time(live.startedAt()), name(host), usb, direction(live.direction()),
                    name(live.fileName()), size(live.bytesDone()), name(live.linuxUsername()), name(live.program()),
                    entry.awaitingHistory() ? "Đang chờ bản ghi kết thúc" : progressLabel(live)), false);
        }).toList();
    }

    private static final class StatusCell extends TableCell<DesktopTable.Row, String> {
        private final ProgressBar bar = new ProgressBar();
        private final Label label = new Label();
        private final VBox content = new VBox(2, label, bar);

        StatusCell() { bar.setMaxWidth(Double.MAX_VALUE); }

        @Override protected void updateItem(String text, boolean empty) {
            super.updateItem(text, empty);
            var table = getTableView();
            int index = getIndex();
            var live = !empty && table != null && index >= 0 && index < table.getItems().size()
                    && table.getItems().get(index).source() instanceof Entry entry && !entry.awaitingHistory()
                    ? entry.live() : null;
            setAccessibleText(empty ? null : text);
            setText(empty || live != null ? null : text);
            setTooltip(empty || text == null || "—".equals(text) ? null
                    : DesktopTable.tooltip(DONE.equals(text) ? SAFE_REMOVAL : text));
            if (live == null) {
                setGraphic(null);
                return;
            }
            label.setText(text);
            bar.setProgress(progress(live));
            bar.setAccessibleText(text);
            setGraphic(content);
        }
    }

    private static double progress(LiveFileActivity live) {
        var total = live.bytesTotal();
        var done = Objects.requireNonNullElse(live.bytesDone(), BigInteger.ZERO);
        return total == null || total.signum() <= 0 ? ProgressBar.INDETERMINATE_PROGRESS
                : Math.min(1.0, Math.max(0.0, done.doubleValue() / total.doubleValue()));
    }

    private static String progressLabel(LiveFileActivity live) {
        double progress = progress(live);
        String done = size(live.bytesDone());
        if (progress < 0) return "Đang chép · " + done;
        return "Đang chép " + (int) (100 * progress) + "% · " + done + "/" + size(live.bytesTotal());
    }

    static List<String> cells(FileActivity row) {
        return List.of(time(row.occurredAt()), name(workstation(row)), usb(row), operation(row), name(row.fileName()),
                size(row.sizeBytes()), name(row.linuxUsername()), name(programName(row)), state(row.state(), row.agentCause()));
    }

    private static String programName(FileActivity row) {
        String exe = row.exe();
        return hasText(exe) ? exe.substring(exe.lastIndexOf('/') + 1) : row.program();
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
            case "RENAME" -> "Đổi tên";
            case "MOVE", "MOVE_TO", "MOVE_FROM" -> "Di chuyển";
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
        String usbPathLabel = hasText(row.previousUsbPath()) ? NEW_USB_PATH_LABEL : USB_PATH_LABEL;
        var details = new StringBuilder(lines("Thời điểm", time(row.occurredAt()), "Thao tác", operation(row),
                "USB", usb(row), "Trạng thái", state(row.state(), row.agentCause())))
                .append(field("Máy trạm", workstation(row)))
                .append(field("Tệp", row.fileName()))
                .append(usbPathField(PREVIOUS_USB_PATH_LABEL, row.previousUsbPath()))
                .append(usbPathField(usbPathLabel, row.usbPath()))
                .append(hasText(row.homePath()) ? field(HOST_PATH_LABEL, row.homePath()) : "")
                .append(field("Người dùng", row.linuxUsername()))
                .append(field("Chương trình", programName(row)));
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

    private static String usbPathField(String label, String path) {
        return hasText(path) ? field(label, "/" + path) : "";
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
        if (bytes == null) return "—";
        var value = new BigDecimal(bytes);
        int unit = 0;
        while (unit < SIZE_UNITS.size() - 1 && value.compareTo(BYTES_PER_UNIT) >= 0) {
            value = value.divide(BYTES_PER_UNIT);
            unit++;
        }
        var format = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN"));
        format.setMaximumFractionDigits(1);
        return format.format(value) + " " + SIZE_UNITS.get(unit);
    }

    private static String name(String value) { return text(displayName(value)); }
    private static boolean hasText(String value) { return value != null && !value.isBlank(); }
    private static String iso(Instant value) { return value == null ? "" : value.toString(); }
}
