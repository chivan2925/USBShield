# USBShield Central Admin Desktop

Ứng dụng vận hành Windows cho quản trị viên workspace. Ưu tiên nhận diện đúng máy trạm, USB và phiên bản policy. Bảng dữ liệu, trạng thái và thao tác phục hồi cần dễ đọc trong phiên làm việc dài.

## Giao diện hiện hành

| Thành phần | Quy ước |
| --- | --- |
| Khung | Thanh điều hướng xanh đậm, nội dung nền sáng. Tiêu đề, bộ lọc, bảng và điều khiển phân trang theo thứ tự thao tác. |
| Chữ | Segoe UI có sẵn trên Windows. Cỡ cơ sở 13 px, tiêu đề trang 27 px, tiêu đề nhóm 16 px. Giữ nguyên dấu tiếng Việt và hiển thị đầy đủ ID dài khi mở chi tiết. |
| Màu | Nền nội dung **#F3F6FA**, bề mặt **#FFFFFF**, chữ **#203143**, phụ **#516378**, điều hướng **#132B3D**, thao tác chính **#13775D**, lỗi **#A02D2B**. |
| Điều khiển | Giữ vùng focus nhìn thấy được. Nhãn có nghĩa khi đứng riêng. Dùng chữ hoặc dấu hiệu ngoài màu cho lỗi, offline, pending và hành động nguy hiểm. |
| Bảng | Tên và trạng thái trước, định danh kỹ thuật sau. Dùng chi tiết để hiển thị nguyên HASH/ID. Giữ filter, page và trạng thái tải nhất quán khi trả lời lỗi hoặc hủy thao tác đọc. |

Sidebar gắn nhãn trang hiện hành với view. Bảng dùng các cột theo nghiệp vụ, mỗi trang có tối đa 15 kết quả. Riêng Hoạt động USB gần nhất trên Tổng quan tải 15 sự kiện mới nhất và có **Xem tất cả**. Các bảng có màn hình chi tiết dùng nút **Xem chi tiết**. Bảng USB dùng nút thao tác ngay trong dòng. Khi cửa sổ hẹp, bảng hỗ trợ cuộn ngang. Các trường dài hiển thị đầy đủ trong tooltip và chi tiết dòng. Bộ lọc trạng thái và loại mặc định là **Tất cả**. Ô ngày giữ chỉ báo focus khi điều hướng bằng bàn phím.

[FXML](src/main/resources/com/group/usbshield/desktop/desktop.fxml) và [CSS JavaFX](src/main/resources/com/group/usbshield/desktop/desktop.css) là nguồn giá trị runtime. Tái sử dụng các lớp .primary, .nav, .muted và .status-bar. Khi thêm biến màu dùng JavaFX looked-up colors. Dùng font và asset local để giữ vận hành offline.

## Trạng thái và tác vụ

