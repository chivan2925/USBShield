package com.group.usbshield.desktop;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import javafx.application.Platform;
import javafx.css.PseudoClass;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.DatePicker;
import javafx.scene.control.Label;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@EnabledOnOs(OS.WINDOWS)
class DesktopViewTest {
    @TempDir Path directory;

    @BeforeAll static void startToolkit() throws Exception {
        var ready = new java.util.concurrent.CountDownLatch(1);
        Platform.startup(() -> {
            Platform.setImplicitExit(false);
            ready.countDown();
        });
        assertTrue(ready.await(15, TimeUnit.SECONDS), "JavaFX toolkit did not start");
    }

    @AfterAll static void stopToolkit() { Platform.exit(); }

    @Test void mergesLiveAndCompletedCopiesUnderTheSameRowKey() throws Exception {
        var time = new AtomicReference<>(Instant.parse("2026-12-07T00:00:00Z"));
        var clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
            @Override public Instant instant() { return time.get(); }
        };
        try (var demo = new DemoBackend(clock)) {
            demo.login("demo-admin", DemoBackend.PASSWORD);
            var view = new FileActivityView.LiveRows();
            var active = view.reconcile(demo.fileActivity(0, java.util.Map.of()).content(),
                    demo.fileActivityLive(""), true, time.get());
            var copyKeys = active.stream().filter(row -> row.live() != null).map(FileActivityView.Entry::key).toList();
            assertEquals(2, copyKeys.size());
            var incoming = active.stream().filter(row -> row.history() == null).findFirst().orElseThrow().key();

            // The live worker can clear the snapshot before the heartbeat-driven durable upload.
            time.set(time.get().plusSeconds(18));
            view.reconcile(demo.fileActivity(0, java.util.Map.of()).content(), demo.fileActivityLive(""), true, time.get());
            var gap = view.reconcile(demo.fileActivity(0, java.util.Map.of()).content(),
                    java.util.List.of(), true, time.get().plusSeconds(1));
            var awaiting = gap.stream().filter(row -> row.key().equals(incoming)).findFirst().orElseThrow();
            assertTrue(awaiting.awaitingHistory());
            assertNull(awaiting.history());
            var unrelatedPage = new FileActivityView.LiveRows();
            assertTrue(unrelatedPage.reconcile(demo.fileActivity(0, java.util.Map.of()).content(),
                    demo.fileActivityLive(""), false, time.get()).stream().allMatch(row -> row.history() != null));
            unrelatedPage.reconcile(demo.fileActivity(0, java.util.Map.of()).content(), demo.fileActivityLive(""),
                    true, time.get());
            assertTrue(unrelatedPage.reconcile(demo.fileActivity(0, java.util.Map.of()).content(),
                    java.util.List.of(), true, time.get().plusSeconds(11)).stream().allMatch(row -> row.history() != null));

            time.set(time.get().plusSeconds(2));
            var complete = view.reconcile(demo.fileActivity(0, java.util.Map.of()).content(),
                    demo.fileActivityLive(""), true, time.get());
            for (var key : copyKeys) {
                var row = complete.stream().filter(entry -> entry.key().equals(key)).findFirst().orElseThrow();
                assertNull(row.live());
                assertEquals("DONE", row.history().state());
            }
        }
    }

    @Test void returnsToLoginWhenLivePollingGetsUnauthorized() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            var liveRequests = new java.util.concurrent.atomic.AtomicInteger();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/file-activity/live", exchange -> {
                liveRequests.incrementAndGet();
                LocalHttpsFixture.respond(exchange, 401, "{}");
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            var stage = fx(() -> {
                var window = new Stage();
                window.setScene(view.getScene());
                window.show();
                window.requestFocus();
                button(view, "Hoạt động tệp").fire();
                return window;
            });
            try {
                await(() -> liveRequests.get() > 0);
                await(() -> view.lookup("#login").isVisible());
                assertEquals("Phiên đã hết hiệu lực. Hãy đăng nhập lại.",
                        fx(() -> ((Label) view.lookup("#notice")).getText()));
                assertFalse(fx(() -> view.lookup("#workspace").isVisible()));
                Thread.sleep(2_300);
                assertEquals(1, liveRequests.get());
            } finally {
                fx(() -> { stage.close(); return null; });
            }
        }
    }

    @Test void stopsLiveRequestsWhenNavigatingAway() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/file-activity/live", exchange -> {
                requests.add("live");
                LocalHttpsFixture.respond(exchange, 200, "[]");
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            var stage = fx(() -> {
                var window = new Stage();
                window.setScene(view.getScene());
                window.show();
                window.requestFocus();
                button(view, "Hoạt động tệp").fire();
                return window;
            });
            try {
                await(() -> requests.contains("live") && !view.lookup("#workspace").isDisabled());
                int polls = fx(() -> {
                    button(view, "Sự kiện USB").fire();
                    return java.util.Collections.frequency(requests, "live");
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> { view.applyCss(); view.layout(); return null; });
                Thread.sleep(2_300);
                assertEquals(polls, java.util.Collections.frequency(requests, "live"));
            } finally {
                fx(() -> { stage.close(); return null; });
            }
        }
    }

    @Test void pollsFileActivityWhenUnfocusedAndPausesWhenMinimized() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new LinkedBlockingQueue<String>();
            var historyRequests = new CopyOnWriteArrayList<String>();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, historyRequests));
            fixture.server.createContext("/api/admin/file-activity/live", exchange -> {
                requests.add("live");
                LocalHttpsFixture.respond(exchange, 200, "[]");
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            var stage = fx(Stage::new);
            var foreground = fx(Stage::new);
            try {
                fx(() -> {
                    stage.setScene(view.getScene());
                    stage.show();
                    foreground.setScene(new Scene(new Label("Cửa sổ khác"), 160, 100));
                    foreground.show();
                    foreground.requestFocus();
                    return null;
                });
                await(() -> stage.isShowing() && !stage.isFocused());
                fx(() -> { button(view, "Hoạt động tệp").fire(); return null; });
                assertEquals("live", requests.poll(8, TimeUnit.SECONDS), "visible unfocused window should poll");

                fx(() -> { stage.setIconified(true); return null; });
                await(stage::isIconified);
                assertTrue(fx(stage::isShowing), "minimized stage is still showing in JavaFX");
                assertNull(requests.poll(2_500, TimeUnit.MILLISECONDS), "minimized window should pause polling");
            } finally {
                fx(() -> { foreground.close(); stage.close(); return null; });
            }
        }
    }

    @Test void opensFileActivityInTheExistingTableAndShowsSafeFileDetails() throws Exception {
        var backend = new DemoBackend();
        try (var controller = new DesktopController(backend)) {
            var view = signIn(controller, 1180, 760, "demo-admin", DemoBackend.PASSWORD);
            fx(() -> {
                button(view, "Hoạt động tệp").fire();
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            fx(() -> {
                var table = (TableView<?>) view.lookup("#table");
                assertEquals(15, table.getItems().size());
                assertEquals("Tệp", table.getColumns().get(5).getText());
                var row = (DesktopTable.Row) table.getItems().get(1);
                var activity = ((FileActivityView.Entry) row.source()).history();
                assertTrue(activity.fileName().contains("\u202e"));
                assertEquals("Chép Máy → USB", table.getColumns().get(4).getCellObservableValue(1).getValue());
                assertEquals("báo cáo.pdf", table.getColumns().get(5).getCellObservableValue(1).getValue());
                assertEquals("Đã xong", table.getColumns().get(9).getCellObservableValue(1).getValue());
                assertTrue(view.lookup("#fileEndpointFilter").isVisible());
                assertTrue(view.lookup("#fileUsbFilter").isVisible());
                return null;
            });
            String details = FileActivityView.detail(backend.fileActivityDetail(2));
            assertTrue(details.contains("Tháo USB an toàn để chắc dữ liệu đã lưu."));
            assertTrue(details.contains("Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay (Tệp)"));
            assertFalse(details.contains("\u202e"));
            assertTrue(FileActivityView.detail(backend.fileActivityDetail(16)).contains("Không xác định USB"));
            var directoryDetails = FileActivityView.detail(backend.fileActivityDetail(3));
            assertTrue(directoryDetails.contains("Chép thư mục (3 tệp)"));
            assertTrue(directoryDetails.contains("dữ liệu�.csv"));
            assertEquals(1, directoryDetails.lines().filter(line -> line.startsWith("Cảnh báo:")).count());
        }
    }

    @Test void describesRenameAndMoveWithUsbPathsAndExecutableName() throws Exception {
        var json = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var record = json.createObjectNode().put("id", 1).put("operation", "RENAME").put("direction", "ON_USB")
                .put("usbPath", "abc-moi.txt").put("previousUsbPath", "abc.txt")
                .put("exe", "/usr/bin/gnome-text-editor").put("program", "gnome-text-edit");
        var rename = json.treeToValue(record, CentralData.FileActivity.class);
        var move = json.treeToValue(record.put("operation", "MOVE").put("usbPath", "chivan 2/abc.txt"),
                CentralData.FileActivity.class);
        String details = FileActivityView.detail(rename);
        var cells = FileActivityView.cells(rename);
        assertAll(
                () -> assertEquals("Đổi tên", cells.get(3)),
                () -> assertEquals("Di chuyển", FileActivityView.cells(move).get(3)),
                () -> assertTrue(details.contains("Đường dẫn cũ trên USB: /abc.txt\nĐường dẫn mới trên USB: /abc-moi.txt\n")),
                () -> assertTrue(FileActivityView.detail(move).contains(
                        "Đường dẫn cũ trên USB: /abc.txt\nĐường dẫn mới trên USB: /chivan 2/abc.txt\n")),
                () -> assertFalse(details.contains("Đường dẫn trên máy") || details.contains("Đường dẫn home")),
                () -> assertEquals("gnome-text-editor", cells.get(7)));
    }

    @Test void describesReadWithOneProgramNameAndItsUsbPath() throws Exception {
        var json = new ObjectMapper();
        var record = json.createObjectNode().put("id", 1).put("operation", "READ").put("direction", "READ")
                .put("usbPath", "abc.txt").put("exe", "/usr/bin/gnome-text-editor").put("program", "gnome-text-edit");
        record.putArray("lossyFields").add("exe");
        var details = FileActivityView.detail(json.treeToValue(record, CentralData.FileActivity.class));
        assertAll(
                () -> assertTrue(details.contains("Đường dẫn trên USB: /abc.txt\n")),
                () -> assertFalse(details.contains("Tệp thực thi")),
                () -> assertTrue(details.contains("Chương trình: gnome-text-editor\n")),
                () -> assertTrue(details.contains("Tên chứa byte không hợp lệ (Chương trình)")));
    }

    @Test void formatsFileActivitySizesInBinaryUnits() throws Exception {
        var json = new ObjectMapper();
        var record = json.createObjectNode().put("id", 1).put("operation", "READ").put("direction", "READ");
        var small = json.treeToValue(record.put("sizeBytes", 4), CentralData.FileActivity.class);
        var kilobyte = json.treeToValue(record.put("sizeBytes", 1024), CentralData.FileActivity.class);
        var gigabyte = json.treeToValue(record.put("sizeBytes", 1_073_741_824), CentralData.FileActivity.class);
        var megabytes = json.treeToValue(record.put("sizeBytes", 506_658_816), CentralData.FileActivity.class);
        var unknown = json.treeToValue(record.putNull("sizeBytes"), CentralData.FileActivity.class);
        assertAll(
                () -> assertEquals("4 B", FileActivityView.cells(small).get(5)),
                () -> assertEquals("1 KB", FileActivityView.cells(kilobyte).get(5)),
                () -> assertEquals("1 GB", FileActivityView.cells(gigabyte).get(5)),
                () -> assertEquals("483,2 MB", FileActivityView.cells(megabytes).get(5)),
                () -> assertEquals("—", FileActivityView.cells(unknown).get(5)),
                () -> assertTrue(FileActivityView.detail(megabytes).contains("Dung lượng: 483,2 MB\n")));
    }

    @Test void formatsLiveCopySizesWithAndWithoutTotal() throws Exception {
        var json = new ObjectMapper();
        var record = json.createObjectNode().put("endpointId", "EP-TEST").put("direction", "USB_TO_HOST")
                .put("bytesDone", 506_658_816).put("bytesTotal", 1_073_741_824).put("transferId", "with-total");
        var withTotal = json.treeToValue(record, CentralData.LiveFileActivity.class);
        var withoutTotal = json.treeToValue(record.putNull("bytesTotal").put("transferId", "without-total"),
                CentralData.LiveFileActivity.class);
        var cells = fx(() -> {
            var table = new TableView<DesktopTable.Row>();
            FileActivityView.update(table, java.util.List.of(
                    new FileActivityView.Entry(null, withTotal), new FileActivityView.Entry(null, withoutTotal)));
            return table.getItems().stream().map(DesktopTable.Row::cells).toList();
        });
        assertAll(
                () -> assertEquals("483,2 MB", cells.get(0).get(5)),
                () -> assertEquals("Đang chép 47% · 483,2 MB/1 GB", cells.get(0).getLast()),
                () -> assertEquals("Đang chép · 483,2 MB", cells.get(1).getLast()));
    }

    @Test void describesFileMonitorAuditWithOnlyRecordedTargetsAndRevision() {
        var action = new CentralData.Audit("fixture-admin", "FILE_MONITOR_ENABLED", "EP-TEST", null,
                "EP-TEST", null, 7L, "Bắt đầu theo dõi", null, null, null, null, null, null, "SUCCEEDED",
                "Máy thử", null);
        String details = DesktopController.auditDetailText(action);
        assertTrue(details.contains("Thao tác: Bật theo dõi tệp"));
        assertTrue(details.contains("Lý do: Bắt đầu theo dõi"));
        assertTrue(details.contains("Máy trạm: Máy thử\nID máy trạm: EP-TEST"));
        assertTrue(details.contains("Revision gửi: 7"));
        assertFalse(details.contains("Revision đã ACK"));
        assertFalse(details.contains("USB:"));
        assertFalse(details.contains("HASH:"));
        assertEquals("Tắt theo dõi tệp", DesktopLabels.status("FILE_MONITOR_DISABLED"));
        assertEquals("Đổi theo dõi tệp", DesktopLabels.status("FILE_MONITOR_CHANGE"));
    }

    @Test void opensAuditDetailsWithAVisibleWarningForAReportedHostname() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/audit", exchange -> LocalHttpsFixture.respond(exchange, 200, """
                    {"content":[{"actorUsername":"fixture-admin","action":"POLICY_ALLOW","targetId":"12",
                      "endpointId":"EP-TEST","endpointName":"Máy\u202e thử","deviceHash":"full-hash","outcome":"SUCCEEDED"}],
                      "page":0,"size":15,"totalElements":1}
                    """));
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            var stage = fx(() -> {
                var window = new Stage();
                window.setScene(view.getScene());
                window.show();
                button(view, "Nhật ký quản trị").fire();
                return window;
            });
            try {
                await(() -> !view.lookup("#workspace").isDisabled());
                Platform.runLater(() -> openFirstRow(view));
                await(() -> activeDialog(stage) != null);
                String details = fx(() -> {
                    var pane = (javafx.scene.control.DialogPane) activeDialog(stage).getScene().getRoot();
                    return ((javafx.scene.control.TextArea) pane.getContent()).getText();
                });
                assertTrue(details.contains("Máy trạm: Máy thử\n"
                        + "Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay (Máy trạm)\nID máy trạm: EP-TEST"));
                assertTrue(details.contains("HASH: full-hash"));
            } finally {
                fx(() -> {
                    var dialog = activeDialog(stage);
                    if (dialog != null) dialog.hide();
                    stage.close();
                    return null;
                });
            }
        }
    }

    @Test void accountCreationConfirmsPasswordBeforeCallingTheWindowsAdapter() throws Exception {
        var calls = new CopyOnWriteArrayList<java.util.List<String>>();
        var stage = fx(Stage::new);
        try {
            var view = fx(() -> {
                var loader = new FXMLLoader(DesktopApplication.class.getResource("admin-create.fxml"));
                loader.setController(new AccountCreationController(stage,
                        (username, password) -> calls.add(java.util.List.of(username, password))));
                Parent root = loader.load();
                stage.setScene(new Scene(root, 630, 610));
                stage.show();
                return root;
            });
            fx(() -> {
                ((TextField) view.lookup("#username")).setText("  admin-test  ");
                ((TextField) view.lookup("#password")).setText("Synthetic-Use-01");
                ((TextField) view.lookup("#confirmation")).setText("Synthetic-Use-02");
                button(view, "Tạo tài khoản").fire();
                assertTrue(((Label) view.lookup("#status")).getText().contains("chưa trùng"));
                assertTrue(calls.isEmpty());
                ((TextField) view.lookup("#confirmation")).setText("Synthetic-Use-01");
                button(view, "Tạo tài khoản").fire();
                assertTrue(((TextField) view.lookup("#password")).getText().isEmpty());
                assertTrue(((TextField) view.lookup("#confirmation")).getText().isEmpty());
                return null;
            });
            await(() -> ((Label) view.lookup("#status")).getText().startsWith("Đã tạo tài khoản"));
            assertEquals(java.util.List.of(java.util.List.of("admin-test", "Synthetic-Use-01")), calls);
            fx(() -> {
                assertTrue(button(view, "Tạo tài khoản").isDisabled());
                button(view, "Quay lại đăng nhập").fire();
                assertFalse(stage.isShowing());
                return null;
            });
        } finally {
            fx(() -> { stage.close(); return null; });
        }
    }

    @Test void actualFxmlSupportsLoginDashboardNavigationAndLogout() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.start();
            var view = signIn(controller, 1180, 760);
            assertEquals("Tổng quan", fx(() -> ((Label) view.lookup("#title")).getText()));
            assertTrue(fx(() -> view.lookup("#dashboard").isVisible()));
            fx(() -> { button(view, "Máy trạm").fire(); return null; });
            await(() -> !view.lookup("#workspace").isDisabled());
            fx(() -> {
                var selectedPage = javafx.css.PseudoClass.getPseudoClass("current-page");
                assertTrue(view.lookup("#endpointsNav").getPseudoClassStates().contains(selectedPage));
                assertFalse(view.lookup("#dashboardNav").getPseudoClassStates().contains(selectedPage));
                assertEquals("Tất cả", ((ComboBox<?>) view.lookup("#stateFilter")).getValue());
                var headings = ((TableView<?>) view.lookup("#table")).getColumns().stream().map(c -> c.getText()).toList();
                assertTrue(headings.containsAll(java.util.List.of("Chi tiết", "Máy trạm", "IP", "USBGuard", "Policy/ACK")), headings.toString());
                return null;
            });
            assertEquals(1, fx(() -> ((TableView<?>) view.lookup("#table")).getItems().size()));
            assertFalse(fx(() -> view.lookup("#next").isDisabled()));
            fx(() -> { button(view, "Trang sau").fire(); return null; });
            await(() -> !view.lookup("#workspace").isDisabled());
            assertTrue(fx(() -> ((Label) view.lookup("#pageLabel")).getText().startsWith("Trang 2")));
            fx(() -> {
                ((TextField) view.lookup("#query")).setText("máy khác");
                button(view, "Tải lại").fire();
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            assertTrue(fx(() -> ((Label) view.lookup("#pageLabel")).getText().startsWith("Trang 1")));
            var day = LocalDate.of(2026, 10, 16);
            var zone = ZoneId.systemDefault();
            var expectedFrom = day.atStartOfDay(zone).toInstant();
            var expectedBefore = day.plusDays(1).atStartOfDay(zone).toInstant();
            for (var target : java.util.Map.of("Máy trạm", "/api/admin/endpoints/page?", "USB", "/api/admin/device-states?",
                    "Danh sách cho phép", "/api/admin/whitelist/page?").entrySet()) {
                fx(() -> { button(view, target.getKey()).fire(); return null; });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    if (target.getKey().equals("Danh sách cho phép")) {
                        var table = (TableView<?>) view.lookup("#table");
                        var workstation = table.getColumns().stream().filter(c -> c.getText().equals("Máy trạm"))
                                .findFirst().orElseThrow();
                        assertEquals("Máy thử", workstation.getCellData(0));
                    }
                    assertTrue(view.lookup("#fromDate").isVisible());
                    assertTrue(view.lookup("#toDate").isVisible());
                    ((DatePicker) view.lookup("#fromDate")).setValue(day);
                    ((DatePicker) view.lookup("#toDate")).setValue(day);
                    button(view, "Tìm").fire();
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                assertTrue(requests.stream().filter(request -> request.startsWith("GET " + target.getValue()))
                        .map(request -> URI.create(request.substring(4)).getQuery())
                        .anyMatch(query -> query.contains("from=" + expectedFrom) && query.contains("before=" + expectedBefore)));
            }
            fx(() -> { button(view, "Sự kiện USB").fire(); return null; });
            await(() -> !view.lookup("#workspace").isDisabled());
            assertEquals("Sự kiện USB", fx(() -> ((Label) view.lookup("#title")).getText()));
            assertEquals(java.util.List.of("Tất cả", "ALLOWED", "BLOCKED", "DETECTED", "SUCCEEDED"),
                    fx(() -> ((ComboBox<?>) view.lookup("#stateFilter")).getItems()));
            assertEquals(1, fx(() -> ((TableView<?>) view.lookup("#table")).getItems().size()));
            var expectedTo = day.plusDays(1).atStartOfDay(zone).toInstant().minusNanos(1_000);
            fx(() -> {
                ((DatePicker) view.lookup("#fromDate")).setValue(day);
                ((DatePicker) view.lookup("#toDate")).setValue(day);
                button(view, "Tìm").fire();
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            assertTrue(requests.stream().filter(request -> request.startsWith("GET /api/admin/events?"))
                    .map(request -> URI.create(request.substring(4)).getQuery())
                    .map(query -> java.util.List.of(query.split("&")))
                    .anyMatch(parameters -> parameters.contains("from=" + expectedFrom) && parameters.contains("to=" + expectedTo)),
                    "Applying the dates must send the local start and inclusive microsecond end in the same request");
            fx(() -> { button(view, "Đăng xuất").fire(); return null; });
            await(() -> view.lookup("#login").isVisible() && !view.lookup("#login").isDisabled());
            assertFalse(fx(() -> view.lookup("#workspace").isVisible()));
            assertTrue(fx(() -> view.lookup("#createAccountButton").isVisible()));
            assertFalse(fx(() -> view.lookup("#demoLogin").isVisible()));
            assertEquals(0, fx(() -> ((TableView<?>) view.lookup("#table")).getItems().size()));
        }
    }

    @Test void usbCatalogShowsDisconnectedStatusDespiteThePreviousDecision() throws Exception {
        try (var controller = new DesktopController(new DemoBackend())) {
            var view = signIn(controller, 970, 650, "demo-admin", DemoBackend.PASSWORD);
            fx(() -> { button(view, "USB").fire(); return null; });
            await(() -> !view.lookup("#workspace").isDisabled());
            fx(() -> {
                ((ComboBox<?>) view.lookup("#stateFilter")).getSelectionModel().selectLast();
                button(view, "Tìm").fire();
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            fx(() -> {
                var table = (TableView<?>) view.lookup("#table");
                var state = table.getColumns().stream().filter(c -> c.getText().equals("Trạng thái"))
                        .findFirst().orElseThrow();
                assertEquals(2, table.getItems().size());
                for (int row = 0; row < table.getItems().size(); row++) {
                    assertEquals("Đã rút", state.getCellData(row));
                }
                return null;
            });
        }
    }

    @Test void demoUsbRowsHaveActionsWithoutNavigationAndAuditShowsAdminOutcome() throws Exception {
        try (var controller = new DesktopController(new DemoBackend())) {
            var view = signIn(controller, 970, 650, "demo-admin", DemoBackend.PASSWORD);
            var stage = fx(() -> {
                var window = new Stage();
                window.setScene(view.getScene());
                window.show();
                button(view, "Máy trạm").fire();
                return window;
            });
            try {
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    var table = (TableView<?>) view.lookup("#table");
                    assertTrue(table.getColumns().stream().anyMatch(c -> c.getText().equals("Policy/ACK")));
                    assertTrue(view.lookup("#fromDate").isVisible());
                    openFirstRow(view);
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    var table = (TableView<?>) view.lookup("#table");
                    assertTrue(view.lookup("#scopeHeader").isVisible());
                    assertTrue(((Label) view.lookup("#scopeSummary")).getText().contains("EP-DEMO-A-1"));
                    assertEquals(4, table.getItems().size());
                    assertTrue(view.lookup("#fromDate").isVisible());
                    assertTrue(table.getColumns().stream().noneMatch(c -> c.getText().equals("Chi tiết")));
                    assertNull(view.lookup("#usbRowHint"));
                    var row = firstRow(view);
                    assertTrue(hasButton(row, "Thu hồi"));
                    assertFalse(hasButton(row, "Cắm lại"));
                    table.getSelectionModel().selectFirst();
                    javafx.event.Event.fireEvent(table, new javafx.scene.input.KeyEvent(
                            javafx.scene.input.KeyEvent.KEY_PRESSED, "", "", javafx.scene.input.KeyCode.ENTER,
                            false, false, false, false));
                    javafx.event.Event.fireEvent(row, new javafx.scene.input.MouseEvent(
                            javafx.scene.input.MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0,
                            javafx.scene.input.MouseButton.PRIMARY, 2, false, false, false, false,
                            true, false, false, true, false, true, null));
                    assertEquals("ubuntu-a-1 · USB", ((Label) view.lookup("#title")).getText());
                    assertFalse(view.lookup("#workspace").isDisabled());
                    button(view, "Quyền cho phép").fire();
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    assertTrue(view.lookup("#fromDate").isVisible());
                    assertTrue(view.lookup("#toDate").isVisible());
                    assertFalse(((TableView<?>) view.lookup("#table")).getColumns().stream()
                            .anyMatch(c -> c.getText().equals("Fingerprint")));
                    button(view, "Nhật ký quản trị").fire();
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    var table = (TableView<?>) view.lookup("#table");
                    var outcomes = table.getColumns().stream().filter(c -> c.getText().equals("Kết quả")).findFirst().orElseThrow();
                    var reasons = table.getColumns().stream().filter(c -> c.getText().equals("Lý do")).findFirst().orElseThrow();
                    assertEquals("Ví dụ kiểm tra trạng thái áp dụng", reasons.getCellData(0));
                    assertEquals(15, table.getItems().size());
                    assertEquals(java.util.Set.of("Thành công", "Thất bại"), java.util.stream.IntStream
                            .range(0, table.getItems().size()).mapToObj(outcomes::getCellData)
                            .collect(java.util.stream.Collectors.toSet()));
                    var workstations = table.getColumns().stream()
                            .filter(c -> c.getText().equals("Máy trạm")).findFirst().orElseThrow();
                    var usb = table.getColumns().stream().filter(c -> c.getText().equals("USB")).findFirst().orElseThrow();
                    assertEquals("ubuntu-a-4", workstations.getCellData(0));
                    assertEquals("USB mẫu 9", usb.getCellData(0));
                    assertTrue(java.util.stream.IntStream.range(0, table.getItems().size())
                            .mapToObj(usb::getCellData).anyMatch("USB chưa có tên (0123456789ab…)"::equals));
                    return null;
                });
                Platform.runLater(() -> openFirstRow(view));
                await(() -> activeDialog(stage) != null);
                String details = fx(() -> {
                    var pane = (javafx.scene.control.DialogPane) activeDialog(stage).getScene().getRoot();
                    String content = ((javafx.scene.control.TextArea) pane.getContent()).getText();
                    ((Button) pane.lookupButton(javafx.scene.control.ButtonType.CLOSE)).fire();
                    return content;
                });
                assertTrue(details.contains("Máy trạm: ubuntu-a-4"));
                assertTrue(details.contains("ID máy trạm: EP-DEMO-A-4"));
                assertTrue(details.contains("USB: USB mẫu 9"));
                assertTrue(details.contains("HASH: fixture-A-usb-9"));
                assertFalse(details.contains("Mã đối tượng: fixture-A-usb-9"));
            } finally {
                fx(() -> {
                    var dialog = activeDialog(stage);
                    if (dialog != null) dialog.hide();
                    stage.close();
                    return null;
                });
            }
        }
    }

    @Test void demoSearchAppliesDatesAndRefreshClearsAllUserFilters() throws Exception {
        try (var controller = new DesktopController(new DemoBackend())) {
            var view = signIn(controller, 970, 650, "demo-admin", DemoBackend.PASSWORD);
            var stage = fx(() -> {
                var window = new Stage();
                window.setScene(view.getScene());
                window.show();
                button(view, "Sự kiện USB").fire();
                return window;
            });
            try {
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    var search = (Parent) view.lookup("#searchBar");
                    assertEquals(1, search.lookupAll(".text-field").stream()
                            .filter(node -> node instanceof TextField field && field.getParent() == search && field.isVisible()).count());
                    assertFalse(hasButton(view, "Áp dụng"));
                    assertFalse(hasButton(view, "Xóa ngày"));
                    assertTrue(view.lookup("#fromDate").isVisible());
                    assertTrue(view.lookup("#findButton").isVisible());
                    var table = (TableView<?>) view.lookup("#table");
                    assertTrue(table.getColumns().stream().anyMatch(c -> c.getText().equals("Quyết định / Kết quả")));
                    table.getSelectionModel().selectFirst();
                    assertNull(view.lookup("#actions"));
                    field(view, "query").setText("lab-user");
                    ((DatePicker) view.lookup("#toDate")).setValue(LocalDate.now().minusDays(7));
                    ((ComboBox<?>) view.lookup("#stateFilter")).getSelectionModel().selectLast();
                    button(view, "Trang sau").fire();
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    assertTrue(((Label) view.lookup("#pageLabel")).getText().startsWith("Trang 2"));
                    assertEquals(15, ((TableView<?>) view.lookup("#table")).getItems().size());
                    button(view, "Tìm").fire();
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    assertEquals(0, ((TableView<?>) view.lookup("#table")).getItems().size());
                    button(view, "Tải lại").fire();
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    assertEquals("", field(view, "query").getText());
                    assertNull(((DatePicker) view.lookup("#toDate")).getValue());
                    assertEquals("Tất cả", ((ComboBox<?>) view.lookup("#stateFilter")).getValue());
                    assertEquals("Tất cả", ((ComboBox<?>) view.lookup("#eventType")).getValue());
                    assertEquals(15, ((TableView<?>) view.lookup("#table")).getItems().size());
                    var eventResult = ((TableView<?>) view.lookup("#table")).getColumns().stream()
                            .filter(c -> c.getText().equals("Quyết định / Kết quả")).findFirst().orElseThrow();
                    assertEquals("Thành công", eventResult.getCellData(0));
                    assertFalse(view.lookup("#fileEndpointFilter").isVisible());
                    assertFalse(view.lookup("#fileUsbFilter").isVisible());
                    return null;
                });
            } finally {
                fx(() -> { stage.close(); return null; });
            }
        }
    }

    private static boolean hasButton(Parent view, String text) {
        return view.lookupAll(".button").stream().filter(Button.class::isInstance).map(Button.class::cast)
                .anyMatch(button -> text.equals(button.getText()));
    }

    @Test void reopeningRevokeResultsFetchesNewEvidenceFromAuditDetail() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/endpoints/EP-TEST/policy-enforcement", exchange -> {
                var now = java.time.Instant.now();
                String evidence = reads.incrementAndGet() == 1 ? """
                        [{"hash":"hash-synthetic","revokeRevision":3,"status":"PENDING"}]
                        """ : """
                        [{"hash":"hash-synthetic","revokeRevision":3,"status":"CONFIRMED",
                          "verified":1,"receivedAt":"%s","validUntil":"%s"}]
                        """.formatted(now, now.plusSeconds(120));
                LocalHttpsFixture.respond(exchange, 200, evidence);
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            var stage = fx(() -> {
                var window = new Stage();
                window.setScene(view.getScene());
                window.show();
                button(view, "Nhật ký quản trị").fire();
                return window;
            });
            try {
                await(() -> !view.lookup("#workspace").isDisabled());
                assertEquals(0, reads.get());
                assertTrue(readRevokeResult(view, stage).contains("Đang chờ bằng chứng"));
                assertTrue(readRevokeResult(view, stage).contains("Đã xác minh chặn"));
                assertEquals(2, reads.get());
            } finally {
                fx(() -> {
                    var dialog = activeDialog(stage);
                    if (dialog != null) dialog.hide();
                    stage.close();
                    return null;
                });
            }
        }
    }

    private static String readRevokeResult(Parent view, Stage stage) throws Exception {
        Platform.runLater(() -> openFirstRow(view));
        await(() -> activeDialog(stage) != null);
        fx(() -> {
            button(activeDialog(stage).getScene().getRoot(), "Trạng thái thực thi Revoke").fire();
            return null;
        });
        await(() -> {
            var dialog = activeDialog(stage);
            return dialog != null && ((javafx.scene.control.DialogPane) dialog.getScene().getRoot())
                    .getHeaderText().startsWith("Kết quả Revoke");
        });
        return fx(() -> {
            var pane = (javafx.scene.control.DialogPane) activeDialog(stage).getScene().getRoot();
            String content = ((javafx.scene.control.TextArea) pane.getContent()).getText();
            ((Button) pane.lookupButton(javafx.scene.control.ButtonType.CLOSE)).fire();
            return content;
        });
    }

    @Test void expiredEnforcementIsLabeledSeparatelyFromAnActiveReceipt() {
        var old = new CentralData.Enforcement("old-hash", 1, "CONFIRMED", "2026-11-28T00:00:00Z",
                "2026-11-28T00:02:00Z", 1, 1, null);
        var fresh = new CentralData.Enforcement("live-hash", 2, "CONFIRMED", "2026-11-28T00:01:00Z",
                "2026-11-28T00:03:00Z", 1, 1, null);
        var snapshot = new CentralData.EndpointDetail(null, java.util.List.of(old, fresh));
        var at = java.time.Instant.parse("2026-11-28T00:02:00Z");
        var expired = DesktopController.enforcementText(snapshot, "old-hash", at);
        assertTrue(expired.contains("Bằng chứng đã hết hạn"));
        assertFalse(expired.contains("Đã xác minh chặn"));
        var active = DesktopController.enforcementText(snapshot, "live-hash", at);
        assertTrue(active.contains("Đã xác minh chặn"));
        assertFalse(active.contains("old-hash"));
    }

    private static void openFirstRow(Parent view) {
        view.applyCss();
        view.layout();
        button(firstRow(view), "Xem chi tiết").fire();
    }

    private static Parent firstRow(Parent view) {
        view.applyCss();
        view.layout();
        return view.lookupAll(".table-row-cell").stream().filter(javafx.scene.control.TableRow.class::isInstance)
                .map(javafx.scene.control.TableRow.class::cast).filter(r -> r.getIndex() == 0).findFirst().orElseThrow();
    }

    @Test void liveUsbEventsShowVerifiedRevokeAndItsRequesterWithinAWorkstation() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/events", exchange -> {
                requests.add("GET " + exchange.getRequestURI());
                LocalHttpsFixture.respond(exchange, 200, """
                        {"content":[
                          {"id":4,"endpointId":"EP-TEST","eventType":"POLICY_REVOKE_APPLIED","decision":"BLOCKED","linuxUsername":"usbdev","revokeRequestedBy":"test-admin"},
                          {"id":3,"endpointId":"EP-TEST","eventType":"POLICY_REVOKE_APPLIED","decision":"BLOCKED","linuxUsername":"UNKNOWN","revokeRequestedBy":"test-admin"},
                          {"id":2,"endpointId":"EP-TEST","eventType":"POLICY_ALLOW_APPLIED","decision":"ALLOWED","linuxUsername":"usbdev"},
                          {"id":1,"endpointId":"EP-TEST","eventType":"DISCONNECTED","decision":"BLOCKED"}
                        ],"page":0,"size":15,"totalElements":4,"totalPages":1}
                        """);
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            fx(() -> {
                assertTrue(hasButton(view, "Hoạt động tệp"));
                button(view, "Máy trạm").fire();
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            fx(() -> { openFirstRow(view); return null; });
            await(() -> !view.lookup("#workspace").isDisabled() && view.lookup("#scopeHeader").isVisible());
            fx(() -> {
                var scope = (Parent) view.lookup("#scopeHeader");
                assertFalse(hasButton(scope, "Hoạt động tệp"));
                button(scope, "Sự kiện USB").fire();
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            fx(() -> {
                var table = (TableView<?>) view.lookup("#table");
                var kind = table.getColumns().stream().filter(c -> c.getText().equals("Sự kiện")).findFirst().orElseThrow();
                var result = table.getColumns().stream().filter(c -> c.getText().equals("Quyết định / Kết quả"))
                        .findFirst().orElseThrow();
                var actor = table.getColumns().stream().filter(c -> c.getText().equals("Người dùng")).findFirst().orElseThrow();
                assertEquals(4, table.getItems().size());
                assertEquals("Áp dụng Revoke", kind.getCellData(0));
                assertEquals("Áp dụng Revoke", kind.getCellData(1));
                assertEquals("Áp dụng Allow", kind.getCellData(2));
                assertEquals("usbdev", actor.getCellData(0));
                assertEquals("Chưa xác định", actor.getCellData(1));
                assertEquals("usbdev", actor.getCellData(2));
                for (int row = 0; row < 3; row++) assertEquals("Thành công", result.getCellData(row));
                assertEquals("—", result.getCellData(3));
                var filter = (ComboBox<?>) view.lookup("#eventType");
                assertTrue(filter.getItems().contains("POLICY_ALLOW_APPLIED"));
                filter.getSelectionModel().select(filter.getItems().indexOf("POLICY_REVOKE_APPLIED"));
                button(view, "Tìm").fire();
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            assertTrue(requests.stream().anyMatch(request -> request.startsWith("GET /api/admin/events?")
                    && request.contains("endpointId=EP-TEST") && request.contains("eventType=POLICY_REVOKE_APPLIED")));
        }
    }

    @Test void accountSettingsRequiresConfirmationAndReturnsToLoginAfterSaving() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            var updates = new CopyOnWriteArrayList<CentralData.CredentialChange>();
            var json = new ObjectMapper();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/account/credentials", exchange -> {
                if (!"POST".equals(exchange.getRequestMethod())
                        || !"after-login".equals(exchange.getRequestHeaders().getFirst("X-CSRF-TOKEN"))) {
                    exchange.sendResponseHeaders(403, -1);
                } else {
                    var update = json.readValue(exchange.getRequestBody(), CentralData.CredentialChange.class);
                    updates.add(update);
                    exchange.sendResponseHeaders("fixture-password".equals(update.currentPassword()) ? 204 : 422, -1);
                }
                exchange.close();
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            fx(() -> {
                button(view, "Cài đặt tài khoản").fire();
                assertFalse(view.lookup("#dataPane").isVisible());
                assertEquals("test-admin", ((Label) view.lookup("#currentUsername")).getText());
                form(view, "wrong-fixture", "different-confirmation");
                button(view, "Cài đặt tài khoản").fire();
                assertEquals("renamed-fixture", field(view, "newUsername").getText());
                assertEquals("wrong-fixture", field(view, "currentPassword").getText());
                var save = button(view, "Lưu thông tin đăng nhập");
                var focused = PseudoClass.getPseudoClass("focused");
                save.pseudoClassStateChanged(focused, true);
                view.applyCss();
                assertEquals(Color.web("#071e17"), save.getBorder().getStrokes().getFirst().getTopStroke());
                save.pseudoClassStateChanged(focused, false);
                save.fire();
                assertTrue(((Label) view.lookup("#notice")).getText().contains("trùng khớp"));
                return null;
            });
            assertTrue(updates.isEmpty());
            fx(() -> {
                form(view, "wrong-fixture", "fixture-new-password");
                button(view, "Lưu thông tin đăng nhập").fire();
                assertTrue(field(view, "currentPassword").getText().isEmpty());
                assertTrue(field(view, "newPassword").getText().isEmpty());
                assertTrue(field(view, "confirmPassword").getText().isEmpty());
                return null;
            });
            await(() -> !view.lookup("#workspace").isDisabled());
            assertEquals("Mật khẩu hiện tại chưa đúng.", fx(() -> ((Label) view.lookup("#notice")).getText()));
            fx(() -> {
                form(view, "fixture-password", "fixture-new-password");
                button(view, "Lưu thông tin đăng nhập").fire();
                return null;
            });
            await(() -> view.lookup("#login").isVisible() && !view.lookup("#login").isDisabled());
            assertEquals("renamed-fixture", fx(() -> field(view, "username").getText()));
            assertEquals(2, updates.size());
            assertEquals("fixture-new-password", updates.getLast().newPassword());
        }
    }

    @Test void showsAllowSuccessAfterRefreshingDevices() throws Exception {
        assertNoticeAfterAllow(false, "Đã lưu quyền cho phép. Agent áp dụng ở lần đồng bộ tới.");
    }

    @Test void showsAllowSuccessBeforeTheRefreshError() throws Exception {
        assertNoticeAfterAllow(true, "Đã lưu quyền cho phép. Agent áp dụng ở lần đồng bộ tới. "
                + "Central trả HTTP 503. Tải lại trước khi thử lại thao tác. Đang giữ kết quả đã tải trước đó.");
    }

    private void assertNoticeAfterAllow(boolean failReload, String expectedNotice) throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/device-states", exchange -> {
                int read = reads.incrementAndGet();
                if (read > 1 && failReload) {
                    LocalHttpsFixture.respond(exchange, 503, "{}");
                } else {
                    LocalHttpsFixture.respond(exchange, 200, """
                            {"content":[{"usbDeviceId":9,"hash":"hash-synthetic","name":"USB thử",
                            "endpointId":"EP-TEST","whitelisted":%s}],"page":0,"size":15,"totalElements":1}
                            """.formatted(read > 1));
                }
            });
            fixture.server.createContext("/api/admin/endpoints/EP-TEST/whitelist", exchange -> {
                var body = new ObjectMapper().readTree(exchange.getRequestBody().readAllBytes());
                if ("POST".equals(exchange.getRequestMethod()) && body.path("usbDeviceId").asLong() == 9
                        && body.path("expectedRevision").asLong() == 2 && body.hasNonNull("operationId")
                        && "after-login".equals(exchange.getRequestHeaders().getFirst("X-CSRF-TOKEN"))) {
                    reasons.add(body.path("reason").asText());
                    LocalHttpsFixture.respond(exchange, 204, "");
                } else {
                    LocalHttpsFixture.respond(exchange, 400, "{}");
                }
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            var stage = fx(() -> {
                var window = new Stage();
                window.setScene(view.getScene());
                window.show();
                button(view, "USB").fire();
                return window;
            });
            try {
                await(() -> reads.get() == 1 && !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    button(firstRow(view), "Cho phép").fire();
                    return null;
                });
                await(() -> activeDialog(stage) != null);
                fx(() -> {
                    var pane = activeDialog(stage).getScene().getRoot();
                    ((TextField) pane.lookup(".text-field")).setText("Sao lưu thử");
                    button(pane, "Cho phép").fire();
                    return null;
                });
                await(() -> reads.get() == 2 && !view.lookup("#workspace").isDisabled());
                assertEquals(java.util.List.of("Sao lưu thử"), reasons);
                fx(() -> {
                    var notice = (Label) view.lookup("#notice");
                    assertEquals(expectedNotice, notice.getText());
                    assertEquals(failReload, notice.getStyleClass().contains("error"));
                    return null;
                });
            } finally {
                fx(() -> {
                    var dialog = activeDialog(stage);
                    if (dialog != null) dialog.hide();
                    stage.close();
                    return null;
                });
            }
        }
    }

    @Test void revokeDialogRequiresAReasonAndOnlySubmitsAfterConfirmation() throws Exception {
        try (var fixture = new LocalHttpsFixture(directory, "ip:127.0.0.1");
             var controller = new DesktopController(new CentralClient(fixture.origin(), CentralTls.trust(fixture.ca)))) {
            var requests = new CopyOnWriteArrayList<String>();
            var reasons = new CopyOnWriteArrayList<String>();
            var json = new ObjectMapper();
            fixture.server.createContext("/", exchange -> CentralClientTest.admin(exchange, requests));
            fixture.server.createContext("/api/admin/endpoints/EP-TEST/whitelist/12", exchange -> {
                if (!"DELETE".equals(exchange.getRequestMethod())
                        || !"after-login".equals(exchange.getRequestHeaders().getFirst("X-CSRF-TOKEN"))) {
                    LocalHttpsFixture.respond(exchange, 403, "{}");
                } else {
                    reasons.add(json.readTree(exchange.getRequestBody().readAllBytes()).path("reason").asText());
                    LocalHttpsFixture.respond(exchange, 204, "");
                }
            });
            fixture.server.start();
            var view = signIn(controller, 970, 650);
            var stage = fx(() -> {
                var testStage = new Stage();
                testStage.setScene(view.getScene());
                testStage.setWidth(970);
                testStage.setHeight(650);
                testStage.show();
                button(view, "Danh sách cho phép").fire();
                return testStage;
            });
            try {
                await(() -> !view.lookup("#workspace").isDisabled());
                fx(() -> {
                    ((TableView<?>) view.lookup("#table")).getSelectionModel().selectFirst();
                    return null;
                });
                openRevokeDialog(view, stage);
                fx(() -> {
                    var pane = activeDialog(stage).getScene().getRoot();
                    assertTrue(button(pane, "Thu hồi").isDisabled());
                    ((TextField) pane.lookup(".text-field")).setText(" \u00A0\u202F ");
                    assertTrue(button(pane, "Thu hồi").isDisabled());
                    button(pane, "Hủy").fire();
                    return null;
                });
                assertTrue(reasons.isEmpty());

                openRevokeDialog(view, stage);
                fx(() -> {
                    var pane = activeDialog(stage).getScene().getRoot();
                    var reason = (TextField) pane.lookup(".text-field");
                    reason.setText("\u00A0 Kết thúc đợt sao lưu \u202F");
                    assertFalse(button(pane, "Thu hồi").isDisabled());
                    button(pane, "Thu hồi").fire();
                    return null;
                });
                await(() -> !view.lookup("#workspace").isDisabled());
                assertEquals(java.util.List.of("Kết thúc đợt sao lưu"), reasons);
            } finally {
                fx(() -> {
                    var remaining = activeDialog(stage);
                    if (remaining != null) remaining.hide();
                    stage.close();
                    return null;
                });
            }
        }
    }

    private static void openRevokeDialog(Parent view, Stage stage) throws Exception {
        Platform.runLater(() -> openFirstRow(view));
        await(() -> activeDialog(stage) != null);
        fx(() -> {
            button(activeDialog(stage).getScene().getRoot(), "Thu hồi quyền USB").fire();
            return null;
        });
        await(() -> {
            var dialog = activeDialog(stage);
            return dialog != null && hasButton(dialog.getScene().getRoot(), "Thu hồi");
        });
    }

    private static Window activeDialog(Stage owner) {
        return Window.getWindows().stream().filter(window -> window instanceof Stage stage && stage.getOwner() == owner)
                .filter(Window::isShowing).findFirst().orElse(null);
    }

    private static Parent signIn(DesktopController controller, int width, int height) throws Exception {
        return signIn(controller, width, height, "test-admin", "fixture-password");
    }

    private static Parent signIn(DesktopController controller, int width, int height, String username, String password)
            throws Exception {
        var view = fx(() -> {
            var loader = new FXMLLoader(DesktopApplication.class.getResource("desktop.fxml"));
            loader.setController(controller);
            Parent root = loader.load();
            var scene = new Scene(root, width, height);
            scene.getStylesheets().add(DesktopApplication.class.getResource("desktop.css").toExternalForm());
            assertTrue(root.lookup("#login").isVisible());
            field(root, "username").setText(username);
            field(root, "password").setText(password);
            button(root, "Đăng nhập").fire();
            assertTrue(field(root, "password").getText().isEmpty());
            return root;
        });
        await(() -> view.lookup("#workspace").isVisible() && !view.lookup("#workspace").isDisabled());
        return view;
    }

    private static void form(Parent view, String current, String confirmation) {
        field(view, "currentPassword").setText(current);
        field(view, "newUsername").setText("renamed-fixture");
        field(view, "newPassword").setText("fixture-new-password");
        field(view, "confirmPassword").setText(confirmation);
    }

    private static TextField field(Parent view, String id) {
        return (TextField) view.lookup("#" + id);
    }

    private static Button button(Parent root, String label) {
        return root.lookupAll(".button").stream().filter(Button.class::isInstance).map(Button.class::cast)
                .filter(b -> label.equals(b.getText())).findFirst().orElseThrow();
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        do {
            if (fx(condition)) return;
            Thread.sleep(25);
        } while (System.nanoTime() < until);
        fail("Desktop action did not complete");
    }

    private static <T> T fx(Callable<T> call) throws Exception {
        var task = new FutureTask<>(call);
        Platform.runLater(task);
        try {
            return task.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            for (var stack : Thread.getAllStackTraces().entrySet()) {
                if (stack.getKey().getName().equals("JavaFX Application Thread")) {
                    timeout.setStackTrace(stack.getValue());
                    break;
                }
            }
            throw timeout;
        }
    }
}
