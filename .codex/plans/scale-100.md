# Plan: Central và Agent chịu được 100 máy Ubuntu cùng lúc

## 1. Mục tiêu và quyết định Owner

Owner yêu cầu (03/12/2026) hệ thống chạy ổn với 100 Agent Ubuntu cùng lúc trên một Central, và kiểm chứng bằng **test tải mô phỏng 100 Agent trong CI**. Tester native chỉ dùng 2 máy ảo. Slice này sửa các nút thắt đã thấy khi review code và thêm test tải. Đây cũng là nền cho tiến độ trực tiếp của slice `file-activity-live`.

Thứ tự: sau slice `audit-names`.

Owner đã duyệt migration V12 (03/12/2026). Slice này không xóa `usb_events`; retention sự kiện USB nằm ở slice `cleanup-hardening` (Owner chọn 30 ngày hoặc 200.000 bản ghi mỗi workspace, 03/12/2026).

## 2. Scope

`--scope` được phép:

- `.codex/plans/scale-100.md`
- `admin-server/src/main/`
- `admin-server/src/test/`
- `admin-server/pom.xml` (chỉ khi cần cấu hình Surefire cho tag `load`, xem mục 3)
- `client-agent/src/main/`
- `client-agent/src/test/`
- `packaging/windows/Install-USBShield.ps1`
- `packaging/nginx/usbshield-https-acl.conf.example`
- `packaging/tests/verify-windows.ps1`
- `.github/workflows/ci.yml`, `.codex/HARNESS.md` (bảng job CI thêm `load`)
- `docs/ARCHITECTURE.md`, `docs/API.md`, `docs/DEVELOPER_GUIDE.md`, `docs/LAB_ACCEPTANCE_GUIDE.md`, `BLUEPRINT.md`, `admin-server/ops/POSTGRES_FLYWAY_BASELINE.md`

Không thêm runtime dependency. Test tải chỉ dùng thư viện đã có trong `pom.xml` (JUnit, Spring Boot Test, JDK HttpClient). Không đổi wire contract hiện có ngoài header `Retry-After` và mã `503` khi quá tải. Dừng nếu test tải cho thấy cần thêm hạ tầng (cache ngoài, message queue).

## 3. Thiết kế

**Nginx** (`Install-USBShield.ps1` khoảng dòng 302 và mẫu Nginx):

- `worker_connections 1024`.
- `upstream usbshield_backend { server 127.0.0.1:18080; keepalive 32; }`, `proxy_http_version 1.1`, `proxy_set_header Connection ""`, `keepalive_timeout 15s`.
- `proxy_set_header X-Real-IP $remote_addr;` trong `location ^~ /api/agent/`, ghi đè mọi giá trị client gửi. Hiện mẫu chỉ đặt `Host` và không có `X-Forwarded-For`.
- Giữ `client_max_body_size 1m` và ACL hiện có.

**PostgreSQL pool và Tomcat** (`application.yml`): đặt rõ `spring.datasource.hikari.maximum-pool-size: 20`, `connection-timeout: 3000` để request trả lỗi trước khi Agent hết thời gian đọc (5 s). Khi không lấy được kết nối, trả `503` có `Retry-After` (xử lý trong `ApiExceptionHandler` cho `/api/agent/**`).

**Trạng thái USB hiện tại** (`AdminScalabilityController.java:52-73`, truy vấn `LATEST` quét mọi `usb_events` của workspace bằng `ROW_NUMBER`):

- Migration `V12__usb_device_states.sql`: bảng `usb_device_states` khóa `(workspace_id, endpoint_id, identity_key)`, các cột cần cho trang USB và tổng quan (`usb_device_id`, `event_type`, `decision`, `occurred_at`, `ingest_order`, `event_hostname` = hostname ghi trong sự kiện), FK ghép tới `endpoints` và `usb_devices` theo workspace. Không lưu tên máy đã tính: truy vấn cũ dùng `COALESCE(e.hostname, ep.hostname)` (`AdminScalabilityController.java:54`) mà `ep.hostname` đổi theo thời gian, nên lúc đọc vẫn JOIN `endpoints` và tính như cũ. Backfill từ đúng truy vấn `LATEST` hiện tại. Index `(workspace_id, occurred_at DESC)`.
- Cùng migration: index `usb_events(workspace_id, endpoint_id, usb_device_id)` cho điều kiện Allow (`EndpointPolicyService.java:64`), và index `usb_events(workspace_id, received_at, ingest_order)` cho job retention của slice `cleanup-hardening`.
- `AgentEventController` upsert projection trong cùng giao dịch, dưới khóa endpoint đã có, chỉ khi sự kiện mới hơn theo `(occurred_at, ingest_order)` và loại sự kiện tham gia phép chiếu (giữ đúng bộ lọc của `LATEST`).
- `/device-states` và `/dashboard/summary` đọc projection. Kết quả phải giống hệt truy vấn cũ: test so sánh hai cách trên cùng dữ liệu.
- `identity_key` dùng đúng biểu thức `IDENTITY` hiện có, đặt ở một chỗ dùng chung.
- `FileActivityRemovalMigrationTest.java:48` đang khẳng định số migration sau V9. Cập nhật con số và ghi lý do trong test.

