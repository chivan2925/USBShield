# USBShield

USBShield quản lý USB Mass Storage trên Ubuntu từ ứng dụng JavaFX trên Windows. Mỗi máy trạm thuộc một workspace và mặc định chặn USB lưu trữ chưa được cấp phép. Trên cấu hình Ubuntu được hỗ trợ, Agent có thể mở quyền cho USB đang cắm sau khi đồng bộ Allow. **Sự kiện USB** ghi **Áp dụng Allow** và **Áp dụng Revoke** khi Agent ACK. Trạng thái thiết bị nằm ở trang **USB**. Khi nhận Revoke, Agent chặn trực tiếp USB đang cắm và báo kết quả kiểm chứng trong **Nhật ký quản trị**. Sau khi cài đặt và đăng ký, Central và Agent trao đổi qua LAN khi mất Internet.

## Bắt đầu

Dùng bộ cài tích hợp đi kèm bản phát hành khi có. Tải asset `USBShield-R1-*.zip` và checksum tương ứng. [GitHub Releases](https://github.com/chivan2925/USBShield/releases)

1. **Windows 11 x64.** Giải nén bộ cài tích hợp `USBShield-R1-*.zip` và chạy `Install-USBShield.cmd` từ terminal Admin. Mở **USBShield** từ Start Menu, chọn **Tạo tài khoản**, xác nhận quyền quản trị Windows rồi đăng nhập.
2. **Ubuntu 24.04 amd64.** Từ thư mục USBShield đã cài trên Windows, chạy script `agent\Deploy-USBShieldAgent.ps1` bằng PowerShell đi kèm để triển khai Agent qua SSH. Script chuyển gói `.deb` và CA, thiết lập `https://usbshield.lab` rồi chờ heartbeat. Với máy đăng ký lần đầu, Admin xác minh Installation ID và cấp vé một lần trong Desktop. [Điều kiện cài và lệnh triển khai](docs/IT_SETUP_GUIDE.md#cài-nhanh-từ-gói-r1)

**Thử giao diện:** Chế độ demo chạy bằng `--demo`, dùng dữ liệu mô phỏng và chạy độc lập với Central và Agent. [Cách chạy và tài khoản demo](docs/ADMIN_GUIDE.md#chế-độ-demo)

- [Sử dụng Central Admin Desktop](docs/ADMIN_GUIDE.md)
- [Kiến trúc và sơ đồ luồng](docs/ARCHITECTURE.md)
- [Đọc mã nguồn và chạy kiểm thử](docs/DEVELOPER_GUIDE.md)
- [Hợp đồng API hiện hành](docs/API.md)
- [Nghiệm thu tổng trên Windows và VMware](docs/LAB_ACCEPTANCE_GUIDE.md)

Trang **Hoạt động tệp** hiển thị metadata thao tác trên USB NTFS dùng `ntfs3`, tiến độ chép hai chiều và trạng thái cuối. Admin bật hoặc tắt theo dõi theo từng máy trạm. [Hướng dẫn Admin](docs/ADMIN_GUIDE.md#hoạt-động-tệp)

[Blueprint v2.5](BLUEPRINT.md) ghi các quyết định sản phẩm, phạm vi dự kiến và ma trận nghiệm thu.

Build từ mã nguồn cần JDK 21 và Maven. [CI](.github/workflows/ci.yml) chạy test tự động trên Windows và Ubuntu khi push lên `vinhkhang` hoặc `main` và khi mở PR vào `main`.

Repository chính thức là [chivan2925/USBShield](https://github.com/chivan2925/USBShield). Quy trình làm việc giữa Owner, Claude Code và Codex nằm ở [AGENTS.md](AGENTS.md).