- Kịch bản chính là đăng nhập, tìm endpoint, xác nhận USB đúng máy, lưu Allow/Revoke và đọc trạng thái sau thay đổi.
- Chi tiết máy trạm dùng cùng bảng và bộ lọc với những màn hình chính. Tiêu đề và phần tóm tắt giữ ngữ cảnh máy khi đổi giữa các bảng. Các điều khiển dữ liệu và thông tin xác thực Agent có nhãn riêng.
- Hộp thoại Allow/Revoke hiển thị endpoint và thiết bị, yêu cầu nhập lý do trước khi lưu. Chi tiết nhật ký hiển thị lại lý do đã ghi.
- **Hoạt động tệp** dùng cùng khung với **Sự kiện USB**. Bảng dùng các cột **Thời điểm**, **Máy trạm**, **USB**, **Thao tác**, **Tệp**, **Dung lượng**, **Người dùng**, **Chương trình** và **Trạng thái**. Các nhãn **Đang chép**, **Đã xong**, **Không đầy đủ**, **Bị gián đoạn** và **Không rõ** hiện bằng chữ. **Đã xong** có tooltip và ghi chú tháo an toàn trong chi tiết.
- Ô **Trạng thái** của lần chép đang được cập nhật dùng thanh tiến độ, nhãn dung lượng (B/KB/MB/GB) và nhãn truy cập. Khi thiếu tổng dung lượng, thanh dùng chế độ không xác định. Dòng tạm có thể hiện **Đang chờ bản ghi kết thúc** trong khoảng chờ tối đa 10 giây từ lúc nhận tiến độ lần cuối. Desktop poll khoảng 2 giây khi cửa sổ đang hiện và không bị thu nhỏ, giãn tới 10 giây khi lỗi. Lựa chọn và vị trí cuộn theo khóa dòng.
- **Bật/Tắt theo dõi tệp** nằm trong chi tiết máy trạm và dùng hộp thoại nhập lý do có sẵn. Dòng phụ phản ánh trạng thái do Agent báo. Chi tiết audit hiện các trường đã ghi nhận.
- Giữ khác biệt giữa **Policy mong muốn**, **Policy Agent đã ACK** (cột **Policy/ACK**) và trạng thái thiết bị đã xác minh. Thể hiện ACK qua **Áp dụng Allow/Revoke**, trạng thái thiết bị qua trang **USB** và bằng chứng chặn qua chi tiết Revoke trong **Nhật ký quản trị**. Ghi rõ tuổi của trạng thái stale.
- **Cài đặt tài khoản** chỉ phục vụ đổi tên đăng nhập và mật khẩu. Xác nhận bằng mật khẩu hiện tại, dùng trường mật khẩu che ký tự, xóa dữ liệu nhạy cảm khi gửi hoặc rời trang và yêu cầu đăng nhập lại sau khi đổi.
- **Tạo tài khoản** mở từ màn hình đăng nhập sau khi người vận hành xác nhận quyền quản trị Windows. Dùng cùng bố cục đăng nhập với thêm một trường xác nhận mật khẩu. Cấp Admin qua công cụ bảo trì trên Central và hiển thị trạng thái lưu trước khi quay về đăng nhập.
- Kiểm trạng thái loading, rỗng, lỗi, timeout và kết quả ghi chưa chắc chắn. Hộp thoại xác nhận cho thao tác nhạy cảm phải có nhận diện đối tượng và lựa chọn hủy. Hiển thị khi phiên hết hạn, chặn thao tác trùng và để người dùng kiểm lại trạng thái sau timeout.
- **Chế độ demo** sử dụng cùng FXML, CSS, các màn hình chi tiết và form. Nhãn demo hiện từ đăng nhập đến workspace. Dữ liệu và thay đổi mô phỏng nằm trong bộ nhớ của tiến trình, với hai workspace riêng.
- Hai chế độ dùng cùng các bộ lọc và bảng co giãn. **Tìm** áp dụng bộ lọc, **Tải lại** xóa bộ lọc. Kết quả thao tác Admin, revision **Policy/ACK** và biên nhận Agent có ý nghĩa riêng.

## Nghiệm thu giao diện

Xem JavaFX thật tại kích thước cửa sổ mặc định 1180 × 760 và tối thiểu 970 × 650 logical pixels. Kiểm Windows scale 100% và 150%, tab order, Enter/Escape, visible focus và nội dung tiếng Việt dài. Dùng dữ liệu synthetic cho màn hình tìm máy, cảnh báo lỗi và xác nhận policy. Mục tiêu contrast là 4.5:1 cho chữ thông thường, 3:1 cho chữ lớn và ranh giới điều khiển quan trọng. Kiểm riêng text selection và focus trên nền thật.

[DesktopViewTest](src/test/java/com/group/usbshield/desktop/DesktopViewTest.java) kiểm đường chạy của FXML trên Windows. Kiểm cơ học và trình tự review nằm trong [skill thiết kế](../.agents/skills/usbshield-design/SKILL.md). Kết quả thị giác, DPI và keyboard cần evidence từ cửa sổ chạy thật.
