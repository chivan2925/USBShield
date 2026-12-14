# Kiến trúc

## Runtime hiện tại

![Triển khai Windows Central và Ubuntu Agent với hai listener HTTPS](../diagrams/deployment.svg)

Windows chạy Central Admin Desktop JavaFX, Nginx, Spring Boot và PostgreSQL. Nginx kết thúc TLS trên hai listener. Listener loopback chỉ chuyển tiếp Admin và auth, listener LAN chỉ chuyển tiếp Agent API từ CIDR đã cấp. Backend và PostgreSQL bind loopback. PostgreSQL lưu tài khoản, endpoint, thiết bị, sự kiện, hoạt động tệp USB và danh sách cho phép theo endpoint. Flyway quản lý schema.

Nginx tái sử dụng kết nối HTTP/1.1 tới backend. Central dùng tối đa 20 kết nối PostgreSQL và chờ tối đa 3 giây để lấy một kết nối. Khi pool cạn, Agent API trả HTTP 503 kèm `Retry-After`.

Ubuntu chạy USBGuard và Agent systemd dưới tài khoản dịch vụ `usbshield`. USBGuard quyết định trên thiết bị bằng rules đã nạp. Agent dùng gateway để quan sát, quản lý allow rules theo HASH và kiểm tra rules sau reconcile. Tách gateway khỏi đồng bộ HTTP để test được contract và failure path bằng test double. Helper trong phiên desktop nhận thông báo qua Unix socket local. Việc không có phiên phù hợp hoặc thông báo lỗi có thể làm mất thông báo desktop trong khi USBGuard vẫn xử lý thiết bị.

Khi Ubuntu boot, systemd xếp thứ tự `usbguard.service` → `usbshield-revoke.socket` → `usbshield-agent.service`.

| Ranh giới | Hành vi source |
| --- | --- |
| LAN → Central | HTTPS tại IP LAN của Nginx. CIDR được cấp chỉ gọi được Agent API. |
| Desktop → Server | HTTPS qua `127.0.0.1` và CA đã provision. JavaFX chuyển HTTP sang luồng nền và giữ session trong bộ nhớ. Spring Security xác minh session, CSRF và workspace của principal. |
| Tạo tài khoản → Windows Central | Trang đăng nhập mở form sau khi Windows xác nhận quyền quản trị. Helper gọi profile bảo trì non-web. Server tạo tài khoản, workspace và audit trong một transaction. |
| Agent → Server | Enrollment v2 dùng vé theo slot đã gắn installation ID. Các request sau claim dùng credential riêng của endpoint. Central kiểm workspace, endpoint và generation trước khi đọc hoặc ghi trạng thái Agent. |
| Agent → USBGuard | IPC ACL riêng cho service account. Daemon áp dụng rules local. Helper Allow/Revoke có Unix socket riêng và quyền hẹp: chặn một HASH, hoặc mở một HASH đã có managed allow rule. |
| Agent → notifier | IPC local cho thông báo đến desktop user. Active session là attribution tốt nhất có thể, có thể là `UNKNOWN`. |

## USB insert, enforcement và sự kiện

![USBGuard quyết định, Agent quan sát, chuyển sự kiện qua outbox và gửi notifier cho phiên phù hợp](../diagrams/usb-insert.svg)

