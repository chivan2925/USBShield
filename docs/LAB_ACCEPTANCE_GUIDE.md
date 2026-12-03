# Nghiệm thu tổng USBShield trên VMware

Hướng dẫn này dành cho thành viên chạy nghiệm thu thật **một lần, sau khi hoàn thành mọi slice**. Central chạy trực tiếp trên Windows 11, Agent chạy trong Ubuntu guest của VMware. Các ca theo mã E01–E22 của [ma trận nghiệm thu](../BLUEPRINT.md#13-acceptance-test-matrix-target). CI đã chạy test tự động. Hướng dẫn này chỉ gồm phần cần máy và USB thật.

## Chuẩn bị

| Hạng mục | Yêu cầu |
| --- | --- |
| Bản cần nghiệm thu | SHA commit trên `vinhkhang`, `USBShield-R1-*.zip` và `.zip.sha256` build từ đúng SHA đó. Cho E17, thêm một gói Agent build từ SHA mới hơn nếu có |
| Windows | Windows 11 x64 sạch, quyền Administrator, OpenSSH Client, Git Bash để chạy script `.sh` |
| Ubuntu | VMware Workstation, Ubuntu 24.04 amd64 guest có tài khoản `sudo`, `openssh-server`, `curl`, `python3`. Guest thứ hai cho ca cô lập |
| Mã nguồn | Bản checkout đúng SHA trên Windows và trong mỗi guest (để có `packaging/tests/`). Script kiểm thử không có trong ZIP |
| Thiết bị | USB thử **NTFS** chỉ chứa dữ liệu có thể mất, ghi VID:PID bằng `lsusb`. Thêm bàn phím hoặc chuột USB. Một USB có nhiều phân vùng cho E19 nếu có |
| Tài khoản Central | Hai tài khoản USBShield (hai workspace) cho E03 |

Thứ tự: cài Central và triển khai Agent khi còn Internet (Ubuntu cần APT để cài phụ thuộc). Chép mã nguồn vào các máy. Sau đó mới ngắt Internet và chạy các ca.

## Ghi kết quả

Với mỗi ca, ghi: mã ca, SHA, SHA-256 của ZIP, tên và SHA-256 gói `.deb` trong `agent/usbshield-agent.release.json`, VID:PID và filesystem của USB, trạng thái mạng (có Internet, chỉ LAN, mất LAN), các bước đã làm, quan sát thực tế và kết luận. Kết luận dùng một trong các giá trị `PASS`, `FAIL`, `SKIP`, `NOT EXECUTED`, `UNSUPPORTED`. Lưu kết quả ngoài repository và gửi cho Owner.

## Mạng lab trên Windows 11

Nối Ubuntu guest vào mạng VMware **Host-only** dùng chung với host Windows. Dùng IP tĩnh hoặc DHCP reservation cho adapter host-only của Windows. Bộ cài Central tự cấu hình listener Nginx, CIDR Agent và firewall từ IP và CIDR nhập lúc cài. [Mạng VMware Workstation](https://knowledge.broadcom.com/external/article?articleNumber=309842)

Nếu dùng thêm adapter NAT để tải gói, ngắt adapter đó khi chạy ca offline. Ngắt Internet vật lý của host và giữ adapter host-only. Xác minh cả Windows và Ubuntu mất Internet nhưng Agent vẫn tới được Central.

## Cài Central và Agent

1. Xác minh SHA-256 của ZIP, giải nén vào thư mục mới. Mở **Terminal (Admin)**, chuyển vào thư mục đã giải nén và chạy `.\Install-USBShield.cmd`. Chạy từ terminal Admin để đọc được thông báo cuối. Nhập IPv4 của adapter host-only và CIDR của Ubuntu. Nếu bộ cài Visual C++ yêu cầu reboot, khởi động lại rồi chạy lại bộ cài.
2. Kết quả mong đợi: dòng `USBShield Central is ready`, và `Get-Service -Name USBShieldPostgreSQL,USBShieldServer,USBShieldProxy` báo cả ba `Running`.
3. Mở **USBShield** từ Start Menu, chọn **Tạo tài khoản**, xác nhận quyền Windows. Thử nhập lại mật khẩu sai và xác nhận bị từ chối. Tạo tài khoản, đăng nhập và xác nhận danh sách máy trạm trống.
4. Triển khai Agent theo [hướng dẫn IT](IT_SETUP_GUIDE.md#2-chuẩn-bị-ubuntu-và-triển-khai-agent-từ-windows) và đăng ký một lần. Kết quả mong đợi: `ONLINE_ENDPOINT=...` và máy hiện **Trực tuyến**.
5. Chạy E22 ngay: khởi động lại Ubuntu và ghi kết quả. Nếu E22 không đạt, áp dụng [drop-in khắc phục](IT_SETUP_GUIDE.md#khi-cài-hoặc-đăng-ký-chưa-xong), khởi động lại, ghi drop-in có khắc phục được không. Giữ drop-in cho các ca sau có khởi động lại (E06, E17, E19) để lỗi đã biết không làm hỏng các ca đó.

## Các ca nghiệm thu

| Mã | Cách làm | Kết quả mong đợi |
| --- | --- | --- |
| E01 | Cắm USB NTFS chưa được cấp phép. Cắm bàn phím hoặc chuột USB | **Đã cắm · Bị chặn** trên Central, thông báo Ubuntu nếu có phiên desktop. Bàn phím và chuột dùng được |
| E02 | Chạy script ở mục dưới với `--allow direct`. Sau đó làm tay: rút USB, Allow, cắm lại. Rút USB, Revoke, cắm lại | Script: Allow có hiệu lực trên cùng lần cắm, Revoke chặn USB đang cắm không cần rút, **Trạng thái thực thi Revoke** là **Đã xác minh chặn**. Làm tay: USB dùng được khi cắm lại sau Allow. Sau Revoke có **Áp dụng Revoke · Thành công** và USB bị chặn khi cắm lại |
| E03 | Đăng ký guest thứ hai vào workspace của tài khoản thứ hai. Cắm cùng USB vào cả hai máy | Mỗi tài khoản chỉ thấy máy, USB, sự kiện và nhật ký của mình. Allow ở workspace A không mở USB trên máy B |
| E04 | Ngắt Internet, giữ LAN. Mở Desktop, Allow/Revoke, xem heartbeat và ACK | Mọi thao tác chạy như khi có Internet |
| E05, E07 | Ngắt riêng đường Agent–Central (tắt adapter host-only của guest). Thu hồi USB đang cắm trên Central | Central hiện desired mới, ACK chưa đổi. USB vẫn theo policy cũ. Nối lại thì Agent áp dụng, chặn USB và ACK đúng revision |
| E06 | Khi mất LAN, khởi động lại Ubuntu. Đăng nhập user thường, thử `usbguard allow-device` | Policy cũ vẫn áp dụng sau reboot. User thường không đổi được policy. Sự kiện trong lúc mất LAN được gửi khi nối lại |
| E08–E10 | Bấm Allow rồi Revoke nhanh trên hai USB hoặc hai máy. Khởi động lại Agent (`sudo systemctl restart usbshield-agent`) ngay sau khi bấm | Không mất thay đổi, revision tăng đúng, ACK không báo sai. Phần trùng lặp, snapshot sai và crash do CI kiểm |
| E11, E12 | Chạy ACL verifier ở mục dưới. Từ Ubuntu, chạy `curl --cacert /etc/usbshield-agent/usbshield-ca.pem https://<IP-Central>/` | Admin route bị từ chối từ LAN. Kết nối dùng IP thay cho tên `usbshield.lab` thất bại do SAN, không có fallback HTTP |
| E13 | Allow, đợi ACK, rút rồi cắm lại USB hai lần | **Sự kiện USB** chỉ có một dòng **Áp dụng Allow** cho lần cấp quyền đó |
| E14 | Đăng xuất, đăng nhập user Linux khác rồi cắm USB | Cột **Người dùng** đổi theo phiên mới. Cột **Tài khoản** trong nhật ký giữ tài khoản USBShield đã thao tác |
| E15 | Khi USB đang cắm, chạy `sudo systemctl restart usbguard`, rồi rút và cắm lại | Sự kiện vẫn được ghi. Khi thiếu bằng chứng, quyết định hiện **Chưa xác định** |
| E16 | Trong lúc mất LAN, cắm và rút USB vài lần rồi nối lại | Mỗi sự kiện xuất hiện đúng một lần, đúng workspace |
| E17 | Khởi động lại Windows. Rút USB đã Allow, chạy lại `Deploy-USBShieldAgent.ps1` từ Windows với `-ReleaseManifest <đường dẫn usbshield-agent.release.json của gói mới>`. Làm bước gỡ sau cùng, khi mọi ca khác đã xong: trên Ubuntu chạy `sudo apt remove usbshield-agent` | Dịch vụ Windows tự chạy lại. Nâng cấp giữ đăng ký và policy. Gỡ xóa các rule USBShield quản lý. Không có gói mới hơn thì ghi phần nâng cấp `NOT EXECUTED`. Cài đè Windows bị từ chối theo thiết kế: ghi `UNSUPPORTED` |
| E18 | Đăng xuất mọi phiên desktop rồi cắm USB. Dừng notifier của phiên rồi cắm lại | Sự kiện vẫn ghi với người dùng **Chưa xác định**. Bảo vệ không đổi khi không có thông báo |
| E19 | Thu hồi khi đang chép tệp lớn vào USB, với USB nhiều phân vùng, và khi rút USB giữa chừng. Khoảng boot: giữ một USB còn Allow và một USB vừa Revoke đã ACK. Tắt nguồn VM (**Power Off**), bật lại và cắm cả hai USB ngay khi màn hình đăng nhập hiện, trước khi Agent chạy xong | Chặn trực tiếp không cần rút. Có thể mất dữ liệu đang ghi. Thất bại không bao giờ báo thành công. Khi boot, cả hai USB bị chặn ngay từ đầu. Sau khi Agent khôi phục, USB còn Allow dùng được (có thể cần rút và cắm lại), USB đã Revoke vẫn bị chặn |
| E20 | Bằng user thường: `ls -l /run/usbshield-revoke.sock`, thử `python3 -c "import socket; s=socket.socket(socket.AF_UNIX); s.connect('/run/usbshield-revoke.sock')"`, thử sửa tệp trong `/etc/usbshield-agent` | Kết nối socket bị từ chối quyền. Không sửa được cấu hình |
| E21 | Theo dõi tệp trên USB NTFS: chép tệp và thư mục hai chiều bằng GNOME Files và `cp`, đọc, đổi tên, xóa, thu hồi giữa lúc chép, mất LAN, tắt theo dõi | Theo [ADR 0005](adr/0005-usb-file-activity.md). **Mục tiêu, chưa triển khai**: ghi `NOT EXECUTED` cho đến khi slice theo dõi tệp bổ sung bước chi tiết |
| E22 | Sau khi cài, khởi động lại Ubuntu. Chạy `systemctl is-active usbguard usbshield-revoke.socket usbshield-agent` và `sudo journalctl -b -o cat \| grep -i "ordering cycle"` | Cả ba `active`, không có dòng ordering cycle. **Lỗi đã biết ở bản hiện tại**: ghi `FAIL` kèm việc drop-in [khắc phục](IT_SETUP_GUIDE.md#khi-cài-hoặc-đăng-ký-chưa-xong) có giúp được không |

## Script kiểm luồng USB

Chạy script trước, rồi làm các thao tác cắm, rút, Allow, Revoke khi script yêu cầu. Script dừng nếu USB đã có Allow từ trước. Từ thư mục mã nguồn trong guest, thay VID:PID bằng giá trị của USB thử:

```bash
python3 -B packaging/tests/verify-vmware-usb.py --usb-id 0951:1665 --allow direct
```

Thêm `--hash` khi có thiết bị cùng VID:PID. `--allow-only` dừng sau Allow. Mặc định là `--revoke direct`, `--timeout 90`. Script chỉ đọc. Nó in `[PASS]` cho từng checkpoint USBGuard và kernel, `[MANUAL]` cho phần cần đối chiếu trên Central, và thoát mã 1 khi không đạt.

## Kiểm ACL và TLS

Chạy lệnh `admin` từ Git Bash trên Windows (WSL không thấy loopback của Windows). Chạy lệnh `client` từ guest Ubuntu:

```bash
bash packaging/tests/verify-phase3-https-acl.sh admin https://127.0.0.1 /c/ProgramData/USBShield/pki/central-ca.pem
bash packaging/tests/verify-phase3-https-acl.sh client https://usbshield.lab /etc/usbshield-agent/usbshield-ca.pem
```

Kết quả mong đợi: lệnh `admin` thấy Admin route trên loopback. Lệnh `client` thấy Admin route bị chặn từ LAN và Agent route trả lời qua HTTPS hợp lệ.

## Helper Revoke trên Ubuntu

Gói Agent R1 đã chứa helper. Cấu hình hỗ trợ: Ubuntu 24.04 amd64 với `usbguard` và `libusbguard1` bản `1.1.2+ds-6build2`, `libqb100` bản `2.0.8-1ubuntu2` và `DeviceManagerBackend=uevent`. Chạy `sudo /usr/libexec/usbshield/usbshield-revoke-check; echo $?`. Đạt khi in `0`. Script không in gì khi đạt. Helper báo `NOT_PRESENT` khi kernel không còn USB ở cổng thiết bị ngoài root hub, và `FAILED/INCOMPLETE_VERIFICATION` khi USBGuard chưa thấy HASH đích nhưng vẫn còn USB ở các cổng đó.

Builder dựng lại helper trên Ubuntu bằng `make -C packaging/revoke-helper all test`. Người nghiệm thu không cần bước này.
