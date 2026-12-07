# Plan: sửa các lỗi còn lại trong code hiện có

## 1. Mục tiêu và quyết định Owner

Owner yêu cầu (03/12/2026): những gì review code và tài liệu cũ còn thấy chưa ổn thì giao Codex sửa. Slice này gom các lỗi nhỏ đã kiểm trên source mà chưa nằm trong plan nào khác, cùng retention sự kiện USB. Owner quyết định (03/12/2026): Central tự xóa sự kiện USB cũ theo cùng mức với Hoạt động tệp (30 ngày hoặc 200.000 bản ghi mỗi workspace); dữ liệu hiện có chỉ là dữ liệu test nên được xóa.

Thứ tự: sau slice `scale-100`, trước `file-monitor-helper`.

## 2. Scope

`--scope` được phép:

- `.codex/plans/cleanup-hardening.md`
- `admin-server/src/main/`, `admin-server/src/test/`
- `admin-desktop/src/main/`, `admin-desktop/src/test/`
- `packaging/systemd/usbshield-agent.service`, `packaging/tests/`
- `docs/API.md`, `docs/LAB_ACCEPTANCE_GUIDE.md`, `docs/IT_SETUP_GUIDE.md`, `docs/ADMIN_GUIDE.md`, `docs/ARCHITECTURE.md`

Ngoài scope: schema, wire contract, bố cục, cột và phong cách giao diện. Owner yêu cầu giữ nguyên khung và phong cách giao diện. Mục 3 và 6 chỉ đổi chữ hiển thị trong ô và hộp thoại có sẵn.

Dừng và hỏi Owner nếu một hardening của unit Agent cần thêm quyền hoặc bỏ một bảo vệ đang có.

## 3. Thiết kế

**1. Audit `FAILED` cho request bị từ chối trước khi vào service.**

API.md (mục Audit) ghi Central lưu `FAILED` khi từ chối:

- thao tác policy;
- thao tác slot, vé hoặc credential Agent.

Hiện `WorkspaceAudit.trackRejection` chỉ bắt `ResponseStatusException` trong lambda. Có ba nhóm lỗi xảy ra ngoài lambda hoặc có kiểu exception khác, nên không có dòng audit:

- thiếu body hoặc JSON sai (`HttpMessageNotReadableException`);
- `@PathVariable` sai kiểu, ví dụ `entryId` không phải số (`MethodArgumentTypeMismatchException`);
- `@Valid` sai;
- lỗi ràng buộc DB trong service (`DataIntegrityViolationException`).

Các lỗi này hiện được `ApiExceptionHandler` trả 400/409.

Cách sửa:

- Gắn action audit lên các handler đang dùng `trackRejection`/`recordRejection` bằng một annotation, ví dụ `@AuditedAdminAction("POLICY_ALLOW")`. Danh sách handler:
  - `AdminEndpointWhitelistController.allow` và `revoke`;
  - ba route của `AdminEnrollmentController`;
  - `AdminCredentialController`.
- `ApiExceptionHandler` nhận `HandlerMethod`. Nếu handler có annotation và principal là `AdminIdentity` thì gọi `recordRejection` trước khi trả 400/409.
- `trackRejection` cũng bắt `DataIntegrityViolationException` để ghi `FAILED` rồi ném lại.
- Không ghi trùng hai dòng cho cùng một request (ví dụ đánh dấu bằng request attribute).
- Không ghi với 401/403, đúng như hiện tại.
- Dòng `FAILED` vẫn dùng target `—` và không lưu dữ liệu gửi lên.

**2. Hardening unit Agent** (`packaging/systemd/usbshield-agent.service`).

Hiện unit chỉ có `ProtectSystem=full`, `ProtectHome=read-only` và `NoNewPrivileges=true`. Thêm các mục không đổi quyền Agent đang dùng:

