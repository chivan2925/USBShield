# Plan: trang Hoạt động tệp trên Desktop

## 1. Mục tiêu

Phần cuối của D09 theo [ADR 0005](../../docs/adr/0005-usb-file-activity.md). Desktop có:

- trang **Hoạt động tệp** (Owner chọn trang riêng 03/12/2026; trang **Sự kiện USB** giữ nguyên);
- nút **Bật/Tắt theo dõi tệp** trong chi tiết máy trạm.

Slice này cũng hoàn tất tài liệu và sơ đồ của tính năng.

- **Thứ tự:** sau `file-activity-sync` (commit `3c9cd9f`) và khi CI của commit đó xanh.
- **Mức độ (AGENTS.md, Owner 07/12/2026):** chỉ làm luồng chính, không theo đuổi edge case nhỏ.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-activity-desktop.md`
- `admin-desktop/src/main/`, `admin-desktop/src/test/`, `admin-desktop/DESIGN.md`
- `docs/`, `diagrams/`, `BLUEPRINT.md`, `README.md`

Không đổi Server, Agent, helper hoặc schema. Dừng nếu cần route hoặc trường API mới.

## 3. API dùng (đã có từ `file-activity-sync`, xem `docs/API.md`)

| Route | Dùng để |
| --- | --- |
| `GET /api/admin/file-activity` | Lấy danh sách. Bộ lọc: `from`, `to`, `endpointId`, `deviceHash` (nhận `UNKNOWN`), `direction`, `state`, `q`. Phân trang: `page`, `size`. |
| `GET /api/admin/file-activity/{id}` | Lấy chi tiết. Trả thêm `children` (tệp con của thư mục), `devicePort`, `deviceSerial`, `rawBytesB64`. |
| `PUT /api/admin/endpoints/{id}/file-monitor` | Bật/tắt theo dõi. Body: `enabled`, `reason`, `expectedRevision`, `operationId`. |
| Danh sách và chi tiết máy trạm | Có thêm `fileMonitorEnabled` và `fileMonitorReported`. |

## 4. Thiết kế

### Giao diện (Owner 03/12/2026)

- Giữ nguyên khung, bố cục và phong cách theo `admin-desktop/DESIGN.md`.
- Trang mới dựng lại đúng khung trang **Sự kiện USB**: sidebar, tiêu đề, thanh lọc, bảng, phân trang, nút **Xem chi tiết**.
- Không thêm kiểu thành phần, màu, font hay bố cục mới.

### Trang Hoạt động tệp

**Cấu trúc**

- Lớp riêng (ví dụ `FileActivityView`), không thêm vào `DesktopController`.
- Thêm mục trong sidebar.
- Bảng 15 dòng mỗi trang.

**Các cột:** Thời điểm, Máy trạm, USB, Thao tác, Tệp, Dung lượng, Người dùng, Chương trình, Trạng thái.

**Bộ lọc:** máy trạm, USB, hướng, trạng thái, khoảng ngày, tìm kiếm.

**Nội dung cột Thao tác**

| `operation` / `direction` | Nhãn |
| --- | --- |
| `COPY` + `HOST_TO_USB` | Chép Máy → USB |
| `COPY` + `USB_TO_HOST` | Chép USB → Máy |
| `COPY_DIRECTORY` | Chép thư mục (n tệp) |
| `READ` | Đọc trên USB |
| `EXEC` | Chạy trên USB |
| `CREATE_DIRECTORY` | Tạo thư mục |
| `DELETE` | Xóa |
| `RENAME`, `MOVE`, `MOVE_TO`, `MOVE_FROM` | Đổi tên/di chuyển |

- Dòng `GAP` hiện "Mất bản ghi" kèm nguyên nhân (`OVERFLOW` hoặc `QUEUE_FULL`).
- Dòng `UNSUPPORTED`:
  - `UNSUPPORTED_FILESYSTEM` hiện "Không hỗ trợ filesystem";
  - `UNSUPPORTED_FANOTIFY_MARK` hiện "Không theo dõi được USB".
- Dòng `GAP` và `UNSUPPORTED` không có `state`, nên cột Trạng thái hiện "—".

**Nhãn trạng thái** (bằng chữ, không chỉ bằng màu)

| `state` | Nhãn |
| --- | --- |
| `ACTIVE` | Đang chép |
| `DONE` | Đã xong |
| `INCOMPLETE` | Không đầy đủ |
| `INTERRUPTED` + `agentCause` `REVOKED` | Bị gián đoạn · Thu hồi quyền |
| `INTERRUPTED` + `agentCause` `UNPLUGGED` | Bị gián đoạn · Đã rút USB |
| `INTERRUPTED`, không có `agentCause` | Bị gián đoạn |
| `UNKNOWN` | Không rõ |

- Dòng **Đã xong** có tooltip, và một dòng phụ trong màn chi tiết: "Chương trình đã ghi xong. Tháo USB an toàn để chắc dữ liệu đã lưu."
- `deviceHash` null hoặc `deviceAmbiguous` hiện "Không xác định USB".

**Xem chi tiết** hiện:

- đường dẫn USB và home;
- mức bằng chứng bằng chữ tiếng Việt: Quan sát trực tiếp, Suy luận, Không rõ;
- nguyên nhân;
- chương trình và `exe`;
- danh sách tệp con khi là dòng thư mục.

**Hiển thị tên an toàn**

- Tên tệp, đường dẫn, chương trình, hostname, tên USB và người dùng đi qua `DesktopLabels.displayName`/`field`, giống các trang hiện có.
- Trường có trong `lossyFields` thêm dòng `Cảnh báo: Tên chứa byte không hợp lệ (<nhãn>)` trong màn chi tiết.
- Danh sách tệp con có tối đa một dòng cảnh báo chung.

### Bật/Tắt theo dõi tệp

- Đặt trong chi tiết máy trạm. Dùng lại nút và hộp thoại lý do có sẵn của Allow/Revoke, không thêm thành phần mới.
- Gửi `expectedRevision` và `operationId` giống Allow/Revoke. Lỗi `409` hiện thông báo tải lại.
- Khi `fileMonitorReported` khác giá trị đã đặt, hiện dòng phụ "Agent chưa nhận thay đổi". Riêng `UNAVAILABLE` hiện "Agent không ghi được cờ cho helper".
- Không ghi "đã áp dụng".

### Nhật ký quản trị

- Nhãn `FILE_MONITOR_ENABLED`: "Bật theo dõi tệp". Nhãn `FILE_MONITOR_DISABLED`: "Tắt theo dõi tệp".
- Nhãn `FILE_MONITOR_CHANGE` (yêu cầu bị từ chối): "Đổi theo dõi tệp".
- Chi tiết dòng audit hiện máy trạm, lý do và revision, không hiện trường trống.

### DemoBackend

- Có dữ liệu cho mỗi trạng thái và hướng, một dòng thư mục có tệp con, một tên `Lossy`.
- Bộ lọc demo cho cùng kết quả như bộ lọc thật trên cùng dữ liệu.

### Sơ đồ

- Thêm `diagrams/file-monitor.svg` theo BLUEPRINT 14.2: helper → hàng đợi → Agent → Central → Desktop, kèm cờ bật/tắt và luồng nguyên nhân gián đoạn.
- Link sơ đồ từ ARCHITECTURE.

## 5. Các bước

1. Thêm route vào client Desktop. Test `CentralClientTest` cho danh sách, chi tiết và PUT cờ.
2. Làm trang, chi tiết, bộ lọc, nhãn và demo. Test:
   - `DesktopViewTest`: nhãn thao tác và trạng thái, ghi chú "Tháo USB an toàn", "Không xác định USB", một tên chứa U+202E được lọc;
   - `DemoBackendTest`: đủ trạng thái, bộ lọc demo khớp bộ lọc thật.
3. Làm nút bật/tắt và nhãn audit. Test: lỗi `409` và chi tiết dòng audit `FILE_MONITOR_*`.
4. Chạy `python -B admin-desktop/tools/check_design.py` với các kích thước trong DESIGN.md.
5. Cập nhật sơ đồ, tài liệu và E21 trong LAB guide.

## 6. Kiểm chứng tự động

- `mvn -B -ntp -f admin-desktop/pom.xml test` (CI Windows).
- `python -B admin-desktop/tools/check_design.py` → PASS.
- `python -B .codex/test_guard.py` → OK.
- Candidate ghi ảnh chụp trang Hoạt động tệp cạnh trang Sự kiện USB.

## 7. Nghiệm thu native (chỉ luồng cơ bản)

Viết lại E21 trong LAB guide thành các bước ngắn, gộp các ca của slice helper và sync. Slice này ghi NOT EXECUTED.

1. `systemctl is-active usbshield-file-monitor` ra `active`. USB định dạng NTFS mount bằng `ntfs3`.
2. Chép một tệp và một thư mục có 3 tệp Máy → USB bằng GNOME Files. Helper chỉ tạo dòng thư mục khi thư mục có từ 2 tệp trở lên. Desktop hiện **Chép Máy → USB · Đã xong** và dòng thư mục có tệp con.
3. Chép một tệp USB → Máy. Desktop hiện **Chép USB → Máy · Đã xong**.
4. Mở một tệp, đổi tên, xóa trên USB. Desktop hiện **Đọc**, **Đổi tên/di chuyển** và **Xóa**.
5. Đang chép tệp lớn vào USB thì rút USB. Desktop hiện **Bị gián đoạn · Đã rút USB**.
6. Đang chép tệp lớn vào USB thì Thu hồi quyền trong Desktop. Desktop hiện **Bị gián đoạn · Thu hồi quyền**.
7. Tắt theo dõi tệp trong Desktop rồi chép tiếp: không có dòng mới. Bật lại: có dòng mới.
8. Ngắt LAN, chép một tệp, nối lại LAN. Dòng đó xuất hiện đúng một lần.

## 8. Tài liệu

- ADMIN_GUIDE: trang Hoạt động tệp, nút bật/tắt, ý nghĩa trạng thái và ý nghĩa "Đã xong".
- ARCHITECTURE: link sơ đồ.
- DESIGN.md: mẫu trang và nhãn.
- ADR 0005: đổi trạng thái thành đã triển khai phần bản ghi kết quả.
- BLUEPRINT: D09 và mục 1 đổi trạng thái. E21 khớp LAB guide.
- README: thêm một dòng tính năng.

## 9. Bàn giao

1. Stage toàn bộ candidate, kèm `git rm .codex/plans/file-activity-desktop.md`.
2. Chạy gate với các scope ở mục 2.
3. Ghi `.codex/handoff/file-activity-desktop-candidate.md`.
4. Dừng, chờ Claude review.
