# Sử dụng Central Admin Desktop

Sau khi [cài Central và triển khai Agent](IT_SETUP_GUIDE.md#cài-nhanh-từ-gói-r1), mở **USBShield** từ Start Menu trên máy Windows Central. Đăng nhập bằng tài khoản của workspace. **Tổng quan** hiển thị số máy trạm, số máy trực tuyến/ngoại tuyến và tối đa 15 sự kiện USB mới nhất. **Xem tất cả** mở trang **Sự kiện USB**. Các bảng danh sách dùng 15 dòng mỗi trang. Rê chuột lên ô để đọc nội dung đầy đủ. Khi cửa sổ hẹp, có thể cuộn ngang các bảng rộng. Dấu `—` chỉ giá trị thiếu hoặc không áp dụng cho dòng đó.

- **Máy trạm** hiển thị kết nối, USBGuard, lần liên lạc cuối và **Policy/ACK**. Hai số lần lượt là revision mong muốn tại Central và revision Agent đã xác nhận. USBGuard hiện **Hoạt động** khi kiểm tra gần đây báo khỏe, và **Không khả dụng** khi kiểm tra lỗi, thiếu hoặc đã cũ, hoặc khi Policy/ACK chưa khớp. Mở **Xem chi tiết** để xem thông tin và danh sách riêng của máy.
- **USB** hiển thị trạng thái ghi nhận gần nhất theo từng máy, gồm **Đã rút** nếu sự kiện cuối là rút USB. Dùng nút **Cho phép** hoặc **Thu hồi** trực tiếp ở dòng USB. **Danh sách cho phép** hiển thị quyền đã lưu. Mở chi tiết quy tắc để xem mã nhận dạng USB (HASH).
- **Sự kiện USB** ghi việc cắm, rút và quan sát áp dụng policy. Dòng **Đã rút** hiện dấu `—` tại cột **Quyết định / Kết quả**. Agent gửi loại chung **Áp dụng policy** khi USBGuard phát tín hiệu áp dụng. Dòng này có kết quả **Thành công** theo tín hiệu đã quan sát. Bằng chứng chặn USB đang cắm nằm ở chi tiết lần Revoke tương ứng.
- **Nhật ký quản trị** ghi các thao tác Admin như Allow/Revoke, đổi thông tin đăng nhập, tạo slot, cấp vé và thu hồi thông tin xác thực. Cột **Kết quả** hiện **Thành công** cho thao tác Central đã lưu, hoặc **Thất bại** nếu Central ghi nhận từ chối thao tác. Biên nhận Agent và ACK xuất hiện riêng trong chi tiết nếu có.

Trên **Máy trạm**, **USB**, **Danh sách cho phép**, **Sự kiện USB** và **Hoạt động tệp**, nhập từ khóa trong ô **Tìm kiếm**. Nút **Tìm** áp dụng từ khóa, khoảng ngày và các bộ lọc có trên trang. **Tải lại** xóa bộ lọc và về trang đầu. Ngày tính theo giờ Windows, gồm cả ngày kết thúc. **Máy trạm** lọc theo lần liên lạc cuối, **USB** theo lần ghi nhận cuối, **Danh sách cho phép** theo thời điểm cấp, **Sự kiện USB** và **Hoạt động tệp** theo thời điểm quan sát.

## Cho phép và thu hồi quyền USB

1. Mở bảng **USB**, chọn đúng máy và USB rồi bấm **Cho phép** hoặc **Thu hồi** trên dòng. Có thể mở **Quyền cho phép** từ chi tiết máy trạm, mở chi tiết quy tắc và dùng **Thu hồi quyền USB**.
2. Nhập lý do rồi xác nhận. Xem **Lý do** và **Kết quả** tại **Nhật ký quản trị**. Bản ghi Allow/Revoke cũ thiếu lý do hiện **Chưa có lý do lưu**.
3. Sau Allow, rút và cắm lại USB khi Agent đã đồng bộ. Sau Revoke, mở bản ghi tương ứng trong **Nhật ký quản trị** rồi bấm **Trạng thái thực thi Revoke** để tải kết quả hiện hành của đúng lần Revoke. Agent có thể làm gián đoạn I/O khi chặn USB đang cắm. Nếu máy mất LAN, lệnh mới chờ Agent nhận được. **Policy/ACK** cho biết tiến độ đồng bộ rules.

## Đăng ký và vận hành

Agent lưu **Installation ID** ở `/var/lib/usbshield-agent/installation-id.json`. Lệnh triển khai từ Windows in ID và tên máy Ubuntu khi cần đăng ký. Trong **Máy trạm**, xác minh máy và dán ID vào **Tạo slot đăng ký**. Mở **Xem chi tiết** của máy vừa tạo, bấm **Cấp vé đăng ký** rồi dán vé vào cửa sổ triển khai đang chờ trong vòng 15 phút. Khi IT cần vô hiệu hóa kết nối Agent, dùng **Thu hồi thông tin xác thực Agent** trong chi tiết máy trạm. Đây là thao tác trên quyền kết nối Central. [Quy trình IT](IT_SETUP_GUIDE.md)

Dùng **Tải lại** sau khi kết nối về Central gián đoạn. Nếu thao tác ghi báo lỗi hoặc timeout, kiểm tra trạng thái hiện tại trước khi thao tác lại. Central có thể xử lý request trước khi đường truyền trả phản hồi. Đăng xuất khi kết thúc.

## Hoạt động tệp

Mở **Hoạt động tệp** để lọc và mở chi tiết sự kiện. Kết quả copy suy luận và kết quả thao tác hệ thống được ghi riêng. [Ý nghĩa bằng chứng, trạng thái và giới hạn pilot](FILE_MONITORING.md)

## Chế độ demo

Từ thư mục repository trên Windows, dùng JDK 21 và Maven để mở desktop với dữ liệu mô phỏng. Chế độ này chạy độc lập với Admin Server, PostgreSQL, Nginx và Ubuntu Agent.

```powershell
mvn -f admin-desktop/pom.xml package
java -jar admin-desktop/target/usbshield-desktop.jar --demo
```

Màn hình hiển thị **Chế độ demo**. Đăng nhập bằng `demo-admin` hoặc `demo-audit` với mật khẩu mẫu `USBShield-demo-2026`. Hai tài khoản có workspace riêng. Trên bảng **USB**, bấm **Cho phép** hoặc **Thu hồi** tại dòng cần thử. Demo ghi quyền Allow vào danh sách cho phép và giữ quyết định USB đã ghi nhận. Các dòng **Áp dụng Allow** và **Áp dụng Revoke** trong demo là dữ liệu mô phỏng. Thay đổi trong demo tự mất khi đóng ứng dụng.

## Cài đặt tài khoản

Với bộ cài tích hợp Windows, chọn **Tạo tài khoản** trên màn hình đăng nhập và xác nhận quyền quản trị Windows. Nhập tên tài khoản, mật khẩu và nhập lại mật khẩu. Khi tạo xong, quay lại màn hình đăng nhập. Tài khoản mới có workspace riêng. Để giữ máy trạm và dữ liệu hiện có, đăng nhập tài khoản hiện tại rồi đổi thông tin trong **Cài đặt tài khoản**.

Mở **Cài đặt tài khoản** và nhập mật khẩu hiện tại. Điền tên đăng nhập mới, mật khẩu mới hoặc cả hai. Để trống mục cần giữ nguyên. Nếu đổi mật khẩu, nhập lại mật khẩu mới ở ô xác nhận. Mật khẩu mới cần ít nhất 12 ký tự Unicode, tối đa 72 byte UTF-8 và không chứa ký tự điều khiển ISO.

Sau khi lưu, đăng nhập lại bằng thông tin mới. Mọi phiên Admin đã mở của tài khoản này hết hiệu lực. Tài khoản giữ nguyên workspace, máy trạm và dữ liệu. Nếu quên mật khẩu, liên hệ IT để đặt lại bằng quy trình bảo trì trên máy Central. [Quy trình bảo trì](DEVELOPER_GUIDE.md#bảo-trì-và-chẩn-đoán)