- `PrivateTmp=yes`;
- `ProtectKernelTunables=yes`, `ProtectKernelModules=yes`, `ProtectKernelLogs=yes`, `ProtectControlGroups=yes`;
- `RestrictSUIDSGID=yes`, `RestrictRealtime=yes`, `RestrictNamespaces=yes`;
- `LockPersonality=yes`;
- `CapabilityBoundingSet=` (rỗng);
- `SystemCallArchitectures=native`;
- `RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6 AF_NETLINK`. Java đọc địa chỉ mạng qua netlink; Agent dùng IPC USBGuard và socket Revoke qua `AF_UNIX`.

Không thêm:

- `MemoryDenyWriteExecute`, vì JIT của Java cần bộ nhớ ghi được và chạy được;
- `PrivateDevices`: `/dev` riêng cũng làm `/dev/shm` riêng, mà IPC của USBGuard (`usbguard watch` và lệnh `usbguard`) dùng bộ nhớ chung trong `/dev/shm`. Ghi lý do này thành comment trong unit để slice sau không thêm vào.
- `ProtectProc`, vì Agent cần thông tin tiến trình và phiên đăng nhập.

Slice `file-activity-sync` (sau slice này) cho Agent ghi tệp cờ dưới `/var/lib/usbshield-file-monitor/agent/`. `ProtectSystem=full` vẫn cho ghi ở `/var/lib` và các mục trên không chặn việc đó.

Test:

- Mở rộng `packaging/tests/test-systemd-boot-order.sh` (đã chạy trong job harness) để `systemd-analyze verify` cả unit Agent mới, không cần sửa `ci.yml`.
- Smoke test trên runner, thêm vào `packaging/tests/test-systemd-restart.sh` (slice `boot-installer` đã cho CI chạy script này bằng `sudo`): `systemd-run --wait -p User=nobody` với đúng các thuộc tính hardening trên, chạy `java -version` và một phép thử ngắn mở socket `AF_UNIX` và `AF_NETLINK`. Nếu cần sửa `ci.yml` để chạy bằng `sudo` thì dừng và xin bổ sung scope.
- Ghi điểm `systemd-analyze security usbshield-agent.service` trước và sau vào candidate, nếu runner chạy được.

**3. Desktop không dừng vì chuỗi thời gian lạ.**

- `DesktopController.enforcementText` (khoảng dòng 645) gọi `Instant.parse(result.validUntil())` không có `try`. Server trả chuỗi sai thì màn chi tiết lỗi.
- Đưa phép parse vào hàm của `DesktopLabels`, theo mẫu `time()` đang bắt `DateTimeParseException`. Chuỗi sai thì hiện "Không rõ thời điểm" và coi như bằng chứng đã hết hạn.
- Test với chuỗi sai.

**4. Bộ lọc demo khớp bộ lọc thật.**

- Bộ lọc trong `DemoBackend` của các trang máy trạm, USB, quy tắc và sự kiện (trang audit không có bộ lọc, `DesktopBackend.audit(int page)`) phải theo đúng ngữ nghĩa API.md: trường được tìm, so khớp chính xác hay chứa, khoảng ngày bao gồm hay loại trừ.
- Viết test bảng ngữ nghĩa cho từng bộ lọc, chạy trên `DemoBackend`. Sửa các chỗ demo lệch tài liệu. Nếu tài liệu lệch server thì sửa API.md theo server, không đổi server.

**5. Retention sự kiện USB.**

- Job hằng ngày (dùng `@EnableScheduling` thêm bằng một lớp cấu hình riêng; slice `file-activity-sync` dùng lại lớp này) xóa trong `usb_events`:
  - sự kiện nhận (`received_at`) trước 30 ngày;
  - sự kiện cũ nhất vượt 200.000 mỗi workspace, theo `(received_at, ingest_order)`. Dòng được giữ (mục dưới) tính vào mức 200.000 nhưng không bao giờ bị xóa; khi chỉ còn dòng được giữ thì job dừng, để mỗi lần chạy luôn kết thúc.