USBGuard cho thiết bị không có interface Mass Storage đi qua base allow rule. Thiết bị storage dùng managed allow rule theo HASH hoặc rơi vào mặc định block. `UsbGuardEventListener` kết hợp presence và policy event. Khi tín hiệu watch thiếu hoặc mất, listener có đường recovery qua snapshot IPC. `EventSenderService` ghi sự kiện vào outbox. Server xác thực endpoint và xử lý retry theo `eventId`. Khi LAN gián đoạn, USBGuard tiếp tục dùng rules local và Agent giữ sự kiện trong giới hạn outbox. Khi phục hồi kết nối, heartbeat yêu cầu worker gửi lại outbox. Worker giữ thứ tự gửi, chạy riêng với heartbeat và pull policy. Agent chỉ đánh dấu giao sự kiện khi Central trả HTTP 200. Sự kiện bị từ chối vĩnh viễn (400 khác lỗi lệch giờ, 409, 413, 422), JSON hỏng hoặc thuộc endpoint khác được chuyển vào `quarantine/`. Sự kiện bị từ chối vì thời điểm vượt trước giờ Central được giữ lại để gửi lại. Khi hết quota, outbox từ chối sự kiện mới. Luồng live watch thử gửi thông báo sau khi ghi sự kiện liên quan vào outbox, với điều kiện Mass Storage bị block/reject, có phiên được resolve và IPC còn dùng được.

Mỗi lượt gửi bù xử lý tối đa 200 sự kiện và gửi tối đa 1 MiB JSON. Phần còn lại đợi heartbeat kế tiếp. Sự kiện riêng lẻ vượt giới hạn HTTP 1 MiB vẫn được lưu nguyên bản trong `quarantine/`.

## Admin Allow, Revoke và đồng bộ policy

Central duy trì `usb_device_states` theo workspace, endpoint và định danh USB. Khi nhận sự kiện hợp lệ, Central ghi sự kiện và cập nhật quan sát mới nhất trong cùng giao dịch, theo thời điểm sự kiện rồi đến thứ tự ingest. Trang thiết bị và số đếm trạng thái trên tổng quan đọc projection. Tên máy tiếp tục lấy từ sự kiện hoặc hostname hiện tại của endpoint.

Job retention hằng ngày xóa sự kiện USB nhận quá 30 ngày hoặc vượt 200.000 bản ghi mỗi workspace, theo thứ tự `(received_at, ingest_order)`. Lần nhận mới nhất của mỗi USB có HASH trên mỗi máy luôn được giữ để Central còn bằng chứng đã từng thấy USB khi xét Allow. Những dòng được giữ vẫn tính vào giới hạn và có thể vượt giới hạn nếu workspace chỉ còn các dòng này.

Mỗi lô xóa đồng thời các dòng `event:` tương ứng trong `usb_device_states`. Projection giữ các dòng `hash:` và `serial:` kể cả khi sự kiện gốc bị xóa. Trên **Tổng quan**, số đếm USB giảm theo các dòng `event:` bị xóa. **Sự kiện đã lưu** giảm theo các sự kiện thuộc danh sách Admin bị xóa.

![Admin cập nhật policy, Agent reconcile rules, gửi ACK và báo kết quả Revoke riêng](../diagrams/policy-sync.svg)

Mỗi Allow/Revoke thực sự đổi quyền ghi actor, endpoint, HASH, revision và lý do vào `admin_audit` cùng giao dịch cập nhật policy. Central ghi kết quả từ chối vào audit ở các luồng Admin hỗ trợ. ACK và biên nhận Revoke thuộc phía Agent. Desktop hiện **Đã cắm · Bị chặn** từ quyết định USBGuard đã ghi. Sự kiện rút giữ dữ liệu gốc ở API và hiện `—` ở cột quyết định trong Desktop.

- Allow chỉ nhận HASH hợp lệ mà endpoint đã báo. Revoke tắt mục whitelist và ghi obligation theo đúng workspace và endpoint trong cùng giao dịch. Allow lại kết thúc obligation. Server chỉ tăng desired version khi có thay đổi thật.
- Agent heartbeat gửi version local và health, rồi pull snapshot khi version đổi hoặc đến kỳ kiểm tra. Agent kiểm JSON, whitelist và obligation, rồi lưu checkpoint của revision cùng digest trước khi reconcile USBGuard.
- Heartbeat đầu tiên lệch ngẫu nhiên 0–5 giây. Khi đăng ký hoặc gửi heartbeat thất bại liên tiếp, Agent chọn ngẫu nhiên từ 0 đến mức trần 5, 10, 20, 40 rồi 60 giây. Sau khi kết nối thành công, Agent trở lại nhịp mặc định 5 giây. Agent dùng thời gian chờ do Central chỉ định qua `Retry-After`, tối đa 60 giây. Đồng bộ policy có worker riêng. Heartbeat và khôi phục watch dùng pool lịch hai luồng.
- Agent từ chối: heartbeat lùi dưới mốc đã biết trong phiên, pull thấp hơn revision đã yêu cầu, snapshot cùng revision nhưng đổi HASH hoặc obligation, và mất contract đã kích hoạt. Checkpoint giữ các ràng buộc này qua restart, kể cả khi lần reconcile trước chưa xong.

