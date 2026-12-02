# Cài đặt và vận hành USBShield

## Cài nhanh từ gói R1

Cần **Windows 11 x64** để chạy Central Admin và **Ubuntu 24.04 amd64** để chạy Agent. Hai máy phải thấy nhau qua LAN. Nếu Ubuntu chạy trong VMware trên cùng máy Windows, có thể dùng adapter **Host-only** để giữ LAN khi ngắt Internet. [Thiết lập mạng lab](LAB_ACCEPTANCE_GUIDE.md#mạng-lab-trên-windows-11)

Dùng bộ cài tích hợp **`USBShield-R1-*.zip`** và tệp **`.zip.sha256`** đi kèm. Dùng `Get-FileHash -Algorithm SHA256` với đường dẫn đến ZIP rồi so với SHA-256 đi kèm trước khi giải nén. Nếu Windows đánh dấu ZIP đã tải về, mở **Properties** của ZIP đã xác minh, chọn **Unblock** nếu có, rồi giải nén vào thư mục mới. Trên Ubuntu, kho APT phải có các phụ thuộc của Agent trong [gói .deb](../packaging/agent-deb/DEBIAN/control). Cài lần đầu có thể cần Internet hoặc kho nội bộ. Sau khi cài và đăng ký, USBShield trao đổi qua LAN.

### 1. Cài Central trên Windows

1. Giải nén bộ cài, mở **`Install-USBShield.cmd`** và xác nhận quyền cài đặt. Bộ cài thiết lập PostgreSQL, backend và Nginx HTTPS cùng Java runtime và PowerShell dùng riêng cho USBShield.
2. Nhập **IPv4 của Windows mà Ubuntu truy cập được** và **CIDR của mạng Ubuntu**. Ví dụ với adapter Windows `192.168.23.1` và Ubuntu `192.168.23.133` trên cùng mạng `/24`, nhập `192.168.23.1` và `192.168.23.0/24`. Dùng IPv4 ổn định. Nếu bộ cài yêu cầu reboot để hoàn tất cài Visual C++, khởi động lại Windows và chạy lại bộ cài.
3. Khi thấy `USBShield Central is ready`, mở **USBShield** từ Start Menu. Chọn **Tạo tài khoản**, xác nhận quyền quản trị Windows, nhập tên và hai ô mật khẩu. Sau khi tạo, quay lại màn hình đăng nhập và đăng nhập bằng tài khoản vừa tạo.

### 2. Chuẩn bị Ubuntu và triển khai Agent từ Windows

Nếu Ubuntu chưa có SSH hoặc `curl`, mở Terminal trên Ubuntu và chạy bằng tài khoản có quyền `sudo`:

```bash
sudo apt update
sudo apt install openssh-server curl
sudo systemctl enable --now ssh
```

Dùng `hostname -I` trên Ubuntu để xem địa chỉ, rồi chọn IP mà Windows truy cập được. Nếu Ubuntu đã có USBGuard với quy tắc riêng, kiểm tra cấu hình hiện có trước khi triển khai. Tháo USB lưu trữ đang được phép trước khi nâng cấp Agent hoặc nếu setup cần đổi cấu hình USBGuard của máy cũ. [Kiểm tra USBGuard và bảo trì](DEVELOPER_GUIDE.md#bảo-trì-và-chẩn-đoán)

Mở **PowerShell trên Windows Central**. Bật **OpenSSH Client** nếu Windows chưa có `ssh.exe` và `scp.exe`. Chuyển vào thư mục USBShield đã cài trong **Program Files**, rồi chạy lệnh với tài khoản Ubuntu và IP thực:

```powershell
Set-Location "$env:ProgramFiles\USBShield"
.\tools\powershell\pwsh.exe -NoProfile -File .\agent\Deploy-USBShieldAgent.ps1 -SshTarget usbdev@192.168.23.133
```

Nếu phiên hiện tại đã dùng **PowerShell 7.4 trở lên** và cho phép chạy script, có thể gọi trực tiếp từ cùng thư mục:

```powershell
.\agent\Deploy-USBShieldAgent.ps1 -SshTarget usbdev@192.168.23.133
```

Khi kết nối lần đầu, xác minh khóa SSH của Ubuntu trước khi chấp nhận. Nhập mật khẩu SSH và sudo nếu Terminal yêu cầu. Script chép gói Agent và CA công khai, cài Agent và cấu hình `https://usbshield.lab`. Nếu tên chưa phân giải, script thêm bản ghi vào `/etc/hosts` bằng IPv4 đã nhập lúc cài Central.

### 3. Đăng ký một lần và kiểm tra

1. Giữ cửa sổ PowerShell đang chạy. Khi script in tên máy Ubuntu và **Installation ID**, đối chiếu với đúng máy cần đăng ký.
2. Trong USBShield, vào **Máy trạm → Tạo slot đăng ký**, nhập tên máy và dán Installation ID. Mở **Xem chi tiết** của máy vừa tạo rồi bấm **Cấp vé đăng ký**.
3. Dán vé vào lời nhắc đang chờ trong PowerShell và nhấn Enter trong vòng **15 phút**. Khi script báo `ONLINE_ENDPOINT=...`, mở trang **Máy trạm** và xác nhận đúng máy đang **Trực tuyến**. Khi chạy lại trên máy đã đăng ký, script dùng credential hiện có.
4. Dùng USB thử chưa có quyền để xác nhận **Đã cắm · Bị chặn**. Giữ USB đang cắm để kiểm Allow và Revoke theo [hướng dẫn Admin](ADMIN_GUIDE.md#cho-phép-và-thu-hồi-quyền-usb).

Allow trực tiếp cần cả Central và Agent hỗ trợ. Nếu lab đang chạy bản cũ, cập nhật Central trước rồi triển khai Agent tương ứng. Tháo an toàn USB lưu trữ trước khi nâng cấp Agent nếu USBGuard cần khởi động lại.

## Khi cài hoặc đăng ký chưa xong

- **Windows:** Bộ cài tích hợp dành cho máy Central mới. Nếu phát hiện bản cài, dữ liệu hoặc dịch vụ đã có, giữ nguyên dữ liệu và kiểm tra nguyên nhân trước khi thử lại. Kiểm tra cổng 443, 15432 và 18080 nếu có thông báo xung đột. Nếu PostgreSQL khởi động không thành công, giữ thư mục `USBShield-recovery-*` mà bộ cài in ra và đọc log dịch vụ trong thư mục `database` của bản phục hồi ở ProgramData. [Quy trình bảo trì](DEVELOPER_GUIDE.md#bảo-trì-và-chẩn-đoán)
- **Ubuntu:** Nếu `usbshield.lab` đã phân giải sang IP khác, chỉnh DNS hoặc bản ghi hosts rồi chạy lại. Nếu chưa có `ONLINE_ENDPOINT`, trên Ubuntu chạy `sudo systemctl status usbshield-agent` và `sudo journalctl -u usbshield-agent --since "10 minutes ago" --no-pager`. Nếu máy đã có credential, kiểm tra HTTPS, CIDR và heartbeat. Nếu máy chưa đăng ký và vé hết hạn hoặc đã mất, chạy lại triển khai và cấp vé mới cho cùng slot đã xác minh.

- **USBGuard trên máy Ubuntu đã cài từ trước:** Gói hiện tại nhận diện và lưu bản sao ACL `:plugdev` mặc định của Ubuntu Noble khi có thể xử lý an toàn. Nếu gói từ chối ACL tùy chỉnh hoặc trạng thái không an toàn, IT sao lưu và rà soát quyền USBGuard trước khi chạy lại. [Cấu hình helper được hỗ trợ](LAB_ACCEPTANCE_GUIDE.md#adapter-revoke-dành-cho-lab-ubuntu)
- **Agent đã có đăng ký cũ:** Nếu script tìm thấy credential nhưng không nhận được heartbeat, cấp vé mới riêng lẻ sẽ không làm script chuyển sang đăng ký mới. Đối chiếu Central và workspace cũ, hoặc phục hồi credential cho đúng slot theo [hướng dẫn bảo trì](DEVELOPER_GUIDE.md#bảo-trì-và-chẩn-đoán).
