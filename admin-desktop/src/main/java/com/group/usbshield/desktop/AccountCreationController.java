package com.group.usbshield.desktop;

import javafx.concurrent.Task;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextField;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

import java.nio.charset.StandardCharsets;

final class AccountCreationController {
    @FunctionalInterface interface CreateAccount { void create(String username, String password) throws Exception; }

    private final Stage stage;
    private final CreateAccount createAccount;
    private boolean busy;

    @FXML private TextField username;
    @FXML private PasswordField password;
    @FXML private PasswordField confirmation;
    @FXML private VBox fields;
    @FXML private Button submit;
    @FXML private Button back;
    @FXML private Label status;

    AccountCreationController(Stage stage, CreateAccount createAccount) {
        this.stage = stage;
        this.createAccount = createAccount;
    }

    @FXML private void create() {
        if (busy || submit.isDisabled()) return;
        String account = username.getText().strip();
        String secret = password.getText();
        if (account.isEmpty() || account.length() > 100 || account.codePoints().anyMatch(Character::isISOControl)) {
            show("Nhập tên tài khoản hợp lệ, tối đa 100 ký tự.", true);
            return;
        }
        if (secret.isBlank() || secret.codePointCount(0, secret.length()) < 12 ||
                secret.getBytes(StandardCharsets.UTF_8).length > 72 || secret.codePoints().anyMatch(Character::isISOControl)) {
            show("Mật khẩu cần ít nhất 12 ký tự, tối đa 72 byte UTF-8, không chứa ký tự điều khiển.", true);
            return;
        }
        if (!secret.equals(confirmation.getText())) {
            show("Hai mật khẩu chưa trùng khớp.", true);
            return;
        }

        clearPasswords();
        setBusy(true);
        show("Đang tạo tài khoản trên Central…", false);
        var task = new Task<Void>() {
            @Override protected Void call() throws Exception {
                createAccount.create(account, secret);
                return null;
            }
        };
        task.setOnSucceeded(event -> {
            setBusy(false);
            fields.setDisable(true);
            submit.setDisable(true);
            show("Đã tạo tài khoản. Quay lại cửa sổ đăng nhập để tiếp tục.", false);
            back.requestFocus();
        });
        task.setOnFailed(event -> {
            setBusy(false);
            show(task.getException().getMessage(), true);
            password.requestFocus();
        });
        var thread = new Thread(task, "usbshield-create-admin");
        thread.setDaemon(true);
        thread.start();
    }

    @FXML private void back() {
        if (closeForm()) stage.close();
    }

    boolean closeForm() {
        if (busy) return false;
        clearPasswords();
        return true;
    }

    private void clearPasswords() {
        password.clear();
        confirmation.clear();
    }

    private void setBusy(boolean value) {
        busy = value;
        fields.setDisable(value);
        submit.setDisable(value);
        back.setDisable(value);
    }

    private void show(String message, boolean error) {
        status.setText(message);
        status.getStyleClass().setAll("label", error ? "error" : "muted");
    }
}
