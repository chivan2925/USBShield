# Kiến trúc

## Runtime hiện tại

Windows chạy Central Admin Desktop JavaFX, Nginx, Spring Boot và PostgreSQL. Nginx kết thúc TLS trên hai listener. Listener loopback chỉ chuyển tiếp Admin và auth, listener LAN chỉ chuyển tiếp Agent API từ CIDR đã cấp. Backend và PostgreSQL bind loopback. PostgreSQL lưu tài khoản, endpoint, thiết bị, sự kiện và danh sách cho phép theo endpoint. Flyway quản lý schema.

Ubuntu chạy USBGuard và Agent systemd dưới tài khoản dịch vụ `usbshield`. USBGuard quyết định trên thiết bị bằng rules đã nạp. Agent dùng gateway để quan sát, quản lý allow rules theo HASH và kiểm tra rules sau reconcile. Tách gateway khỏi đồng bộ HTTP để test được contract và failure path bằng test double. Helper trong phiên desktop nhận thông báo qua Unix socket local. Việc không có phiên phù hợp hoặc thông báo lỗi có thể làm mất thông báo desktop trong khi USBGuard vẫn xử lý thiết bị.

| Ranh giới | Hành vi source |
| --- | --- |
| LAN → Central | HTTPS tại IP LAN của Nginx. CIDR được cấp chỉ gọi được Agent API. |
| Desktop → Server | HTTPS qua `127.0.0.1` và CA đã provision. JavaFX chuyển HTTP sang luồng nền và giữ session trong bộ nhớ. Spring Security xác minh session, CSRF và workspace của principal. |
| Agent → Server | Enrollment v2 dùng vé theo slot đã gắn installation ID. Các request sau claim dùng credential riêng của endpoint. Central kiểm workspace, endpoint và generation trước khi đọc hoặc ghi trạng thái Agent. |
| Agent → USBGuard | IPC ACL riêng cho service account. Daemon áp dụng rules local. |
| Agent → notifier | IPC local cho thông báo đến desktop user. Active session là attribution tốt nhất có thể, có thể là `UNKNOWN`. |

## USB insert, enforcement và sự kiện

![USBGuard quyết định, Agent quan sát, chuyển sự kiện qua outbox và gửi notifier cho phiên phù hợp](../diagrams/usb-insert.svg)

USBGuard cho thiết bị không có interface Mass Storage đi qua base allow rule. Thiết bị storage dùng managed allow rule theo HASH hoặc rơi vào mặc định block. `UsbGuardEventListener` kết hợp presence và policy event. Khi tín hiệu watch thiếu hoặc mất, listener có đường recovery qua snapshot IPC. `EventSenderService` ghi sự kiện vào outbox. Server xác thực endpoint và xử lý retry theo `eventId`. Khi LAN gián đoạn, USBGuard tiếp tục dùng rules local và Agent giữ sự kiện trong giới hạn outbox. Khi phục hồi kết nối, heartbeat cycle gọi drain. Luồng live watch thử gửi thông báo sau khi ghi sự kiện liên quan vào outbox, với điều kiện Mass Storage bị block/reject, có phiên được resolve và IPC còn dùng được.

## Admin Allow, Revoke và đồng bộ policy

![Admin cập nhật policy, Agent reconcile rules, gửi ACK và báo kết quả Revoke riêng](../diagrams/policy-sync.svg)

Mỗi Allow/Revoke thực sự đổi quyền ghi actor, endpoint, HASH, revision và lý do vào `admin_audit` cùng giao dịch cập nhật policy. Sự kiện USB bị Block hiển thị mã lý do mặc định, suy ra khi đọc từ quyết định Agent đã ghi.

Allow được xác thực theo endpoint đã báo thiết bị và HASH hợp lệ. Revoke tắt mục whitelist và ghi obligation theo đúng workspace và endpoint trong cùng giao dịch. Allow lại kết thúc obligation. Server tăng desired version khi thực sự thay đổi. Agent heartbeat gửi version local và health, rồi pull snapshot khi version đổi hoặc đến kỳ kiểm tra. Agent kiểm JSON, whitelist và obligation được thương lượng, rồi lưu checkpoint của revision cùng digest trước khi reconcile USBGuard. Agent từ chối heartbeat lùi dưới mốc đã biết trong phiên, pull thấp hơn revision đã yêu cầu, snapshot cùng revision đổi HASH hoặc obligation, và việc mất contract đã kích hoạt. Checkpoint vẫn giữ các ràng buộc qua restart, kể cả khi lần reconcile trước chưa xong.

Sau khi kiểm tra rules, Agent lưu applied version và pending ACK trước khi gửi ACK. Pending ACK chỉ được xóa khi nhận HTTP 2xx. Lần thử tiếp theo đi qua pull và reconcile mới. Khi endpoint mất LAN, desired version có thể đi trước applied version. Hành vi hiện tại cần rút/cắm lại để kiểm tra Allow/Revoke trên thiết bị đang cắm. ACK xác nhận revision rules đã áp dụng.

Sau khi lưu applied rules, Agent gọi [AttachedStorageRevoke](../client-agent/src/main/java/com/group/usbshield/agent/usbguard/AttachedStorageRevoke.java) theo danh sách Revoke của snapshot. Agent lưu từng kết quả và sequence trước khi gửi. Khi hết cửa sổ hoặc mất LAN, Agent ưu tiên các kết quả còn chờ ở lần pull tiếp theo. Agent quan sát lại trước khi gửi và giữ receipt cũ nếu bằng chứng và cửa sổ trùng nhau. Allow mới bỏ yêu cầu cũ. Central lưu bản nhận mới nhất theo yêu cầu và credential generation.

Adapter Ubuntu dành cho lab gửi một HASH tới helper riêng qua Unix socket. Helper xác thực UID của Agent, chọn Mass Storage trên một kết nối USBGuard và xác minh lại định danh, `authorized=0` và các block device dưới đúng node USB. Helper chạy bằng tài khoản riêng với ACL USBGuard cho thao tác thiết bị. Bản mặc định tắt đường native và báo `FAILED/BACKEND_UNAVAILABLE`. Điều kiện bật và các ca nghiệm thu nằm trong [hướng dẫn lab](LAB_ACCEPTANCE_GUIDE.md).

## Mục tiêu v2.5

[Blueprint](../BLUEPRINT.md) quy định vận hành không cần Internet khi LAN còn và giữ policy/outbox local khi mất LAN. Revoke mục tiêu chặn USB đang cắm khi Agent nhận và thực thi policy, với kết quả actual block riêng và retry khi lỗi. Allow mục tiêu vẫn cần rút/cắm lại. File monitoring và lifecycle cài đặt phát hành thuộc các slice sau.

### Quyết định kiến trúc

- [Workspace, enrollment và chuyển đổi dữ liệu](adr/0001-workspace-enrollment.md)
- [Policy versioning và xác nhận Revoke](adr/0002-policy-sync-revoke.md)
- [Quan sát file USB và giới hạn dữ liệu](adr/0003-file-observation-privacy.md)
- [Central Desktop và cài đặt Windows](adr/0004-desktop-windows-installation.md)
