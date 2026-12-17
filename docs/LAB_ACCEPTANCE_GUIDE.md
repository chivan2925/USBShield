# Nghiệm thu tổng USBShield trên VMware

Hướng dẫn này dành cho thành viên chạy nghiệm thu thật **một lần, sau khi hoàn thành mọi slice**. Central chạy trực tiếp trên Windows 11, Agent chạy trong Ubuntu guest của VMware. Các ca theo mã E01–E23 của [ma trận nghiệm thu](../BLUEPRINT.md#13-acceptance-test-matrix-target). CI đã chạy test tự động. Hướng dẫn này chỉ gồm phần cần máy và USB thật.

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

1. Xác minh SHA-256 của ZIP, giải nén vào thư mục mới. Nhấp đúp `Install-USBShield.cmd` từ File Explorer và hủy xác nhận UAC một lần. Kiểm tra launcher hiện `Đã hủy xác nhận quyền Windows` và chờ phím. Nhấp đúp lại, đồng ý UAC rồi nhập IPv4 của adapter host-only và CIDR của Ubuntu. Nếu bộ cài Visual C++ yêu cầu reboot, khởi động lại rồi chạy lại bộ cài.
2. Kiểm tra cửa sổ còn hiện dòng `USBShield Central is ready` cho đến khi nhấn Enter. Xác minh nhật ký `setup-<LogId>.log` tồn tại trong `%ProgramData%\USBShield-setup-logs` và `Get-Service -Name USBShieldPostgreSQL,USBShieldServer,USBShieldProxy` báo cả ba `Running`.
3. Mở **USBShield** từ Start Menu, chọn **Tạo tài khoản**, xác nhận quyền Windows. Thử nhập lại mật khẩu sai và xác nhận bị từ chối. Tạo tài khoản, đăng nhập và xác nhận danh sách máy trạm trống.
4. Triển khai Agent theo [hướng dẫn IT](IT_SETUP_GUIDE.md#2-chuẩn-bị-ubuntu-và-triển-khai-agent-từ-windows) và đăng ký một lần. Kết quả mong đợi: `ONLINE_ENDPOINT=...` và máy hiện **Trực tuyến**.

## Các ca nghiệm thu

| Mã | Cách làm | Kết quả mong đợi |
| --- | --- | --- |
| E01 | Cắm USB NTFS chưa được cấp phép. Cắm bàn phím hoặc chuột USB | **Đã cắm · Bị chặn** trên Central, thông báo Ubuntu nếu có phiên desktop. Bàn phím và chuột dùng được |
| E02 | Chạy script ở mục dưới với `--allow direct`. Sau đó làm tay: rút USB, Allow, cắm lại. Rút USB, Revoke, cắm lại | Script: Allow có hiệu lực trên cùng lần cắm, Revoke chặn USB đang cắm không cần rút, **Trạng thái thực thi Revoke** là **Đã xác minh chặn**. Làm tay: USB dùng được khi cắm lại sau Allow. Sau Revoke có **Áp dụng Revoke · Thành công** và USB bị chặn khi cắm lại |
| E03 | Đăng ký guest thứ hai vào workspace của tài khoản thứ hai. Cắm cùng USB vào cả hai máy | Mỗi tài khoản chỉ thấy máy, USB, sự kiện và nhật ký của mình. Allow ở workspace A không mở USB trên máy B |
| E04 | Ngắt Internet, giữ LAN. Mở Desktop, Allow/Revoke, xem heartbeat và ACK | Mọi thao tác chạy như khi có Internet |
| E05, E07 | Ngắt riêng đường Agent–Central (tắt adapter host-only của guest). Thu hồi USB A đang cắm trên Central và giữ nguyên lần cắm đó suốt ca. Khi mất LAN, tạo thêm sự kiện bằng cách cắm và rút USB B. Nối lại LAN và mở Tổng quan cùng Sự kiện USB trong lúc Agent gửi bù | Central hiện desired mới, ACK chưa đổi khi mất LAN và USB A vẫn theo policy cũ. Sau khi nối lại, kiểm trực tiếp rằng USB A bị chặn truy cập trên cùng lần cắm. Kiểm riêng ACK đúng revision trên Central. Các sự kiện tồn đọng xuất hiện đúng một lần và Desktop vẫn tải được các trang trong lúc gửi bù |
| E06 | Khi mất LAN, khởi động lại Ubuntu. Đăng nhập user thường, thử `usbguard allow-device` | Policy cũ vẫn áp dụng sau reboot. User thường không đổi được policy. Sự kiện trong lúc mất LAN được gửi khi nối lại |
| E08–E10 | Bấm Allow rồi Revoke nhanh trên hai USB hoặc hai máy. Khởi động lại Agent (`sudo systemctl restart usbshield-agent`) ngay sau khi bấm | Không mất thay đổi, revision tăng đúng, ACK không báo sai. Phần trùng lặp, snapshot sai và crash do CI kiểm |
| E11, E12 | Chạy ACL verifier ở mục dưới. Từ Ubuntu, chạy `curl --cacert /etc/usbshield-agent/usbshield-ca.pem https://<IP-Central>/` | Admin route bị từ chối từ LAN. Kết nối dùng IP thay cho tên `usbshield.lab` thất bại do SAN, không có fallback HTTP |
| E13 | Allow, đợi ACK, rút rồi cắm lại USB hai lần | **Sự kiện USB** chỉ có một dòng **Áp dụng Allow** cho lần cấp quyền đó |
| E14 | Đăng xuất, đăng nhập user Linux khác rồi cắm USB. Mở một dòng Allow/Revoke trong **Nhật ký quản trị**. Đổi tên máy và [đăng ký lại vào cùng slot](DEVELOPER_GUIDE.md#bảo-trì-và-chẩn-đoán), rồi tải lại nhật ký và mở dòng cũ. Gửi Allow với revision cũ theo [bước kiểm audit](#kiểm-audit-allow-bị-từ-chối-e14) | Cột **Người dùng** đổi theo phiên mới. Cột **Tài khoản** trong nhật ký giữ tài khoản USBShield đã thao tác. Cột **Máy trạm** và **USB** hiện tên, dòng cũ hiện tên máy mới và chi tiết có ID máy cùng HASH đầy đủ. Allow bị từ chối có đúng một dòng `FAILED` |
| E15 | Khi USB đang cắm, chạy `sudo systemctl restart usbguard`, rồi rút và cắm lại | Sự kiện vẫn được ghi. Khi thiếu bằng chứng, quyết định hiện **Chưa xác định** |
| E16 | Trong lúc mất LAN, cắm và rút USB vài lần rồi nối lại | Mỗi sự kiện xuất hiện đúng một lần, đúng workspace |
| E17 | Khởi động lại Windows. Rút USB đã Allow, chạy lại `Deploy-USBShieldAgent.ps1` từ Windows với `-ReleaseManifest <đường dẫn usbshield-agent.release.json của gói mới>`. Làm bước gỡ sau cùng, khi mọi ca khác đã xong. Trên Ubuntu chạy `sudo apt remove usbshield-agent`, sau đó chạy `sudo systemctl restart usbguard` và `systemctl is-active usbguard` | Dịch vụ Windows tự chạy lại. Nâng cấp giữ đăng ký và policy. Gỡ xóa các rule USBShield quản lý. USBGuard khởi động lại và báo `active` mà không cần reboot. Không có gói mới hơn thì ghi phần nâng cấp `NOT EXECUTED`. Cài đè Windows bị từ chối theo thiết kế: ghi `UNSUPPORTED` |
| E18 | Đăng xuất mọi phiên desktop rồi cắm USB. Dừng notifier của phiên rồi cắm lại | Sự kiện vẫn ghi với người dùng **Chưa xác định**. Bảo vệ không đổi khi không có thông báo |
| E19 | Thu hồi khi đang chép tệp lớn vào USB, với USB nhiều phân vùng, và khi rút USB giữa chừng. Khoảng boot: giữ một USB còn Allow và một USB vừa Revoke đã ACK. Tắt nguồn VM (**Power Off**), bật lại và cắm cả hai USB ngay khi màn hình đăng nhập hiện, trước khi Agent chạy xong | Chặn trực tiếp không cần rút. Có thể mất dữ liệu đang ghi. Thất bại không bao giờ báo thành công. Khi boot, cả hai USB bị chặn ngay từ đầu. Sau khi Agent khôi phục, USB còn Allow dùng được (có thể cần rút và cắm lại), USB đã Revoke vẫn bị chặn |
| E20 | Bằng user thường: `ls -l /run/usbshield-revoke.sock`, thử `python3 -c "import socket; s=socket.socket(socket.AF_UNIX); s.connect('/run/usbshield-revoke.sock')"`, thử sửa tệp trong `/etc/usbshield-agent` | Kết nối socket bị từ chối quyền. Không sửa được cấu hình |
| E21 | Chạy [nghiệm thu hoạt động tệp trên USB NTFS](#kiểm-hoạt-động-tệp-trên-usb-e21) trên Ubuntu và Desktop | Phần A đạt hết: chép hai chiều có tiến độ, chép thư mục, đọc, đổi tên, xóa trên USB, tắt/bật theo dõi và tháo USB an toàn. Phần B ghi kết quả riêng cho từng ca, gồm thu hồi giữa lần chép ở cả hai chiều |
| E22 | Chạy các bước [kiểm tra boot và phục hồi trên Ubuntu](#kiểm-tra-boot-và-phục-hồi-trên-ubuntu-e22) | Cả bốn unit tự lên, link enable của socket nằm dưới `usbguard.service.wants` và không có ordering cycle. Heartbeat, Allow/Revoke và phục hồi rule sau khi USBGuard bị kill hoạt động như mô tả |
| E23 | Chạy các bước [đo độ trễ Admin khi Agent gửi bù](#đo-độ-trễ-admin-khi-agent-gửi-bù-e23) trên Windows Central đã cài với hai Ubuntu guest | Ghi p95 và lỗi theo từng route trong lúc gửi bù. Ghi riêng kết quả job `load` của CI |

### Kiểm hoạt động tệp trên USB (E21)

Phần A là luồng chính để trình bày, Phần B kiểm thêm khi tập dượt. E21 đạt khi Phần A đạt. Mục nào của Phần B FAIL thì báo Owner kèm ghi chú. **Máy** trong các chiều chép là máy Ubuntu đã cài Agent. Windows chỉ chạy Central Desktop và dùng để chuẩn bị tệp trên USB. Chép tệp trong Phần A và Phần B bằng **Files** (GNOME Files) trên Ubuntu, dùng **Copy**/**Paste** ở menu chuột phải hoặc kéo thả. Dùng terminal cho phần chuẩn bị, kiểm trạng thái ở bước B4 và đối chiếu khi chẩn đoán.

#### Chuẩn bị (trước buổi trình bày)

1. **USB.** Trên Windows, format USB bằng NTFS. Chép sẵn vào USB:
   - `tai-lieu.txt`: tệp văn bản ngắn;
   - `video-1.mp4` và `video-2.mp4`: hai tệp lớn, mỗi tệp 500 MB đến 1 GB.

   Tháo USB an toàn trên Windows.
2. **Ubuntu.** Trong home, tạo:
   - `~/Demo/bao-cao.pdf`: tệp bất kỳ vài MB;
   - `~/Demo/tep-lon.iso`: tệp 1 GB trở lên (ISO bất kỳ hoặc `head -c 1G /dev/urandom > ~/Demo/tep-lon.iso`);
   - thư mục `~/ho-so` chứa ba tệp `1.txt`, `2.txt`, `3.txt`.

   Giữ đuôi tệp như trên để Files không phải đọc nội dung để đoán loại tệp. Không đặt tệp thử trong thư mục có tên bắt đầu bằng dấu chấm. Helper bỏ qua các thư mục ẩn.
3. **Kiểm máy.** Cắm USB vào VM Ubuntu, Allow USB trên Desktop, rồi mở USB trong Files để Ubuntu tự mount. Chạy:

   ```bash
   systemctl is-active usbshield-agent usbshield-file-monitor
   findmnt -no FSTYPE --target /media/$USER/<tên-USB>
   ```

   Hai unit báo `active` và FSTYPE là `ntfs3`. Nếu FSTYPE là `fuseblk`, theo dõi tệp không chạy với USB này. Thử cấu hình udisks2 sau (chưa kiểm chứng trong lab), rồi tháo và cắm lại USB:

   ```bash
   printf '[defaults]\nntfs_drivers=ntfs3\n' | sudo tee /etc/udisks2/mount_options.conf
   sudo systemctl restart udisks2
   ```

   Nếu vẫn không phải `ntfs3`, ghi **UNSUPPORTED** cho E21 kèm FSTYPE.
4. **Desktop.** Đăng nhập, mở **Hoạt động tệp**, dùng trang đầu, không lọc. Đặt cửa sổ VM và cửa sổ Desktop cạnh nhau, không thu nhỏ Desktop.
5. **Tập dượt.** Chạy hết Phần A rồi Phần B ít nhất một lần trước buổi trình bày.
   - Nếu ở bước A3 không kịp thấy **Đang chép**, thay `tep-lon.iso` bằng tệp 3–4 GB.
   - Phần B rút USB và thu hồi quyền giữa lúc chép, nên volume NTFS có thể bị đánh dấu lỗi. Sau khi tập, cắm USB vào Windows, chạy `chkdsk <ổ>: /f`, rồi tháo an toàn.
   - Giữ một bản `tai-lieu.txt` trên Windows. Trước khi trình bày, trên USB xóa mọi thứ trừ `video-1.mp4` và `video-2.mp4`, rồi chép lại `tai-lieu.txt` từ bản đó vì bước A6 đã đổi tên và xóa tệp. Trong `~/Demo`, xóa `video-1.mp4` và `video-2.mp4`. Tháo USB an toàn, cắm lại vào VM và chạy lại lệnh `findmnt` ở bước 3. Lần cắm lại này giúp lần chép USB → Máy đọc từ USB thật, đủ lâu để thấy tiến độ.

#### Phần A — trình bày

Làm theo thứ tự. Sau mỗi bước, chờ Files báo chép xong, chờ thêm khoảng 10 giây rồi mới làm bước kế tiếp. Nếu làm quá nhanh, hai lần chép liên tiếp có thể bị gộp thành một dòng thư mục. Mở chi tiết dòng để chỉ đường dẫn, tài khoản Linux và chương trình. Khi mở thư mục USB, chương trình tạo ảnh xem trước có thể sinh dòng **Đọc trên USB** với tên chương trình khác `nautilus`. Đây là hành vi bình thường.

1. **Máy → USB, một tệp (Copy/Paste).** Trong `~/Demo`, chuột phải `bao-cao.pdf` → **Copy**. Mở USB, chuột phải vùng trống → **Paste**. Desktop hiện **Chép Máy → USB · Đã xong**. Trong chi tiết, **Đường dẫn trên máy** trỏ tới `~/Demo/bao-cao.pdf`.
2. **Máy → USB, thư mục (kéo thả).** Kéo thư mục `~/ho-so` thả vào cửa sổ USB. Desktop hiện một dòng **Tạo thư mục** và ba dòng chép từng tệp. Khoảng 5 giây sau khi chép xong, ba dòng tệp được gộp thành **Chép thư mục (3 tệp)**. Mở chi tiết, có đủ ba tệp con.
3. **Máy → USB, có tiến độ (Copy/Paste).** Copy `tep-lon.iso` rồi Paste vào USB. Quan sát Desktop khi vẫn thao tác trong VM. Dòng **Đang chép** hiện phần trăm tăng dần và dung lượng đã chép/tổng, rồi cùng dòng đổi sang **Đã xong**.
4. **USB → Máy, có tiến độ (kéo thả).** Kéo `video-1.mp4` từ USB thả vào `~/Demo`. Quan sát Desktop khi VM vẫn đang được chọn. Dòng **Đang chép** ở chiều **Chép USB → Máy** tăng dần, rồi đổi sang **Chép USB → Máy · Đã xong**. Trong chi tiết, **Đường dẫn trên máy** trỏ tới `~/Demo/video-1.mp4`.
5. **USB → Máy (Copy/Paste).** Trên USB, chuột phải `video-2.mp4` → **Copy**. Trong `~/Demo`, chuột phải → **Paste**. Desktop hiện **Chép USB → Máy · Đã xong**.
6. **Thao tác trên USB.**
   - Làm mới thư mục USB trong Files và chờ khoảng 10 giây. Bảng không có dòng **Đọc trên USB** mới của chương trình `nautilus`.
   - Mở `tai-lieu.txt` trên USB bằng Text Editor rồi đóng. Sau vài giây, Desktop hiện **Đọc trên USB**. Chi tiết hiện một dòng **Chương trình** dùng tên đầy đủ như trong bảng.
   - Chuột phải `tai-lieu.txt` → **Rename**, đổi thành `tai-lieu-moi.txt`. Desktop hiện **Đổi tên**. Chi tiết hiện **Đường dẫn cũ trên USB: /tai-lieu.txt** rồi **Đường dẫn mới trên USB: /tai-lieu-moi.txt**.
   - Chọn `tai-lieu-moi.txt`, nhấn **Shift+Delete** và xác nhận **Delete**. Desktop hiện **Xóa**. Không dùng **Move to Trash**, vì Files sẽ chuyển tệp vào thư mục `.Trash-1000` trên USB và Desktop hiện thêm các dòng di chuyển.
7. **Tắt và bật theo dõi.**
   - Mở chi tiết máy trạm, chọn **Tắt theo dõi tệp**, nhập lý do. Desktop báo **Đã lưu thay đổi theo dõi tệp**. Bấm **Tải lại** đến khi chi tiết máy hết dòng **Agent chưa nhận thay đổi**.
   - Copy/Paste `~/ho-so/1.txt` vào thư mục gốc của USB. Bảng **Hoạt động tệp** không có dòng mới.
   - Chọn **Bật theo dõi tệp**, chờ hết **Agent chưa nhận thay đổi**, rồi Copy/Paste `~/ho-so/2.txt` vào thư mục gốc của USB. Bảng có dòng **Chép Máy → USB · Đã xong** mới.
8. **Tháo USB an toàn.** Trong Files, bấm nút tháo cạnh tên USB ở thanh bên. Files báo có thể rút USB.

#### Phần B — kiểm thêm khi tập dượt

Không cần trình bày. Làm sau Phần A và ghi kết quả từng mục riêng (PASS, FAIL hoặc UNSUPPORTED). Trước B1, xóa `tep-lon.iso` trên USB để Files không hỏi ghi đè.

1. **Rút USB khi đang chép.** Copy/Paste `tep-lon.iso` vào USB, rút USB khi Files đang chép. Desktop hiện **Bị gián đoạn · Đã rút USB**.
2. **Thu hồi quyền khi đang chép Máy → USB.** Cắm USB vào Windows, chạy `chkdsk <ổ>: /f`, tháo an toàn rồi cắm lại vào VM. Xóa `tep-lon.iso` dở dang trên USB nếu còn. Copy/Paste `tep-lon.iso` vào USB. Khi đang chép, mở trang **USB** và bấm **Thu hồi** trên dòng USB. Desktop hiện **Bị gián đoạn · Thu hồi quyền**. Allow lại sau khi xong.
3. **Gửi bù khi mất LAN.** Ngắt mạng host-only của VM, Copy/Paste một tệp vào USB, rồi nối lại. Dòng đó xuất hiện đúng một lần.
4. **Chép về `/var/tmp`.** Chạy `stat -c %d /home /var/tmp`. Nếu hai số khác nhau, ghi **UNSUPPORTED**. Nếu giống nhau, trong Files mở **Other Locations** → **Computer** → `/var/tmp`, rồi kéo `video-1.mp4` từ USB thả vào. Desktop hiện **Chép USB → Máy · Đã xong** với đường dẫn trong `/var/tmp`.
5. **Thu hồi quyền khi đang chép USB → Máy.**
   1. Sau B2, cắm USB vào Windows, chạy `chkdsk <ổ>: /f`, xóa `tep-lon.iso` dở dang trên USB nếu còn, tháo an toàn rồi cắm lại vào VM. Allow lại USB nếu cần.
   2. Copy/Paste `~/Demo/tep-lon.iso` vào USB và chờ **Đã xong**. Tháo an toàn rồi cắm lại vào VM để lần đọc lấy dữ liệu từ USB thật.
   3. Tạo thư mục `~/Nhan` và bảo đảm thư mục này chưa có `tep-lon.iso` để Files giữ nguyên tên tệp. Kéo `tep-lon.iso` từ USB thả vào `~/Nhan`. Tránh thả vào `~/Demo` vì đó là nơi giữ tệp nguồn. Khi Desktop hiện **Đang chép** ở chiều **Chép USB → Máy**, mở trang **USB** và bấm **Thu hồi** trên dòng USB.
   4. Desktop phải hiện **Chép USB → Máy · Bị gián đoạn · Thu hồi quyền** trên cùng dòng. Nếu hiện **Không đầy đủ** hoặc dòng biến mất, ghi **FAIL** kèm kết quả quan sát được. [Giới hạn ghi nhận trong ADR 0005](adr/0005-usb-file-activity.md)
   5. Sau ca, Allow lại, xóa thư mục `~/Nhan` và tháo USB an toàn. Cắm USB vào Windows rồi chạy `chkdsk <ổ>: /f`.

Sau Phần B, dọn tệp thử và chép lại `tai-lieu.txt` theo phần chuẩn bị trước buổi trình bày.

Tệp rất nhỏ có thể chép xong trước khi helper theo dõi được đích. Khi đó lần chép từ USB về máy bằng `nautilus` có thể không có dòng tương ứng. Vì vậy Phần A dùng tệp lớn cho chiều USB → Máy. [ADR 0005](adr/0005-usb-file-activity.md)

#### Chẩn đoán khi thiếu đường dẫn hoặc dòng chép

Lặp lại ca ở Phần A với tệp thử lớn và đích trống. Ghi riêng việc thấy tiến độ và việc thấy dòng sau khi chép xong. Trong lúc Files đang chép, chạy lệnh sau trên Ubuntu để đếm FD theo quyền mở và vị trí, giữ kín tên đường dẫn.

```bash
sudo ls -l /proc/$(pgrep -nx nautilus)/fd | grep -E '/home/|/tmp/' |
  awk '{p = substr($0, index($0, " -> ") + 4); print substr($1, 2, 2), (p ~ /\/\.[^/]+\// ? "hidden-dir" : "other")}' |
  sort | uniq -c
```

Sau khi chép xong, chờ khoảng 10 giây rồi xem log. `home_events` là số thông báo home có FID mà helper đã đọc, trước khi lọc tiến trình và đường dẫn. `home_mark_errors` xuất hiện trong tổng kết khi helper dừng bình thường.

```bash
sudo journalctl -u usbshield-file-monitor -b --no-pager | grep -E 'home_mark|home_events|stopped' | tail -5
```

Đọc các bản ghi cuối còn trong queue ngay sau mỗi ca. Lệnh chỉ in trạng thái và việc có `homePath`. Agent có thể đã gửi và helper có thể đã dọn segment cũ.

```bash
sudo python3 - <<'PY'
from collections import deque
import json
from pathlib import Path

fields = ("type", "operation", "direction", "evidence", "state")
records = deque(maxlen=8)
for path in sorted(Path("/var/lib/usbshield-file-monitor/queue").glob("*.jsonl"))[-3:]:
    try:
        with path.open("rb") as segment:
            for line in segment:
                if line.endswith(b"\n"):
                    try:
                        row = json.loads(line)
                    except ValueError:
                        continue
                    if isinstance(row, dict):
                        records.append({**{key: row.get(key) for key in fields},
                                        "homePath": bool(row.get("homePath"))})
    except FileNotFoundError:
        continue
for record in records:
    print(json.dumps(record))
PY
```

Để đối chiếu với terminal, thay `usb` bằng mount `ntfs3` đã xác nhận ở bước chuẩn bị. Tạo hai thư mục thử trống và chép cùng tên tệp ở cả hai chiều. Sau mỗi `cp`, kiểm queue và Desktop như với Files.

```bash
usb='/media/TEN_USER/TEN_USB'
host_test=$(mktemp -d -- "$HOME/usbshield-cp.XXXXXX") &&
usb_test=$(mktemp -d -- "$usb/usbshield-cp.XXXXXX") &&
cp -- "$HOME/Demo/tep-lon.iso" "$usb_test/tep-lon.iso"
```

```bash
cp -- "${usb_test:?}/tep-lon.iso" "${host_test:?}/tep-lon.iso"
```

Ghi cho từng chiều và từng ứng dụng kết quả trên Desktop, các trường queue ở trên và số đếm `home_events` nếu có. Một dòng `READ` từ `cp` cho thấy helper thấy nguồn USB nhưng chưa ghép được đích. Dọn hai thư mục thử sau khi đối chiếu.

### Kiểm audit Allow bị từ chối (E14)

Chuẩn bị hai USB có HASH đã được cùng một máy trạm báo lên và chưa được Allow. Mở hai phiên Desktop trong cùng workspace. Ở phiên A, mở hộp **Cho phép USB** cho USB thứ nhất và giữ nguyên hộp thoại. Ở phiên B, Allow USB thứ hai rồi kiểm revision của máy đó đã tăng. Xác nhận hộp thoại ở phiên A để gửi revision cũ. Desktop báo lỗi xung đột. Tải lại **Nhật ký quản trị** và kiểm có đúng một dòng **Cấp quyền USB · Thất bại** cho lần gửi của phiên A.

### Kiểm tra boot và phục hồi trên Ubuntu (E22)

1. Khởi động lại Ubuntu sau khi cài Agent. Sau đó lặp lại với VM cấu hình **1 vCPU**. Sau mỗi lần boot, chạy:

   ```bash
   systemctl is-active usbguard usbshield-revoke.socket usbshield-agent usbshield-file-monitor
   sudo journalctl -b -o cat | grep -i 'ordering cycle'
   systemctl show usbshield-revoke.socket -p After -p WantedBy
   ls /etc/systemd/system/*.wants/usbshield-revoke.socket
   ```

   Cả bốn unit báo `active`, journal không có dòng ordering cycle liên quan, `After=` có `usbguard.service` và `WantedBy=` có `usbguard.service`. Link enable nằm trong `usbguard.service.wants`. Với gói mới, kiểm Central nhận heartbeat của Agent. Thử Allow và Revoke trên USB thử. Sau khi Desktop tải lại dữ liệu, kiểm thông báo **Đã lưu quyền cho phép. Agent áp dụng ở lần đồng bộ tới.** và **Đã lưu thu hồi quyền. Agent chặn ở lần đồng bộ tới.** tương ứng.

2. Khi ba unit đang `active`, cắm sẵn một USB đã Allow và một USB chưa Allow. Xác nhận USB đã Allow truy cập được và USB chưa Allow bị chặn. Ghi giờ rồi chạy `sudo systemctl kill -s KILL usbguard`. Sau vài giây, kiểm cả ba unit đã tự về `active` bằng `systemctl is-active usbguard usbshield-revoke.socket usbshield-agent`.

   Khi USBGuard khởi động, `usbshield-boot-policy` bỏ các rule `usbshield-managed`. Với `RestartMode=direct`, Agent tiếp tục chạy và thêm lại rule ở lần kiểm policy kế tiếp (60 giây sau lần thành công).

   - Chạy ngay `sudo usbguard list-rules` để kiểm rule `usbshield-managed` đã mất. Nếu lần kiểm của Agent đã chạy và rule xuất hiện lại trước lệnh, dùng `sudo journalctl -u usbshield-agent` để xác nhận có lần reconcile sau thời điểm kill. Trường hợp đó không ghi FAIL vì bỏ lỡ khoảng rule vắng mặt.
   - Trong vòng 75 giây kể từ lúc kill, chạy lại `sudo usbguard list-rules` và kiểm rule `usbshield-managed` đã trở lại.
   - Kiểm USB đã Allow dùng lại được trên cùng lần cắm. Nếu phải rút và cắm lại, ghi FAIL kèm ghi chú. USB chưa Allow phải vẫn bị chặn.

3. Trên Ubuntu đã cài bản Agent cũ và áp dụng đúng drop-in `/etc/systemd/system/usbshield-revoke.socket.d/10-boot-order.conf` theo hướng dẫn đi kèm bản cũ, nâng cấp lên gói đang nghiệm thu. Kiểm tra drop-in đã được xóa và link cũ trong `sockets.target.wants` đã được gỡ. Khởi động lại và kiểm lại các lệnh ở bước 1.

### Đo độ trễ Admin khi Agent gửi bù (E23)

1. Trên hai guest đã đăng ký vào cùng workspace lab, tắt adapter host-only và tạo tồn đọng bằng cách cắm, rút USB thử. Ghi cấu hình Windows Central, số sự kiện tồn đọng và khoảng thời gian gửi bù sau khi nối lại LAN.
2. Trong lúc hai Agent gửi bù, dùng phiên Admin lab qua HTTPS loopback của Central để lặp các GET `/api/admin/device-states`, `/api/admin/events`, `/api/admin/dashboard/summary` và `/api/admin/file-activity/live`. Giữ nguyên bộ lọc trong một lần đo và gửi `from`, `to` hợp lệ cho tổng quan. Tính thời gian từ lúc gửi yêu cầu đến khi đọc hết phản hồi. Ghi mã HTTP và đánh dấu lần đo còn nằm trong khoảng gửi bù.

   Chạy ví dụ bằng PowerShell 7 trên Windows Central. Đăng nhập trước khi nối lại LAN. Trong khối `try`, lặp lệnh GET cuối với từng route trong khoảng gửi bù. Cột thứ hai của kết quả là thời gian tính bằng giây.

   ```powershell
   $central = 'https://127.0.0.1'
   $ca = "$env:ProgramData\USBShield\pki\central-ca.pem"
   $jar = (New-TemporaryFile).FullName
   try {
       $csrf = curl.exe -fsS --cacert $ca -c $jar "$central/api/auth/csrf" | ConvertFrom-Json
       $admin = Get-Credential -Message 'Tài khoản Admin lab'
       @{username = $admin.UserName; password = $admin.GetNetworkCredential().Password} |
           ConvertTo-Json -Compress |
           curl.exe -fsS --cacert $ca -b $jar -c $jar -H "$($csrf.headerName): $($csrf.token)" `
               -H 'Content-Type: application/json' --data-binary '@-' -o NUL "$central/api/auth/login"
       if ($LASTEXITCODE -ne 0) { throw 'Đăng nhập lab thất bại' }
       curl.exe -sS --cacert $ca -b $jar -o NUL -w '%{http_code} %{time_total}\n' "$central/api/admin/file-activity/live"
   } finally {
       Remove-Item -LiteralPath $jar
   }
   ```
3. Với từng route, ghi số mẫu thành công, số lỗi và p95 của các mẫu thành công trong khoảng gửi bù. Sắp mẫu theo thời gian tăng dần và lấy vị trí làm tròn lên của `0,95 × số mẫu`, đếm từ 1. Nếu một đợt gửi bù kết thúc quá nhanh để lấy mẫu, tạo lại tồn đọng rồi đo thêm với cùng cấu hình. Báo số liệu Windows riêng. Bài tải 100 Agent trên Ubuntu CI yêu cầu p95 dưới 500 ms cho `/api/admin/file-activity/live` và dưới 1 giây cho các route Admin còn lại.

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