Central ghi biên nhận thao tác cùng transaction và kiểm revision kỳ vọng dưới khóa endpoint. Agent kiểm revision mới nhất tại bước công bố checkpoint đã ghi tạm và tại mỗi lệnh đổi managed rule. Khi revision mới đến giữa lúc reconcile, Agent hủy lần reconcile cũ, gỡ các Allow vừa thử thêm và giữ lại ACK. Agent có thể khôi phục checkpoint đã công bố khi mất LAN hoặc khi Central trả revision thấp hay snapshot bị từ chối, sau đó kéo lại policy để gửi ACK hoặc lấy cửa sổ báo cáo bằng chứng mới. Agent kiểm lại bằng chứng Revoke sau khi khởi động, đổi đăng ký, nối lại Central, mất watch, cắm lại cùng HASH, đổi cửa sổ quan sát hoặc khi lần trước chưa có kết quả thành công.

Fence của revision tiếp tục bảo vệ đường mở USB đang cắm sau ACK. Agent kiểm lại sau `listDevices()`, ngay trước khi gọi helper và sau khi helper trả về. Khi revision đã bị thay thế, Agent giữ lượt Allow đã lưu cho lần đồng bộ sau và dừng phát bằng chứng `POLICY_ALLOW_VERIFIED` cho lượt đó. Heartbeat vẫn có thể công bố revision mới vì lời gọi helper nằm ngoài `publicationLock`. Khoảng hở còn lại bắt đầu sau lần kiểm trước khi gọi và kéo dài trong lượt gọi helper đang chạy (timeout 8 giây). USB có thể đã mở trong khoảng này. Lần đồng bộ kế tiếp trên cùng worker xử lý revision mới qua đường Revoke hiện có.

Sau khi kiểm tra rules, Agent lưu applied version và pending ACK trước khi gửi ACK. Pending ACK chỉ được xóa khi nhận HTTP 2xx. Lần thử tiếp theo đi qua pull và reconcile mới. Khi endpoint mất LAN, desired version có thể đi trước applied version. ACK xác nhận revision rules đã áp dụng. Central ghi **Áp dụng Allow** hoặc **Áp dụng Revoke** một lần cho từng thay đổi còn hiệu lực trong revision được ACK.

Sau khi Central hỗ trợ tính năng xác nhận ACK đúng revision mong muốn, Agent có thể yêu cầu helper mở quyền cho USB lưu trữ đang Block và có HASH trong whitelist hiện hành. Helper kiểm quy tắc Allow do USBShield quản lý, yêu cầu đúng một instance phù hợp và đối chiếu kết nối USBGuard với Linux. Sau khi cấp quyền, helper kiểm `authorized=1` và thiết bị khối thuộc đúng instance. Agent lưu thao tác chờ trước khi gọi helper và giữ nguyên ID cùng thời điểm quan sát native khi gửi lại bằng chứng qua outbox. Mỗi chu kỳ chỉ xử lý một thiết bị và luân phiên các thiết bị còn chờ. Central dùng bằng chứng này để tính trạng thái trên trang **USB**. Quy tắc Allow đã áp dụng cũng dùng được cho lần cắm tiếp theo nếu USB vắng mặt hoặc cần cắm lại.

