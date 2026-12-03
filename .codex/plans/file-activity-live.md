# Plan: tiến độ trực tiếp khi chép tệp USB

## 1. Mục tiêu và quyết định Owner

Khi một tệp đang được chép vào hoặc ra USB, trang **Hoạt động tệp** hiện dòng **Đang chép** với thanh tiến độ. Khi xong, chính dòng đó đổi thành **Đã xong**, **Không đầy đủ**, **Bị gián đoạn** hoặc **Không rõ**. Owner quyết định (03/12/2026): hiện trên trang Hoạt động tệp, không trong Sự kiện USB; helper có `CAP_SYS_PTRACE` để biết dung lượng nguồn; kiểm 100 máy bằng test tải CI. Thiết kế trong [ADR 0005](../../docs/adr/0005-usb-file-activity.md) mục 4, 6 và 9.

Thứ tự: sau slice `file-activity-desktop`.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-activity-live.md`
- `packaging/file-monitor/`, `packaging/tests/`
- `admin-server/src/main/`, `admin-server/src/test/`
- `client-agent/src/main/`, `client-agent/src/test/`
- `admin-desktop/src/main/`, `admin-desktop/src/test/`, `admin-desktop/DESIGN.md`
- `.github/workflows/ci.yml`
- `docs/`, `diagrams/`, `BLUEPRINT.md`, `README.md`

Migration V14 cho bảng lần chép đang chạy được Owner duyệt (03/12/2026) theo ADR 0005. Không thêm dependency. Không đưa tiến độ vào hàng đợi bền vững hoặc vào heartbeat. Dừng nếu test tải cho thấy cần push từ Central (SSE/WebSocket) thay cho poll.

## 3. Thiết kế

**Helper.**

- Tập lần chép đang chạy có giới hạn (256). Thêm khi thấy `FAN_OPEN`/`FAN_MODIFY` trên tệp USB của tiến trình đã ghép. Lưu handle của chính tệp (FID từ `FAN_REPORT_FID` của nhóm USB tệp, slice `file-monitor-helper`) và PID, không lưu tên (đổi tên vẫn đúng).
- **Không giữ fd trên USB.** Mọi fd, kể cả `O_PATH`, đều giữ mount và làm **Tháo USB an toàn** thất bại. Mỗi lần đo (tối đa mỗi giây) helper mở bằng `open_by_handle_at(..., O_PATH)`, `fstat`, rồi đóng ngay. Khi mountinfo báo mount đổi hoặc biến mất, ngừng đo mọi lần chép của mount đó.
- `bytesDone`: đọc dòng `pos:` trong `/proc/<pid>/fdinfo/<fd>` của fd ghi tương ứng. Máy → USB: fd của tệp USB. USB → Máy: fd của tệp đích trong home. Không có fdinfo, hoặc `pos` bằng 0 (chương trình ghi bằng `pwrite` không dời vị trí), thì dùng `st_size` và ghi giới hạn này trong ADMIN_GUIDE. Không dùng heuristic `st_blocks` vì `fallocate` và tệp thưa làm sai.
- `bytesTotal`: Máy → USB lấy dung lượng tệp nguồn trong home (fd đọc của cùng PID). USB → Máy lấy dung lượng tệp USB. Không tìm được thì null.
- Ghi ảnh chụp `/run/usbshield-file-monitor/inflight.json` (tmpfs, `RuntimeDirectory=usbshield-file-monitor` với `RuntimeDirectoryMode=0750` ghi rõ vì mặc định là 0755, nhóm `usbshield`) bằng tạm + rename tối đa mỗi giây khi có thay đổi: `generation` tăng dần, danh sách `{transferId, usbHashHint (cổng/VID:PID/serial), direction, fileName, usbPath, homePath, bytesDone, bytesTotal, startedAt, updatedAt, program, linuxUsername}`.

**Agent.**

- `FileActivityForwarder` (slice `file-activity-sync`) thêm bước đọc ảnh chụp mỗi 2 s khi có lần chép đang chạy, chỉ gửi khi `generation` đổi. `POST /api/agent/file-activity/progress` với ngữ nghĩa thay thế toàn bộ tập đang chạy của endpoint. Ánh xạ HASH như slice trước. Lỗi gửi thì bỏ, không thử lại ảnh chụp cũ. Tôn trọng backoff và `Retry-After`.
- Không dùng luồng heartbeat. Khi không có lần chép nào, không gửi gì.

**Central.**

- Migration `V14__usb_file_transfers.sql`: bảng `UNLOGGED` (dữ liệu tạm, mất khi PostgreSQL crash là chấp nhận được) `usb_file_transfers` khóa `(workspace_id, endpoint_id, transfer_id)`, các cột của ảnh chụp cộng `state`, `cause`, `sequence` (= generation), `finished_at`. FK ghép tới `endpoints`. Index `(workspace_id, updated_at DESC)`.
- Route progress: kiểm credential và generation bằng đọc thường, **không khóa dòng endpoint**. Heartbeat giữ `PESSIMISTIC_WRITE` trên dòng đó (`EndpointRepository.java:13`), nên `FOR SHARE` cũng tranh khóa với heartbeat. Điều kiện sequence bên dưới đủ bảo vệ dữ liệu.
- Upsert `ON CONFLICT ... DO UPDATE ... WHERE usb_file_transfers.state = 'ACTIVE' AND EXCLUDED.sequence > usb_file_transfers.sequence`. Không insert dòng mới nếu `usb_file_activity` đã có bản ghi kết thúc cho `transfer_id` đó (ảnh chụp tới muộn sau khi dòng đã bị dọn). Lần chép có trong DB, `ACTIVE`, nhưng vắng trong ảnh chụp mới: giữ nguyên chờ bản ghi kết thúc bền vững. Giới hạn 256 mục mỗi lần gửi.
- Bản ghi `FINISH` bền vững (route của slice `file-activity-sync`) upsert dòng `usb_file_transfers` cùng `transfer_id` sang trạng thái cuối với `finished_at`, kể cả khi chưa có dòng. Ảnh chụp tới sau không đưa dòng về `ACTIVE` nhờ điều kiện `state`.
- `transferId` là UUID mới cho mỗi lần chép, nên `generation` đếm lại sau khi helper khởi động lại không đụng dòng cũ.
- Đọc: trạng thái `STALE` tính lúc đọc, `ACTIVE` mà `updated_at` cũ hơn 30 s hiện **Không rõ** (như `offlineAfter` trong `AdminEndpointController.java:36-38`). Job dọn xóa dòng đã kết thúc sau 60 s (bản ghi lịch sử nằm ở `usb_file_activity`) và dòng `ACTIVE` không cập nhật quá 24 giờ.
- `GET /api/admin/file-activity/live?endpointId=` trả tối đa 100 dòng `ACTIVE` và dòng kết thúc trong 60 s, JOIN tên máy và USB, phạm vi workspace.

**Desktop.** **Giao diện (Owner 03/12/2026):** giữ nguyên khung, bố cục và phong cách hiện có theo `admin-desktop/DESIGN.md`. `ProgressBar` trong ô Trạng thái là thành phần mới duy nhất, dùng token màu và font hiện có; không thêm vùng, màu, font hay bố cục mới.

- Dòng **Đã xong** vừa chuyển trạng thái giữ ghi chú "Tháo USB an toàn để chắc dữ liệu đã lưu" ngay trên dòng (theo slice `file-activity-desktop`).
- Dòng đang chạy nằm đầu bảng hiện có của trang Hoạt động tệp, không thêm vùng riêng. Ô trạng thái `HBox(ProgressBar, Label)`: "Đang chép 45% · 12,3/27 MB · 8 MB/s", hoặc thanh không xác định kèm số byte khi thiếu tổng. `ProgressBar.setAccessibleText`.
- `DesktopTable` thêm cập nhật theo khóa (`transferId`) để giữ lựa chọn, focus và vị trí cuộn. Không xếp lại dòng giữa chừng; có dòng mới thì báo "Có hoạt động mới · Tải lại" bằng nhãn trạng thái hiện có của trang, không thêm banner.
- Poll bằng `ScheduledService` chu kỳ 2 s trên executor `worker` hiện có, không đi qua `run()` (không khóa giao diện). Chỉ chạy khi trang đang mở, cửa sổ được chọn và không có thao tác khác. Dừng khi đổi trang, đăng xuất, đóng cửa sổ, mất focus. Lỗi poll: giữ dòng cũ, hiện "Cập nhật lúc HH:mm:ss" và giãn chu kỳ tới 10 s.
- `DemoBackend` mô phỏng lần chép theo `Clock` được inject: một lần xong, một lần bị gián đoạn do thu hồi.

## 4. Các bước

1. Helper: tập đang chạy, mở-đo-đóng theo handle, `pos` từ fdinfo, tổng từ `/proc/<pid>/fd`, ảnh chụp. Test lõi với fdinfo và sự kiện giả. Test tích hợp `sudo` của slice helper thêm ca: `umount` thành công khi đang đo một lần chép.
2. Central: V14, route progress, upsert theo sequence, STALE, dọn, route live. Test integration: sequence cũ bị bỏ, hai workspace, STALE sau 30 s với clock giả, FINISH ghi đè ACTIVE, FINISH tới trước mọi ảnh chụp, ảnh chụp tới sau FINISH và sau khi dòng bị dọn không tạo lại dòng ACTIVE, route progress không chờ khi heartbeat đang giữ khóa endpoint.
3. Agent: đọc ảnh chụp, gửi khi đổi, bỏ khi lỗi. Test đơn vị.
4. Desktop: ô tiến độ, cập nhật theo khóa, poll và điều kiện dừng, demo. Test với clock đổi được: cùng dòng đi từ Đang chép sang Đã xong; poll dừng khi đổi trang hoặc mất focus; lựa chọn được giữ.
5. Test tải: mở rộng `HundredAgentsLoadTest` cho mỗi Agent ảo gửi progress mỗi 2 s với 1-3 lần chép và một Admin ảo poll route live mỗi 2 s. Tiêu chí của `scale-100` vẫn đạt, p95 route progress < 300 ms.
6. Tài liệu.

## 5. Kiểm chứng tự động

- `make -C packaging/file-monitor all test`.
- `mvn` test ba module (CI), job `load` đạt.
- `python -B admin-desktop/tools/check_design.py`, `python -B .codex/test_guard.py`.

## 6. Nghiệm thu native

Thêm vào E21 của LAB guide, ghi NOT EXECUTED trong slice:

- Chép tệp ≥ 2 GB vào USB và ra máy: Desktop hiện **Đang chép** với phần trăm tăng dần, rồi cùng dòng đổi thành **Đã xong**.
- Thu hồi giữa chừng: dòng đổi thành **Bị gián đoạn · Thu hồi quyền** trong vài giây.
- Chép xong rồi **Tháo USB an toàn** ngay: thao tác thành công, helper không giữ USB.
- Ngắt LAN giữa chừng: dòng thành **Không rõ** sau khoảng 30 s; nối lại thì hiện trạng thái cuối đúng.
- Kiểm ở kích thước cửa sổ 970 × 650 và 1180 × 760, scale 100% và 150%.

## 7. Tài liệu

- ADMIN_GUIDE: cách đọc dòng đang chép, ý nghĩa **Không rõ** khi mất cập nhật.
- ARCHITECTURE: luồng tiến độ không bền vững và sơ đồ file monitor.
- API: route progress và live.
- DESIGN.md: mẫu ô tiến độ và quy tắc poll.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/file-activity-live.md`, chạy gate với các scope ở mục 2, ghi `.codex/handoff/file-activity-live-candidate.md` rồi dừng chờ Claude review.