**Khóa đọc** `PolicyEnforcementReports.activeStatus` (dòng 131) đang `PESSIMISTIC_WRITE` endpoint cho một GET. Đổi sang đọc thường trong giao dịch `REPEATABLE_READ` read-only.

**Giới hạn đăng ký** `EnrollmentRateLimit` / `EnrollmentService.java:87-88`: chỉ trừ ngân sách chung sau khi tìm thấy vé. Vé không tồn tại tính vào ngân sách riêng theo địa chỉ nguồn để request rác không chặn đăng ký thật. Địa chỉ nguồn là `X-Real-IP` chỉ khi remote address của kết nối là loopback (Nginx cùng máy); ngược lại dùng remote address. Không đọc `X-Forwarded-For`. Số bucket theo nguồn có giới hạn (ví dụ 1.024, LRU) để không tăng bộ nhớ vô hạn.

**USB không có HASH** (`UsbCatalogWriter.java:15-28`): khi HASH null mà có serial, dùng lại dòng theo `(workspace_id, vendor_id, product_id, serial_number)` thay vì tạo dòng mới mỗi sự kiện. Khóa endpoint hiện có không chặn hai endpoint cùng tìm-rồi-tạo, nên lấy `pg_advisory_xact_lock` theo băm của bộ khóa đó trước khi tìm. Không thêm unique index (dữ liệu cũ có thể đã trùng). Không serial thì giữ hành vi cũ và ghi chú trong test.

**Agent.**

- Lập lịch (`HeartbeatCoordinator.java:83`, `UsbGuardEventListener.java:251` dùng chung một luồng `@Scheduled`): thêm `spring.task.scheduling.pool.size: 2` và chuyển phần đồng bộ policy sang executor một luồng riêng do heartbeat kích hoạt, theo mẫu `EventSenderService.transportWorker`. Khôi phục sự kiện USB không bị chặn bởi đồng bộ.
- Backoff có jitter: sau lần lỗi liên tiếp, khoảng heartbeat tăng 5 → 10 → 20 → 40 → 60 s, cộng ngẫu nhiên đầy đủ trong khoảng đó. Lần đầu sau khi khởi động lệch ngẫu nhiên 0–5 s. Đăng ký lỗi 401/429 dùng cùng backoff (`EndpointManager.java:143`). Tôn trọng `Retry-After` khi có.
- Outbox (`OutboxSpoolService.java:349-411`): mỗi lần drain tối đa 200 sự kiện hoặc 1 MiB rồi nhường. Lần drain tiếp theo theo nhịp heartbeat.
- Báo cáo Revoke (`RevokeSync.java:62-78, 103-106`): không gọi helper và gửi lại báo cáo mỗi lần đồng bộ. Agent không nhận `validUntil` (`PolicySnapshot.Observation` chỉ có `id` và `generation`), và plan này không đổi wire contract. Chỉ gọi helper và báo lại khi một trong các điều kiện sau đúng:
  - `Observation.id` khác lần báo trước (Central đã xoay cửa sổ quan sát, `PolicyEnforcementReports.java:72-89`);
  - kết quả lần trước khác `CONFIRMED`/`NOT_PRESENT`;
  - registration đổi, hoặc Agent vừa khởi động hay vừa nối lại Central (giữ bất biến "Recheck live evidence after a reconnect or restart", `RevokeSync.java:71`);
  - listener thấy USB cùng HASH được cắm sau lần báo trước.
- Khôi phục checkpoint khi Central còn sống nhưng snapshot bị từ chối hoặc desired thấp hơn mốc local (`HeartbeatCoordinator.java:149-151`, `PolicySyncService.java:82-89`): gọi `recoverOffline(registration)` như nhánh mất kết nối, đúng ADR 0002.
- Dọn tệp tạm khi khởi động: xóa `.event_*.json.tmp` trong spool và `.endpoint-*.tmp` trong thư mục dữ liệu nếu là tệp thường, không phải symlink, đúng mẫu tên của mình.

**Test tải** `admin-server/src/test/java/.../load/HundredAgentsLoadTest.java`, tag JUnit `load`:

