package com.group.usbshield.desktop;

import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.concurrent.Task;
import javafx.css.PseudoClass;
import javafx.fxml.FXML;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.*;
import javafx.stage.Stage;

import javax.net.ssl.SSLException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import static com.group.usbshield.desktop.CentralData.*;
import static com.group.usbshield.desktop.DesktopLabels.time;
import static com.group.usbshield.desktop.DesktopLabels.status;
import static com.group.usbshield.desktop.DesktopLabels.displayName;
import static com.group.usbshield.desktop.DesktopLabels.field;
import static com.group.usbshield.desktop.DesktopLabels.lines;
import static com.group.usbshield.desktop.DesktopLabels.text;
import com.group.usbshield.desktop.DesktopTable.Row;

final class DesktopController implements AutoCloseable {
    private static final String ALL_STATES = "Tất cả";
    private static final PseudoClass CURRENT_PAGE = PseudoClass.getPseudoClass("current-page");
    private static final Pattern REASON_EDGE_SPACES = Pattern.compile("(?U)^\\s+|\\s+$");
    private enum View {
        DASHBOARD("Tổng quan"), ENDPOINTS("Máy trạm"), DEVICES("USB"),
        WHITELIST("Danh sách cho phép"), EVENTS("Sự kiện USB"), FILE_ACTIVITY("Hoạt động tệp"),
        AUDIT("Nhật ký quản trị"),
        SETTINGS("Cài đặt tài khoản");
        final String title;
        View(String title) { this.title = title; }
    }
    private record Filters(String search, String state, String eventType, LocalDate from, LocalDate to,
                           String fileEndpoint, String fileUsb) {
        DateRange dates(ZoneId zone) {
            return new DateRange(from == null ? null : from.atStartOfDay(zone).toInstant(),
                    to == null ? null : to.plusDays(1).atStartOfDay(zone).toInstant());
        }
    }
    private record Location(View view, String workstation, Filters filters, int page) {}
    private record LivePage(Page<FileActivity> history, List<LiveFileActivity> active) {}