Sau khi lưu applied rules, Agent gọi [AttachedStorageRevoke](../client-agent/src/main/java/com/group/usbshield/agent/usbguard/AttachedStorageRevoke.java) theo danh sách Revoke của snapshot. Agent chặn cục bộ và lưu kết quả cùng sequence trước khi gửi. Khi có nhiều yêu cầu, Agent gửi báo cáo đầu tiên đã lưu trên luồng nền trong lúc tiếp tục kiểm USB còn lại. Khi hết cửa sổ hoặc mất LAN, Agent ưu tiên các kết quả còn chờ ở lần pull tiếp theo. Agent quan sát lại trước khi gửi và giữ receipt cũ nếu bằng chứng và cửa sổ trùng nhau. Allow mới bỏ yêu cầu cũ. Central lưu bản nhận mới nhất theo yêu cầu và credential generation để tra cứu từ **Nhật ký quản trị**. Central lấy tên phiên Linux trong sự kiện áp dụng mới từ ACK. Bản ghi thiếu tên hiển thị **Chưa xác định**. Audit lưu riêng tài khoản USBShield đã yêu cầu thao tác.

Nếu reconcile rules thất bại sau khi Agent đã xác thực và lưu checkpoint của snapshot, Agent vẫn thử chặn cục bộ theo các yêu cầu Revoke trong checkpoint. Central tiếp tục thấy revision cũ. ACK và báo cáo thực thi chờ lần đồng bộ có thể kiểm tra lại rules.

