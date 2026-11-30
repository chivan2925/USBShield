# ADR 0004 — Central Desktop và cài đặt Windows

**Trạng thái.** R1 dùng một gói ZIP, một entry point cài sạch, runtime đi kèm và WinSW quản lý dịch vụ Windows. Nghiệm thu lifecycle thuộc E17. Phạm vi D06, D07 và vận hành LAN của D03. [Blueprint](../../BLUEPRINT.md)

## Bối cảnh

Trước P2, Spring Boot đóng gói frontend Node/Vite. Hiện tại JavaFX thay frontend web. Bộ cài R1 thiết lập Nginx và PostgreSQL trên Windows; Agent Ubuntu chạy theo service unit. [Server POM](../../admin-server/pom.xml) · [Build release](../../admin-server/build-release.ps1) · [Nginx mẫu](../../packaging/nginx/usbshield-https-acl.conf.example) · [Agent unit](../../packaging/systemd/usbshield-agent.service)

## Runtime hiện hành và phạm vi lifecycle

- Dùng module `admin-desktop` với JavaFX tương thích JDK 21, FXML/CSS và client HTTPS typed. Controller/view model giữ UI. Use case application điều phối request, timeout, cancel và pagination ngoài FX thread. Đóng gói runtime Windows cho app, giữ Spring Boot/JPA/PostgreSQL/Flyway và Agent Spring Boot non-web. Giữ notifier process và entry point hiện có trong `client-agent` cho đến khi có lý do tách module.
- Desktop chạy dưới user Windows trên Central host và giữ session/CSRF qua TLS. Desktop xác thực IP SAN `127.0.0.1`; Agent dùng DNS SAN `usbshield.lab` và CA công khai do script triển khai chuyển qua SSH. Admin API chỉ truy cập qua loopback. Listener LAN chỉ mở Agent API trên 443 cho CIDR đã cấp. Backend và PostgreSQL bind loopback. UI tách desired/applied/actual và offline/stale theo ADR 0002.
- Desktop quản lý đăng nhập, tổng quan, máy trạm, USB, Danh sách cho phép, sự kiện, hoạt động tệp và audit. Kiểm kê pilot đọc qua API quản trị. Demo Mode dùng cùng giao diện với adapter mô phỏng; luồng tạo tài khoản dùng quyền Windows chỉ có ở chế độ thật.
- Phân tách Windows service identity cho DB, backend và Nginx adapter theo dữ liệu cần đọc, tránh quyền local admin lúc chạy. Secret/PKI và DB data vào thư mục dữ liệu bảo vệ, binary vào thư mục ứng dụng. TLS private key chỉ proxy/service identity đã cấp, app chỉ cần CA. Dùng log rotation và health checks để launcher báo service/DB/TLS lỗi chính xác.

## Bộ cài và lifecycle

R1 dùng `Install-USBShield.cmd` gọi script PowerShell trong gói ZIP. `jpackage` tạo app image, WinSW đăng ký PostgreSQL, backend và Nginx với Service Control Manager. Installer kiểm checksum payload và chữ ký Microsoft của bộ Visual C++. Lifecycle nâng cấp, gỡ và ký gói cần kiểm riêng trước khi phân phối rộng. [Builder Windows](../../packaging/windows/Build-USBShieldInstaller.ps1) · [Oracle jpackage](https://docs.oracle.com/en/java/javase/21/jpackage/packaging-overview.html) · [Nginx Windows](https://nginx.org/en/docs/windows.html)

1. **Preflight và provision.** Kiểm Windows target, kiến trúc, quyền, cổng, IP/CIDR và dấu hiệu cài đặt đã có. Bootstrap DB role và TLS. Từ Desktop, Windows xác nhận quyền quản trị trước khi form tạo tài khoản mở. Profile bảo trì non-web tạo tài khoản và workspace theo ADR 0001.
2. **Start và verification.** Khởi động DB rồi bật backend/Flyway, xác minh readiness. Bộ cài kiểm cấu hình Nginx và HTTPS loopback trước khi tạo lối tắt Desktop. Kiểm HTTPS Agent từ LAN lúc triển khai. Kiểm vận hành khi ngắt Internet trong nghiệm thu. Từ máy LAN Client, xác minh Admin/auth route bị từ chối và cổng backend/DB không truy cập được. Kiểm CA hoặc SAN sai với Desktop và Agent đều fail closed, không fallback sang HTTP. Fail ở step nào báo trạng thái step đó và giữ dữ liệu để phục hồi. Không đưa credential vào logs, args hoặc status output.
3. **Mục tiêu upgrade và uninstall.** Bộ cài tích hợp hiện dành cho cài mới. Với lifecycle tương lai, đối chiếu version/protocol, backup DB/config đã test restore, drain hoặc bảo toàn outbox endpoint. Upgrade chạy migrations đã duyệt, có rollback trước khi nhận ghi mới. Sau DB migration có ghi dữ liệu cần forward repair hoặc restore đã duyệt. Uninstall gỡ service/app và giữ DB/config theo mặc định. Xóa dữ liệu cần quyết định riêng được hiển thị và ghi nhận. Thu hồi firewall/TLS material theo tài nguyên thuộc installer, giữ tài nguyên ngoài scope cài.

## Gate phát hành và phần còn mở

Launcher P2 nằm trong một gói Windows cùng API JAR, JavaFX app image và Java runtime. Desktop dùng IP SAN `127.0.0.1` để kết nối trực tiếp đến listener loopback, Nginx dùng DNS SAN riêng cho Agent LAN. Cách này bỏ DNS khỏi đường xác thực Desktop. Gói tích hợp provision PKI lab, PostgreSQL và cấu hình các Windows service. [Hướng dẫn IT](../IT_SETUP_GUIDE.md)

Kiểm parity API/Desktop qua LAN khi ngắt Internet. Kiểm cài sạch, restart, quyền service, TLS và khôi phục lỗi trên Windows. Chạy kiểm thử lifecycle của Agent .deb riêng trên Ubuntu. E04, E12 và E17 tiếp tục áp dụng cho mục tiêu phát hành. Trước khi phân phối rộng, hoàn thiện và kiểm nâng cấp/gỡ Windows, ký gói và quy tắc rollback.

Bộ cài candidate tạo PostgreSQL riêng, cấu hình Nginx và CA lab có DNS SAN `usbshield.lab` cùng IP SAN `127.0.0.1`. Dịch vụ dùng LocalService cùng ACL theo Service SID. Installer kiểm checksum payload và giữ lại dữ liệu bảo vệ nếu setup dừng giữa chừng. Cài sạch dùng [Install-USBShield.cmd](../../packaging/windows/Install-USBShield.cmd). Cần đóng gate lifecycle và ký gói trước khi phát hành rộng.
