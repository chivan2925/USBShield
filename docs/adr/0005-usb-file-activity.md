# ADR 0005 — Theo dõi hoạt động tệp trên USB

**Trạng thái:** Owner đã duyệt hướng thiết kế ngày 03/12/2026 (quyết định D09 trong [Blueprint](../../BLUEPRINT.md#3-quyết-định-owner-và-các-chi-tiết-cần-review-trước-implementation)). **Chưa triển khai.** Hành vi chi tiết và kiểm thử nằm trong plan của slice tương ứng, sau đó được ghi vào các guide khi code hoàn tất.

## Bối cảnh

Owner mở lại việc theo dõi tệp, thay quyết định D04/D08 ngày 30/11/2026. Pilot cũ dùng Linux Audit và đã được gỡ ở V10. Pilot đó phụ thuộc `auditd`, sinh nhiều bản ghi ngoài phạm vi và thường chỉ kết luận được "chưa xác định". Linux không có sự kiện "sao chép". Hệ thống chỉ thấy một tiến trình đọc tệp này và ghi tệp khác, nên hướng sao chép là suy luận có bằng chứng, không phải quan sát trực tiếp.

## Quyết định

1. **Phạm vi thiết bị.** Chỉ USB lưu trữ đã được Allow, mount bằng driver kernel `ntfs3` trên Ubuntu 24.04 amd64. Filesystem khác hoặc NTFS qua FUSE (`ntfs-3g`) được báo `UNSUPPORTED_FILESYSTEM` và không thu dữ liệu.
2. **Cơ chế.** Một helper C++ chạy root dưới systemd, tách khỏi Agent, dùng fanotify chế độ FID (`FAN_REPORT_DFID_NAME`):
   - Đánh dấu filesystem của mỗi mount USB hợp lệ cho tạo, xóa, đổi tên/di chuyển, mở, đọc xong (`CLOSE_NOWRITE`) và ghi xong (`CLOSE_WRITE`).
   - Đánh dấu filesystem chứa `/home` cho `CLOSE_WRITE` và `CLOSE_NOWRITE`. Helper lọc theo PID trước khi resolve tên, chỉ giữ sự kiện trong thư mục home của tài khoản người dùng thật (UID ≥ 1000) và ghép được với hoạt động USB của cùng tiến trình. Hoạt động home không ghép được bị bỏ, không lưu.
   - Helper giữ quyền tối thiểu: `CAP_SYS_ADMIN` cho fanotify, `CAP_DAC_READ_SEARCH` cho `open_by_handle_at`. Lấy UID và tên tiến trình từ `/proc/<pid>/status` và `comm`, không cần `CAP_SYS_PTRACE`. Helper không nhận lệnh từ người dùng hay từ mạng.
3. **Phân loại.**

   | Thao tác | Hướng | Mức bằng chứng |
   | --- | --- | --- |
   | Ghi xong tệp trên USB, kèm tệp nguồn trong home nếu ghép được | `HOST_TO_USB` (Máy → USB) | `OBSERVED` cho tệp đích; nguồn `INFERRED` hoặc `UNKNOWN` |
   | Đọc tệp USB và cùng tiến trình ghi xong tệp trong home trong 5 giây | `USB_TO_HOST` (USB → Máy) | `INFERRED` |
   | Đọc tệp USB không thấy đích | `READ` (Đọc trên USB) | `OBSERVED` |
   | Tạo thư mục, xóa, đổi tên, di chuyển trong USB | `ON_USB` | `OBSERVED` |

   Mỗi bản ghi có tên tệp, đường dẫn tương đối trong USB, đường dẫn trong home khi có, dung lượng, thời điểm, tài khoản Linux, tên chương trình và HASH USB. Sao chép thư mục được gộp thành một dòng có số tệp và tổng dung lượng, giữ chi tiết từng tệp. Đọc lặp lại cùng tệp bởi cùng tiến trình trong 60 giây được gộp làm một. Thao tác bị cắt ngang bởi Revoke, rút USB hoặc tràn hàng đợi kernel được đánh dấu `INTERRUPTED` hoặc `UNKNOWN`, không báo hoàn tất.
4. **Định danh USB.** Helper gửi cổng USB (sysfs), VID:PID và serial của thiết bị chứa mount. Agent ánh xạ sang HASH bằng snapshot USBGuard của chính nó. Không ánh xạ được thì để `UNKNOWN`.
5. **Hàng đợi và gửi lên Central.** Helper ghi vào hàng đợi bền vững riêng, giới hạn 64 MiB hoặc 20.000 sự kiện. Hàng đợi tách khỏi outbox sự kiện USB để không tranh quota bảo vệ. Khi đầy, helper ghi một mốc gián đoạn và tiếp tục khi có chỗ. Agent đọc theo thứ tự, gửi qua Agent API bằng credential của endpoint, ghi cursor sau HTTP 2xx. Helper chỉ xóa mục đã qua cursor. Central xử lý trùng theo `eventId` và lấy workspace từ credential.
6. **Bật/tắt.** Mỗi máy trạm có cờ theo dõi tệp trong policy snapshot, **mặc định bật**. Admin đổi trong chi tiết máy trạm. Việc đổi cờ được ghi audit. Agent truyền cờ cho helper qua thư mục runtime của Agent. Enforcement USB không phụ thuộc helper.
7. **Lưu trữ tại Central.** Giữ 30 ngày tính từ lúc nhận hoặc tối đa 200.000 bản ghi mỗi workspace, chạm mức nào trước thì dọn theo mức đó. Dọn hằng ngày và ghi số bản ghi đã dọn. Không xuất dữ liệu và không đọc nội dung tệp.
8. **Hiển thị.** Desktop có trang **Hoạt động tệp** với tìm kiếm, lọc theo máy trạm, USB, hướng, thao tác và khoảng ngày, 15 dòng mỗi trang. Dòng gộp mở được chi tiết từng tệp.

## Hệ quả

- Hướng `USB_TO_HOST` và đường dẫn nguồn của `HOST_TO_USB` là suy luận. Chúng có thể thiếu khi ứng dụng chép qua tiến trình khác (ví dụ dịch vụ GVfs), khi tệp nhỏ đóng quá nhanh, khi ghi qua `mmap` hoặc khi hàng đợi kernel tràn. Giao diện phải phân biệt `OBSERVED`, `INFERRED` và `UNKNOWN`.
- Đánh dấu filesystem chứa `/home` sinh nhiều sự kiện. Helper lọc theo PID trong bộ nhớ có giới hạn và báo gián đoạn khi quá tải. Hiệu năng được đo trong nghiệm thu native.
- Tên tệp có thể là dữ liệu nhạy cảm. Chỉ Admin của workspace sở hữu máy trạm được đọc. Log của helper và Agent không ghi tên tệp.
- Cần migration mới, Agent API, Admin API, trang Desktop, gói `.deb` thêm helper và unit systemd, cùng sơ đồ luồng file monitor.
