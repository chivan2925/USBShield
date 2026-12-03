# Plan: gửi hoạt động tệp USB lên Central

## 1. Mục tiêu và quyết định Owner

Phần thứ hai của D09 theo [ADR 0005](../../docs/adr/0005-usb-file-activity.md). Agent đọc hàng đợi của helper (slice `file-monitor-helper`) và gửi lên Central. Central lưu bản ghi, có Admin API, cờ bật/tắt theo máy trạm và retention. Giao diện thuộc slice `file-activity-desktop`.

Quyết định Owner (03/12/2026):

- Cờ theo máy trạm, mặc định bật.
- Giữ dữ liệu 30 ngày hoặc 200.000 bản ghi mỗi workspace.
- Workspace luôn lấy từ credential.

Thứ tự: sau slice `file-monitor-helper`.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-activity-sync.md`
- `admin-server/src/main/`, `admin-server/src/test/`
- `client-agent/src/main/`, `client-agent/src/test/`
- `packaging/file-monitor/README.md`: chỉ khi cần làm rõ hợp đồng, ghi lý do. Không đổi định dạng mà helper đã commit không đọc được.
- `docs/API.md`, `docs/ARCHITECTURE.md`, `admin-server/ops/POSTGRES_FLYWAY_BASELINE.md`

Migration V13 được Owner duyệt (03/12/2026) theo ADR 0005, gồm đổi ràng buộc `chk_audit_policy_fields` ở mục 3. Không thêm dependency. Dừng nếu:

- cần đổi chuỗi canonical `usbshield-rules-v2`;
- cần đổi wire contract hiện có ngoài các trường thêm ở mục 3.

## 3. Thiết kế

**Migration `V13__usb_file_activity.sql`.**

- **`usb_file_activity`:** mỗi lần chép hoặc thao tác một dòng.
  - Khóa `(workspace_id, endpoint_id, record_key)`. `record_key` là `transferId` với `START`/`FINISH`, là `eventId` với `OP`/`GAP`/`UNSUPPORTED`.
  - Các cột theo hợp đồng README: `operation`, `direction`, `evidence`, `state`, `cause`, `usb_device_id`, `device_hash`, `usb_path`, `home_path`, `file_name`, `size_bytes`, `source_size_bytes`, `linux_username`, `program`, `exe`, `group_id`, `file_count`, `occurred_at`, `finished_at`, `received_at`.
  - `usb_device_id` là FK ghép theo workspace, nullable.
  - Index `(workspace_id, occurred_at DESC)`, `(workspace_id, endpoint_id, occurred_at DESC)`, `(workspace_id, group_id)`.
- **`usb_file_activity_receipts`:** khóa `(workspace_id, endpoint_id, event_id)`, có `payload_digest` (SHA-256 của bản ghi đã chuẩn hóa) và `received_at`. Đây là cách chống trùng mà `usb_events` đang dùng (`AgentEventController.java:51-63`), tách khỏi dòng dữ liệu vì dòng đó còn thay đổi.
- **`endpoints.file_monitor_enabled`:** `boolean NOT NULL DEFAULT true`.
- **`endpoints.file_monitor_reported`:** `varchar` nullable, giá trị trong `ON`/`OFF`/`UNAVAILABLE`/`UNKNOWN`.
- **Ràng buộc `chk_audit_policy_fields`** (`V9__admin_action_outcomes.sql:6-14`) hiện bắt `endpoint_id`, `device_hash`, `policy_version` và `reason` là NULL với mọi action khác `POLICY_*`.
  - Thêm nhánh cho `FILE_MONITOR_ENABLED`/`FILE_MONITOR_DISABLED` với `outcome = 'SUCCEEDED'`:
    - `endpoint_id IS NOT NULL`, `device_hash IS NULL`;
    - `actor_username IS NOT NULL`, `policy_version > 1`;
    - `reason` theo đúng quy tắc khoảng trắng và ký tự điều khiển của nhánh policy.
  - Nhánh thứ hai hiện là `(outcome = 'FAILED' OR action NOT IN ('POLICY_ALLOW', 'POLICY_REVOKE')) AND endpoint_id IS NULL ...` (V9:13-14). Thêm hai action `FILE_MONITOR_*` vào danh sách `NOT IN`, nếu không dòng `FILE_MONITOR_*` thành công thiếu `endpoint_id` vẫn lọt qua nhánh này. Dòng `FAILED` giữ nguyên quy tắc.
  - Test migration: dòng audit cũ vẫn hợp lệ, dòng mới hợp lệ, dòng `FILE_MONITOR_*` thiếu `endpoint_id` bị từ chối.
- **`FileActivityRemovalMigrationTest`:** cập nhật số migration.

**Agent API** `POST /api/agent/file-activity` (protocol 2, credential của endpoint):

- Giới hạn lô:
  - lô tối đa 200 bản ghi và dưới 512 KiB;
  - kiểm `schema`, enum và giới hạn độ dài theo README. Hướng gồm `HOST_TO_USB`, `USB_TO_HOST`, `READ`, `EXEC`, `ON_USB`.
- Chống trùng cho từng bản ghi:
  - Tính digest, rồi `INSERT ... ON CONFLICT DO NOTHING` vào bảng receipts.
  - Đã có cùng digest → `DUPLICATE`.
  - Khác digest → `CONFLICT`.
  - Mới → áp dụng.
- Áp dụng, cho kết quả như nhau dù `START` hay `FINISH` tới trước:
  - `START` tạo dòng `ACTIVE` nếu chưa có. Nếu dòng đã kết thúc thì chỉ điền các trường còn thiếu.
  - `FINISH` tạo dòng nếu chưa có (bản ghi `FINISH` mang đủ trường theo README của helper), hoặc cập nhật sang trạng thái cuối.
- Phản hồi:
  - HTTP 200 trả kết quả từng bản ghi `{eventId, result: ACCEPTED|DUPLICATE|CONFLICT|INVALID}`.
  - Lô quá lớn → 413. Lô sai cấu trúc → 422.
- Workspace và endpoint lấy từ credential.
- Không lấy khóa `FOR UPDATE` trên dòng endpoint. Khóa chính của bảng receipts tự xử lý ghi đồng thời. Vì không qua `lockCurrent`, route đọc lại `credential_generation` của endpoint bằng đọc thường trong cùng giao dịch trước khi ghi, và từ chối 401 nếu khác generation của credential (thay cho lần kiểm lại dưới khóa ở `AgentEventController.java:49-50`).

**Admin API.**

- `GET /api/admin/file-activity`:
  - phân trang như các route khác (size 1-100, `from`/`to`);
  - lọc theo `endpointId`, `deviceHash`, `direction`, `state`, và `q` (tên tệp, máy, USB, người dùng);
  - JOIN tên máy và tên USB như slice `audit-names`.
- `GET /api/admin/file-activity/{id}`: trả chi tiết, kèm danh sách tệp con nếu là dòng gộp.
- `PUT /api/admin/endpoints/{endpointId}/file-monitor`:
  - nhận `enabled`, `reason`, `expectedRevision`, `operationId`;
  - làm theo mẫu Allow/Revoke: idempotent theo `operationId`, tăng desired revision, ghi audit `FILE_MONITOR_*` với `endpoint_id`, `policy_version` và `reason`;
  - đặt cờ bằng đúng giá trị hiện tại thì không tăng revision và không ghi audit, trả trạng thái hiện tại (ADR 0002: revision chỉ tăng khi trạng thái đổi);
  - bị từ chối thì ghi dòng `FAILED` như hiện có.
- `AdminAuditQuery`:
  - dòng `FILE_MONITOR_*` có `endpoint_id`, nên alias `ep` trả tên máy;
  - trường applied/enforcement chỉ giữ cho `POLICY_*`;
  - test đi kèm.
- Response danh sách và chi tiết máy trạm (`EndpointResponse` trong `AdminEndpointController`) thêm `fileMonitorEnabled` (giá trị Admin đặt) và `fileMonitorReported` (Agent báo), để Desktop hiện công tắc đúng giá trị và cảnh báo khi hai giá trị khác nhau. Test và API.md đi kèm.
- Policy response thêm `fileMonitorContract: 1` và `fileMonitorEnabled`.

**Retention.**

- Dùng lại lớp cấu hình `@EnableScheduling` mà slice `cleanup-hardening` đã thêm.
- Job `@Scheduled` chạy hằng ngày:
  - xóa bản ghi nhận trước 30 ngày;
  - xóa bản ghi cũ nhất vượt 200.000 mỗi workspace;
  - xóa receipt cũ hơn 30 ngày.
- Xóa theo lô (ví dụ 5.000 dòng mỗi giao dịch) để không khóa lâu.
- Log số dòng đã xóa, không log tên tệp.
- Test với `Clock` giả.

**Agent: cờ trong snapshot và checkpoint.**

- `PolicyResponse` thêm hai trường. `PolicyCheckpoint` thêm `Boolean fileMonitorEnabled`; null nghĩa là Central cũ, chưa có contract.
- Quy tắc `accepts`:
  - Checkpoint đã có giá trị mà snapshot mới thiếu trường thì từ chối, như `revokeDigest` (ADR 0002:24).
  - Cùng version thì cờ phải bằng nhau.
- `PolicySnapshot.restore` dựng lại response kèm cờ, để `saved.equals(restored)` vẫn đúng.
- Test:
  - round-trip lưu rồi khôi phục;
  - checkpoint cũ không có trường vẫn khôi phục được;
  - snapshot thiếu trường sau khi đã có thì bị từ chối.
- Cờ không đưa vào chuỗi canonical `usbshield-rules-v2`.

**Agent: tệp cờ cho helper.**

- Đường dẫn `/var/lib/usbshield-file-monitor/agent/enabled`.
- Ghi bằng tệp tạm cùng thư mục rồi rename, mode 0640.
- Thời điểm ghi:
  - lúc khởi động, từ checkpoint bền vững;
  - trong `recoverOffline`;
  - trước khi ACK snapshot mới.
- Chưa đăng ký (không có checkpoint) thì không ghi; helper khi đó không thu.
- Ghi lỗi (ví dụ helper chưa cài nên thiếu thư mục) chỉ log cảnh báo và đếm, không chặn ACK hay đồng bộ policy. ACK của revision không chứng minh cờ đã có hiệu lực (AGENTS.md: ACK và tác dụng thật cần chứng cứ riêng), nên Agent báo riêng trạng thái cờ, xem mục dưới.

**Agent: báo trạng thái cờ.** Heartbeat thêm `fileMonitorStatus` theo mẫu `usbGuardStatus` (`HeartbeatRequest`): `ON`/`OFF` là giá trị Agent đã ghi thành công cho helper, `UNAVAILABLE` khi ghi lỗi, `UNKNOWN` khi chưa ghi lần nào. Central lưu ở `endpoints.file_monitor_reported` (cột nullable trong V13; Agent cũ không gửi thì null) và trả trong response máy trạm cạnh `fileMonitorEnabled`. Test: ghi lỗi → heartbeat báo `UNAVAILABLE` và revision vẫn được ACK.

**Agent: `FileActivityForwarder`.**

- Executor một luồng riêng, kích hoạt sau heartbeat thành công, cạnh `requestOutboxDrain()`. Tìm theo tên symbol, vì số dòng đã đổi sau `scale-100`.
- Đọc hàng đợi:
  - đọc segment theo thứ tự từ cursor;
  - bỏ qua dòng cuối chưa có `\n`;
  - dòng dài quá 16 KiB hoặc sai giới hạn README thì bỏ và đếm.
- Gửi lô ≤ 200 bản ghi và < 512 KiB qua `AdminServerClient.sendFileActivity`.
- Xử lý kết quả:
  - `ACCEPTED`/`DUPLICATE` → đi tiếp.
  - `CONFLICT`/`INVALID` → đếm, log `eventId` (không log tên tệp), bỏ qua và đi tiếp.
  - HTTP 413 hoặc 422 → chia đôi lô. Một bản ghi đơn vẫn bị từ chối thì bỏ và đếm.
  - Lỗi mạng hoặc 5xx → giữ cursor, theo backoff và `Retry-After` của `scale-100`.
- Ghi cursor vào `agent/cursor` sau khi xử lý xong lô, bằng tệp tạm + rename như `EndpointManager.persistAtomically`.

**Agent: HASH và nguyên nhân gián đoạn.**

- Ánh xạ HASH:
  - lấy `UsbGuardGateway.listDevices()` và `via-port` từ rule thô (`UsbGuardRuleSyntax`);
  - khớp cổng, VID:PID và serial;
  - không duy nhất, hoặc `device.ambiguous`, thì gán `UNKNOWN`.
- Nhật ký nguyên nhân:
  - nằm trong bộ nhớ, tối đa 256 mục, giữ 10 phút;
  - `RevokeSync` thêm mục `REVOKED` khi gọi `block` cho một HASH;
  - `UsbGuardEventListener` thêm mục `UNPLUGGED` khi thấy `DISCONNECTED`.
- Bản ghi `INTERRUPTED/UNKNOWN` có cùng HASH và thời điểm trong vòng 30 s sau một mục thì nhận cause của mục đó, ưu tiên `REVOKED`.

## 4. Các bước

1. Central: V13 và test migration. Chạy trước khi sửa code để thấy test fail.
2. Central: Agent API. Test integration:
   - hai workspace;
   - `DUPLICATE` và `CONFLICT`;
   - `FINISH` tới trước `START`;
   - lô quá lớn và lô sai cấu trúc;
   - tên có ký tự điều khiển đã escape.
3. Central: Admin API, cờ, audit, retention. Test:
   - audit khi đổi cờ, revision tăng, gửi lại cùng `operationId`, đặt cùng giá trị không tăng revision;
   - `fileMonitorEnabled` trong response máy trạm;
   - credential bị thu hồi giữa chừng thì route Agent trả 401;
   - retention theo ngày và theo số lượng;
   - tên máy trong audit.
4. Agent: cờ trong checkpoint, tệp cờ, forwarder, HASH, nhật ký nguyên nhân. Test đơn vị với thư mục tạm, client giả và clock giả, gồm các ca:
   - dòng ghi dở;
   - chia lô khi nhận 413;
   - bỏ bản ghi `CONFLICT`;
   - reboot khi không có LAN mà cờ đang tắt: tệp cờ vẫn được ghi `0` từ checkpoint.
5. Test tải: mỗi Agent ảo của `HundredAgentsLoadTest` gửi thêm một lô 20 bản ghi mỗi 10 s. Tiêu chí của `scale-100` vẫn đạt.
6. Tài liệu.

## 5. Kiểm chứng tự động

- `mvn -B -ntp -f admin-server/pom.xml test` và `mvn -B -ntp -f client-agent/pom.xml test` (CI).
- Job `load` đạt.
- `python -B .codex/test_guard.py` → OK.

## 6. Nghiệm thu native

Slice này không thêm ca riêng. Slice `file-activity-desktop` viết lại E21, gồm các ca:

- mất LAN rồi nối lại thì gửi đủ, không trùng;
- tắt theo dõi rồi reboot khi không có LAN;
- thu hồi hoặc rút USB giữa chừng thì có cause đúng.

## 7. Tài liệu

- API.md: route Agent `file-activity` với kết quả từng bản ghi, route Admin, PUT cờ, `fileMonitorEnabled` trong response máy trạm, hai trường mới trong policy response.
- ARCHITECTURE: luồng helper → hàng đợi → Agent → Central, chống trùng, cờ.
- Runbook PostgreSQL: dòng V13.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/file-activity-sync.md`, chạy gate với các scope ở mục 2, ghi `.codex/handoff/file-activity-sync-candidate.md`, rồi dừng chờ Claude review.
