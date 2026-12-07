# Plan: tiến độ trực tiếp khi chép tệp USB

## 1. Mục tiêu và quyết định Owner

Khi một tệp đang được chép vào hoặc ra USB, trang **Hoạt động tệp** hiện **Đang chép** kèm thanh tiến độ. Khi chép xong, chính dòng đó đổi sang trạng thái cuối, ví dụ **Đã xong**. Đây là phần còn lại của [ADR 0005](../../docs/adr/0005-usb-file-activity.md) mục 6 và 9.

Quyết định của Owner:

- **03/12/2026:**
  - hiện tiến độ trên trang Hoạt động tệp;
  - helper có `CAP_SYS_PTRACE`;
  - kiểm 100 máy bằng test tải CI.
- **07/12/2026:**
  - làm **cả hai chiều**, Máy → USB và USB → Máy;
  - Central giữ tiến độ **trong bộ nhớ**: không migration, không job dọn;
  - chỉ làm luồng chính theo mục "Mức độ" của AGENTS.md.

**Thứ tự:** sau `file-activity-desktop` (commit `77dbed7`), khi CI của commit đó xanh.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-activity-live.md`
- `packaging/file-monitor/`, `packaging/tests/`
- `admin-server/src/main/`, `admin-server/src/test/`
- `client-agent/src/main/`, `client-agent/src/test/`
- `admin-desktop/src/main/`, `admin-desktop/src/test/`, `admin-desktop/DESIGN.md`
- `docs/`, `diagrams/`, `BLUEPRINT.md`, `README.md`

Ràng buộc:

- Không migration, không thêm dependency.
- Tiến độ không vào hàng đợi bền vững của helper và không vào heartbeat.

## 3. Thiết kế

### Helper (`packaging/file-monitor/`)

**Máy → USB**

- Helper đã theo dõi lần chép này trong `transfers_`: có `transferId`, `size` cập nhật theo mỗi `FAN_MODIFY` và `sourceSize` từ tệp nguồn.
- Mục tiến độ lấy thẳng từ đây:
  - `bytesDone = size`;
  - `bytesTotal = sourceSize`, hoặc null nếu không có.
- Không mở thêm fd nào.

**USB → Máy**

- Hiện `case Kind::open` bỏ qua sự kiện. Thêm việc ghi nhớ mỗi tệp USB được mở bởi tiến trình đã biết, kèm kích thước tệp.
  - Kích thước: thêm `FAN_OPEN` vào nhánh tính size ở `file-monitor.cpp:425`. Handle `O_PATH` được mở rồi đóng ngay như các sự kiện khác.
  - `FAN_OPEN` không phân biệt mở để đọc hay để ghi. Vì vậy bỏ mục khi có bất kỳ sự kiện nào sau đây với cùng tiến trình và tệp: `closeRead`, `closeWrite`, `modify`, `execute`.
  - Bỏ mục khi tiến trình đã thoát.
  - Bỏ mục khi đã thử `findDestination` 5 lần mà không thấy tệp đích.
  - Giới hạn số mục bằng `maxPending`.
- Mỗi giây, với mục đã mở quá 1 s, helper gọi hàm mới `findDestination(process)` trong `kernel-evidence.cpp`.
  - Hàm làm ngược với `findSource`: tìm đúng một fd ghi (`O_WRONLY`/`O_RDWR` theo `fdinfo`) trỏ tới tệp thường trong home của người dùng.
  - Thấy đúng một tệp thì gán `transferId` mới, một lần cho mỗi mục. Khi đó `bytesDone` là kích thước tệp home và `bytesTotal` là kích thước tệp USB.
  - Không thấy, hoặc thấy nhiều tệp, thì không có mục tiến độ.
- `stat` qua `/proc/<pid>/fd/N` chỉ chạm tệp trong home. Helper không giữ fd nào trên USB, nên **Tháo USB an toàn** vẫn hoạt động.
- Khi `observeHome` sinh OP `USB_TO_HOST` cho đúng tiến trình và tệp USB đó, OP mang `transferId` đã gán.
  - Ở `closeRead`, chép `transferId` của mục sang bản ghi `Read` do `observeRead` tạo. `observeHome` lấy OP từ bản ghi này.
  - Khi bản ghi `Read` được phát thành READ độc lập (`core.cpp:213`, `401`, `483`), xóa `transferId`. Nếu không, Agent và Central sẽ từ chối READ đó.
  - Đây là thay đổi hợp đồng duy nhất: OP `COPY`/`USB_TO_HOST` có thể có `transferId` UUID.
  - Mọi OP khác vẫn để `transferId` rỗng.

**Ảnh chụp**

- Đường dẫn: `/run/usbshield-file-monitor/live.json`.
- Thêm vào unit `RuntimeDirectory=usbshield-file-monitor` và `RuntimeDirectoryMode=0750`. Tệp có mode `0640`, nhóm `usbshield`.
- Ghi bằng tệp tạm rồi rename, tối đa mỗi giây và chỉ khi nội dung đổi.
- Không còn lần chép nào thì ghi `items: []` một lần.
- Nội dung: `{"schema":1,"generation":n,"items":[...]}`, tối đa 64 mục.
- Mỗi mục có:
  - `transferId`, `direction`, `fileName`, `usbPath`, `homePath`;
  - `bytesDone`, `bytesTotal`;
  - `startedAt`, `updatedAt`, `program`, `linuxUsername`;
  - `device`, cùng dạng với bản ghi.
- Chuỗi dùng lại hàm escape, Lossy và giới hạn của `json-record.cpp`.

### Agent

- Thêm lớp mới (ví dụ `FileActivityLive`) trên luồng riêng, không đi qua `FileActivityForwarder` hay heartbeat.
- Mỗi 2 s đọc `live.json` (giới hạn 256 KiB, bỏ qua nếu JSON sai). Chỉ gửi khi `generation` đổi.
- Khi còn mục đang chạy, gửi lại ít nhất mỗi 10 s để Central không cho hết hạn.
- Gửi tới `POST /api/agent/file-activity/live` với body `{generation, items}`, thay thế toàn bộ tập đang chạy của endpoint.
- `deviceHash` dùng logic HASH đã có của `FileActivityEvidence`. Mục tiến độ không có nguyên nhân.
  - Không gọi `attribute()`, vì hàm này đọc `occurredAt` và lưu transfer START.
  - Tách phần tra HASH thuần từ thiết bị đang cắm và nhật ký ra hàm riêng, rồi dùng chung cho cả hai đường.
- Gửi lỗi thì bỏ ảnh chụp đó, không thử lại. Tôn trọng backoff và `Retry-After`.
- Chỉ chạy khi cờ theo dõi tệp đang bật.
- `QueuedFileActivity` chấp nhận `transferId` UUID cho OP `COPY`/`USB_TO_HOST`.

### Central

**Bản ghi lịch sử**

- `FileActivityRecord` chấp nhận `transferId` cho OP `COPY`/`USB_TO_HOST`. Khi có, dùng nó làm `record_key`, giống START/FINISH.
- Dòng danh sách và chi tiết Admin thêm trường `recordKey`.

**Kho tiến độ**

- Bean giữ `ConcurrentHashMap` theo `(workspaceId, endpointId)`. Mỗi giá trị là ảnh chụp cuối kèm thời điểm nhận.
- `POST /api/agent/file-activity/live`:
  - xác thực credential Agent như route file-activity;
  - tối đa 64 mục;
  - bỏ ảnh chụp có `generation` nhỏ hơn bản đang giữ, trừ khi bản đang giữ đã quá 30 s;
  - không khóa dòng endpoint.
- Khi ingest nhận FINISH, hoặc OP `USB_TO_HOST` có `transferId`, Central xóa mục cùng `transferId` khỏi kho. Desktop khi đó thấy trạng thái cuối từ bản ghi lịch sử.
  - Nên xóa sau khi giao dịch commit, ví dụ bằng `TransactionSynchronization`.
- Ảnh chụp quá 30 s bị bỏ lúc đọc.
- Kho mất khi Central khởi động lại, điều này chấp nhận được. Đặt giới hạn tổng số mục, ví dụ 100 máy × 64.

**Route Admin**

- `GET /api/admin/file-activity/live?endpointId=` trả các mục còn hạn của workspace từ identity Admin.
- Mỗi mục có tên máy và tên USB, lấy bằng JOIN đọc như danh sách.
- Mỗi mục có thêm `endpointId` và `updatedAt`.

### Desktop

Giữ khung và phong cách hiện có. `ProgressBar` trong ô Trạng thái là thành phần mới duy nhất (Owner duyệt 03/12/2026), dùng màu và font hiện có.

**Tự cập nhật**

- Khi trang Hoạt động tệp đang mở và cửa sổ đang được chọn, poll mỗi 2 s trên executor `worker` hiện có. Mỗi lần poll gọi route live và tải lại trang danh sách hiện tại.
- Dừng poll khi đổi trang, đăng xuất hoặc đóng cửa sổ.
- Poll lỗi thì giữ dữ liệu cũ, hiện "Cập nhật lúc HH:mm:ss" bằng nhãn trạng thái sẵn có, và giãn chu kỳ tới 10 s.

**Ghép dữ liệu**

- Dòng có `recordKey` trùng `transferId` của một mục live hiện ô Trạng thái dạng "Đang chép 45% · 12,3/27 MB". Thiếu tổng thì dùng thanh không xác định kèm số byte. Có `setAccessibleText`.
- Mục live chưa có dòng lịch sử, như USB → Máy hoặc START chưa tới, được thêm lên đầu bảng.
  - Chỉ thêm khi đang ở trang 1 và không có bộ lọc.
  - Các dòng này không có `id` nên không mở được màn chi tiết.
- Khi mục live biến mất, dòng cùng khóa hiện trạng thái cuối của lịch sử, chính là cùng một dòng.
- Cập nhật theo khóa để giữ lựa chọn và vị trí cuộn.

**DemoBackend:** mô phỏng một lần chép mỗi chiều theo `Clock` được inject, đi từ Đang chép tới Đã xong.

## 4. Các bước

1. **Helper:** mục tiến độ từ `transfers_`, theo dõi tệp USB đang mở để đọc, `findDestination`, `transferId` trên OP `USB_TO_HOST`, ghi `live.json`, unit. Test:
   - `core-test`: mục tiến độ hai chiều, OP mang đúng `transferId`, READ độc lập không có `transferId`, mục mở-để-ghi trên USB bị bỏ khi `closeWrite`;
   - `kernel-evidence-test`: `findDestination` với fd ghi giả trong home;
   - test tích hợp có sẵn thêm một ca `umount` thành công trong lúc helper đang đo một lần chép USB → Máy.
2. **Central:** hợp đồng `transferId` cho OP, `recordKey`, kho tiến độ, hai route, xóa mục khi FINISH/OP tới. Test integration:
   - ảnh chụp có `generation` cũ bị bỏ;
   - hai workspace không thấy dữ liệu của nhau;
   - mục hết hạn sau 30 s với clock giả;
   - FINISH và OP `USB_TO_HOST` xóa đúng mục.
3. **Agent:** đọc ảnh chụp, gửi khi đổi, gửi lại mỗi 10 s, bỏ khi lỗi, hợp đồng `transferId` cho OP. Test đơn vị.
4. **Desktop:** ô tiến độ, ghép theo khóa, poll và điều kiện dừng, demo. Test với clock đổi được:
   - cùng một dòng đi từ Đang chép tới Đã xong;
   - poll dừng khi đổi trang.
5. **Test tải:** mở rộng `HundredAgentsLoadTest`. Mỗi Agent ảo gửi live mỗi 2 s với 1–2 mục, một Admin ảo poll route live mỗi 2 s. Tiêu chí `scale-100` hiện có vẫn đạt, thêm p95 của route live dưới 300 ms.
6. **Tài liệu:**
   - API: hai route, `recordKey`, `transferId` cho OP;
   - helper README: `live.json` và `transferId` cho OP;
   - ADR 0005: Central giữ tiến độ trong bộ nhớ;
   - ADMIN_GUIDE, DESIGN.md (ô tiến độ và poll), sơ đồ `file-monitor.svg`;
   - E21 trong LAB guide.

## 5. Kiểm chứng tự động

- `make -C packaging/file-monitor all test`.
- Test `mvn` của ba module (CI), job load đạt.
- `python -B admin-desktop/tools/check_design.py`.
- `python -B .codex/test_guard.py`.

## 6. Nghiệm thu native (luồng cơ bản)

Thêm vào E21 của LAB guide. Slice này ghi NOT EXECUTED.

1. Chép một tệp ≥ 1 GB Máy → USB bằng GNOME Files. Desktop hiện **Đang chép** với phần trăm tăng dần, rồi cùng dòng đổi thành **Đã xong**.
2. Làm như bước 1 theo chiều USB → Máy.
3. Chép xong rồi **Tháo USB an toàn** ngay. Thao tác thành công.

## 7. Bàn giao

1. Stage toàn bộ candidate, kèm `git rm .codex/plans/file-activity-live.md`.
2. Chạy gate với các scope ở mục 2.
3. Ghi `.codex/handoff/file-activity-live-candidate.md`.
4. Dừng, chờ Claude review.