- **Luôn giữ sự kiện mới nhất của mỗi cặp (endpoint, `usb_device_id`) khi USB có HASH**, tức dòng `usb_devices` tương ứng có `device_hash IS NOT NULL`, kể cả khi cũ hơn 30 ngày. "Mới nhất" là lớn nhất theo `(received_at, ingest_order)`. Điều kiện kiểm bằng join khóa chính sang `usb_devices`, không cần index mới.
  - Lý do giữ: điều kiện Allow (`EndpointPolicyService.java:64`) yêu cầu USB đã từng được endpoint báo lên; xóa hết sự kiện của cặp đó sẽ làm Allow bị từ chối.
  - Allow cũng từ chối USB không có HASH hợp lệ (`EndpointPolicyService.java:69`), nên giữ sự kiện của USB không có HASH không bảo vệ gì. Mặt khác, `UsbCatalogWriter.observe` tạo một dòng `usb_devices` mới cho mỗi sự kiện của USB không có HASH và không có serial. Nếu giữ cả nhóm này thì mỗi sự kiện như vậy là "mới nhất" của cặp riêng, không bao giờ bị xóa, và bảng tăng không giới hạn.
  - Sự kiện có `usb_device_id` NULL, hoặc của USB không có HASH, bị xóa theo ngày và số lượng như mọi sự kiện khác.
- **Projection `usb_device_states` (V12).** USB không có HASH và không có serial dùng định danh `event:<id>` (view `usb_device_observations`), nên mỗi sự kiện như vậy là một dòng riêng. Truy vấn `LATEST` trước V12 tự bỏ các dòng này khi sự kiện bị xóa. Projection thì giữ mãi, làm trang USB lệch dữ liệu còn lại và bảng tăng không giới hạn. Vì vậy:
  - trong cùng giao dịch với mỗi lô xóa, job xóa dòng `usb_device_states` khớp `(workspace_id, endpoint_id, identity_key)` của đúng các sự kiện vừa xóa. Lấy bộ id bằng `DELETE … RETURNING workspace_id, endpoint_id, id` (hoặc đúng tập id đã chọn cho lô). Dựng `identity_key` bằng cùng biểu thức với view, `CONCAT('event:', CAST(id AS VARCHAR))`. Bộ ba này là khóa chính của bảng, nên không cần thêm index;
  - không đụng dòng `hash:` và `serial:`. Các dòng này giữ quan sát mới nhất của USB, kể cả khi sự kiện gốc đã bị xóa.
  - Giới hạn đã biết, ngoài scope: dòng `usb_devices` của USB không có HASH có thể còn lại sau khi mọi sự kiện của nó bị xóa. Dòng `serial:` trong projection vẫn tham chiếu nó bằng khóa ngoại. Job không xóa `usb_devices`.
- Không bảng nào tham chiếu `usb_events` bằng khóa ngoại (kiểm lại khi làm). Xóa theo lô (ví dụ 5.000 dòng mỗi giao dịch), log số dòng đã xóa. Phần xóa theo ngày và số lượng dùng index V12 `usb_events(workspace_id, received_at, ingest_order)`; phần giữ dòng mới nhất dùng index V12 `(workspace_id, endpoint_id, usb_device_id)`. Không thêm index ngoài V12.
- Ghi chú trong API.md: sự kiện bị xóa thì Agent gửi lại cùng `eventId` sẽ được nhận như mới; outbox Agent không giữ sự kiện lâu tới 30 ngày trong vận hành bình thường.
- Test với `Clock` giả, nạp sự kiện qua `/api/agent/events` khi có thể: xóa đúng theo ngày và theo số lượng, hai workspace độc lập, sự kiện mới nhất của mỗi cặp có HASH được giữ, sự kiện cũ của USB không có HASH (có hoặc không có serial) bị xóa theo ngày, workspace chỉ còn dòng được giữ mà vẫn vượt mức thì job kết thúc, dòng có `usb_device_id` NULL bị xóa theo ngày, Allow vẫn thành công với USB chỉ còn sự kiện cũ. Với projection:
  - dòng `hash:` và `serial:` và kết quả `/device-states` của chúng không đổi;
  - dòng `event:` của sự kiện bị xóa biến mất khỏi bảng, khỏi `/device-states` và khỏi các số đếm của `/dashboard/summary`, còn dòng `event:` của sự kiện còn giữ thì vẫn còn;
  - sau mỗi lần chạy, mọi dòng `event:` đều trỏ tới một sự kiện còn tồn tại cùng workspace và endpoint;
  - xóa lô của workspace A không đụng projection của workspace B.