    private final DesktopBackend client;
    private final Clock clock = Clock.systemDefaultZone();
    private final FileActivityView.LiveRows liveRows = new FileActivityView.LiveRows();
    private final boolean demo;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "usbshield-desktop-io");
        thread.setDaemon(true);
        return thread;
    });
    private Task<?> active;
    private String pendingNotice;
    private Task<LivePage> liveTask;
    private Timeline liveTimer;
    private Instant liveLastUpdated;
    private Instant liveRetryAt = Instant.MIN;
    private String liveNotice;
    private volatile boolean closed;
    private View view = View.DASHBOARD;
    private int pageIndex;
    private boolean hasNext;
    private Filters appliedFilters;
    private Map<View, Button> navigation;
    private final ArrayDeque<Location> backStack = new ArrayDeque<>();
    private Endpoint scope;
    private Filters activeLoadFilters;

    @FXML private VBox login;
    @FXML private Button createAccountButton;
    @FXML private Label demoLogin;
    @FXML private Label demoSidebar;
    @FXML private Button createSlotButton;
    @FXML private VBox scopeHeader;
    @FXML private Label scopeSummary;
    @FXML private FlowPane scopeActions;
    @FXML private BorderPane workspace;
    @FXML private TextField username;
    @FXML private PasswordField password;
    @FXML private Label identity;
    @FXML private Label title;
    @FXML private Button dashboardNav;
    @FXML private Button endpointsNav;
    @FXML private Button devicesNav;
    @FXML private Button whitelistNav;
    @FXML private Button eventsNav;
    @FXML private Button fileActivityNav;
    @FXML private Button auditNav;
    @FXML private Button settingsNav;
    @FXML private Label notice;
    @FXML private ProgressIndicator progress;
    @FXML private Button cancel;
    @FXML private FlowPane searchBar;
    @FXML private Button findButton;
    @FXML private Button refreshButton;
    @FXML private TextField query;
    @FXML private TextField fileEndpointFilter;
    @FXML private TextField fileUsbFilter;
    @FXML private ComboBox<String> stateFilter;
    @FXML private ComboBox<String> eventType;
    @FXML private DatePicker fromDate;
    @FXML private DatePicker toDate;
    @FXML private Label fromLabel;
    @FXML private Label toLabel;
    @FXML private FlowPane dashboard;
    @FXML private HBox dashboardCaption;
    @FXML private TableView<Row> table;
    @FXML private HBox paging;
    @FXML private Label pageLabel;
    @FXML private Button previous;
    @FXML private Button next;
    @FXML private HBox dataToolbar;
    @FXML private VBox dataPane;
    @FXML private VBox accountSettings;
    @FXML private AccountSettingsController accountSettingsController;

    DesktopController(DesktopBackend client) {
        this.client = client;
        demo = client instanceof DemoBackend;
    }

    @FXML private void initialize() {
        liveTimer = new Timeline(new KeyFrame(javafx.util.Duration.seconds(2), ignored -> pollFileActivity()));
        liveTimer.setCycleCount(Animation.INDEFINITE);
        table.setPlaceholder(new Label("Không có kết quả."));
        table.setColumnResizePolicy(TableView.UNCONSTRAINED_RESIZE_POLICY);
        table.setRowFactory(ignored -> {
            var row = new TableRow<Row>();
            row.setOnMouseClicked(event -> {
                if (view != View.DEVICES && event.getClickCount() == 2 && !row.isEmpty()
                        && !(event.getTarget() instanceof Node node && inside(node, Button.class))) openDetails(row.getItem().source());
            });
            return row;
        });
        table.setOnKeyPressed(event -> {
            if (view == View.DEVICES || event.getCode() != javafx.scene.input.KeyCode.ENTER
                    || event.getTarget() instanceof Node node && inside(node, Button.class)) return;
            var selected = table.getSelectionModel().getSelectedItem();
            if (selected != null) {
                openDetails(selected.source());
                event.consume();
            }
        });
        show(createAccountButton, !demo);
        show(demoLogin, demo);
        show(demoSidebar, demo);
        configureSearchControls();
        navigation = Map.of(View.DASHBOARD, dashboardNav, View.ENDPOINTS, endpointsNav,
                View.DEVICES, devicesNav, View.WHITELIST, whitelistNav, View.EVENTS, eventsNav,
                View.FILE_ACTIVITY, fileActivityNav, View.AUDIT, auditNav, View.SETTINGS, settingsNav);
        workspace.addEventFilter(MouseEvent.MOUSE_PRESSED, event -> {
            if (event.getTarget() instanceof Node node && inside(node, DatePicker.class)) return;
            if (fromDate.isFocused() || toDate.isFocused()) workspace.requestFocus();
        });
        stateFilter.setButtonCell(allStatesCell());
        stateFilter.setCellFactory(ignored -> filterCell(false));
        eventType.setButtonCell(allStatesCell());
        eventType.setCellFactory(ignored -> filterCell(false));
        accountSettingsController.configure(this::changeCredentials, error -> message(error, true));
        showLogin();
    }

    private void configureSearchControls() {
        searchBar.getChildren().removeAll(stateFilter, eventType, fromLabel, fromDate, toLabel, toDate);
        var stateLabel = new Label();
        stateLabel.textProperty().bind(stateFilter.accessibleTextProperty());
        var typeLabel = new Label();
        typeLabel.textProperty().bind(eventType.accessibleTextProperty());
        stateFilter.setPrefWidth(144);
        eventType.setPrefWidth(144);
        fromDate.setPrefWidth(143);
        toDate.setPrefWidth(143);
        searchBar.getChildren().addAll(searchBar.getChildren().indexOf(findButton), List.of(
                filterGroup(stateLabel, stateFilter), filterGroup(typeLabel, eventType),
                filterGroup(fromLabel, fromDate), filterGroup(toLabel, toDate)));
        refreshButton.setTooltip(DesktopTable.tooltip("Xóa bộ lọc và tải lại từ trang đầu."));
        findButton.setTooltip(DesktopTable.tooltip("Tìm theo từ khóa và áp dụng các bộ lọc đang chọn."));
        query.setTooltip(DesktopTable.tooltip("Tìm trên các cột thông tin. Dùng bộ lọc riêng cho trạng thái và thời gian."));
        fileUsbFilter.setTooltip(DesktopTable.tooltip("Nhập HASH hoặc UNKNOWN để tìm hoạt động chưa xác định USB."));
        table.widthProperty().addListener((ignored, before, after) -> DesktopTable.fitColumns(table));
    }

    private static HBox filterGroup(Label label, Control control) {
        label.setLabelFor(control);
        var group = new HBox(6, label, control);
        group.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        group.visibleProperty().bind(control.visibleProperty());
        group.managedProperty().bind(control.managedProperty());
        return group;
    }

    @FXML private void signIn() {
        String account = username.getText().strip();
        String secret = password.getText();
        password.clear();
        if (account.isEmpty() || secret.isBlank()) {
            message("Nhập tên tài khoản và mật khẩu.", true);
            return;
        }
        run(() -> client.login(account, secret), session -> {
            identity.setText(session.username());
            show(login, false);
            show(workspace, true);
            navigate(View.DASHBOARD);
        }, false);
    }

    @FXML private void openAccountCreation() {
        if (active != null) return;
        password.clear();
        run(() -> {
            WindowsAccountSetup.installed().openForm();
            return null;
        }, ignored -> message("Hoàn tất tạo tài khoản trong cửa sổ vừa mở.", false), false,
                failure -> message(failure.getMessage(), true));
        message("Đang chờ xác nhận quyền quản trị Windows…", false);
    }

    @FXML private void signOut() {
        run(() -> { client.logout(); return null; }, ignored -> showLogin(), false, problem -> {
            showLogin();
            message("Đã xóa phiên cục bộ. Central chưa xác nhận đăng xuất.", true);
        });
    }

    private void showLogin() {
        stopLivePolling();
        pendingNotice = null;
        scope = null;
        backStack.clear();
        show(workspace, false);
        show(login, true);
        table.getItems().clear();
        dashboard.getChildren().clear();
        identity.setText("");
        appliedFilters = null;
        query.clear();
        stateFilter.setValue(null);
        password.clear();
        accountSettingsController.clear();
        message("", false);
    }

    @FXML private void openDashboard() { navigate(View.DASHBOARD); }
    @FXML private void openEndpoints() { navigate(View.ENDPOINTS); }
    @FXML private void openDevices() { navigate(View.DEVICES); }
    @FXML private void openWhitelist() { navigate(View.WHITELIST); }
    @FXML private void openEvents() { navigate(View.EVENTS); }
    @FXML private void openFileActivity() { navigate(View.FILE_ACTIVITY); }
    @FXML private void openAudit() { navigate(View.AUDIT); }
    @FXML private void openSettings() {
        if (view != View.SETTINGS) navigate(View.SETTINGS);
    }

    private void navigate(View target) {
        scope = null;
        backStack.clear();
        showView(target, null);
    }

    private void showView(View target, Location restore) {
        stopLivePolling();
        view = target;
        table.getItems().clear();
        dashboard.getChildren().clear();
        pageIndex = 0;
        appliedFilters = null;
        pageLabel.setText("");
        setPageButtons(0, false);
        table.setPlaceholder(new Label("Đang chờ dữ liệu…"));
        navigation.forEach((page, button) -> {
            button.pseudoClassStateChanged(CURRENT_PAGE, page == target);
            button.setAccessibleHelp(page == target ? "Trang hiện hành" : null);
        });
        title.setText(scope == null ? target.title : text(displayName(scope.hostname())) + " · " + target.title);
        title.setTooltip(scope == null ? null : new Tooltip(title.getText()));
        show(scopeHeader, scope != null);
        show(createSlotButton, target == View.ENDPOINTS && scope == null);
        boolean settings = target == View.SETTINGS;
        show(dataToolbar, !settings);
        show(dataPane, !settings);
        show(accountSettings, settings);
        if (settings) {
            accountSettingsController.open(identity.getText());
            message("", false);
            return;
        }
        accountSettingsController.clear();
        query.clear();
        fileEndpointFilter.clear();
        fileUsbFilter.clear();
        var states = switch (target) {
            case ENDPOINTS -> List.of("online", "offline");
            case DEVICES -> List.of("allowed", "blocked", "detected", "disconnected");
            case EVENTS -> demo ? List.of("ALLOWED", "BLOCKED", "SUCCEEDED", "FAILED")
                    : List.of("ALLOWED", "BLOCKED", "DETECTED", "SUCCEEDED");
            case FILE_ACTIVITY -> FileActivityView.STATES;
            default -> List.<String>of();
        };
        stateFilter.getItems().setAll(states);
        stateFilter.getItems().addFirst(ALL_STATES);
        stateFilter.getSelectionModel().selectFirst();
        show(stateFilter, !states.isEmpty());
        boolean searchable = target != View.DASHBOARD && target != View.AUDIT;
        stateFilter.setAccessibleText(target == View.EVENTS ? "Kết quả" : "Trạng thái");
        boolean fileActivity = target == View.FILE_ACTIVITY;
        eventType.setAccessibleText(fileActivity ? "Hướng" : "Loại sự kiện");
        if (fileActivity) {
            eventType.getItems().setAll(ALL_STATES);
            eventType.getItems().addAll(FileActivityView.DIRECTIONS);
        } else if (demo) {
            eventType.getItems().setAll(ALL_STATES, "CONNECTED", "DISCONNECTED", "DEMO_ALLOW", "DEMO_REVOKE");
        } else {
            eventType.getItems().setAll(ALL_STATES, "CONNECTED", "DISCONNECTED", "POLICY_ALLOW_APPLIED", "POLICY_REVOKE_APPLIED");
        }
        eventType.getSelectionModel().selectFirst();
        show(eventType, target == View.EVENTS || fileActivity);
        show(fileEndpointFilter, fileActivity && scope == null);
        show(fileUsbFilter, fileActivity);
        show(searchBar, searchable);
        show(fromDate, searchable);
        show(toDate, searchable);
        fromDate.setValue(null);
        toDate.setValue(null);
        show(paging, target != View.DASHBOARD);
        show(dashboard, target == View.DASHBOARD);
        show(dashboardCaption, target == View.DASHBOARD);
        if (scope != null) renderScope();
        if (restore == null || restore.filters() == null) {
            reload(0);
            return;
        }
        var saved = restore.filters();
        query.setText(saved.search());
        if (!saved.state().isEmpty()) stateFilter.getSelectionModel().select(saved.state());
        if (!saved.eventType().isEmpty()) eventType.getSelectionModel().select(saved.eventType());
        fromDate.setValue(saved.from());
        toDate.setValue(saved.to());
        fileEndpointFilter.setText(saved.fileEndpoint());
        fileUsbFilter.setText(saved.fileUsb());
        appliedFilters = saved;
        reload(restore.page());
    }

    @FXML private void search() { reload(0); }
    @FXML private void refresh() {
        query.clear();
        fileEndpointFilter.clear();
        fileUsbFilter.clear();
        stateFilter.getSelectionModel().selectFirst();
        eventType.getSelectionModel().selectFirst();
        fromDate.setValue(null);
        toDate.setValue(null);
        reloadCurrent(0, draftFilters());
    }

    private void reloadCurrent(int index, Filters filters) {
        if (scope == null) reload(index, filters);
        else reloadScope(index, filters);
    }
    @FXML private void previousPage() { if (pageIndex > 0) reload(pageIndex - 1, currentPageFilters()); }
    @FXML private void nextPage() { if (hasNext) reload(pageIndex + 1, currentPageFilters()); }
    @FXML private void cancelRead() { if (active != null) active.cancel(true); }

    private void reload(int index) {
        reload(index, draftFilters());
    }

    private Filters draftFilters() {
        return new Filters(query.getText(), selected(stateFilter), selected(eventType), fromDate.getValue(),
                toDate.getValue(), fileEndpointFilter.getText(), fileUsbFilter.getText());
    }

    private Filters currentPageFilters() {
        return appliedFilters == null ? draftFilters() : appliedFilters;
    }

    private void reload(int index, Filters filters) {
        if (view == View.SETTINGS) return;
        if (filters.from() != null && filters.to() != null && filters.to().isBefore(filters.from())) {
            message("Chọn khoảng ngày hợp lệ.", true);
            return;
        }
        DateRange dates = filters.dates(ZoneId.systemDefault());
        String workstation = scope == null ? "" : scope.endpointId();
        int requestedPage = filters.equals(appliedFilters) ? index : 0;
        Task<?> previousTask = active;
        switch (view) {
            case DASHBOARD -> loadDashboard();
            case ENDPOINTS -> run(() -> client.endpoints(requestedPage, filters.search(), filters.state(), dates), page -> present(page,
                    List.of("Máy trạm", "Kết nối", "IP", "OS", "Người dùng", "Policy/ACK", "USBGuard", "Liên lạc cuối"),
                    e -> endpointCells(e, health(e))), true);
            case DEVICES -> run(() -> client.devices(requestedPage, filters.search(), workstation, filters.state(), null, dates), page -> present(page,
                    List.of("USB", "Máy trạm", "VID:PID", "Serial", "Trạng thái", "Whitelist", "Ghi nhận cuối"),
                    DesktopController::deviceCells), true);
            case WHITELIST -> run(() -> client.whitelist(requestedPage, filters.search(), workstation, "", dates), this::presentWhitelist, true);
            case EVENTS -> loadEvents(requestedPage, workstation, filters, dates);
            case FILE_ACTIVITY -> {
                var params = fileActivityFilters(filters, dates);
                run(() -> client.fileActivity(requestedPage, params), this::presentFileActivity, true);
            }
            case AUDIT -> run(() -> client.audit(requestedPage), page -> present(page,
                    List.of("Thời điểm", "Tài khoản", "Thao tác", "Lý do", "Máy trạm", "USB", "Revision", "Kết quả"),
                    DesktopController::auditCells), true);
            case SETTINGS -> throw new IllegalStateException("Settings has no data refresh");
        }
        if (active != null && active != previousTask) activeLoadFilters = filters;
    }

    private void presentWhitelist(Page<Rule> page) {
        present(page, List.of("USB", "Máy trạm", "VID:PID", "Serial", "Thời điểm cấp"),
                DesktopController::ruleCells);
    }

    private void loadDashboard() {
        var today = LocalDate.now();
        var zone = ZoneId.systemDefault();
        run(() -> client.dashboard(today.atStartOfDay(zone).toInstant(), today.plusDays(1).atStartOfDay(zone).toInstant()),
                snapshot -> {
                    var totals = snapshot.summary();
                    var counts = snapshot.endpoints();
                    dashboard.getChildren().setAll(metric("Tổng máy trạm", counts.onlineEndpoints() + counts.offlineEndpoints()),
                            metric("Trực tuyến", counts.onlineEndpoints()), metric("Ngoại tuyến", counts.offlineEndpoints()),
                            metric("USB từng ghi nhận", totals.totalDevices()),
                            metric("Sự kiện đã lưu", totals.recentEvents()));
                    displayRows(snapshot.recent().stream().limit(DesktopBackend.PAGE_SIZE).toList(),
                            eventHeadings(), DesktopController::eventCells);
                }, true);
    }

    private void loadEvents(int index, String workstation, Filters draft, DateRange dates) {
        var filters = Map.of("endpointId", workstation, "q", draft.search(), "outcome", draft.state(),
                "eventType", draft.eventType(), "from", iso(dates.from()),
                "to", dates.before() == null ? "" : dates.before().minus(1, ChronoUnit.MICROS).toString());
        run(() -> client.events(index, filters), page -> present(page, eventHeadings(), DesktopController::eventCells), true);
    }

    private static String iso(Instant time) { return time == null ? "" : time.toString(); }

    static Instant inclusiveEventEnd(LocalDate date, ZoneId zone) {
        return date.plusDays(1).atStartOfDay(zone).toInstant().minus(1, ChronoUnit.MICROS);
    }

    private static String selected(ComboBox<String> combo) {
        String value = combo.getValue();
        return ALL_STATES.equals(value) ? "" : Objects.toString(value, "");
    }

    private ListCell<String> allStatesCell() {
        return filterCell(true);
    }

    private ListCell<String> filterCell(boolean button) {
        return new ListCell<>() {
            @Override protected void updateItem(String value, boolean empty) {
                super.updateItem(value, empty);
                if (value == null) {
                    setText(button ? ALL_STATES : null);
                } else if (view == View.FILE_ACTIVITY && !ALL_STATES.equals(value)) {
                    setText(FileActivityView.STATES.contains(value)
                            ? FileActivityView.state(value, null) : FileActivityView.direction(value));
                } else {
                    setText(switch (value) {
                    case "SUCCEEDED" -> "Thành công";
                    case "FAILED" -> "Thất bại";
                    case "DEMO_ALLOW" -> "Áp dụng Allow";
                    case "DEMO_REVOKE" -> "Áp dụng Revoke";
                    case "UNKNOWN" -> "Chưa xác định";
                    default -> status(value);
                    });
                }
            }
        };
    }

    private static boolean inside(Node node, Class<? extends Node> type) {
        for (Node current = node; current != null; current = current.getParent()) {
            if (type.isInstance(current)) return true;
        }
        return false;
    }

    private static List<String> eventHeadings() {
        return List.of("Thời điểm", "Sự kiện", "Quyết định / Kết quả", "Máy trạm", "USB", "Người dùng");
    }

    static List<String> endpointCells(Endpoint endpoint, String health) {
        return cells(displayName(endpoint.hostname()), status(endpoint.status()), endpoint.ipAddress(),
                displayName(endpoint.operatingSystem()), displayName(endpoint.currentUser()),
                text(endpoint.policyVersion()) + " / " + text(endpoint.appliedPolicyVersion()), health, time(endpoint.lastSeen()));
    }

    static List<String> deviceCells(Device usb) {
        return cells(displayName(usb.name()), displayName(usb.endpointName()), vidPid(usb.vendorId(), usb.productId()),
                displayName(usb.serialNumber()), status(usb.status()), whitelistStatus(usb), time(usb.detectedAt()));
    }

    static List<String> ruleCells(Rule rule) {
        return cells(displayName(rule.name()), displayName(rule.endpointName()), vidPid(rule.vendorId(), rule.productId()),
                displayName(rule.serial()), time(rule.createdAt()));
    }

    static List<String> eventCells(Event event) {
        var usb = event.device();
        return cells(time(event.occurredAt()), DesktopLabels.eventType(event), DesktopLabels.eventResult(event),
                displayName(event.hostname()), displayName(usb == null ? null : usb.name()), displayName(DesktopLabels.eventUser(event)));
    }

    static List<String> auditCells(Audit audit) {
        return cells(time(audit.occurredAt()), audit.actorUsername(), status(audit.action()), auditReason(audit),
                DesktopLabels.auditWorkstation(audit), DesktopLabels.auditUsb(audit), audit.policyVersion(),
                DesktopLabels.adminOutcome(audit.outcome()));
    }

    private <T> void present(Page<T> page, List<String> headings, Function<T, List<String>> adapter) {
        displayRows(page.content(), headings, adapter);
        presentPage(page);
    }

    private void presentFileActivity(Page<FileActivity> page) {
        liveRows.clear();
        FileActivityView.show(table, page.content(), this::openDetails);
        presentPage(page);
        liveLastUpdated = clock.instant();
        liveRetryAt = Instant.MIN;
        liveTimer.playFromStart();
    }

    private Map<String, String> fileActivityFilters(Filters filters, DateRange dates) {
        return FileActivityView.filters(filters.search(), scope == null ? filters.fileEndpoint() : scope.endpointId(),
                filters.fileUsb(), filters.state(), filters.eventType(), dates);
    }

    private void pollFileActivity() {
        if (closed || view != View.FILE_ACTIVITY || liveTask != null || active != null || appliedFilters == null
                || !visibleWorkspace() || clock.instant().isBefore(liveRetryAt)) return;
        int page = pageIndex;
        var params = fileActivityFilters(appliedFilters, appliedFilters.dates(ZoneId.systemDefault()));
        String endpointId = params.get("endpointId");
        boolean includeNew = page == 0 && params.values().stream().allMatch(String::isBlank);
        var task = new Task<LivePage>() {
            @Override protected LivePage call() throws Exception {
                var live = client.fileActivityLive(endpointId);
                return new LivePage(client.fileActivity(page, params), live);
            }
        };
        task.setOnSucceeded(event -> {
            if (liveTask != task) return;
            liveTask = null;
            var updates = task.getValue();
            var now = clock.instant();
            FileActivityView.update(table, liveRows.reconcile(updates.history().content(), updates.active(), includeNew, now));
            presentPage(updates.history());
            liveLastUpdated = now;
            liveRetryAt = Instant.MIN;
            if (Objects.equals(notice.getText(), liveNotice)) message("", false);
            liveNotice = null;
        });
        task.setOnFailed(event -> {
            if (liveTask != task) return;
            liveTask = null;
            if (returnToLoginIfSessionExpired(task.getException())) return;
            liveRetryAt = clock.instant().plusSeconds(10);
            liveNotice = "Cập nhật lúc " + DateTimeFormatter.ofPattern("HH:mm:ss").withZone(clock.getZone())
                    .format(liveLastUpdated);
            message(liveNotice, true);
        });
        liveTask = task;
        worker.execute(task);
    }

    private boolean visibleWorkspace() {
        var scene = workspace.getScene();
        var window = scene == null ? null : scene.getWindow();
        return workspace.isVisible() && window != null && window.isShowing()
                && (!(window instanceof Stage stage) || !stage.isIconified());
    }

    private void stopLivePolling() {
        if (liveTimer != null) liveTimer.stop();
        cancelLiveRequest();
        liveRows.clear();
        liveNotice = null;
    }

    private void cancelLiveRequest() {
        var task = liveTask;
        liveTask = null;
        if (task != null) task.cancel(true);
    }

    private void presentPage(Page<?> page) {
        pageIndex = page.page();
        pageLabel.setText("Trang " + (pageIndex + 1) + "  ·  " + page.totalElements() + " kết quả");
        setPageButtons(pageIndex, page.hasNext());
    }

    private <T> void displayRows(List<T> items, List<String> headings, Function<T, List<String>> adapter) {
        boolean usb = view == View.DEVICES;
        DesktopTable.show(table, items, headings, adapter, usb ? null : this::openDetails,
                usb ? row -> usbActions((Device) row) : null);
    }

    private void setPageButtons(int index, boolean more) {
        hasNext = more;
        previous.setDisable(index == 0);
        next.setDisable(!more);
    }

    private List<DesktopTable.RowAction> usbActions(Device usb) {
        if (!identifiable(usb)) return List.of();
        if (Boolean.FALSE.equals(usb.whitelisted())) {
            return List.of(new DesktopTable.RowAction("Cho phép", () -> allowDevice(usb)));
        }
        if (Boolean.TRUE.equals(usb.whitelisted())) {
            return List.of(new DesktopTable.RowAction("Thu hồi", () -> revokeDevice(usb)));
        }
        return List.of();
    }

    private static void addAction(FlowPane target, String label, Runnable handler) {
        var button = new Button(label);
        button.setOnAction(event -> handler.run());
        target.getChildren().add(button);
    }

    private void openDetails(Object row) {
        if (active != null || view == View.DEVICES) return;
        switch (row) {
            case Endpoint endpoint -> openScope(endpoint.endpointId());
            case Rule rule -> ruleDetail(rule);
            case Event event -> run(() -> client.event(event.id()), this::eventDetail, true);
            case FileActivityView.Entry entry when entry.history() != null -> run(() -> client.fileActivityDetail(entry.history().id()),
                    fresh -> detail("Chi tiết hoạt động tệp", FileActivityView.detail(fresh)), true);
            case Audit audit -> auditDetail(audit);
            default -> { }
        }
    }

    private void ruleDetail(Rule rule) {
        var dialog = detailDialog("Chi tiết quy tắc", ruleDetailText(rule));
        var revoke = new ButtonType("Thu hồi quyền USB", ButtonBar.ButtonData.OTHER);
        dialog.getDialogPane().getButtonTypes().addFirst(revoke);
        if (dialog.showAndWait().orElse(ButtonType.CLOSE) == revoke) revokeRule(rule);
    }

    static String ruleDetailText(Rule rule) {
        return lines("ID máy trạm", rule.endpointId(), "Mã nhận dạng USB (HASH)", rule.fingerprintValue(),
                "VID:PID", vidPid(rule.vendorId(), rule.productId()))
                + field("Serial", rule.serial()) + lines("Thời điểm cấp", time(rule.createdAt()));
    }

    private void auditDetail(Audit a) {
        var dialog = detailDialog("Nhật ký quản trị", auditDetailText(a));
        var checkRevoke = new ButtonType("Trạng thái thực thi Revoke", ButtonBar.ButtonData.OTHER);
        if ("POLICY_REVOKE".equals(a.action()) && a.endpointId() != null && a.deviceHash() != null) {
            dialog.getDialogPane().getButtonTypes().addFirst(checkRevoke);
        }
        if (dialog.showAndWait().orElse(ButtonType.CLOSE) == checkRevoke) {
            run(() -> client.endpointDetail(a.endpointId()),
                    fresh -> endpointDetail(fresh, a.deviceHash(), a.policyVersion()), true);
        }
    }

    static String auditDetailText(Audit a) {
        if (FileActivityView.isMonitorAudit(a.action())) return FileActivityView.auditDetail(a);
        String endpointId = DesktopLabels.auditEndpointId(a);
        String details = lines("Thao tác", status(a.action()), "Mã thao tác", a.action(),
                "Tài khoản", a.actorUsername(), "Thời điểm", time(a.occurredAt()),
                "Kết quả", DesktopLabels.adminOutcome(a.outcome()), "Lý do", auditReason(a))
                + field("Máy trạm", a.endpointName());
        if (endpointId != null) details += lines("ID máy trạm", endpointId);
        details += field("USB", a.deviceName());
        if (a.deviceHash() != null && !a.deviceHash().isBlank()) details += lines("HASH", a.deviceHash());
        String targetId = a.targetId();
        if (targetId != null && !targetId.isBlank() && !"—".equals(targetId)
                && !targetId.equals(endpointId) && !targetId.equals(a.deviceHash())) {
            details += lines("Mã đối tượng", targetId);
        }
        String policy = a.policyVersion() == null ? "" : lines(
                "Revision gửi", a.policyVersion(), "Revision đã ACK hiện tại", a.currentAppliedRevision());
        String enforcement = a.enforcementOutcome() == null ? "" : lines("Bằng chứng Revoke gần nhất đã lưu",
                DesktopLabels.enforcement(a.enforcementOutcome()), "Central nhận", time(a.enforcementReceivedAt()),
                "USB phù hợp", a.enforcementMatched(),
                "Đã xác minh", a.enforcementVerified()) + field("Lỗi", a.enforcementFailure());
        return details + policy + enforcement;
    }

    private static String auditReason(Audit audit) {
        if (audit.reason() != null && !audit.reason().isBlank()) return audit.reason();
        return "POLICY_ALLOW".equals(audit.action()) || "POLICY_REVOKE".equals(audit.action())
                ? "Chưa có lý do lưu" : "Không áp dụng";
    }

    private void openScope(String workstation) {
        run(() -> client.endpoint(workstation), fresh -> {
            backStack.push(new Location(view, scope == null ? null : scope.endpointId(), appliedFilters, pageIndex));
            scope = fresh;
            showView(View.DEVICES, null);
        }, true);
    }

    private void reloadScope(int index, Filters filters) {
        String workstation = scope.endpointId();
        run(() -> client.endpoint(workstation), fresh -> {
            scope = fresh;
            renderScope();
            reload(index, filters);
        }, true);
    }

    @FXML private void backFromDetail() {
        var back = backStack.peek();
        if (back == null) return;
        if (back.workstation() == null) {
            backStack.pop();
            scope = null;
            showView(back.view(), back);
        } else {
            run(() -> client.endpoint(back.workstation()), fresh -> {
                backStack.pop();
                scope = fresh;
                showView(back.view(), back);
            }, true);
        }
    }

    private void renderScope() {
        var workstation = scope;
        String summary = text(workstation.endpointId()) + "  ·  " + status(workstation.status())
                + "  ·  USBGuard " + health(workstation) + "  ·  Policy " + text(workstation.policyVersion())
                + " / ACK " + text(workstation.appliedPolicyVersion()) + FileActivityView.monitorNotice(workstation);
        scopeSummary.setText(summary);
        scopeSummary.setTooltip(DesktopTable.tooltip(summary));
        scopeActions.getChildren().clear();
        scopeAction("Thông tin máy trạm", () -> detail(text(displayName(workstation.hostname())),
                endpointSummary(workstation, health(workstation))));
        scopeAction("USB đã thấy", () -> showView(View.DEVICES, null));
        scopeAction("Quyền cho phép", () -> showView(View.WHITELIST, null));
        scopeAction("Sự kiện USB", () -> showView(View.EVENTS, null));
        if (workstation.fileMonitorEnabled() != null && workstation.policyVersion() != null) {
            String action = workstation.fileMonitorEnabled() ? "Tắt theo dõi tệp" : "Bật theo dõi tệp";
            scopeAction(action, () -> toggleFileMonitor(workstation, action));
        }
        scopeAction("Cấp vé đăng ký", () -> issueTicket(workstation.endpointId()));
        scopeAction("Thu hồi thông tin xác thực Agent", () -> revokeCredential(workstation));
    }

    private void scopeAction(String title, Runnable handler) { addAction(scopeActions, title, handler); }

    private void toggleFileMonitor(Endpoint endpoint, String action) {
        String description = field("Máy trạm", endpoint.hostname())
                + lines("ID máy trạm", endpoint.endpointId(), "Revision hiện tại", endpoint.policyVersion());
        policyReason(action, description.stripTrailing(), action).ifPresent(reason -> {
            UUID operation = UUID.randomUUID();
            change(() -> client.setFileMonitor(endpoint.endpointId(), !endpoint.fileMonitorEnabled(),
                    reason, endpoint.policyVersion(), operation),
                    "Đã lưu thay đổi theo dõi tệp. Agent áp dụng ở lần đồng bộ tới.");
        });
    }

    private void revokeDevice(Device usb) {
        run(() -> client.whitelist(0, "", usb.endpointId(), usb.hash()).content().stream()
                .filter(rule -> usb.endpointId().equals(rule.endpointId()) && usb.hash().equals(rule.fingerprintValue()))
                .findFirst().orElseThrow(() -> new DesktopBackend.RequestFailure(404)), this::revokeRule, true);
    }

    private static boolean identifiable(Device usb) {
        return usb.usbDeviceId() != null && usb.hash() != null && !usb.hash().isBlank();
    }

    private static String whitelistStatus(Device usb) {
        if (usb.whitelisted() == null) return "Chưa xác định quyền";
        return usb.whitelisted() ? "Có quyền" : "Chưa cấp quyền";
    }

    private static String vidPid(String vendor, String product) {
        return DesktopLabels.usbModel(vendor, product);
    }

    static String endpointSummary(Endpoint e, String health) {
        return field("Tên máy", e.hostname()) + lines("ID máy trạm", e.endpointId())
                + field("Hệ điều hành", e.operatingSystem()) + lines("Địa chỉ", e.ipAddress())
                + field("Người dùng Ubuntu", e.currentUser()) + lines("Kết nối", status(e.status()),
                "Liên lạc cuối", time(e.lastSeen()), "USBGuard", health, "Kiểm tra cuối", time(e.usbGuardCheckedAt()),
                "Policy mong muốn", e.policyVersion(), "Policy Agent đã ACK", e.appliedPolicyVersion());
    }

    private void endpointDetail(EndpointDetail snapshot, String hash, Long revision) {
        var e = snapshot.endpoint();
        var sameRevoke = new EndpointDetail(e, snapshot.enforcement().stream()
                .filter(result -> Objects.equals(revision, result.revokeRevision())).toList());
        String content = lines("ID máy trạm", e.endpointId(), "Policy mong muốn", e.policyVersion(),
                "Policy Agent đã ACK", e.appliedPolicyVersion()) + "\n" + enforcementText(sameRevoke, hash, Instant.now());
        detail("Kết quả Revoke · " + text(displayName(e.hostname())), content);
    }

    static String enforcementText(EndpointDetail snapshot, String hash, Instant now) {
        var content = new StringBuilder(lines("Thời điểm tải", time(now.toString())));
        content.append("Mở lại để kiểm tra kết quả mới. Kết quả có bằng chứng chỉ có giá trị trong thời hạn hiển thị.\n\n");
        var results = snapshot.enforcement().stream().filter(result -> hash == null || hash.equals(result.hash())).toList();
        if (results.isEmpty()) content.append("Chưa có yêu cầu Revoke đang hiệu lực.\n");
        for (var result : results) {
            content.append(lines("HASH", result.hash(), "Revision Revoke", result.revokeRevision()));
            Instant expiry = DesktopLabels.parseTime(result.validUntil());
            if (result.validUntil() != null && (expiry == null || !expiry.isAfter(now))) {
                content.append(lines("Kết quả", "Bằng chứng đã hết hạn", "Hết hạn lúc", DesktopLabels.expiryTime(expiry))).append('\n');
                continue;
            }
            content.append(lines("Kết quả", DesktopLabels.enforcement(result.status()), "Đã xác minh", result.verified(),
                    "USB phù hợp", result.matched(),
                    "Central nhận", time(result.receivedAt()), "Bằng chứng có hiệu lực đến", time(result.validUntil())))
                    .append(field("Lỗi", result.failure())).append('\n');
        }
        return content.toString();
    }

    private void eventDetail(Event e) {
        var dialog = detailDialog("Sự kiện USB", eventDetailText(e));
        var endpointLink = new ButtonType("Mở máy trạm", ButtonBar.ButtonData.OTHER);
        if (e.endpointId() != null) dialog.getDialogPane().getButtonTypes().addFirst(endpointLink);
        if (dialog.showAndWait().orElse(ButtonType.CLOSE) == endpointLink) openScope(e.endpointId());
    }

    static String eventDetailText(Event e) {
        var d = e.device();
        String reason = "CONNECTED".equals(e.eventType()) && "USB_POLICY_BLOCKED".equals(e.decisionReason())
                ? lines("Lý do", "Agent ghi nhận quyết định chặn USB trong sự kiện này.") : "";
        boolean application = DesktopLabels.isPolicyApplication(e);
        boolean revoke = "POLICY_REVOKE_APPLIED".equals(e.eventType());
        boolean revokeAck = revoke && e.revokeRuleAcknowledged();
        boolean allowAck = "POLICY_ALLOW_APPLIED".equals(e.eventType());
        String timestamps = revoke && !revokeAck
                ? lines("Central nhận xác nhận chặn", time(e.receivedAt()))
                : lines("Thời điểm", time(e.occurredAt()), "Central nhận", time(e.receivedAt()));
        String workstationUser = DesktopLabels.eventUser(e);
        String attribution = revoke
                ? field("Người dùng máy trạm trong chu kỳ áp dụng", workstationUser)
                        + lines("Admin yêu cầu", e.revokeRequestedBy(), "Nguồn xác nhận",
                        revokeAck ? "Agent đã áp dụng quy tắc Revoke. Xem trạng thái chặn trong Nhật ký quản trị."
                                : "Agent đã xác minh chặn USB.")
                : allowAck ? field("Người dùng máy trạm trong chu kỳ áp dụng", workstationUser)
                        + lines("Nguồn xác nhận", "Agent đã áp dụng quy tắc Allow.")
                : field("Người dùng", workstationUser) + lines("UID", e.linuxUid(), "Phiên", e.sessionId())
                        + field("Loại phiên", e.sessionType()) + field("Seat", e.seat());
        String content = field("Máy trạm", e.hostname()) + lines("ID máy trạm", e.endpointId())
                + field("USB", d == null ? null : d.name()) + lines("HASH", d == null ? null : d.hash(),
                "Sự kiện", DesktopLabels.eventType(e), "Mã sự kiện", e.eventType(), application ? "Kết quả áp dụng" : "Quyết định", DesktopLabels.eventResult(e))
                + timestamps + attribution + reason;
        if (application && !allowAck && !revokeAck) content += lines("Trạng thái USB ghi nhận", status(e.decision()));
        return content;
    }

    private void allowDevice(Device value) {
        run(() -> client.endpoint(value.endpointId()), endpoint ->
                policyReason("Cho phép USB", deviceIdentity(value)
                                + "\nRevision hiện tại: " + endpoint.policyVersion()
                                + (demo ? "\nDemo lưu quyền cho phép và giữ quyết định USB đã ghi nhận."
                                        : "\nSau khi đồng bộ, Agent thử mở quyền cho USB đang cắm. "
                                        + "Xem trạng thái trên trang USB."),
                        "Cho phép").ifPresent(reason -> {
                    UUID operation = UUID.randomUUID();
                    change(() -> client.allow(value.endpointId(), value.usbDeviceId(), reason, endpoint.policyVersion(), operation),
                            "Đã lưu quyền cho phép. Agent áp dụng ở lần đồng bộ tới.");
                }), true);
    }

    private void revokeRule(Rule value) {
        run(() -> client.endpoint(value.endpointId()), endpoint ->
                policyReason("Thu hồi quyền cho phép", ruleIdentity(value)
                                + "\nRevision hiện tại: " + endpoint.policyVersion()
                                + "\nKhi Agent nhận và thực thi, USB đang cắm bị chặn trực tiếp. "
                                + "Thao tác đang đọc hoặc ghi có thể gián đoạn và mất dữ liệu. "
                                + (demo ? "Xem kết quả trong Sự kiện USB hoặc Nhật ký quản trị."
                                        : "Xem trạng thái thực thi trong chi tiết Nhật ký quản trị."),
                        "Thu hồi").ifPresent(reason -> {
                    UUID operation = UUID.randomUUID();
                    change(() -> client.revoke(value.endpointId(), value.id(), reason, endpoint.policyVersion(), operation),
                            "Đã lưu thu hồi quyền. Agent chặn ở lần đồng bộ tới.");
                }), true);
    }

    private Optional<String> policyReason(String title, String description, String action) {
        var dialog = dialog(title);
        var identity = new Label(description);
        identity.setWrapText(true);
        var reason = new TextField();
        var caption = new Label("Lý do (tối đa 240 ký tự)");
        caption.setLabelFor(reason);
        reason.setTextFormatter(new TextFormatter<String>(edit -> edit.getControlNewText().length() <= 240 ? edit : null));
        dialog.getDialogPane().setContent(new VBox(9, identity, caption, reason));
        var confirm = new ButtonType(action, ButtonBar.ButtonData.OK_DONE);
        var cancel = new ButtonType("Hủy", ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().setAll(confirm, cancel);
        dialog.getDialogPane().lookupButton(confirm).disableProperty().bind(
                Bindings.createBooleanBinding(() -> REASON_EDGE_SPACES.matcher(reason.getText()).replaceAll("").isEmpty(),
                        reason.textProperty()));
        dialog.setOnShown(event -> Platform.runLater(reason::requestFocus));
        return dialog.showAndWait().filter(confirm::equals)
                .map(chosen -> REASON_EDGE_SPACES.matcher(reason.getText()).replaceAll(""));
    }

    static String deviceIdentity(Device device) {
        return (field("USB", device.name()) + lines("ID máy trạm", device.endpointId(),
                "USB ID", device.usbDeviceId(), "HASH", device.hash())).stripTrailing();
    }

    static String ruleIdentity(Rule rule) {
        return (field("USB", rule.name()) + lines("ID máy trạm", rule.endpointId(),
                "Rule ID", rule.id(), "HASH", rule.fingerprintValue())).stripTrailing();
    }

    private void revokeCredential(Endpoint value) {
        if (confirm("Thu hồi thông tin xác thực Agent", value.endpointId()
                + "\nAgent sẽ cần vé mới để kết nối lại. Quy tắc USBGuard trên máy vẫn có hiệu lực cục bộ.")) {
            change(() -> client.revokeCredential(value.endpointId()), "Đã thu hồi thông tin xác thực Agent.");
        }
    }

    private void change(CheckedAction command, String successNotice) {
        run(() -> { command.run(); return null; }, ignored -> {
            pendingNotice = successNotice;
            reloadCurrent(pageIndex, currentPageFilters());
        }, false);
    }

    private void changeCredentials(CredentialChange change) {
        String newLogin = Objects.requireNonNullElse(change.newUsername(), identity.getText());
        run(() -> { client.changeCredentials(change); return null; }, ignored -> {
            showLogin();
            username.setText(newLogin);
            password.requestFocus();
            message("Đã lưu thông tin đăng nhập. Hãy đăng nhập lại.", false);
        }, false, this::showCredentialFailure);
    }

    private void showCredentialFailure(Throwable error) {
        if (error instanceof DesktopBackend.RequestFailure response && response.status() < 500) {
            switch (response.status()) {
                case 400 -> message("Kiểm tra tên mới và yêu cầu mật khẩu. Mật khẩu mới phải khác mật khẩu hiện tại.", true);
                case 409 -> message("Tên đăng nhập này không khả dụng.", true);
                case 422 -> message("Mật khẩu hiện tại chưa đúng.", true);
                default -> showFailure(error);
            }
            return;
        }
        client.discardSession();
        showLogin();
        message("Central chưa xác nhận đã lưu. Hãy đăng nhập để kiểm tra thông tin trước khi thử lại.", true);
    }

    @FXML private void createSlot() {
        var installation = new TextField();
        installation.setPromptText("Installation UUID đã xác minh");
        var name = new TextField();
        name.setPromptText("Tên máy trạm");
        var instructions = new Label("Agent Ubuntu tạo ID cài đặt. Dán ID lệnh triển khai hiển thị, "
                + "hoặc lấy từ /var/lib/usbshield-agent/installation-id.json trên đúng máy trạm.");
        instructions.setWrapText(true);
        var installationLabel = new Label("ID cài đặt (Installation ID)");
        installationLabel.setLabelFor(installation);
        var nameLabel = new Label("Tên máy trạm");
        nameLabel.setLabelFor(name);
        var form = new VBox(9, instructions, installationLabel, installation, nameLabel, name);
        var dialog = dialog("Tạo slot đăng ký");
        dialog.getDialogPane().setContent(form);
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        if (dialog.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
        try {
            String raw = installation.getText().strip();
            UUID id = UUID.fromString(raw);
            String hostname = name.getText().strip();
            if (!id.toString().equalsIgnoreCase(raw) || hostname.isBlank() || hostname.length() > 150) {
                throw new IllegalArgumentException();
            }
            run(() -> client.allocateSlot(id, hostname), slot -> {
                navigate(View.ENDPOINTS);
                detail("Slot đã tạo", slot.endpointId() + "\nChọn máy trạm và dùng Cấp vé để đăng ký.");
            }, false);
        } catch (IllegalArgumentException invalid) {
            message("Nhập UUID đầy đủ và tên máy trạm hợp lệ.", true);
        }
    }

    private void issueTicket(String endpoint) {
        if (!confirm("Cấp vé đăng ký", endpoint + "\nVé trước chưa dùng sẽ bị thay thế.")) return;
        run(() -> client.issueTicket(endpoint), ticket -> {
            var value = new TextField(ticket.enrollmentToken());
            value.setEditable(false);
            var dialog = dialog("Vé đăng ký Agent");
            dialog.getDialogPane().setContent(new VBox(9, new Label("Hết hạn: " + time(ticket.expiresAt())),
                    new Label("Chuyển vé qua kênh IT được bảo vệ."), value));
            dialog.getDialogPane().getButtonTypes().setAll(ButtonType.CLOSE);
            dialog.showAndWait();
            value.clear();
        }, false);
    }

    private Dialog<ButtonType> dialog(String heading) {
        var dialog = new Dialog<ButtonType>();
        dialog.setTitle("USBShield");
        dialog.setHeaderText(heading);
        dialog.initOwner(workspace.getScene().getWindow());
        dialog.getDialogPane().setPrefWidth(530);
        dialog.getDialogPane().getStylesheets().addAll(workspace.getScene().getStylesheets());
        return dialog;
    }

    private boolean confirm(String heading, String content) {
        var dialog = dialog(heading);
        var label = new Label(content);
        label.setWrapText(true);
        dialog.getDialogPane().setContent(label);
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        return dialog.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    }

    private void detail(String heading, String content) {
        detailDialog(heading, content).showAndWait();
    }

    private Dialog<ButtonType> detailDialog(String heading, String content) {
        var field = new TextArea(content);
        field.setWrapText(true);
        field.setEditable(false);
        var dialog = dialog(heading);
        dialog.getDialogPane().setContent(field);
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.CLOSE);
        return dialog;
    }

    private <T> void run(Callable<T> request, Consumer<T> success, boolean cancellable) {
        run(request, success, cancellable, this::showFailure);
    }

    private <T> void run(Callable<T> request, Consumer<T> success, boolean cancellable, Consumer<Throwable> failure) {
        if (active != null) return;
        cancelLiveRequest();
        var task = new Task<T>() {
            @Override protected T call() throws Exception { return request.call(); }
        };
        task.setOnSucceeded(ignored -> {
            if (activeLoadFilters != null) appliedFilters = activeLoadFilters;
            finish();
            success.accept(task.getValue());
            // A mutation callback starts a reload. Keep the notice for that task's result.
            if (active == null && pendingNotice != null) {
                message(pendingNotice, false);
                pendingNotice = null;
            }
        });
        task.setOnFailed(ignored -> {
            boolean load = activeLoadFilters != null;
            finish();
            failure.accept(task.getException());
            if (pendingNotice != null) {
                if (workspace.isVisible()) message(pendingNotice + " " + notice.getText(), true);
                pendingNotice = null;
            }
            if (load && workspace.isVisible()) {
                table.setPlaceholder(new Label("Không tải được dữ liệu. Dùng Tải lại để thử lại."));
                if (!table.getItems().isEmpty()) message(notice.getText() + " Đang giữ kết quả đã tải trước đó.", true);
            }
        });
        task.setOnCancelled(ignored -> {
            boolean load = activeLoadFilters != null;
            finish();
            pendingNotice = null;
            if (load && table.getItems().isEmpty()) table.setPlaceholder(new Label("Đã hủy tải dữ liệu."));
            message("Đã hủy tải dữ liệu.", false);
        });
        active = task;
        login.setDisable(true);
        workspace.setDisable(true);
        show(progress, true);
        show(cancel, cancellable);
        message(client instanceof DemoBackend ? "Đang tải dữ liệu demo…" : "Đang kết nối Central…", false);
        worker.execute(task);
    }

    private void finish() {
        active = null;
        activeLoadFilters = null;
        login.setDisable(false);
        workspace.setDisable(false);
        show(progress, false);
        show(cancel, false);
        message("", false);
    }

    private boolean returnToLoginIfSessionExpired(Throwable error) {
        if (workspace.isVisible() && error instanceof DesktopBackend.RequestFailure rejection
                && rejection.status() == 401) {
            showLogin();
            message("Phiên đã hết hiệu lực. Hãy đăng nhập lại.", true);
            return true;
        }
        return false;
    }

    private void showFailure(Throwable error) {
        if (returnToLoginIfSessionExpired(error)) return;
        if (error instanceof DesktopBackend.RequestFailure rejection) {
            message(switch (rejection.status()) {
                case 400 -> "Central từ chối dữ liệu nhập. Kiểm tra các trường và bộ lọc.";
                case 401 -> "Tên tài khoản hoặc mật khẩu không hợp lệ.";
                case 403 -> "Yêu cầu bị từ chối. Kiểm tra quyền hoặc đăng nhập lại.";
                case 404 -> "Tài nguyên không còn khả dụng trong workspace.";
                case 409 -> "Trạng thái tại Central đã thay đổi hoặc điều kiện thao tác chưa đạt. Tải lại để kiểm tra.";
                default -> "Central trả HTTP " + rejection.status() + ". Tải lại trước khi thử lại thao tác.";
            }, true);
        } else if (error instanceof SSLException) {
            message("Xác minh TLS thất bại. Kiểm tra CA, SAN 127.0.0.1 và giờ hệ thống.", true);
        } else if (error instanceof HttpTimeoutException) {
            message("Central phản hồi quá thời gian. Tải lại để kiểm tra trước khi thử lại thao tác.", true);
        } else {
            message("Không đọc được phản hồi từ Central. Kiểm tra dịch vụ và HTTPS cục bộ.", true);
        }
    }

    private void message(String value, boolean error) {
        notice.setText(value);
        notice.getStyleClass().remove("error");
        if (error) notice.getStyleClass().add("error");
    }

    private static VBox metric(String name, long value) {
        var heading = new Label(name);
        var number = new Label(Long.toString(value));
        number.getStyleClass().add("metric-number");
        var card = new VBox(13, heading, number);
        card.getStyleClass().add("metric");
        card.setPrefWidth(170);
        card.setMinWidth(170);
        card.setPadding(new Insets(19));
        return card;
    }

    private String health(Endpoint e) {
        if (demo) {
            return DemoBackend.usbGuardAvailable(e) ? "Hoạt động" : "Không khả dụng";
        }
        return !e.usbGuardStale() && "HEALTHY".equals(e.usbGuardStatus()) ? "Hoạt động" : "Không khả dụng";
    }
    private static List<String> cells(Object... values) { return Arrays.stream(values).map(DesktopLabels::text).toList(); }

    private static void show(Node node, boolean visible) {
        node.setVisible(visible);
        node.setManaged(visible);
    }

    @Override public void close() {
        closed = true;
        if (Platform.isFxApplicationThread()) stopLivePolling();
        else if (liveTimer != null) Platform.runLater(this::stopLivePolling);
        if (active != null) active.cancel(true);
        worker.shutdownNow();
        client.close();
    }

    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}
