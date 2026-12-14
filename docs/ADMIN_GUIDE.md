# Sử dụng Central Admin Desktop

Sau khi [cài Central và triển khai Agent](IT_SETUP_GUIDE.md#cài-nhanh-từ-gói-r1), mở **USBShield** từ Start Menu trên máy Windows Central. Đăng nhập bằng tài khoản của workspace. **Tổng quan** hiển thị số máy trạm, số máy trực tuyến/ngoại tuyến, **USB từng ghi nhận**, **Sự kiện đã lưu** và tối đa 15 sự kiện USB mới nhất. **Xem tất cả** mở trang **Sự kiện USB**. Các bảng danh sách dùng 15 dòng mỗi trang. Rê chuột lên ô để đọc nội dung đầy đủ. Khi cửa sổ hẹp, có thể cuộn ngang các bảng rộng. Dấu `—` chỉ giá trị thiếu hoặc không áp dụng cho dòng đó.

Central dọn sự kiện USB đã nhận quá 30 ngày hoặc vượt 200.000 bản ghi mỗi workspace, đồng thời luôn giữ lần thấy mới nhất của mỗi USB có HASH trên mỗi máy.

Dòng **Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay** xuất hiện dưới trường có ký tự điều khiển do máy trạm hoặc USB báo. Các ký tự này có thể đánh lừa cách đọc tên. Central vẫn lưu giá trị gốc. Danh tính USB dựa trên HASH.

- **Máy trạm** hiển thị kết nối, USBGuard, lần liên lạc cuối và **Policy/ACK**. Hai số lần lượt là revision mong muốn tại Central và revision Agent đã xác nhận. USBGuard hiện **Hoạt động** khi kiểm tra gần đây báo khỏe, và **Không khả dụng** khi kiểm tra lỗi, thiếu hoặc đã cũ, hoặc khi Policy/ACK chưa khớp. Mở **Xem chi tiết** để xem thông tin và danh sách riêng của máy.
- **USB** hiển thị trạng thái ghi nhận gần nhất theo từng máy, gồm **Đã rút** nếu sự kiện cuối là rút USB. Dùng nút **Cho phép** (USB **Chưa cấp quyền**) hoặc **Thu hồi** (USB **Có quyền**) trực tiếp ở dòng USB. Dòng **Chưa xác định quyền** hoặc thiếu HASH không có nút. **Danh sách cho phép** hiển thị quyền đã lưu và tên máy trạm. Mở chi tiết quy tắc để xem ID máy trạm và mã nhận dạng USB (HASH).
- **Sự kiện USB** phân biệt **Đã cắm**, **Đã rút**, **Áp dụng Allow** và **Áp dụng Revoke**. Dòng **Đã rút** hiện `—` ở **Quyết định / Kết quả**. Cột **Người dùng** hiển thị tài khoản Linux do Agent ghi cùng sự kiện. Với Allow/Revoke, đó là phiên Agent quan sát trong chu kỳ áp dụng. Bản ghi thiếu tên hiển thị **Chưa xác định**.
- **Nhật ký quản trị** ghi các thao tác Admin như Allow/Revoke, đổi thông tin đăng nhập, tạo slot, cấp vé và thu hồi thông tin xác thực. Cột **Máy trạm** và **USB** hiện tên hiện tại. Khi thiếu tên, bảng dùng ID máy hoặc nhãn **USB chưa có tên** kèm HASH rút gọn nếu có. Mở chi tiết để xem ID máy và HASH đầy đủ. Cột **Tài khoản** là tên đăng nhập USBShield được lưu lúc thao tác. Cột **Kết quả** hiện **Thành công** cho thao tác Central đã lưu, hoặc **Thất bại** nếu Central ghi nhận từ chối thao tác. Biên nhận Agent và ACK xuất hiện riêng trong chi tiết nếu có.

Trên **Máy trạm**, **USB**, **Danh sách cho phép**, và **Sự kiện USB**, nhập từ khóa trong ô **Tìm kiếm**. Nút **Tìm** áp dụng từ khóa, khoảng ngày và các bộ lọc có trên trang. **Tải lại** xóa bộ lọc và về trang đầu. Ngày tính theo giờ Windows, gồm cả ngày kết thúc. **Máy trạm** lọc theo lần liên lạc cuối, **USB** theo lần ghi nhận cuối, **Danh sách cho phép** theo thời điểm cấp, **Sự kiện USB** theo thời điểm quan sát.

## Hoạt động tệp

Mở **Hoạt động tệp** để xem các thao tác đã ghi nhận trên USB NTFS dùng `ntfs3`. **Tìm** áp dụng ID máy trạm, HASH USB, hướng, trạng thái, từ khóa và khoảng ngày theo giờ Windows. Nhập `UNKNOWN` vào ô HASH USB để tìm bản ghi chưa xác định USB. Chọn **Xem chi tiết** để đọc đường dẫn, mức bằng chứng, nguyên nhân, chương trình và các tệp con của dòng thư mục. Trang **Sự kiện USB** vẫn là nơi xem lần cắm, rút và ACK Allow/Revoke.

Khi chép từ USB, đích có thể nằm trong home hoặc trong `/tmp` và `/var/tmp` cùng filesystem với `/home`. Helper có thể ghép bản ghi sau khi tiến trình đã thoát nếu còn nhận diện đã xác minh. Tệp rất nhỏ hoặc lần chép dài có ứng viên bị dọn trước khi ghép có thể chỉ hiện **Đọc trên USB** nếu lượt đọc qua bộ lọc. Với Files (`nautilus`), lượt đọc độc lập bị bỏ nên lần chép không ghép được đích có thể không có dòng tương ứng.

- **Đang chép** là lần chép còn mở. Thanh tiến độ hiện dung lượng (B/KB/MB/GB/TB) và phần trăm khi biết tổng dung lượng. Ở trang đầu không lọc, dòng tạm xuất hiện trước khi Central lưu lịch sử. Khi có bản ghi cuối, dòng cùng khóa đổi sang kết quả tương ứng. **Không đầy đủ** cho biết lượt chép kết thúc với dữ liệu không đầy đủ. **Không rõ** cho biết hệ thống chưa xác định được kết quả.
- **Bị gián đoạn** áp dụng cho cả hai chiều và có thể kèm **Thu hồi quyền** hoặc **Đã rút USB** nếu Agent liên kết được nguyên nhân. Chiều USB → Máy chỉ có tiến độ khi đích giữ cùng tên và nằm ngoài thư mục ẩn. Nếu Files đổi tên vì trùng, không có dòng tiến độ hay bản ghi gián đoạn. Lần chép bị cắt ngang có thể hiện **Không đầy đủ** hoặc không có dòng. [ADR 0005](adr/0005-usb-file-activity.md)
- **Mất bản ghi** và cảnh báo không hỗ trợ cho biết giới hạn quan sát.
- **Đã xong** nghĩa là chương trình đã ghi xong. Dùng **Tháo USB an toàn** để chắc dữ liệu đã lưu.
- Khi xóa thư mục trên USB, bảng hiện một dòng **Xóa** cho thư mục và từng tệp hoặc thư mục con bị xóa.

Vào **Máy trạm**, mở chi tiết một máy rồi chọn **Bật theo dõi tệp** hoặc **Tắt theo dõi tệp**. Nhập lý do và xác nhận. Khi Central báo xung đột revision, chọn **Tải lại** rồi kiểm tra trạng thái trước khi thử lại. Dòng **Agent chưa nhận thay đổi** cho biết trạng thái Agent báo đang lệch với cờ đã đặt. **Agent không ghi được cờ cho helper** cho biết lỗi ghi cờ. Xem lý do và revision đã ghi tại **Nhật ký quản trị**.

Trang tự cập nhật khoảng hai giây một lần khi cửa sổ đang hiện và không bị thu nhỏ. Dòng tạm có thể hiện **Đang chờ bản ghi kết thúc** trong khoảng chờ tối đa 10 giây từ lúc nhận tiến độ lần cuối. Khi mất kết nối, **Cập nhật lúc HH:mm:ss** cho biết thời điểm dữ liệu trên màn hình được nhận lần cuối.

## Cho phép và thu hồi quyền USB

1. Mở bảng **USB**, chọn đúng máy và USB rồi bấm **Cho phép** hoặc **Thu hồi** trên dòng. Có thể mở **Quyền cho phép** từ chi tiết máy trạm, mở chi tiết quy tắc và dùng **Thu hồi quyền USB**.
2. Nhập lý do (tối đa 240 ký tự) rồi xác nhận. Xem **Lý do** và **Kết quả** tại **Nhật ký quản trị**. Bản ghi Allow/Revoke cũ thiếu lý do hiện **Chưa có lý do lưu**.
3. **Allow.** Chờ **Policy/ACK** khớp. **Áp dụng Allow · Thành công** ghi nhận ACK cho quy tắc. Trên cấu hình Ubuntu được hỗ trợ, giữ USB đang cắm và bấm **Tải lại** trên trang **USB** để xem trạng thái sau khi Agent xác minh Ubuntu đã nhận thiết bị lưu trữ. Nếu USB chưa cắm, quy tắc có hiệu lực cho lần cắm tiếp theo. Nếu Agent chưa xác minh được USB đang cắm, lần đồng bộ tiếp theo có thể thử lại. Có thể rút và cắm lại để dùng quy tắc đã áp dụng.
4. **Revoke.** **Áp dụng Revoke · Thành công** ghi nhận ACK cho quy tắc, kể cả khi USB đã rút. Để xem kết quả chặn thiết bị đang cắm, mở đúng lần Revoke rồi chọn **Trạng thái thực thi Revoke** trong **Nhật ký quản trị**. Chi tiết sự kiện lịch sử ghi nguồn xác nhận chặn nếu sự kiện được tạo theo cách cũ. Chặn trực tiếp có thể làm gián đoạn I/O và gây mất dữ liệu.
5. Khi máy mất LAN, thay đổi chờ Agent đồng bộ. ACK theo dõi tiến độ cập nhật quy tắc; trạng thái thực thi Revoke cho biết kết quả chặn thiết bị.

## Đăng ký và vận hành

Agent lưu **Installation ID** ở `/var/lib/usbshield-agent/installation-id.json`. Lệnh triển khai từ Windows in ID và tên máy Ubuntu khi cần đăng ký. Trong **Máy trạm**, xác minh máy và dán ID vào **Tạo slot đăng ký**. Mở **Xem chi tiết** của máy vừa tạo, bấm **Cấp vé đăng ký** rồi dán vé vào cửa sổ triển khai đang chờ trong vòng 15 phút. Khi IT cần vô hiệu hóa kết nối Agent, dùng **Thu hồi thông tin xác thực Agent** trong chi tiết máy trạm. Đây là thao tác trên quyền kết nối Central. [Quy trình IT](IT_SETUP_GUIDE.md)

Dùng **Tải lại** sau khi kết nối về Central gián đoạn. Nếu thao tác ghi báo lỗi hoặc timeout, kiểm tra trạng thái hiện tại trước khi thao tác lại. Central có thể xử lý request trước khi đường truyền trả phản hồi. Đăng xuất khi kết thúc.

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