**6. Tên do Agent hoặc USB báo hiển thị an toàn** (Owner duyệt 06/12/2026).

- Các chuỗi sau do người dùng máy trạm, thiết bị USB hoặc Agent tự đặt:
  - tên USB và serial USB, lấy từ descriptor của thiết bị;
  - hostname, tài khoản Linux, hệ điều hành, `sessionType`/`seat` và `enforcementFailure`, do Agent báo.
- Desktop hiện các chuỗi này nguyên văn. Ký tự đảo chiều chữ như U+202E có thể làm tên hiển thị khác dữ liệu thật. Ký tự định dạng vô hình làm hai tên khác nhau trông giống hệt.
- Lọc ở lớp hiển thị. Server giữ giá trị gốc làm bằng chứng, để tìm kiếm và chống trùng. Danh tính USB vẫn là HASH: chi tiết hiện HASH và ID đầy đủ theo `DESIGN.md`.
- Thay `DesktopLabels.singleLineAuditName` bằng hàm `DesktopLabels.displayName(String)`:
  - `null` trả `null`;
  - bỏ mọi ký tự `\p{Cf}` trừ ZWNJ (U+200C) và ZWJ (U+200D). Nhóm này gồm mọi ký tự điều khiển hướng chữ (U+061C, U+200E, U+200F, U+202A–U+202E, U+2066–U+2069) và các ký tự vô hình như U+200B, U+2060–U+2064, U+FEFF, U+00AD và ký tự tag;
  - sau đó đổi mỗi chuỗi `\p{Cc}`, `\p{Zl}`, `\p{Zp}` liên tiếp thành một khoảng trắng;
  - nếu kết quả rỗng thì nơi gọi dùng fallback hiện có, ví dụ ID máy hoặc "USB chưa có tên (HASH…)" như `auditWorkstation`/`auditUsb`.
