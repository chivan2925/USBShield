# Nghiệm thu USBShield trên VMware

Chạy Central trực tiếp trên máy Windows 11 và Agent trong Ubuntu guest VMware. Dùng [luồng cài tích hợp và triển khai qua SSH](IT_SETUP_GUIDE.md#cài-nhanh-từ-gói-r1). Dùng một USB thử có dữ liệu có thể mất. Gắn USB passthrough vào Ubuntu guest và chọn đúng endpoint trong Desktop. Ca chính dùng Windows và một Ubuntu guest. Chuẩn bị guest thứ hai với credential riêng khi chạy ma trận cô lập workspace và máy trạm.

## Mạng lab trên Windows 11

Nối Ubuntu guest vào mạng VMware **Host-only** dùng chung với host Windows. Dùng IP tĩnh hoặc DHCP reservation cho địa chỉ Central trên adapter host-only. Trong lab, cấu hình IP listener Nginx, CIDR Agent và firewall theo đúng subnet này. DNS nội bộ hoặc cấu hình hosts của guest cần phân giải tên TLS của Agent về IP host-only. Desktop vẫn kết nối qua `127.0.0.1` với CA đã provision. [Mạng VMware Workstation](https://knowledge.broadcom.com/external/article?articleNumber=309842)

Nếu dùng thêm adapter NAT cho tải gói, ngắt adapter đó khi nghiệm thu offline. Ngắt đường Internet vật lý của host trong lúc kiểm thử và giữ adapter host-only. Xác minh Windows và Ubuntu đều mất Internet, đồng thời Agent vẫn tới được listener Central trước khi chạy ca chính. Các ca mất LAN và guest thứ hai thuộc ma trận mở rộng.

## Cài sạch Central trên Windows 11

1. Dùng Windows 11 x64 sạch, xác minh checksum của `USBShield-R1-*.zip`, giải nén và mở `Install-USBShield.cmd`. Điền IP của adapter lab và CIDR Ubuntu. Nếu bộ cài Visual C++ yêu cầu reboot, khởi động lại rồi chạy lại bộ cài. Chờ thông báo `USBShield Central is ready`.
2. Mở **USBShield** từ Start Menu. Trên màn hình đăng nhập, chọn **Tạo tài khoản**, xác nhận quyền quản trị Windows, nhập tên và hai ô mật khẩu. Kiểm tra mật khẩu nhập lại sai bị từ chối. Tạo tài khoản lab với hai ô khớp, rồi quay lại đăng nhập. Dashboard phải mở được và workspace mới bắt đầu với danh sách máy trạm trống.
3. Xác minh `USBShieldPostgreSQL`, `USBShieldServer` và `USBShieldProxy` đang chạy bằng `Get-Service -Name USBShieldPostgreSQL,USBShieldServer,USBShieldProxy`. Phân biệt ca kiểm bộ cài này với [regression và smoke loopback](DEVELOPER_GUIDE.md#build-và-test-từ-repo-root).

## Luồng USB trên Ubuntu guest

Trên Central, dùng [lệnh triển khai Agent qua SSH](IT_SETUP_GUIDE.md#2-chuẩn-bị-ubuntu-và-triển-khai-agent-từ-windows) và chờ `ONLINE_ENDPOINT`. Kiểm **Trực tuyến** ở **Máy trạm**. Dùng USB thử riêng có dữ liệu có thể mất.

1. Cắm USB chưa được cấp phép vào guest. Kiểm **Đã cắm · Bị chặn** và thông báo Ubuntu nếu Agent nhận diện được phiên.
2. Trên Central bấm **Cho phép**, nhập lý do, chờ **Áp dụng Allow** và đối chiếu **Policy/ACK**. Giữ USB đang cắm. Kiểm **Được phép** trên trang **USB**, xác nhận Ubuntu có thiết bị khối cùng kết nối USB, rồi thử đọc tệp mẫu nếu filesystem hỗ trợ.
3. Giữ USB đang cắm, bấm **Thu hồi** và nhập lý do. Kiểm **Áp dụng Revoke** sau ACK. Kiểm USB mất quyền truy cập và đối chiếu **Trạng thái thực thi Revoke** trong **Nhật ký quản trị**. Lặp riêng khi USB đã rút để kiểm sự kiện ACK và trạng thái **USB không còn hiện diện** nếu Agent xác minh được.
4. Có thể lặp lại với phiên Linux thứ hai. Cột **Người dùng** trong sự kiện phản ánh phiên Agent quan sát; cột **Tài khoản** trong audit phản ánh tài khoản USBShield đã thao tác. Dòng **Đã rút** hiện `—` ở **Quyết định / Kết quả**.


Xác định VID:PID từ USB rồi chạy lệnh sau từ repository root. Dùng Python 3 và quyền sudo để đọc USBGuard. Script hướng dẫn rút/cắm, Allow và Revoke, tự chờ trạng thái ở từng bước.

```bash
python3 -B packaging/tests/verify-vmware-usb.py --usb-id 0951:1665 --allow direct
```

Thay VID:PID trong ví dụ bằng ID thiết bị thử từ `lsusb`. Thêm `--hash` để chọn đúng HASH khi có thiết bị cùng VID:PID. Dùng `--allow-only` để dừng sau khi quan sát Allow. Mặc định là `--revoke direct`. Dùng chế độ `replug` cho từng thao tác tương ứng khi kiểm bản cũ. Script kiểm HASH/cổng USBGuard, managed Allow, kernel authorization và thiết bị khối. Ở bước giữ nguyên kết nối, script cũng đối chiếu runtime ID và địa chỉ bus/device của Linux. Script chỉ đọc. Nó thoát mã 1 nếu không có quan sát đạt trong thời gian chờ.

## Adapter Revoke dành cho lab Ubuntu

Dùng Ubuntu 24.04 amd64 với `usbguard` và `libusbguard1` bản `1.1.2+ds-6build2`, `libqb100` bản `2.0.8-1ubuntu2` và `DeviceManagerBackend=uevent` trong `/etc/usbguard/usbguard-daemon.conf`. Gate so hash daemon cùng thư viện được nạp và kiểm service đã khởi động với cấu hình này. Các binary hoặc backend khác cần đối chiếu nguồn và thử riêng trước khi mở hỗ trợ. Dùng USB scratch cho ca chặn trực tiếp vì block có thể làm gián đoạn I/O.

Adapter lab chỉ báo `NOT_PRESENT` khi inventory kernel không còn USB ở cổng thiết bị ngoài root hub. Nếu USBGuard chưa thấy HASH đích nhưng vẫn có USB ở các cổng này, helper báo `FAILED/INCOMPLETE_VERIFICATION` vì có thể daemon chưa thấy lần cắm thay vào cùng cổng.

1. Build trên Ubuntu với `g++`, `make`, `libusbguard-dev` và `libqb-dev` đúng bản Noble ở trên. Chạy `make -C packaging/revoke-helper all test`. Nếu đóng gói từ Windows, builder nhận binary Ubuntu qua `-RevokeHelperPath`.
2. Triển khai [gói Agent R1](IT_SETUP_GUIDE.md#cài-nhanh-từ-gói-r1). Package cài helper, [socket](../packaging/revoke-helper/usbshield-revoke.socket), service và ACL riêng. Chạy `sudo /usr/libexec/usbshield/usbshield-revoke-check` để kiểm phiên bản và backend đã được hỗ trợ.
3. Chạy ca `--revoke direct`. Đối chiếu `CONFIRMED` từ Central với quan sát kernel cho đúng USB. Thử khi đang I/O, nhiều phân vùng, hai thiết bị cùng HASH, thiết bị khác cùng VID:PID, rút/cắm nhanh và restart daemon. Xác minh UID thường không gọi được socket.

## Quan sát ca chính và ma trận mở rộng

| Tình huống | Quan sát cần đối chiếu |
| --- | --- |
| Allow/Revoke | Windows hiển thị đúng endpoint và USB, desired tăng khi đổi policy, applied bắt kịp. USB event xuất hiện ở đúng workspace và có attribution nếu xác định được. Khi cắm USB bị chặn hoặc bị reject, kiểm notifier nếu Agent xác định được phiên X11/Wayland phù hợp. Mở chi tiết lần Revoke trong **Nhật ký quản trị** để đối chiếu trạng thái thực thi của chính lần đó với quan sát kernel. Sau khi rút USB, dòng **Đã rút** hiển thị `—` ở **Quyết định / Kết quả**. |
| Cài đặt tài khoản | Dùng tài khoản lab. Đổi tên đăng nhập, mật khẩu hoặc cả hai. Xác minh thông tin cũ bị từ chối, phiên cũ hết hiệu lực và đăng nhập bằng thông tin mới vẫn thấy cùng máy trạm và dữ liệu workspace. |
| Ngắt Internet, giữ LAN | Giữ kết nối nội bộ Windows–Ubuntu. Xác minh WAN đã ngắt qua cấu hình lab. Chạy [ACL verifier](../packaging/tests/verify-phase3-https-acl.sh) từ Central và từ Ubuntu Agent với CA phù hợp. Mở Desktop, lưu policy, xem heartbeat/pull/ACK và thực hiện lại luồng USB. |
| Ngắt LAN và nối lại | Ghi desired/applied trước khi ngắt riêng đường Agent–Central. Trên Central tạo một thay đổi whitelist thật cho endpoint đó. Trên Agent, cắm hoặc rút USB mẫu và ghi lại thời điểm để đối chiếu event. Kiểm desired mới còn pending và USBGuard dùng policy cũ. Nối lại, đối chiếu revision và event ở Central, kiểm event chỉ xuất hiện một lần. Lặp qua reboot trong phiên nghiệm thu recovery. |
| Cô lập workspace và máy trạm | Dùng hai workspace và hai endpoint. Xác minh Allow A không cấp quyền cho B, dữ liệu và chức năng của A không xuất hiện dưới B. |
| USB đang bận | Dùng USB thử riêng để kiểm Revoke khi đang I/O, nhiều phân vùng hoặc sau khi phục hồi kết nối. Đối chiếu trạng thái chặn của cùng lần gắn với [ma trận nghiệm thu](../BLUEPRINT.md#13-acceptance-test-matrix-target). |
| Lifecycle và quyền | Kiểm cài sạch và restart cùng các bước privilege/TLS thuộc ma trận. Ghi riêng ca nâng cấp/gỡ theo khả năng của từng gói và các ca còn thiếu. |

Giữ kết quả theo từng ca trong chat hoặc log ngoài repository. Lưu phiên bản gói, pha mạng và kết quả quan sát. PASS của script áp dụng cho các checkpoint USBGuard/kernel mà script đã chạy.
