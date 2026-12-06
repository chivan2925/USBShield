# Plan: trang Hoạt động tệp trên Desktop

## 1. Mục tiêu và quyết định Owner

Phần cuối của D09 theo [ADR 0005](../../docs/adr/0005-usb-file-activity.md). Desktop có trang **Hoạt động tệp** và công tắc **Theo dõi tệp** trong chi tiết máy trạm. Slice này cũng hoàn tất tài liệu và sơ đồ của cả tính năng. Owner chọn trang riêng (03/12/2026); trang **Sự kiện USB** giữ nguyên.

Thứ tự: sau slice `file-activity-sync`.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-activity-desktop.md`
- `admin-desktop/src/main/`, `admin-desktop/src/test/`, `admin-desktop/DESIGN.md`
- `docs/`, `diagrams/`, `BLUEPRINT.md`, `README.md`

Không đổi Server, Agent, helper hoặc schema. Dừng nếu cần route hoặc trường API mới.

## 3. Thiết kế

**Giao diện (Owner 03/12/2026):** giữ nguyên khung, bố cục và phong cách hiện có theo `admin-desktop/DESIGN.md`. Chỉ đổi số cột và nội dung từng cột trong giới hạn plan này; không thêm kiểu thành phần, màu, font hay bố cục mới. Trang Hoạt động tệp dựng lại đúng khung của một trang danh sách hiện có (ví dụ Sự kiện USB): sidebar, tiêu đề, thanh lọc, bảng, phân trang, nút **Xem chi tiết** và màn chi tiết. Candidate ghi trang mẫu đã theo và ảnh chụp so sánh hai trang.

**Trang Hoạt động tệp.**

- Lớp riêng (ví dụ `FileActivityView`), không thêm vào `DesktopController` (981 dòng).
- Mục trong sidebar.
- Bảng theo `DESIGN.md`, 15 dòng mỗi trang. Các cột:
  - Thời điểm, Máy trạm, USB, Hướng, Tệp;
  - Dung lượng, Người dùng, Chương trình, Trạng thái.
- Bộ lọc giống API: máy trạm, USB, hướng, trạng thái, khoảng ngày, tìm kiếm.
- **Xem chi tiết** hiện:
  - đường dẫn USB và home;
  - mức bằng chứng (`OBSERVED`/`INFERRED`/`UNKNOWN` bằng chữ tiếng Việt);
  - nguyên nhân;
  - chương trình và `exe`;
  - danh sách tệp con của dòng gộp.
- Tên có `Lossy`: màn chi tiết thêm dòng `Cảnh báo: Tên chứa byte không hợp lệ (<nhãn>)`. Ô bảng không có nhãn.
- Tên tệp, đường dẫn, chương trình, `exe`, hostname, tên USB và người dùng đều đi qua `DesktopLabels.displayName` (slice `cleanup-hardening`) ở mọi nơi hiện chúng: ô bảng, tooltip, chi tiết, tiêu đề dialog và danh sách tệp con. Bất kỳ người dùng máy trạm nào cũng đặt được tên tệp chứa U+202E. Màn chi tiết dùng `DesktopLabels.field` như các trang khác, nên mỗi trường mà `hasHiddenControls` trả `true` có dòng `Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay (<nhãn>)` ngay sau nó. Thêm dạng `field(label, raw, lossy)` để xếp dòng theo thứ tự:
  1. dòng trường;
  2. dòng `Lossy`, nếu có;
  3. dòng ký tự điều khiển, nếu có.

  Với danh sách tệp con:
  - thêm một dòng `Cảnh báo: Tên chứa byte không hợp lệ (Tệp con)` khi có ít nhất một tệp con `Lossy`;
  - rồi thêm một dòng `Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay (Tệp con)` khi có ít nhất một tệp con bị lọc;
  - không thêm một dòng cho mỗi tệp.

  Test có tên tệp chứa U+202E:
  - bảng hiện tên đã lọc;
  - chi tiết có dòng cảnh báo ngay sau trường;
  - tên vừa `Lossy` vừa bị lọc có hai dòng đúng thứ tự;
  - thư mục gộp có tệp con bị lọc có đúng một dòng `(Tệp con)`.

**Nhãn hướng** tiếng Việt: Máy → USB, USB → Máy, Đọc trên USB, Chạy trên USB, Trên USB. Bộ lọc Hướng có đủ năm giá trị.

**Nhãn trạng thái** tiếng Việt: Đang chép, Đã xong, Không đầy đủ, Bị gián đoạn · Thu hồi quyền, Bị gián đoạn · Đã rút USB, Không rõ.

- Phân biệt bằng chữ, không chỉ bằng màu.
- Dòng **Đã xong** có ghi chú ngắn ngay trên dòng (tooltip, và một dòng phụ trong chi tiết): "Chương trình đã ghi xong. Tháo USB an toàn để chắc dữ liệu đã lưu."
- USB nhân bản (`ambiguous`) hiện "Không xác định USB".

**Điều khiển Theo dõi tệp.** Nằm trong chi tiết máy trạm, đọc giá trị từ `fileMonitorEnabled` của response máy trạm. Dựng bằng nút và hộp thoại lý do có sẵn của Allow/Revoke (nút "Tắt theo dõi tệp"/"Bật theo dõi tệp" kèm dòng trạng thái), không thêm thành phần công tắc mới. Gửi kèm `expectedRevision` giống Allow/Revoke. Lỗi revision cũ hiện thông báo tải lại. Khi `fileMonitorReported` khác giá trị đã đặt, hiện dòng phụ "Agent chưa nhận thay đổi" (hoặc "Agent không ghi được cờ cho helper" với `UNAVAILABLE`) bằng chữ, theo mẫu trạng thái hiện có. Không ghi "đã áp dụng": `ON` chỉ chứng minh Agent đã ghi tệp cờ, không chứng minh helper đang chạy.

**Nhật ký quản trị.** Thêm nhãn tiếng Việt cho `FILE_MONITOR_ENABLED` ("Bật theo dõi tệp") và `FILE_MONITOR_DISABLED` ("Tắt theo dõi tệp"). `auditDetail` chỉ hiện các trường revision đã ACK và enforcement với dòng `POLICY_*`; dòng `FILE_MONITOR_*` hiện máy trạm, lý do và revision.

**DemoBackend.** Có dữ liệu cho đủ các trạng thái và hướng, một dòng gộp thư mục, một tên lossy. Bộ lọc demo phải cho cùng kết quả như bộ lọc thật trên cùng dữ liệu.

**Sơ đồ.** Thêm `diagrams/file-monitor.svg` theo quy trình BLUEPRINT 14.2: helper → hàng đợi → Agent → Central → Desktop, cờ và luồng nguyên nhân gián đoạn. Link sơ đồ từ ARCHITECTURE.

## 4. Các bước

1. Test `CentralClientTest` cho các route file-activity và cờ.
2. Trang, chi tiết, bộ lọc, nhãn, demo. Test:
   - `DesktopViewTest`: ô, chi tiết, ghi chú "tháo USB an toàn", fallback tên;
   - `DemoBackendTest`: các trạng thái và parity của bộ lọc.
3. Công tắc, hộp thoại và nhãn audit. Test: lỗi revision cũ, idempotent khi bấm lặp, chi tiết dòng audit `FILE_MONITOR_*` không có trường trống.
4. `python -B admin-desktop/tools/check_design.py` với các kích thước trong DESIGN.md.
5. Sơ đồ và tài liệu, LAB guide E21.

## 5. Kiểm chứng tự động

- `mvn -B -ntp -f admin-desktop/pom.xml test` (CI Windows).
- `python -B admin-desktop/tools/check_design.py` → PASS.
- `python -B .codex/test_guard.py` → OK.

## 6. Nghiệm thu native

Viết lại E21 trong LAB guide thành các bước cụ thể, gộp các ca của slice helper và sync. Ghi NOT EXECUTED trong slice.

- Hệ thống file và dịch vụ:
  - `findmnt -no FSTYPE` của USB ra `ntfs3`. USB `fuseblk` hiện "Không hỗ trợ filesystem".
  - `systemctl is-active usbshield-file-monitor` ra `active`.
- Các thao tác cơ bản:
  - Chép bằng GNOME Files và `cp`, theo cả hai chiều Máy → USB và USB → Máy: một tệp lớn (≥ 1 GB) và một thư mục 50 tệp.
  - Đọc, đổi tên, xóa, tạo thư mục trên USB. Chạy một script bằng `bash` (ghi Đọc) và một tệp thực thi trên USB nếu mount cho phép (ghi Chạy).
  - Chép từ USB vào `/tmp`: chỉ có dòng Đọc trên USB.
  - Mỗi thao tác hiện đúng một lần, với hướng, tên, dung lượng và mức bằng chứng.
- Ngắt giữa chừng:
  - Thu hồi khi đang chép tệp lớn, cả vào USB và ra máy → **Bị gián đoạn · Thu hồi quyền**.
  - Rút USB giữa chừng → **Bị gián đoạn · Đã rút USB**.
  - Chép vào USB gần đầy → **Không đầy đủ**.
  - Tắt nguồn VM khi đang chép rồi bật lại → **Không rõ**.
  - Mất LAN khi chép, nối lại → bản ghi được gửi đủ, không trùng.
- Bật/tắt theo dõi:
  - Tắt trong Desktop → không có bản ghi mới.
  - Đang tắt thì reboot khi không có LAN → vẫn không có bản ghi.
  - Bật lại → có bản ghi.
- Không ghi nhận sai:
  - Hoạt động trong home không liên quan USB, cùng ảnh thu nhỏ của GNOME Files, không xuất hiện.
  - **Tháo USB an toàn** thành công khi helper đang chạy.
- Kiểm giao diện ở cửa sổ 970 × 650 và 1180 × 760, scale 100% và 150%.

## 7. Tài liệu

- ADMIN_GUIDE: trang Hoạt động tệp, công tắc, ý nghĩa trạng thái và mức bằng chứng, giới hạn của suy luận, ý nghĩa "Đã xong".
- ARCHITECTURE: link sơ đồ.
- DESIGN.md: mẫu trang và nhãn trạng thái.
- ADR 0005: đổi trạng thái thành đã triển khai phần bản ghi kết quả.
- BLUEPRINT:
  - D09 và mục 1: đổi trạng thái;
  - E21 khớp LAB guide.
- README: một dòng tính năng.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/file-activity-desktop.md`, chạy gate với các scope ở mục 2, ghi `.codex/handoff/file-activity-desktop-candidate.md`, rồi dừng chờ Claude review.