- Dùng hàm này ở **mọi nơi** Desktop hiện các chuỗi trên: ô bảng, tooltip, màn chi tiết, tiêu đề dialog, tiêu đề phạm vi máy trạm (`DesktopController` khoảng dòng 271), và hộp xác nhận Allow/Revoke (`deviceIdentity`/`ruleIdentity`). Trang USB không có màn chi tiết, nên hộp xác nhận là nơi admin đọc tên USB trước khi quyết định.
- **Nhãn cảnh báo** (Owner duyệt 06/12/2026, một câu chung cho mọi trường):
  - `DesktopLabels.hasHiddenControls(String s)` trả `s != null && !s.equals(displayName(s))`. Hàm này suy ra từ `displayName`, nên hai hàm không thể lệch nhau.
  - Thêm một helper tĩnh, ví dụ `DesktopLabels.field(String label, String raw)`. Chuyển `lines`/`text` từ `DesktopController` sang `DesktopLabels`, để định dạng `nhãn: giá trị` chỉ có một bản. Helper trả dòng `label: displayName(raw)` qua `lines`. Khi `raw` là `null`, rỗng, hoặc mọi ký tự đều bị lọc, dòng đó là `label: —` như `lines` đang làm. Nếu `hasHiddenControls(raw)` thì helper thêm ngay sau đó dòng `Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay (<label>)`. `<label>` là đúng nhãn của dòng ngay trên, ví dụ "Tên máy" trong tóm tắt máy trạm, "Máy trạm" trong chi tiết sự kiện và audit.
  - Dùng helper cho mọi trường trong danh sách trên, ở các nơi sau:
    - `ruleDetail`, `auditDetail`, `eventDetail`, `endpointSummary`, `enforcementText`;
    - hộp xác nhận `deviceIdentity`/`ruleIdentity`.

    Tách phần tạo chữ của các màn chi tiết này thành hàm tĩnh, để test không cần FX. `endpointSummary` đang gọi `health(e)` và đọc trường `demo`; hàm tĩnh nhận sẵn chuỗi health. Không đổi trường `demo`.
  - Hộp xác nhận Allow/Revoke giữ đúng các dòng hiện có: USB, ID máy trạm, USB ID hoặc Rule ID, HASH. Không thêm dòng Serial.
  - Không có nhãn ở ô bảng, tooltip, tiêu đề dialog và tiêu đề phạm vi máy trạm. Những chỗ này chỉ hiện chuỗi đã lọc.
  - Dòng cảnh báo dùng cùng định dạng `nhãn: giá trị` với các dòng khác. Không thêm màu, biểu tượng hay thành phần mới.
- Dữ liệu, API, bố cục và cột giữ nguyên.
- Test:
  - Test `DesktopLabels` không cần FX:
    - các ký tự U+202E, U+2066, U+200E, U+200F, U+061C, U+200B và U+FEFF bị bỏ;
    - ZWJ và ZWNJ được giữ;
    - xuống dòng thành khoảng trắng;
    - `null` trả `null`;
    - tên chỉ có ký tự bị lọc thì nơi gọi dùng fallback.
  - Test `hasHiddenControls`:
    - chạy toàn bộ tập mẫu của `displayName` và kiểm `hasHiddenControls(s) == !s.equals(displayName(s))`;
    - `true` với U+202E, U+200B, U+FEFF, U+2028 và xuống dòng;
    - `false` với tên thường, tên tiếng Việt dạng tổ hợp (dấu là `Mn`, không phải `Cf`), tên chỉ có thêm ZWJ hoặc ZWNJ, và `null`.
  - Test `deviceIdentity` và `ruleIdentity` với tên chứa U+202E:
    - tên đã được lọc;
    - dòng `Cảnh báo: … (USB)` đứng ngay sau dòng `USB:` và trước dòng `ID máy trạm:`;
    - không có dòng Serial.

    Với tên thường thì không có dòng cảnh báo.
  - Test chữ của từng màn chi tiết trên, mỗi màn có một trường độc hại: dòng cảnh báo đứng ngay sau đúng trường đó.
  - Một test JavaFX mở màn chi tiết của dòng có tên chứa U+202E và kiểm có dòng cảnh báo.
  - Tách các hàm tạo ô bảng đang viết inline trong `reload` thành hàm tĩnh có thể test không cần FX. Kiểm các trang Tổng quan (bảng hoạt động gần đây, dùng chung `eventCells`), Máy trạm, USB, Danh sách cho phép, Sự kiện USB và Nhật ký quản trị: mỗi trang có một dòng mang tên chứa U+202E và ô hiện tên đã lọc.
  - `DesktopViewTest` chỉ chạy trên Windows. Ghi điều này vào candidate.

## 4. Các bước

1. Test server: mỗi route có audit, gửi thiếu body, JSON sai, path sai kiểu, `@Valid` sai và lỗi ràng buộc, thì có đúng một dòng `FAILED`. Với 401/403 thì không có dòng nào. Chạy để thấy test fail.
2. Annotation và handler, `trackRejection` bắt lỗi ràng buộc. Test pass, test audit cũ không đổi.
3. Unit Agent và test `systemd-analyze`.
4. Desktop: hàm parse an toàn và test.
5. Test bảng ngữ nghĩa bộ lọc demo và các sửa.
6. Retention sự kiện USB và test.
7. Hàm hiển thị tên chung và test.
8. Tài liệu.

