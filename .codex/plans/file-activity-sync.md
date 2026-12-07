# Plan: gửi hoạt động tệp USB lên Central

## 1. Mục tiêu và quyết định Owner

Phần thứ hai của D09 theo [ADR 0005](../../docs/adr/0005-usb-file-activity.md). Agent đọc hàng đợi của helper (slice `file-monitor-helper`) và gửi lên Central. Central lưu bản ghi, có Admin API, cờ bật/tắt theo máy trạm và retention. Giao diện thuộc slice `file-activity-desktop`.

Quyết định Owner (03/12/2026):

- Cờ theo máy trạm, mặc định bật.
- Giữ dữ liệu 30 ngày hoặc 200.000 bản ghi mỗi workspace.
- Workspace luôn lấy từ credential.

Thứ tự: sau slice `file-monitor-close-identity` (commit `e373eaa`, CI run #21 xanh). Hợp đồng helper là `packaging/file-monitor/README.md` và `json-record.cpp` tại commit đó. Khi plan, README và code helper khác nhau, code helper tại `e373eaa` (`json-record.cpp`, `queue.cpp`, `core.cpp`, `file-monitor.cpp`) là chuẩn, rồi tới README; mọi điểm lệch phải ghi trong candidate file và sửa README theo mục 2.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-activity-sync.md`
- `admin-server/src/main/`, `admin-server/src/test/`
- `client-agent/src/main/`, `client-agent/src/test/`
- `packaging/file-monitor/README.md`: chỉ khi cần làm rõ hợp đồng, ghi lý do. Không đổi định dạng mà helper đã commit không đọc được. Việc đã biết, đều là mô tả lại code đã có:
  - cause `QUEUE_FULL` của `GAP` operation `queue` (`queue.cpp:220`);
  - giới hạn byte của `linuxUsername` (256), `groupId` (64), `port` (255), `vidPid` (9), `serial` (255), tính trên byte UTF-8 sau khi giải mã, U+FFFD tính 3 byte (`json-record.cpp:126-142`);
  - `port`, `vidPid`, `serial` cùng `<field>Lossy`/`<field>B64` nằm trong object `device`; mọi bản ghi, kể cả `GAP`, đều có object `device`.
- `docs/API.md`, `docs/ARCHITECTURE.md`, `admin-server/ops/POSTGRES_FLYWAY_BASELINE.md`

Migration V13 được Owner duyệt (03/12/2026) theo ADR 0005, gồm đổi ràng buộc `chk_audit_policy_fields` ở mục 3. Không thêm dependency. Dừng nếu:

- cần đổi chuỗi canonical `usbshield-rules-v2`;
- cần đổi wire contract hiện có ngoài các trường thêm ở mục 3.

## 3. Thiết kế

**Migration `V13__usb_file_activity.sql`.**

- **`usb_file_activity`:** mỗi lần chép hoặc thao tác một dòng.
  - Khóa `(workspace_id, endpoint_id, record_key)`. `record_key` là `transferId` với `START`/`FINISH`, là `eventId` với `OP`/`GAP`/`UNSUPPORTED`. Bản ghi mới trùng `record_key` của một dòng khác `record_type` → `CONFLICT`, không ghi đè.
  - Các cột theo hợp đồng README: `record_type` (`TRANSFER` cho dòng gộp `START`/`FINISH`, hoặc `OP`, `GAP`, `UNSUPPORTED`), `operation`, `direction`, `evidence`, `state`, `cause` (luôn là giá trị helper ghi), `agent_cause` (nullable, `REVOKED`/`UNPLUGGED` do Agent suy ra), `device_hash` (NULL khi chưa biết; không bao giờ lưu chuỗi `UNKNOWN`), `usb_path`, `home_path`, `file_name`, `size_bytes`, `source_size_bytes`, `linux_username`, `program`, `exe`, `group_id`, `file_count`, `occurred_at`, `finished_at`, `received_at`.
  - Thông tin thiết bị thô từ `device`: `device_port`, `device_vid_pid`, `device_serial`, `device_ambiguous`. Desktop dùng `device_vid_pid` khi HASH là `UNKNOWN`.
  - Dấu vết mã hóa: `truncated boolean NOT NULL DEFAULT false`; `lossy_fields text[] NOT NULL DEFAULT '{}'` chứa tên các trường có `<field>Lossy: true` (tập cố định: `fileName`, `program`, `exe`, `linuxUsername`, `groupId`, `usbPath`, `homePath`, `device.port`, `device.vidPid`, `device.serial`; `raw_b64` dùng cùng tên khóa); `raw_b64 jsonb` nullable, ánh xạ tên trường sang giá trị `<field>B64`. ADR 0005 mục 6 giữ byte gốc của tên không phải UTF-8; Desktop cần cờ `Lossy` cho dòng cảnh báo (`file-activity-desktop` mục 3).
  - Không có cột FK tới `usb_devices`. Bản ghi tệp có thể tới trước USB event tạo dòng catalog (forwarder và outbox cùng chạy sau heartbeat), nên tên USB được JOIN theo `(workspace_id, device_hash)` như `AdminAuditQuery`.
  - Index `(workspace_id, occurred_at DESC)`, `(workspace_id, endpoint_id, occurred_at DESC)`, `(workspace_id, endpoint_id, group_id)`.
- **`usb_file_activity_receipts`:** khóa `(workspace_id, endpoint_id, event_id)`, có `payload_digest` (SHA-256 của bản ghi đã chuẩn hóa) và `received_at`. Đây là cách chống trùng mà `usb_events` đang dùng (`AgentEventController.java:52-69`), tách khỏi dòng dữ liệu vì dòng đó còn thay đổi.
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
  - kiểm `schema`, enum và giới hạn độ dài theo code helper. Hướng gồm `HOST_TO_USB`, `USB_TO_HOST`, `READ`, `EXEC`, `ON_USB`. `operation` gồm `COPY`, `COPY_DIRECTORY`, `READ`, `EXEC`, `CREATE_DIRECTORY`, `DELETE`, `MOVE_TO`, `MOVE_FROM`, `MOVE`, `RENAME`, `usb`/`home`/`queue` (chữ thường, chỉ cho `GAP`), `UNSUPPORTED_FILESYSTEM`, `UNSUPPORTED_FANOTIFY_MARK`.
  - Parse body với `STRICT_DUPLICATE_DETECTION`. Khóa JSON trùng ở bất kỳ đâu làm cả lô thành 422; Agent đã chia đôi lô tới một bản ghi rồi bỏ. `occurredAt` ở tương lai không bị từ chối: đây là bản ghi hợp lệ của helper trên máy lệch giờ, và từ chối thì Agent bỏ vĩnh viễn. Retention dùng `received_at` nên không bị ảnh hưởng. Ghi giới hạn "máy trạm lệch giờ thì thứ tự theo thời điểm có thể sai" trong ARCHITECTURE.
- Mỗi phần tử của lô là `{record, deviceHash, agentCause}`:
  - `record` là đúng object JSON của một dòng queue, không sửa.
  - `deviceHash` (HASH hoặc `UNKNOWN`) và `agentCause` (`REVOKED`/`UNPLUGGED`, nullable) là phần Agent bổ sung, xem mục "HASH và nguyên nhân gián đoạn".
  - Digest chỉ tính trên `record` đã chuẩn hóa (khóa sắp theo thứ tự, không khoảng trắng; dùng Jackson có sẵn, không thêm dependency). Phần bổ sung không vào digest, nên Agent gửi lại sau khi khởi động lại (mất nhật ký nguyên nhân, USB đã rút) vẫn là `DUPLICATE`, không thành `CONFLICT`.
  - Phần bổ sung theo luật **giá trị biết được đầu tiên thắng**: `device_hash` chỉ điền khi đang NULL, `agent_cause` chỉ điền khi đang NULL; áp dụng cả khi kết quả là `DUPLICATE`, trong cùng giao dịch. Vì `START` và `FINISH` chung một dòng, HASH lấy lúc `START` (USB còn cắm) được giữ khi `FINISH` tới với `UNKNOWN`.
  - `deviceHash` là `UNKNOWN` hoặc qua `UsbHashIdentity.valid` (`admin-server/.../policy/UsbHashIdentity.java`), không thì `INVALID`. Phải kiểm `UNKNOWN` trước, vì chuỗi này cũng qua `valid()`. `UNKNOWN` lưu thành NULL.
  - `agentCause` chỉ lưu khi dòng có `state = INTERRUPTED` và `cause = UNKNOWN`; không bao giờ ghi đè `cause`.
- Kiểm theo loại bản ghi (giá trị rỗng là hợp lệ khi README cho phép):

  | `type` / `operation` | `transferId` | `direction` | `evidence` | `state`/`cause` | Ghi chú |
  | --- | --- | --- | --- | --- | --- |
  | `START` / `COPY` | UUID | `HOST_TO_USB` | `UNKNOWN` hoặc `INFERRED` | `ACTIVE`, cause rỗng | |
  | `FINISH` / `COPY` | UUID | `HOST_TO_USB` | `UNKNOWN` hoặc `INFERRED` | `DONE`, `INCOMPLETE`, `INTERRUPTED/UNKNOWN`, `UNKNOWN` với `RESTART`, `DISABLED`, `OVERFLOW`, `STALE` | Mang đủ metadata như `START`; tên có thể là tên cuối sau khi đổi tên |
  | `OP` / `READ`, `EXEC`, `CREATE_DIRECTORY`, `DELETE`, `MOVE_TO`, `MOVE_FROM`, `MOVE`, `RENAME` | rỗng | `READ`, `EXEC`, `ON_USB` | `OBSERVED` | `DONE`, cause rỗng | |
  | `OP` / `COPY` | rỗng | `USB_TO_HOST` | `INFERRED` | `DONE` hoặc `INCOMPLETE`, cause rỗng | Một bản ghi duy nhất sau khi đóng tệp trong home, không có `START` |
  | `OP` / `COPY_DIRECTORY` | rỗng | `HOST_TO_USB` hoặc `USB_TO_HOST` | `INFERRED` (chấp nhận thêm `UNKNOWN`) | `DONE`, `INCOMPLETE`, `INTERRUPTED/UNKNOWN`, `UNKNOWN` với `STALE` hoặc `OVERFLOW` | Chỉ tóm tắt mới có `fileCount` |
  | `GAP` / `usb`, `home`, `queue` | rỗng | rỗng | rỗng | state rỗng; `OVERFLOW` (usb/home) hoặc `QUEUE_FULL` (queue) | Không có tệp; có object `device` với `ambiguous:false` và không có trường khác |
  | `UNSUPPORTED` / `UNSUPPORTED_FILESYSTEM`, `UNSUPPORTED_FANOTIFY_MARK` | rỗng | rỗng | rỗng | rỗng | Không có tệp; `device` có port, VID:PID, serial |

  Bản ghi hợp lệ theo code helper không bao giờ được trả `INVALID`. Fixture ở bước 2 phải phủ mọi dòng của bảng.
- Chống trùng cho từng bản ghi:
  - Tính digest, rồi `INSERT ... ON CONFLICT DO NOTHING` vào bảng receipts.
  - Đã có cùng digest → `DUPLICATE`.
  - Khác digest → `CONFLICT`.
  - Mới → áp dụng. Ghi dòng bằng upsert `ON CONFLICT` trên khóa dòng, để `START` và `FINISH` tới đồng thời không thành lỗi unique. Khi kết quả là `CONFLICT` vì khác `record_type`, rollback cả receipt, để lần gửi lại cho cùng kết quả.
- Áp dụng, cho kết quả như nhau dù `START` hay `FINISH` tới trước:
  - `occurred_at` lấy từ `START`; chưa có `START` thì tạm lấy từ `FINISH`. `finished_at` lấy từ `FINISH`.
  - `START` tạo dòng `ACTIVE` nếu chưa có. Nếu dòng đã có `FINISH`, `START` chỉ đặt `occurred_at`.
  - `FINISH` tạo dòng nếu chưa có, hoặc **thay trọn bộ** các cột lấy từ `record` (tên, đường dẫn, kích thước, danh tính, `lossy_fields`, `raw_b64`, `truncated`, thiết bị thô, trạng thái), trừ `occurred_at` và phần bổ sung. Như vậy cờ `Lossy` của tên tạm không dính vào tên cuối. Ngoại lệ: `FINISH` có `cause = RESTART` không ghi đè một dòng đã có `FINISH` khác (có thể xảy ra khi mất điện lúc helper chưa `fdatasync`); nó chỉ được lưu receipt.
- Phản hồi:
  - HTTP 200 trả kết quả từng bản ghi `{eventId, result: ACCEPTED|DUPLICATE|CONFLICT|INVALID}`.
  - Lô quá lớn → 413. Lô sai cấu trúc → 422.
- Workspace và endpoint lấy từ credential.
- Không lấy khóa `FOR UPDATE` trên dòng endpoint. Khóa chính của bảng receipts tự xử lý ghi đồng thời. Vì không qua `lockCurrent`, route đọc lại `credential_generation` của endpoint bằng đọc thường trong cùng giao dịch trước khi ghi, và từ chối 401 nếu khác generation của credential (thay cho lần kiểm lại dưới khóa `lockCurrent` ở `AgentEventController.java:53`).

**Admin API.**

- `GET /api/admin/file-activity`:
  - phân trang như các route khác (size 1-100, `from`/`to`);
  - lọc theo `endpointId`, `deviceHash`, `direction`, `state`, và `q` (tên tệp, máy, USB, người dùng);
  - JOIN tên máy và tên USB như slice `audit-names`; tên USB JOIN theo `(workspace_id, device_hash)`, không theo FK.
- Quy tắc nhóm trong danh sách. Helper chỉ phát tóm tắt `COPY_DIRECTORY` khi nhóm có từ hai tệp và mọi tệp đã kết thúc; tệp lẻ vẫn mang `groupId` mà không có tóm tắt. Danh sách trả dòng tóm tắt, dòng có `group_id` null, và mọi dòng chi tiết mà nhóm của nó (cùng `workspace_id`, `endpoint_id`, `group_id`) chưa có tóm tắt. Như vậy khi đang chép thư mục, từng tệp hiện riêng; khi tóm tắt tới, chúng gộp lại; tóm tắt không bao giờ tới (tắt theo dõi, helper khởi động lại, queue đầy) thì tệp hiện riêng mãi. Bộ lọc và `q` chạy trên dòng hiển thị; tìm theo tên của tệp con đã gộp trả về dòng tóm tắt của nó. Tóm tắt tới sau cùng nên thường có HASH `UNKNOWN` khi USB đã rút: khi lưu tóm tắt và mỗi khi điền HASH cho một dòng con, Central điền `device_hash` của tóm tắt từ HASH đã biết của dòng con cùng nhóm sớm nhất theo `occurred_at` rồi `id`, chỉ khi tóm tắt vẫn NULL sau khi áp HASH Agent gửi cho chính nó (`UPDATE ... WHERE device_hash IS NULL`), để lọc theo USB không làm mất cả thư mục. Test các trường hợp này, kể cả hai endpoint có cùng `groupId`.
- Danh sách và chi tiết trả `cause`, `agentCause`, `lossyFields`, `truncated`, `deviceAmbiguous` và `deviceVidPid` (cột USB của Desktop cần hai trường sau khi HASH là `UNKNOWN`). Chi tiết trả thêm `rawBytesB64` (ánh xạ trường → base64), `devicePort`, `deviceSerial`, và với dòng tóm tắt, danh sách tệp con mang `lossyFields` của từng tệp. Đây là toàn bộ trường mà `file-activity-desktop` cần; slice đó không được thêm trường API.
- `GET /api/admin/file-activity/{id}`: trả chi tiết, kèm danh sách tệp con (cùng `workspace_id`, `endpoint_id`, `group_id`) nếu là dòng tóm tắt.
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
- Đọc hàng đợi (README mục "Queue and Agent files"):
  - chỉ đọc tệp tên đúng mẫu `<20 chữ số>.jsonl` trong `/var/lib/usbshield-file-monitor/queue`; bỏ qua tên khác (ví dụ tệp tạm `.usbshield-new` của helper);
  - đọc theo số tăng dần, bắt đầu từ segment và byte offset của cursor. Chưa có cursor thì bắt đầu từ segment nhỏ nhất, offset 0. Cursor trỏ tới segment không còn (kể cả lúc khởi động) thì bắt đầu từ segment nhỏ nhất có số lớn hơn, offset 0;
  - helper có thể giữ lại segment có số nhỏ hơn cursor khi còn `START` chưa khớp (`queue.cpp:236`). Agent bỏ qua các segment này, không gửi lại;
  - bỏ qua dòng cuối chưa có `\n`; offset luôn trỏ ngay sau `\n` cuối đã xử lý;
  - nếu offset lớn hơn kích thước segment, hoặc byte ngay trước offset không phải `\n` (helper đã cắt đuôi sau khi mất điện), đọc lại segment đó từ offset 0; Central trả `DUPLICATE` cho phần đã gửi;
  - segment biến mất khi đang đọc thì chuyển sang segment kế tiếp có số lớn hơn;
  - Agent không `flock` thư mục `queue`; helper giữ khóa `LOCK_EX|LOCK_NB` trên đó (`file-monitor.cpp:210`) và sẽ không khởi động được;
  - dòng dài quá 16 KiB hoặc sai giới hạn README thì bỏ và đếm.
- Gửi lô ≤ 200 bản ghi và < 512 KiB qua `AdminServerClient.sendFileActivity`.
- Xử lý kết quả:
  - `ACCEPTED`/`DUPLICATE` → đi tiếp.
  - `CONFLICT`/`INVALID` → đếm, log `eventId` (không log tên tệp), bỏ qua và đi tiếp.
  - HTTP 413 hoặc 422 → chia đôi lô. Một bản ghi đơn vẫn bị từ chối thì bỏ và đếm.
  - Lỗi mạng hoặc 5xx → giữ cursor, theo backoff và `Retry-After` của `scale-100`.
- Ghi cursor vào `agent/cursor` sau khi xử lý xong lô, bằng tệp tạm trong chính thư mục `agent/` + rename như `EndpointManager.persistAtomically`. Nội dung đúng README: `<segment-id> <byte-offset>` và LF tùy chọn, tệp thường, chủ sở hữu `usbshield`, tối đa 64 byte. Helper bỏ qua cursor sai dạng mà không báo, rồi không dọn queue cho tới khi đầy và phát `GAP QUEUE_FULL`, nên test đơn vị kiểm đúng định dạng này.
- Agent chạy `User=usbshield`, `Group=usbshield` (`packaging/systemd/usbshield-agent.service`). Thư mục `queue` là `0750 root:usbshield`, `agent` là `0770 root:usbshield` (`packaging/file-monitor/usbshield-file-monitor.conf`). Không cần đổi quyền hay unit. Nếu cần thì dừng và hỏi Owner.

**Agent: HASH và nguyên nhân gián đoạn.**

- Ánh xạ HASH:
  - lấy `UsbGuardGateway.listDevices()` và `via-port` từ rule thô. `UsbGuardRuleSyntax` hiện chỉ kiểm `via-port` (`UsbGuardRuleSyntax.java:74`) bằng tokenizer fail-closed, ném lỗi với escape `\xHH` mà USBGuard dùng trong `name`/`serial`. Thêm một hàm trích `via-port` riêng, khoan dung: không bao giờ ném, không trích được thì trả rỗng (cổng không rõ, ánh xạ ra `UNKNOWN`). Có test với rule chứa `\xHH`;
  - khớp cổng, VID:PID (không phân biệt hoa thường) và serial;
  - `listDevices()` lỗi thì gán `UNKNOWN`, vẫn gửi và đi tiếp, không giữ cursor;
  - không duy nhất, hoặc `device.ambiguous`, thì gán `UNKNOWN`.
- Ánh xạ diễn ra lúc gửi. USB đã rút trước khi gửi (ví dụ `FINISH INTERRUPTED` sinh ngay khi mount biến mất, hoặc gửi bù sau khi mất LAN lâu) thì không còn trong `listDevices()`. Vì vậy:
  - Agent nhớ HASH theo `transferId` khi đã ánh xạ được cho `START` (trong bộ nhớ, tối đa 4.096 mục, bỏ khi đã gửi `FINISH` hoặc sau 10 phút) và dùng cho `FINISH` cùng `transferId`;
  - nếu vẫn chưa có HASH, dùng nhật ký nguyên nhân làm nguồn thứ hai: các mục có cùng cổng, VID:PID và serial (và `device.ambiguous` là `false`). Mọi mục khớp cùng một HASH thì dùng HASH đó; khác HASH thì `UNKNOWN`;
  - Central giữ HASH đầu tiên đã biết theo luật bổ sung ở trên.
- Nhật ký nguyên nhân:
  - nằm trong bộ nhớ, tối đa 256 mục, giữ 10 phút;
  - mỗi mục lưu HASH, thông tin thiết bị (`via-port`, VID:PID, serial) và thời điểm;
  - nhật ký và bản đồ `transferId` được ba luồng dùng (watch, policy sync, forwarder), nên phải thread-safe;
  - **mọi việc thu thập cho nhật ký là best-effort**: `listDevices()` hay trích `via-port` lỗi (kể cả `UnsupportedOperationException` của gateway giả) chỉ log và đếm. Không bao giờ chặn, hoãn hay bỏ `block`, không ảnh hưởng report/ACK của Revoke, không chặn audit `DISCONNECTED` và dọn notifier của Remove;
  - `REVOKED` (trong `RevokeSync`, cả đường đồng bộ lẫn `recoverLocally`): `RevokeSync` chỉ gọi một observer hẹp do thành phần nhật ký sở hữu: `blocked(hash, startedAt, result)` sau mỗi lần `block` (với `startedAt` ghi ngay trước `block`) và `passFinished()` ở cuối lượt (với `reconcile` là sau `deliver`). Observer tự bắt `RuntimeException`. Chỉ khi lượt có ít nhất một kết quả `CONFIRMED` hoặc `matched > 0`, observer lấy **một** ảnh chụp `listDevices()` trong `passFinished()` rồi thêm mục cho các HASH đó; thiết bị bị chặn vẫn có trong `list-devices` với target `block`. Không bao giờ gọi `listDevices()` trước hay giữa các lần `block` (CLI có timeout 10 s, `UsbGuardCommandRunner.java:23`, dài hơn deadline 8 s ở `RevokeSync.java:27-29`). USB đã rút trước khi chụp thì không có mục: không rõ, không gán nhầm. Không thêm mục khi `NOT_PRESENT` hay lỗi (ADR 0005: "Agent vừa chặn đúng HASH đó"). Mục trùng `(HASH, cổng)` chỉ cập nhật thời điểm, để retry không đẩy mục `UNPLUGGED` ra khỏi giới hạn 256;
  - `UNPLUGGED`: chỉ từ sự kiện Remove tường minh mà `UsbGuardEventListener.handlePresence` xử lý (nhánh `DISCONNECTED`) với thiết bị Mass Storage, lấy thông tin từ `UsbDeviceInfo` của sự kiện. Không thêm từ đường phát hiện muộn `forgetDetachedObservation` (`remove-not-observed`), vì thời điểm đó là lúc phát hiện chứ không phải lúc rút.
- Bản ghi `INTERRUPTED/UNKNOWN` khớp một mục khi:
  - thời điểm: `occurredAt` của helper chỉ có độ chính xác giây (`file-monitor.cpp:47`), còn gỡ mount và sự kiện USBGuard chạy song song. Làm tròn thời điểm của mục xuống giây rồi so trong cửa sổ hai phía, từ mục − 5 s tới mục + 30 s;
  - thiết bị: cùng HASH nếu đã biết HASH; nếu HASH là `UNKNOWN` thì cùng cổng, VID:PID và serial của `record.device`, và `device.ambiguous` là `false`.
  Khớp nhiều mục thì ưu tiên `REVOKED`. Agent gửi giá trị này trong `agentCause`, không sửa `record`.
- Giới hạn, ghi trong candidate file và ARCHITECTURE:
  - Agent khởi động lại thì mất bản đồ `transferId` và nhật ký;
  - mất LAN lâu hơn 10 phút, hoặc bản ghi chỉ được gửi sau khi USB đã rút mà không có mục nhật ký, thì HASH và `agentCause` có thể không có;
  - mục `REVOKED` chỉ có sau khi `block` trả kết quả; nếu forwarder gửi `FINISH INTERRUPTED` trước đó thì `agent_cause` ở lại NULL (không rõ, không gán nhầm);
  - USBGuard escape serial trong rule (`UsbGuardEventParser.java:17`) còn helper giữ serial thô từ sysfs, nên serial có ký tự đặc biệt có thể không khớp; khi đó kết quả là không rõ, không gán nhầm.

## 4. Các bước

1. Central: V13 và test migration. Chạy trước khi sửa code để thấy test fail.
2. Central: Agent API. Test integration:
   - hai workspace;
   - `DUPLICATE` và `CONFLICT`;
   - `FINISH` tới trước `START`;
   - lô quá lớn và lô sai cấu trúc;
   - tên có ký tự điều khiển đã escape;
   - tên `Lossy` lưu đúng `lossy_fields` và `raw_b64`;
   - cùng `record` gửi lại với `deviceHash`/`agentCause` khác → `DUPLICATE`; giá trị đã biết đầu tiên được giữ, và lần gửi lại với HASH đã biết điền được dòng đang có HASH NULL;
   - đủ mọi dòng của bảng kiểm theo loại, gồm `GAP` `QUEUE_FULL` có object `device` và `UNSUPPORTED_FANOTIFY_MARK`;
   - `START` có HASH rồi `FINISH` với `UNKNOWN`: dòng giữ HASH; `FINISH` tới trước `START`: `occurred_at` lấy từ `START` khi nó tới; `FINISH` đổi tên thay cả cờ `Lossy`;
   - `deviceHash` sai định dạng → `INVALID`; `UNKNOWN` lưu NULL; bản ghi tới trước USB event vẫn hiện tên USB khi catalog có sau; khóa JSON trùng → 422 cả lô;
   - `FINISH RESTART` tới sau một `FINISH` khác không đổi dòng; `OP` trùng `record_key` của dòng `TRANSFER` → `CONFLICT`, gửi lại đúng bản ghi đó vẫn `CONFLICT` (receipt đã rollback);
   - tóm tắt nhận HASH từ dòng con; lọc theo `deviceHash` vẫn trả thư mục đã gộp;
   - `agentCause` lưu riêng, `cause` giữ giá trị helper;
   - `occurredAt` ở tương lai vẫn `ACCEPTED`;
   - fixture lấy từ dòng JSON do `encodeRecord` của helper sinh ra, không tự viết tay định dạng. Helper chỉ build trên Linux, nên Codex viết một chương trình tạm ngoài repo, link với `packaging/file-monitor/json-record.cpp`, dựng `Record` cho mỗi dòng của bảng kiểm theo loại, chạy trên WSL Ubuntu, rồi chép kết quả vào `admin-server/src/test/resources`. Ghi lệnh build/chạy và mã nguồn chương trình tạm trong candidate file. Không sửa `packaging/file-monitor/*.cpp`.
3. Central: Admin API, cờ, audit, retention. Test:
   - audit khi đổi cờ, revision tăng, gửi lại cùng `operationId`, đặt cùng giá trị không tăng revision;
   - `fileMonitorEnabled` và `fileMonitorReported` trong response máy trạm; heartbeat có `fileMonitorStatus` được lưu;
   - credential bị thu hồi giữa chừng thì route Agent trả 401;
   - retention theo ngày và theo số lượng;
   - tên máy trong audit.
4. Agent: cờ trong checkpoint, tệp cờ, forwarder, HASH, nhật ký nguyên nhân. Test đơn vị với thư mục tạm, client giả và clock giả, gồm các ca:
   - dòng ghi dở;
   - định dạng tệp cursor, bắt đầu khi chưa có cursor, cursor trỏ segment đã dọn, bỏ qua segment nhỏ hơn cursor và tên tệp lạ;
   - `FINISH INTERRUPTED` sau khi USB đã rút, HASH lấy từ bản đồ `transferId`: cause khớp theo HASH;
   - `FINISH INTERRUPTED` khi chưa ánh xạ được `START` (HASH `UNKNOWN`): HASH và cause lấy từ mục nhật ký khớp cổng, VID:PID, serial; `ambiguous = true` thì không khớp;
   - bản ghi cùng giây với mục và bản ghi tới trước mục tối đa 5 s vẫn khớp; ngoài cửa sổ thì không;
   - `REVOKED` thắng `UNPLUGGED`; `block` trả `NOT_PRESENT` không tạo mục `REVOKED`; Remove phát hiện muộn không tạo mục `UNPLUGGED`;
   - cursor vượt kích thước segment hoặc không nằm sau `\n` thì đọc lại segment từ 0;
   - chia lô khi nhận 413 và khi nhận 422;
   - ở cả `reconcile` và `recoverLocally`: `listDevices` ném lỗi (kể cả gateway giả không hỗ trợ) thì `block` vẫn được gọi cho mọi obligation và report vẫn được lưu; mỗi lượt gọi `listDevices()` nhiều nhất một lần, sau mọi `block`, và không gọi khi không có kết quả đủ điều kiện; Remove có rule chứa `\xHH` vẫn gửi audit `DISCONNECTED`;
   - ánh xạ `listDevices` không duy nhất thì `UNKNOWN`; hai mục nhật ký khớp thiết bị nhưng khác HASH thì `UNKNOWN`;
   - bỏ bản ghi `CONFLICT`;
   - reboot khi không có LAN mà cờ đang tắt: tệp cờ vẫn được ghi `0` từ checkpoint;
   - ghi tệp cờ lỗi → heartbeat báo `UNAVAILABLE` và revision vẫn được ACK.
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

- API.md: route Agent `file-activity` với dạng phần tử `{record, deviceHash, agentCause}` và kết quả từng bản ghi; route Admin với mọi trường mới của danh sách và chi tiết; PUT cờ; `fileMonitorEnabled` và `fileMonitorReported` trong response máy trạm; `fileMonitorStatus` trong heartbeat; hai trường mới trong policy response.
- ARCHITECTURE: luồng helper → hàng đợi → Agent → Central, chống trùng, cờ, mục giới hạn HASH/cause ở mục 3, và giới hạn máy trạm lệch giờ.
- Runbook PostgreSQL: dòng V13.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/file-activity-sync.md`, chạy gate với các scope ở mục 2, ghi `.codex/handoff/file-activity-sync-candidate.md`, rồi dừng chờ Claude review.
