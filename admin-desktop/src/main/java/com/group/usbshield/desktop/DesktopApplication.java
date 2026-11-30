package com.group.usbshield.desktop;

import javafx.application.Application;
import javafx.fxml.FXMLLoader;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.stage.Stage;

public final class DesktopApplication extends Application {
    private DesktopController controller;

    @Override
    public void start(Stage stage) throws Exception {
        if (getParameters().getRaw().equals(java.util.List.of("--create-admin"))) {
            openAccountForm(stage);
            return;
        }
        boolean demo = getParameters().getRaw().equals(java.util.List.of("--demo"));
        DesktopBackend client;
        try {
            client = demo ? new DemoBackend() : DesktopConfiguration.environment().connect();
        } catch (Exception failure) {
            var error = new Alert(Alert.AlertType.ERROR, """
                    Kiểm tra USBSHIELD_DESKTOP_CA và USBSHIELD_CENTRAL_URL.
                    Central Desktop yêu cầu CA hợp lệ và HTTPS trên 127.0.0.1.
                    """.strip());
            error.setHeaderText("Không thể đọc cấu hình Central");
            error.showAndWait();
            return;
        }

        controller = new DesktopController(client);
        var loader = new FXMLLoader(DesktopApplication.class.getResource("desktop.fxml"));
        loader.setController(controller);
        var scene = new Scene(loader.load(), 1180, 760);
        scene.getStylesheets().add(DesktopApplication.class.getResource("desktop.css").toExternalForm());
        stage.setTitle(demo ? "USBShield — Chế độ demo" : "USBShield — Quản trị trung tâm");
        stage.setMinWidth(970);
        stage.setMinHeight(650);
        stage.setScene(scene);
        stage.show();
    }

    private void openAccountForm(Stage stage) throws Exception {
        var setup = WindowsAccountSetup.installed();
        var form = new AccountCreationController(stage, setup::create);
        var loader = new FXMLLoader(DesktopApplication.class.getResource("admin-create.fxml"));
        loader.setController(form);
        var scene = new Scene(loader.load(), 970, 700);
        scene.getStylesheets().add(DesktopApplication.class.getResource("desktop.css").toExternalForm());
        stage.setTitle("USBShield — Tạo tài khoản");
        stage.setMinWidth(630);
        stage.setMinHeight(610);
        stage.setScene(scene);
        stage.setOnCloseRequest(event -> {
            if (!form.closeForm()) event.consume();
        });
        stage.show();
    }

    @Override
    public void stop() {
        if (controller != null) controller.close();
    }
}