- Dựng Central bằng Spring Boot Test với PostgreSQL test của CI, cổng ngẫu nhiên. Tạo 1 workspace, 100 endpoint đã đăng ký bằng fixture dùng service thật.
- Seed 200.000 `usb_events` phân bố trên 100 endpoint và 2.000 USB.
- 100 Agent ảo trên virtual thread, mỗi Agent: heartbeat 5 s, pull policy 60 s, gửi 1 sự kiện USB mỗi 10 s, ACK khi revision đổi. Đồng thời một Admin ảo đổi Allow/Revoke mỗi 2 s và đọc `/device-states`, `/dashboard/summary`, `/events` mỗi 2 s. Chạy 120 s.
- Mô phỏng Central khởi động lại: dừng 10 s rồi chạy tiếp, 100 Agent kết nối lại cùng lúc kèm hàng đợi tồn đọng 500 sự kiện mỗi Agent.
- Agent ảo dùng cùng công thức backoff/jitter và `Retry-After` như Agent thật, để đợt kết nối lại sau khi khởi động lại giống thực tế.
- Admin ảo ngừng đổi policy ở giây 100. Sau đó có 20 s yên để mọi Agent ACK.
- Tiêu chí: 0 lỗi 5xx khác 503 có `Retry-After`; 503 không quá 1% request Agent trong cả lần chạy và không có ngoài 30 s sau khi khởi động lại; p95 heartbeat < 500 ms và p99 < 2 s ngoài 30 s sau khi khởi động lại; p95 trang Admin < 1 s; không mất hay trùng sự kiện (đếm theo `eventId`); mọi Agent ACK đúng revision cuối trước khi hết 20 s yên.
- Test chạy trong job CI riêng `load` (ubuntu-24.04, PostgreSQL 18 service, timeout 20 phút), không chạy trong `mvn test` mặc định. Cách ưu tiên: `@EnabledIfSystemProperty(named = "usbshield.load", matches = "true")` và job `load` chạy `-Dusbshield.load=true -Dtest=HundredAgentsLoadTest`. Nếu dùng tag Surefire thì đặt `excludedGroups` qua property ghi đè được trong `admin-server/pom.xml`, vì `excludedGroups` cố định sẽ triệt tiêu `-Dgroups=load`. Candidate ghi bằng chứng: job Server mặc định có test bị skip, job `load` chạy đúng 1 test. Ghi số đo vào log job.

Agent ảo là client HTTP tối giản trong test, không dùng `client-agent`. Backoff của Agent thật được test đơn vị riêng trong `client-agent`.

## 4. Các bước

1. Viết `HundredAgentsLoadTest` và job CI `load`. Chạy trên baseline với PostgreSQL 18 local (cách dựng trong DEVELOPER_GUIDE) để ghi số đo trước khi sửa (dự kiến fail ở tiêu chí trang Admin hoặc heartbeat). Không có PostgreSQL local thì ghi số đo trước là NOT EXECUTED; CI chỉ chạy sau khi push nên không đo được baseline. Ghi số đo vào candidate file.
2. V12 và projection. Test so sánh kết quả projection với truy vấn `LATEST` cũ trên dữ liệu có sự kiện rút, Allow/Revoke applied, USB thiếu HASH và hai workspace cùng HASH.
3. Pool, `503`/`Retry-After`, khóa đọc enforcement, giới hạn đăng ký, catalog USB không HASH. Mỗi thay đổi có test đơn vị hoặc integration fail trước.
4. Agent: executor đồng bộ riêng, backoff/jitter, `Retry-After`, ngân sách drain, giảm báo cáo Revoke, khôi phục checkpoint online, dọn tệp tạm. Test đơn vị với clock và random giả.
5. Nginx: cấu hình mới. Thêm kiểm chuỗi cấu hình trong `verify-windows.ps1`.
6. Chạy lại test tải, đạt tiêu chí.
7. Tài liệu.

## 5. Kiểm chứng tự động

- `mvn -B -ntp -f admin-server/pom.xml test` và `mvn -B -ntp -f client-agent/pom.xml test` → pass (CI).
- Lệnh của job `load` (theo cách chọn ở mục 3) → pass, log có p95/p99 và số 503.
- `python -B .codex/test_guard.py` → OK.

## 6. Nghiệm thu native

Thêm E23 vào BLUEPRINT mục 13: "100 Agent đồng thời: CI job `load` đạt tiêu chí, native chỉ kiểm 2 máy". LAB guide không thêm ca 100 máy. Thêm vào E05/E07 của LAB guide: sau khi nối lại LAN, Agent gửi lại tồn đọng mà Desktop vẫn dùng được. Ghi NOT EXECUTED trong slice.

## 7. Tài liệu

- ARCHITECTURE: projection trạng thái USB, backoff/jitter, ngân sách drain.
- API.md: `503` + `Retry-After` cho route Agent khi quá tải.
- DEVELOPER_GUIDE: cách chạy test tải local và job CI `load`.
- `.codex/HARNESS.md`: thêm job `load` vào bảng job CI.
- Runbook PostgreSQL: dòng V12.
- BLUEPRINT: E23.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/scale-100.md`, chạy gate với các scope ở mục 2, ghi `.codex/handoff/scale-100-candidate.md` kèm số đo trước/sau rồi dừng chờ Claude review.
