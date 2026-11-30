package com.group.usbshield.desktop;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Adapts the Desktop form to the installed Windows maintenance entry point. */
record WindowsAccountSetup(Path root) {
    private static final ObjectMapper JSON = new ObjectMapper();

    static WindowsAccountSetup installed() throws Exception {
        if (System.getProperty("os.name").startsWith("Windows")) {
            var application = Path.of(WindowsAccountSetup.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (application.getFileName().toString().equals("usbshield-desktop.jar")) {
                var root = application.getParent().getParent().getParent();
                if (Files.isRegularFile(root.resolve("New-USBShieldAdmin.ps1")) &&
                        Files.isRegularFile(root.resolve("tools/powershell/pwsh.exe"))) return new WindowsAccountSetup(root);
            }
        }
        throw new IOException("Tạo tài khoản cần bản USBShield được cài bằng bộ cài Windows mới.");
    }

    void openForm() throws Exception {
        var process = start(List.of("-OpenForm"));
        process.getOutputStream().close();
        if (await(process) != 0) {
            throw new IOException("Cần xác nhận quyền quản trị Windows để mở trang tạo tài khoản.");
        }
    }

    void create(String username, String password) throws Exception {
        var process = start(List.of());
        try (var stdin = process.getOutputStream()) {
            JSON.writeValue(stdin, Map.of("username", username, "password", password));
        } catch (IOException failure) {
            if (await(process) != 10) throw failure;
            throw new IOException("Mở trang tạo tài khoản từ USBShield và xác nhận quyền quản trị Windows.");
        }
        switch (await(process)) {
            case 0 -> { }
            case 10 -> throw new IOException("Mở trang tạo tài khoản từ USBShield và xác nhận quyền quản trị Windows.");
            case 12 -> throw new IOException("Central chưa sẵn sàng. Kiểm tra dịch vụ Windows rồi thử lại.");
            case 13 -> throw new IOException("Central chưa xác nhận kết quả. Hãy thử đăng nhập trước khi tạo lại.");
            default -> throw new IOException("Không tạo được tài khoản. Kiểm tra tên đã dùng hoặc liên hệ IT.");
        }
    }

    private Process start(List<String> arguments) throws IOException {
        var command = new ArrayList<>(List.of(root.resolve("tools/powershell/pwsh.exe").toString(),
                "-NoProfile", "-NonInteractive", "-File", root.resolve("New-USBShieldAdmin.ps1").toString()));
        command.addAll(arguments);
        return new ProcessBuilder(command).directory(root.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    private static int await(Process process) throws IOException, InterruptedException {
        try {
            if (process.waitFor(90, TimeUnit.SECONDS)) return process.exitValue();
            throw new IOException("Hết thời gian chờ Windows. Kiểm tra kết quả trước khi thử lại.");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
