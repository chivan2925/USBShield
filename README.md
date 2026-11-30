# USBShield

USBShield quản lý USB Mass Storage trên Ubuntu từ ứng dụng JavaFX trên Windows. Mỗi máy trạm thuộc một workspace và mặc định chặn USB lưu trữ chưa được cấp phép. Sau khi Agent đồng bộ Allow, rút USB và cắm lại để sử dụng. Revoke yêu cầu Agent chặn USB đang cắm khi nhận policy và báo kết quả xác minh riêng. Sau khi cài đặt và đăng ký, Central và Agent trao đổi qua LAN khi mất Internet.

## Bắt đầu

Dùng bộ cài tích hợp đi kèm bản phát hành khi có. Tải asset `USBShield-R1-*.zip` và checksum tương ứng. [GitHub Releases](https://github.com/chivan2925/USBShield/releases)

1. **Windows 11 x64.** Giải nén bộ cài tích hợp `USBShield-R1-*.zip` và chạy `Install-USBShield.cmd`. Mở **USBShield** từ Start Menu, chọn **Tạo tài khoản**, xác nhận quyền quản trị Windows rồi đăng nhập.
2. **Ubuntu 24.04 amd64.** Từ thư mục USBShield đã cài trên Windows, chạy script `agent\Deploy-USBShieldAgent.ps1` bằng PowerShell đi kèm để triển khai Agent qua SSH. Script chuyển gói `.deb` và CA, thiết lập `https://usbshield.lab` rồi chờ heartbeat. Với máy đăng ký lần đầu, Admin xác minh Installation ID và cấp vé một lần trong Desktop. [Điều kiện cài và lệnh triển khai](docs/IT_SETUP_GUIDE.md#cài-nhanh-từ-gói-r1)

**Thử giao diện:** Chế độ demo chạy bằng `--demo`, dùng dữ liệu mô phỏng và chạy độc lập với Central và Agent. [Cách chạy và tài khoản demo](docs/ADMIN_GUIDE.md#chế-độ-demo)

**Theo dõi tệp:** Pilot tùy chọn hỗ trợ NTFS dùng driver `ntfs3` và thư mục Ubuntu được cấu hình. Pilot lưu metadata và mức bằng chứng quan sát. [Phạm vi và giới hạn pilot](docs/FILE_MONITORING.md)

- [Sử dụng Central Admin Desktop](docs/ADMIN_GUIDE.md)
- [Kiến trúc và sơ đồ luồng](docs/ARCHITECTURE.md)
- [Đọc mã nguồn và chạy kiểm thử](docs/DEVELOPER_GUIDE.md)
- [Hợp đồng API hiện hành](docs/API.md)
- [Nghiệm thu trên Windows và VMware](docs/LAB_ACCEPTANCE_GUIDE.md)

[Blueprint v2.5](BLUEPRINT.md) ghi các quyết định sản phẩm, phạm vi dự kiến và ma trận nghiệm thu. Build từ mã nguồn cần JDK 21 và Maven. Các kiểm thử tích hợp Central dùng PostgreSQL test riêng.

Repository chính thức là [chivan2925/USBShield](https://github.com/chivan2925/USBShield). Quy trình làm việc với Codex nằm ở [AGENTS.md](AGENTS.md).
