# Plan: sửa các lỗi còn lại trong code hiện có

## 1. Mục tiêu và quyết định Owner

Owner yêu cầu (03/12/2026): những gì review code và tài liệu cũ còn thấy chưa ổn thì giao Codex sửa. Slice này gom các lỗi nhỏ đã kiểm trên source mà chưa nằm trong plan nào khác. Không thêm tính năng.

Thứ tự: sau slice `scale-100`, trước `file-monitor-helper`.

## 2. Scope

`--scope` được phép:

- `.codex/plans/cleanup-hardening.md`
- `admin-server/src/main/`, `admin-server/src/test/`
- `admin-desktop/src/main/`, `admin-desktop/src/test/`
- `packaging/systemd/usbshield-agent.service`, `packaging/tests/`
- `docs/API.md`, `docs/LAB_ACCEPTANCE_GUIDE.md`, `docs/IT_SETUP_GUIDE.md`

Ngoài scope: schema, wire contract, giao diện. Owner yêu cầu giữ nguyên khung và phong cách giao diện, nên slice này không đổi bố cục hay cột.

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
- `PrivateDevices` hay `ProtectProc`, vì Agent đọc thông tin USB qua USBGuard và hệ thống.

Slice `file-activity-sync` (sau slice này) cho Agent ghi tệp cờ dưới `/var/lib/usbshield-file-monitor/agent/`. `ProtectSystem=full` vẫn cho ghi ở `/var/lib` và các mục trên không chặn việc đó.

Test:

- `systemd-analyze verify` (dùng cách của `test-systemd-boot-order.sh`).
- Ghi điểm `systemd-analyze security usbshield-agent.service` trước và sau vào candidate, nếu runner chạy được.

**3. Desktop không dừng vì chuỗi thời gian lạ.**

- `DesktopController.enforcementText` (khoảng dòng 645) gọi `Instant.parse(result.validUntil())` không có `try`. Server trả chuỗi sai thì màn chi tiết lỗi.
- Đưa phép parse vào hàm của `DesktopLabels`, theo mẫu `time()` đang bắt `DateTimeParseException`. Chuỗi sai thì hiện "Không rõ thời điểm" và coi như bằng chứng đã hết hạn.
- Test với chuỗi sai.

**4. Bộ lọc demo khớp bộ lọc thật.**

- Mỗi trang danh sách (máy trạm, USB, quy tắc, sự kiện, audit) có bộ lọc trong `DemoBackend` phải theo đúng ngữ nghĩa API.md: trường được tìm, so khớp chính xác hay chứa, khoảng ngày bao gồm hay loại trừ.
- Viết test bảng ngữ nghĩa cho từng bộ lọc, chạy trên `DemoBackend`. Sửa các chỗ demo lệch tài liệu. Nếu tài liệu lệch server thì sửa API.md theo server, không đổi server.

## 4. Các bước

1. Test server: mỗi route có audit, gửi thiếu body, JSON sai, path sai kiểu, `@Valid` sai và lỗi ràng buộc, thì có đúng một dòng `FAILED`. Với 401/403 thì không có dòng nào. Chạy để thấy test fail.
2. Annotation và handler, `trackRejection` bắt lỗi ràng buộc. Test pass, test audit cũ không đổi.
3. Unit Agent và test `systemd-analyze`.
4. Desktop: hàm parse an toàn và test.
5. Test bảng ngữ nghĩa bộ lọc demo và các sửa.
6. Tài liệu.

## 5. Kiểm chứng tự động

- `mvn -B -ntp -f admin-server/pom.xml test` và `mvn -B -ntp -f admin-desktop/pom.xml test` (CI).
- Test `systemd-analyze` trong job harness.
- `python -B admin-desktop/tools/check_design.py` → PASS.
- `python -B .codex/test_guard.py` → OK.

## 6. Nghiệm thu native

Ghi NOT EXECUTED trong slice.

- Thêm vào E22: sau khi cài gói mới, `usbshield-agent` active, heartbeat lên Central, Allow/Revoke hoạt động.
- Thêm vào E14: gửi request Allow sai từ Desktop thì có dòng `FAILED`.

## 7. Tài liệu

- API.md: ghi rõ dòng `FAILED` gồm cả lỗi body, kiểu tham số, kiểm hợp lệ và ràng buộc dữ liệu. Sửa ngữ nghĩa bộ lọc nếu bước 5 thấy tài liệu lệch server.
- IT_SETUP_GUIDE: nếu đổi unit Agent làm khác bước chẩn đoán, cập nhật lệnh kiểm.

## 8. Bàn giao

- Stage toàn bộ candidate kèm `git rm .codex/plans/cleanup-hardening.md`.
- Chạy gate với các scope ở mục 2.
- Cho reviewer của Codex review theo AGENTS.md.
- Ghi `.codex/handoff/cleanup-hardening-candidate.md`, rồi dừng chờ Claude review.
