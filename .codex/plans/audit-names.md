# Plan: tên máy trạm và tên USB trong Nhật ký quản trị

## 1. Mục tiêu và quyết định Owner

Trang **Nhật ký quản trị** hiện cột **Máy trạm** là ID endpoint và cột **USB / Đối tượng** là HASH hoặc `targetId`. Owner quyết định (03/12/2026): hiện **tên hiện tại** của máy trạm và USB, lấy bằng JOIN lúc đọc, và giữ ID/HASH đầy đủ trong màn hình chi tiết. Không lưu tên lịch sử, không đổi schema.

Thứ tự: sau slice `boot-installer`.

## 2. Scope

`--scope` được phép:

- `.codex/plans/audit-names.md`
- `admin-server/src/main/java/com/group/usbshield/server/auth/`
- `admin-server/src/test/java/com/group/usbshield/server/`
- `admin-desktop/src/main/java/com/group/usbshield/desktop/`
- `admin-desktop/src/test/java/com/group/usbshield/desktop/`
- `docs/API.md`, `docs/ADMIN_GUIDE.md`, `docs/LAB_ACCEPTANCE_GUIDE.md`

Không đổi schema hoặc migration, quyền, route mới, cột ngoài trang audit. Dừng nếu cần thêm bộ lọc audit (việc này thuộc slice khác).

## 3. Thiết kế

**Server.** `AdminAuditController` (`auth/AdminAuditController.java`). Tách truy vấn đọc sang lớp `AdminAuditQuery` (`@Repository`, cùng package) để controller chỉ kiểm tham số và gọi query; giữ `@Transactional(readOnly = true, isolation = REPEATABLE_READ)`.

- `AuditRow` thêm `endpointName` và `deviceName` ở cuối record. Giữ `endpointId`, `deviceHash`, `targetId`.
- Dòng policy (`POLICY_ALLOW`, `POLICY_REVOKE`): alias `ep` hiện có đã join `endpoints` theo `(workspace_id, endpoint_id)`. Lấy `ep.hostname`.
- Dòng slot, vé, credential (`ENDPOINT_SLOT_CREATED`, `ENROLLMENT_TICKET_ISSUED`, `ENDPOINT_CREDENTIAL_REVOKED`): V9 bắt `endpoint_id` NULL, ID nằm ở `target_id`. Thêm alias riêng `LEFT JOIN endpoints tgt ON tgt.workspace_id = audit.workspace_id AND tgt.endpoint_id = audit.target_id AND audit.action IN (...)`. Không dùng lại `ep` vì `currentAppliedRevision` chỉ thuộc dòng policy. Trả `endpointName = COALESCE(ep.hostname, tgt.hostname)` và `endpointId` của dòng này vẫn là NULL như hiện tại; Desktop dùng `targetId` làm fallback.
- USB: `LEFT JOIN usb_devices d ON d.workspace_id = audit.workspace_id AND d.device_hash = audit.device_hash`. `uk_device_workspace_hash` (V3:29) bảo đảm tối đa một dòng. `deviceName = d.device_name`, NULL nếu thiếu. Không thay bằng "USB chưa có tên" ở server; Desktop quyết định nhãn.
- Mọi điều kiện join có `workspace_id`. `WHERE audit.workspace_id = ?` giữ trước ORDER/LIMIT. Dòng `FAILED` có target `—` giữ NULL tên.
- Tên là tên hiện tại: `hostname` có thể đổi khi đăng ký lại hoặc heartbeat.

**Desktop.** **Giao diện (Owner 03/12/2026):** giữ nguyên khung, bố cục và phong cách hiện có theo `admin-desktop/DESIGN.md`. Chỉ đổi số cột và nội dung từng cột như plan này nêu; không thêm kiểu thành phần, màu, font hay bố cục mới.

- `CentralData.Audit`: thêm `endpointName`, `deviceName`. JSON reader bỏ qua trường lạ nên tương thích Central cũ.
- `DesktopController` cột audit (khoảng dòng 383-385): **Máy trạm** = `endpointName`, nếu thiếu dùng `endpointId`, rồi `targetId` với ba action endpoint, rồi `—`. Cột USB đổi tiêu đề thành **USB**: `deviceName`, nếu thiếu dùng nhãn "USB chưa có tên" kèm HASH rút gọn, nếu không có HASH dùng `—`. `DesktopLabels` chưa có nhãn này (hiện chỉ server có, `AdminScalabilityController.java:120`): thêm hằng và hàm định dạng vào `DesktopLabels`, cùng chữ với server. Dòng không liên quan USB hiện `—` thay vì `targetId`.
- `auditDetail` (khoảng dòng 525-548): luôn hiện **Máy trạm** (tên) và **ID máy trạm** đầy đủ khi có, **USB** (tên) và **HASH** đầy đủ khi có. Đổi nhãn "Đối tượng" thành "Mã đối tượng" và chỉ hiện khi khác ID máy trạm và HASH.
- Đặt logic chọn nhãn trong một hàm tĩnh của `DesktopLabels` (ví dụ `auditWorkstation(Audit)`, `auditUsb(Audit)`) để test không cần FX.
- `DemoBackend` (khoảng dòng 109-117, 229-239): điền tên từ `account.endpoints` và `account.devices` theo ID/HASH. Thêm một dòng demo thiếu tên để thấy fallback.

## 4. Các bước

1. Test server trong `ServerApiIntegrationTest` (hoặc lớp test audit mới): hai workspace có cùng HASH với `device_name` khác nhau và endpoint khác tên. Mỗi Admin chỉ thấy tên của workspace mình. Dòng slot/vé/credential có `endpointName`. Dòng FAILED không có tên. Test fail trước khi sửa.
2. Tách `AdminAuditQuery`, thêm JOIN và trường. Test bước 1 pass, test audit cũ không đổi.
3. Test `CentralClientTest`: fixture có và không có hai trường mới đều parse được.
4. Test `DesktopLabels` cho các fallback. Test `DesktopViewTest` (khoảng dòng 255-265): ô hiện tên máy và tên USB của demo, dòng thiếu tên hiện fallback, chi tiết chứa HASH đầy đủ. `DemoBackendTest` kiểm hai trường.
5. Sửa `CentralData`, `DesktopController`, `DesktopLabels`, `DemoBackend`.
6. Tài liệu.

## 5. Kiểm chứng tự động

- `mvn -B -ntp -f admin-server/pom.xml test` với PostgreSQL test (CI job Server).
- `mvn -B -ntp -f admin-desktop/pom.xml test` (CI job Desktop, Windows).
- `python -B admin-desktop/tools/check_design.py` → PASS.

## 6. Nghiệm thu native

Thêm vào E14 của LAB guide: trong Nhật ký quản trị, cột Máy trạm và USB hiện tên. Đổi tên máy (đăng ký lại) thì dòng cũ hiện tên mới. Chi tiết dòng hiện ID và HASH đầy đủ. Ghi NOT EXECUTED trong slice.

## 7. Tài liệu

- `docs/API.md` dòng Audit Admin: thêm `endpointName`, `deviceName` là tên hiện tại, có thể null.
- `docs/ADMIN_GUIDE.md` mục Nhật ký quản trị: cột Máy trạm và USB hiện tên hiện tại; chi tiết có ID và HASH.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/audit-names.md`, chạy gate với các scope ở mục 2, ghi `.codex/handoff/audit-names-candidate.md` rồi dừng chờ Claude review.