## 5. Kiểm chứng tự động

- `mvn -B -ntp -f admin-server/pom.xml test` và `mvn -B -ntp -f admin-desktop/pom.xml test` (CI).
- Test `systemd-analyze` trong job harness.
- `python -B admin-desktop/tools/check_design.py` → PASS.
- `python -B .codex/test_guard.py` → OK.

## 6. Nghiệm thu native

Ghi NOT EXECUTED trong slice.

- Thêm vào E22: sau khi cài gói mới, `usbshield-agent` active, heartbeat lên Central, Allow/Revoke hoạt động.
- Thêm vào E22 bước 2: mỗi lần USBGuard khởi động, `usbshield-boot-policy` bỏ các rule `usbshield-managed`, và với `RestartMode=direct` Agent không khởi động lại. Agent chỉ thêm lại rule ở lần kiểm policy kế tiếp (60 s sau lần thành công, `HeartbeatCoordinator`). Cắm sẵn một USB đã Allow và một USB chưa Allow, rồi chạy `sudo systemctl kill -s KILL usbguard`. Khi ba unit đã `active` lại:
  - ghi ngay `sudo usbguard list-rules` (tài khoản đăng nhập không có quyền IPC USBGuard) để thấy rule `usbshield-managed` đã mất. Nếu lần kiểm của Agent chạy trước lệnh này và rule đã có lại, kiểm journal của `usbshield-agent` có lần reconcile sau thời điểm kill, không ghi FAIL;
  - trong khoảng 75 s, `sudo usbguard list-rules` có lại rule `usbshield-managed`;
  - USB đã Allow dùng lại được mà không cần rút ra cắm lại. Nếu phải cắm lại thì ghi FAIL kèm ghi chú;
  - USB chưa Allow vẫn bị chặn.
- Thêm vào E14: gửi request Allow sai từ Desktop thì có dòng `FAILED`.

## 7. Tài liệu

- API.md: ghi rõ dòng `FAILED` gồm cả lỗi body, kiểu tham số, kiểm hợp lệ và ràng buộc dữ liệu. Sửa ngữ nghĩa bộ lọc nếu bước 5 thấy tài liệu lệch server.
- IT_SETUP_GUIDE: nếu đổi unit Agent làm khác bước chẩn đoán, cập nhật lệnh kiểm.
- ADMIN_GUIDE: một câu về dòng `Cảnh báo: Có ký tự điều khiển đã ẩn hoặc thay`. Dòng này nghĩa là máy trạm hoặc USB đã báo chuỗi có ký tự điều khiển, ví dụ để đánh lừa cách hiển thị. Central vẫn lưu giá trị gốc. Danh tính USB là HASH.
- ADMIN_GUIDE và ARCHITECTURE: Central giữ sự kiện USB 30 ngày hoặc 200.000 bản ghi mỗi workspace, luôn giữ lần thấy gần nhất của mỗi USB có HASH trên mỗi máy. ARCHITECTURE thêm: retention xóa cùng lúc dòng `event:` trong `usb_device_states` của sự kiện bị xóa, còn trạng thái của USB có HASH hoặc serial vẫn giữ. Trên Tổng quan, các số đếm USB giảm theo dòng `event:` bị xóa, còn "Sự kiện đã lưu" giảm theo mọi sự kiện bị xóa.

## 8. Bàn giao

- Stage toàn bộ candidate kèm `git rm .codex/plans/cleanup-hardening.md`.
- Chạy gate với các scope ở mục 2.
- Cho reviewer của Codex review theo AGENTS.md.
- Ghi `.codex/handoff/cleanup-hardening-candidate.md`, rồi dừng chờ Claude review.
