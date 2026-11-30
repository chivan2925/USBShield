# Theo dõi tệp USB

Pilot theo dõi volume NTFS dùng driver `ntfs3` dưới `/media` khi USBGuard báo Allow và kernel xác nhận USB đang được cấp quyền. IT cấu hình một thư mục cục bộ dành riêng cho pilot. Bộ thu chỉ lưu metadata và chỉ gửi hoạt động có đường dẫn thuộc một volume USB trong phạm vi đó.

## Bật pilot

1. Trên Central đã cài bằng gói Windows, dùng quyền Windows Administrator để thêm `<env name="USBSHIELD_FILE_ACTIVITY_ENABLED" value="true" />` trong phần tử `<service>` của `%ProgramData%\USBShield\backend\USBShieldServer.xml`. Giữ ACL của tệp vì các mục khác chứa cấu hình DB được bảo vệ. Chạy `Restart-Service -Name USBShieldServer` trong PowerShell quản trị để bật API pilot. Schema pilot được tạo qua Flyway V7 khi backend chạy migration.
2. Trên Ubuntu, [triển khai Agent](IT_SETUP_GUIDE.md#cài-nhanh-từ-gói-r1) trước rồi cài thêm `auditd` và Python 3 cho pilot. Linux Audit cần daemon đang chạy, có log ở `/var/log/audit/audit.log` và cho phép thêm hoặc gỡ rule. Xác nhận cấu hình Audit hiện có cho phép rule pilot.
3. Tạo thư mục chuyên dùng `/srv/usbshield-pilot` thuộc root, mode `0755`. Thư mục cha phải thuộc root và chỉ root có quyền ghi. Cấp quyền cho người dùng ở thư mục con, ví dụ `/srv/usbshield-pilot/work`. Tạo tệp root-owned `/etc/usbshield-agent/file-monitor.json` mode `0600` với nội dung `{"hostRoot":"/srv/usbshield-pilot"}`. Đặt `USBSHIELD_FILE_ACTIVITY_ENABLED=true` trong cấu hình môi trường Agent. Chuỗi thư mục cha của mount USB dưới `/media` cũng phải thuộc root và chỉ root có quyền ghi.
4. Khởi động lại Agent rồi chạy `sudo systemctl enable --now usbshield-file-activity.service`. Collector đã enable khởi động cùng Agent và chờ Agent bật pilot xác nhận đăng ký ở thư mục runtime. Sau khi khôi phục Agent, kiểm tra `systemctl is-active usbshield-file-activity.service` và mở **Hoạt động tệp** để kiểm tra bản ghi. Đọc mẫu kiểm kê qua API quản trị nếu cần chẩn đoán. Khi dừng pilot, chạy `sudo systemctl disable --now usbshield-file-activity.service`. Collector gỡ riêng rule mang khóa `usbshield_f1`.

Linux Audit duy trì log gốc cục bộ theo cấu hình OS. Một syscall khớp rule có thể sinh thêm bản ghi gốc chứa dòng lệnh hoặc đường dẫn ngoài phạm vi. IT giới hạn truy cập và thời gian lưu log gốc theo chính sách của máy trạm. Collector chỉ đưa metadata đã kiểm tra phạm vi vào hàng đợi USBShield và không đưa dòng lệnh vào Central.

## Cách đọc dữ liệu

- **Hoạt động tệp** tìm theo từ khóa như máy trạm, HASH USB hoặc UID, và có bộ lọc hướng, kết quả và khoảng ngày. Chi tiết hiển thị đường dẫn tương đối của nguồn và đích nếu quan sát được.
- **Quan sát trực tiếp** ghi thao tác hệ thống và kết quả syscall. `OPEN_WRITE` là mở để ghi. Lần đổi tên thất bại khi `mv` đi qua hai filesystem có thể xuất hiện trước các thao tác kế tiếp.
- **Suy luận** yêu cầu syscall chuyển dữ liệu có kết quả dương và xác minh hai file descriptor. Collector dùng quyền giới hạn nên thường chỉ ghi nhận mở, tạo, đổi tên hoặc xóa khi `cp`, `mv` hay GNOME Files chạy dưới tài khoản desktop. Đường dẫn hoặc kết quả copy thiếu bằng chứng được để ở mức chưa xác định. Kết quả chép toàn bộ tệp vẫn là chưa xác định kể cả khi có bằng chứng suy luận.
- Mẫu kiểm kê hiện đọc qua API quản trị `file-monitor-state`. API trả loại, kích thước và thời điểm sửa, tối đa bốn volume với 64 mục mỗi volume. API trả cờ `partial` khi lần quét gặp giới hạn, symlink, đổi mount hoặc lỗi đọc metadata. Central ẩn mẫu quá 45 giây hoặc khi credential đã bị thu hồi hay thay thế. Response kèm thời điểm quan sát mẫu. Trạng thái còn hiển thị số dấu mốc gián đoạn và thời điểm gần nhất nếu Central đã nhận thông tin đó.

## Kiểm luồng tệp hai chiều

Dùng tệp mẫu trên USB NTFS và trong thư mục Ubuntu đã cấu hình. Sao chép USB → Ubuntu và Ubuntu → USB bằng GNOME Files. Kiểm Ctrl+C/Ctrl+V và kéo thả thành các ca riêng. Lặp lại hai chiều với `cp` và `mv`, dùng tệp mẫu riêng để dễ đối chiếu. Kiểm tệp đích bằng `sha256sum` và xác nhận nguồn còn sau copy hoặc đã biến mất sau move thành công. Trong **Hoạt động tệp**, đối chiếu các đường dẫn, hướng và mức bằng chứng quan sát được. Việc kiểm tra tệp đích độc lập với dữ liệu collector, nên giao diện vẫn có thể hiển thị kết quả copy chưa xác định.

## Mất kết nối và giữ dữ liệu

Hàng đợi tệp tách khỏi sự kiện bảo vệ USB. Giới hạn là 64 MiB hoặc 10.000 sự kiện. Khi chạm giới hạn, collector giữ các sự kiện đang chờ và ghi một dấu mốc gián đoạn nếu còn có thể ghi checkpoint. Agent gửi theo số thứ tự và chỉ xóa mục sau HTTP 204. Central giữ biên nhận gần nhất theo endpoint để ACK lại một lần gửi bị mất phản hồi ngay cả khi đã dọn bản ghi hoạt động.

Khi đổi endpoint mà hàng đợi cũ còn dữ liệu, collector tạm dừng và Central hiển thị `BLOCKED_QUEUE_SCOPE`. Endpoint mới bắt đầu bộ đếm gián đoạn riêng khi nhận hàng đợi. Nếu Central từ chối mục đầu hoặc tệp hàng đợi không hợp lệ, Agent giữ nguyên thứ tự và báo `BLOCKED_DELIVERY` trong mẫu kế tiếp. IT xác định nguyên nhân trước khi xử lý. Nếu cần cách ly mục bị lỗi hoặc hàng đợi đã nghỉ, dừng collector và Agent, chuyển đúng tệp sự kiện dạng số vào nơi lưu riêng do root quản lý với quyền truy cập hạn chế, giữ nguyên `cursor.json` và endpoint gốc của bằng chứng. Khởi động Agent và kiểm tra collector, trạng thái cùng khả năng gửi tiếp.

Central giữ tối đa 7 ngày từ lúc nhận hoặc 100.000 hoạt động mỗi workspace. Inventory là mẫu mới nhất theo endpoint. Pilot không có API xuất dữ liệu hay đọc nội dung tệp.

Khi bộ lưu trữ collector mất toàn bộ và credential Agent còn hiệu lực, collector mới chờ Central xác nhận sequence trước khi thu tiếp. Agent lấy mốc qua HTTPS bằng credential hiện hành. Collector ghi checkpoint mới và dấu gián đoạn nếu Central đã có dữ liệu trước đó. Nếu chỉ mất cursor trong khi tệp hàng đợi vẫn còn, IT phục hồi hoặc cách ly dữ liệu cũ trước.

### Luồng dữ liệu

![Luồng theo dõi tệp từ mount NTFS và Linux Audit đến Agent, Central, Desktop và API kiểm kê](../diagrams/file-monitoring.svg)