Gói Agent R1 bật Allow/Revoke native (`native-revoke-enabled: true` trong cấu hình gói) trên cấu hình Ubuntu 24.04 amd64 được hỗ trợ. Cấu hình mặc định khi chạy từ source để giá trị này `false`. Agent gửi một HASH tới helper riêng qua Unix socket. Helper xác thực UID của Agent và danh tính tiến trình USBGuard, chọn Mass Storage trên cùng kết nối rồi xác minh lại định danh, `authorized=0` và việc các block device dưới đúng node USB đã biến mất. systemd chạy USBGuard foreground để PID tạo listener khớp `MainPID`. Helper dùng tài khoản riêng và ACL chỉ cho thao tác cần thiết. Khi backend vắng hoặc không qua xác thực, Central nhận `FAILED/BACKEND_UNAVAILABLE`. [Cấu hình và kiểm thử lab](LAB_ACCEPTANCE_GUIDE.md#helper-revoke-trên-ubuntu)

## Helper theo dõi tệp USB

[Sơ đồ luồng hoạt động tệp, cờ theo dõi và nguyên nhân gián đoạn](../diagrams/file-monitor.svg)

Gói Agent chạy `usbshield-file-monitor` như một dịch vụ riêng trên Ubuntu. Helper gắn mark fanotify lên USB Mass Storage dùng `ntfs3`, quan sát metadata và ghi JSON Lines vào hàng đợi riêng. Quyền duyệt thiết bị và áp dụng quy tắc vẫn thuộc Agent và USBGuard.

Để suy luận đường dẫn trên máy, helper đánh dấu tạm thời filesystem chứa `/home` và ghép sự kiện theo tiến trình. Phạm vi gồm `/home/<user>`, cùng `/tmp` và `/var/tmp` nếu cùng filesystem với `/home`.

Helper ghi JSON Lines vào queue bền vững. Sau heartbeat thành công, một worker riêng của Agent đọc các dòng đã kết thúc bằng LF, bổ sung HASH và nguyên nhân nếu có bằng chứng, rồi gửi lô về Central. Worker ghi cursor bằng rename nguyên tử sau khi Central trả kết quả của lô. Central dùng khóa receipt theo workspace, endpoint và event ID để chống trùng, gộp START/FINISH theo transfer ID và gộp tệp con theo tóm tắt thư mục. Tên USB được tra theo HASH lúc Admin đọc, kể cả khi catalog xuất hiện sau hoạt động tệp. [Hợp đồng helper](../packaging/file-monitor/README.md)

Admin đặt cờ theo máy trạm, mặc định bật. Chỉ thay đổi cờ mới tăng desired revision. Agent lưu cờ cùng checkpoint và ghi tệp `agent/enabled` trước heartbeat đầu tiên khi khởi động, khi phục hồi offline và trước ACK. Khi heartbeat đã công bố revision mới hơn, các đường đồng bộ và phục hồi bỏ qua rename cờ của revision cũ. Checkpoint cũ được nhận cờ lần đầu ở cùng revision. Khi cờ đã biết, cùng revision phải giữ nguyên cờ và các snapshot sau phải có cờ. Heartbeat báo kết quả ghi riêng với ACK. Với máy chưa có checkpoint, helper chỉ dùng quy tắc khởi động của chính nó.

Agent khớp theo cổng, VID:PID và serial. Khi USB đã rút, HASH của START có thể nối với FINISH qua transfer ID. Nhật ký nguyên nhân giữ tối đa 256 mục trong 10 phút. Mục rút USB chỉ đến từ Remove tường minh. Với Revoke, Agent lấy tối đa một snapshot sau lượt block, chỉ từ kết quả `CONFIRMED`, trên worker riêng để report và ACK không chờ CLI. Agent bỏ kết quả cho lần kết nối đã đổi khi phát hiện Insert, Remove, mất watch hoặc HASH không còn được theo dõi. `agentCause` chỉ bổ sung cho `INTERRUPTED/UNKNOWN` khi cửa sổ thời gian và định danh khớp.

Khởi động lại Agent làm mất bảng transfer ID và nhật ký nguyên nhân. Mất LAN hơn 10 phút, mất quan sát hoặc USB đã rút khi gửi bù có thể làm thiếu HASH và nguyên nhân. Nếu FINISH được gửi trước khi có mục Revoke thì nguyên nhân giữ trạng thái chưa rõ. Cơ chế phát hiện thay đổi lần kết nối phụ thuộc vào thông tin Agent đã nhận từ USBGuard. Serial có escape từ USBGuard có thể không khớp serial thô của helper. Đồng hồ máy trạm lệch có thể đổi thứ tự theo thời điểm quan sát.

Central dọn hoạt động tệp theo thời điểm nhận, giữ tối đa 30 ngày và 200.000 dòng mỗi workspace. Receipt hết hạn sau 30 ngày. Luồng trên máy được kiểm riêng với USB thật trong E21.

Tiến độ đi qua ảnh chụp ở `/run` và worker Agent riêng. Central thay thế ảnh chụp theo workspace và máy trạm, giới hạn 64 mục mỗi máy trên tối đa 200 máy dùng chung cho mọi workspace. Bản ghi kết thúc xóa mục cùng UUID sau commit. Desktop ghép ảnh chụp và lịch sử bằng máy trạm cùng UUID. Ảnh chụp hết hạn sau 30 giây và mất khi Central khởi động lại.

## Quyết định v2.5

[Blueprint](../BLUEPRINT.md) lưu phạm vi sản phẩm, các quyết định Owner và ma trận nghiệm thu. [Hướng dẫn IT](IT_SETUP_GUIDE.md) mô tả bộ cài Central, triển khai Agent và bảo trì.

### Quyết định kiến trúc

- [Workspace, enrollment và chuyển đổi dữ liệu](adr/0001-workspace-enrollment.md)
- [Policy versioning và xác nhận Revoke](adr/0002-policy-sync-revoke.md)
- [Central Desktop và cài đặt Windows](adr/0004-desktop-windows-installation.md)
- [Theo dõi hoạt động tệp trên USB](adr/0005-usb-file-activity.md)

ADR 0003 thuộc pilot theo dõi tệp bằng Linux Audit, đã gỡ cùng migration V10. ADR 0005 thay hướng đó.
