# repo-review-fixes — sửa sau review toàn repo trước PR

## 1. Mục tiêu và quyết định Owner

Owner yêu cầu (07/12/2026) review toàn bộ `admin-desktop/`, `admin-server/`, `client-agent/`, `packaging/`, `diagrams/`, `docs/` và Markdown của repo, rồi sửa trước khi tạo PR `vinhkhang` → `main`. Năm reviewer read-only đọc HEAD `cdb4485`. Có một MAJOR (cache quota outbox) và hai minor ở gói `.deb`. Còn lại là các chỗ tài liệu lệch với code. Slice này sửa đúng các mục đó.

Quyết định Owner 07/12/2026:
- Sửa cache quota outbox, hai lỗi `.deb` và mọi mục tài liệu ở §3.4.
- Thêm thông báo thành công sau Allow, Revoke, bật/tắt theo dõi tệp và thu hồi thông tin xác thực Agent. Dùng nhãn `#notice` hiện có, không thêm phần tử giao diện.
- Ghi chú trong hướng dẫn nghiệm thu rằng tiến độ live chỉ cập nhật khi cửa sổ Desktop đang được chọn.
- Ghi rõ phạm vi "một việc" của revoke helper khi có cả `REVOKE1` và `ALLOW1`.
- Không làm: chống dò tài khoản đăng nhập, các nit còn lại của review.

## 2. Scope

Thứ tự: làm sau `cdb4485`. Baseline là HEAD `vinhkhang` lúc Codex bắt đầu, khi plan này đã có trên nhánh.

Scope gate (mỗi dòng là một `--scope`):
- `.codex/plans/repo-review-fixes.md`
- `client-agent/src/main/java/com/group/usbshield/agent/outbox/`
- `client-agent/src/test/java/com/group/usbshield/agent/outbox/`
- `packaging/agent-deb/DEBIAN/`
- `packaging/tests/`
- `admin-desktop/src/main/`
- `admin-desktop/src/test/`
- `docs/`
- `BLUEPRINT.md`

Không được:
- đổi admin-server, schema, migration, dependency, quyền unit hay ACL USBGuard;
- đổi bố cục, cột hay CSS của Desktop;
- đổi hành vi `remove` hiện có của `prerm` (kiểm USB đã Allow, gỡ managed grant, gỡ ACL).

Stop gate:
- Sửa cache outbox mà `OutboxUsageCacheRegressionTest` hoặc `OutboxSpoolServiceTest` phải đổi assertion hiện có thì dừng và báo.
- Sửa `prerm` cần đổi thứ tự dừng Agent hoặc cách gỡ grant thì dừng và báo.

## 3. Thiết kế

### 3.1 Cache quota outbox (MAJOR)

`OutboxSpoolService.spool()` (`:137`, `synchronized`) nhớ `cachedUsage` và mtime thư mục (`:181-183`). `currentUsage()` (`:220-233`) chỉ quét lại khi mtime đổi. `drainBatch` xóa tệp đã gửi (`:428`) nhưng không bỏ cache. Nếu lần xóa rơi vào cùng tick mtime với lần ghi trước, cache vẫn đếm tệp đã xóa. NTFS có tick khoảng 15,6 ms, ext4 cũ khoảng 1–4 ms. Mỗi cặp ghi rồi xóa trong cùng tick cộng thêm một sự kiện ma. Khi chạm hạn mức thì mọi `spool()` bị từ chối đến khi Agent restart. Sự kiện bị từ chối nằm trong hàng đợi bộ nhớ của `UsbGuardEventListener` và mất khi restart. CI Windows #30 lượt đầu fail ở `OutboxUsageCacheRegressionTest:69`.

Sửa:
- Thêm `private synchronized void invalidateUsage() { cachedUsage = null; }`.
- Gọi ngay sau khi `file.delete()` trả `true` ở `:428`.
- Thứ tự khóa là `drainLock` rồi `this`. `spool()` chỉ lấy `this` và không gọi HTTP, nên không deadlock.
- Không đổi đường xóa thất bại, quarantine hay publish lỗi; các đường đó đã đúng.

### 3.2 Gói `.deb` (minor)

- `postrm` (`packaging/agent-deb/DEBIAN/postrm`): với `remove` và `purge`, chạy `systemctl daemon-reload || true` khi có `/run/systemd/system` để systemd bỏ drop-in `usbguard.service.d/40-usbshield-boot-policy.conf` đã bị gỡ. Nếu không, restart USBGuard trước khi reload hay reboot sẽ fail vì `ExecStartPre` trỏ tới tệp đã bị xóa. Giữ nguyên nhánh `purge` hiện có.
- `prerm:95-98`: hiện tại mọi action đều stop rồi disable `usbshield-file-monitor`. Đổi để `upgrade` chỉ stop, còn `remove` vẫn stop và disable. Khi đó, nếu `postinst` thoát sớm (ví dụ Agent không ready trong 45 s), monitor vẫn enabled và tự lên khi boot.

### 3.3 Thông báo thành công trên Desktop

`DesktopController.change` (`:941-943`) chạy lệnh rồi `reloadCurrent`. `finish()` (`:1088-1096`) xóa `#notice`, nên hiện không có thông báo nào. Nếu reload lỗi, admin chỉ thấy lỗi tải và không biết thay đổi đã lưu hay chưa.

Sửa:
- `change` nhận thêm chuỗi thông báo. Sau khi lệnh thành công, lưu chuỗi đó vào một field dùng một lần `pendingNotice` rồi gọi `reloadCurrent` như cũ. `reloadCurrent` chạy task thứ hai và `finish()` của task đó xóa `#notice`, nên phải hiện thông báo ở `run`.
- Trong `run`, `onSucceeded` (`:1060-1064`): sau `success.accept`, nếu có `pendingNotice` thì `message(pendingNotice, false)` rồi xóa field.
- `onFailed` (`:1065-1073`): sau `failure.accept`, nếu còn ở workspace và có `pendingNotice` thì ghép nó vào đầu thông điệp lỗi, trước đoạn nối "Đang giữ kết quả" ở `:1071`, rồi xóa field. Nếu 401 đã đưa về đăng nhập thì chỉ xóa field.
- Xóa `pendingNotice` khi hủy (`:1075-1080`) và trong `showLogin`, để thông báo cũ không lọt sang lần tải khác.
- Bốn chỗ gọi và nội dung:
  - Allow (`:886`): "Đã lưu quyền cho phép. Agent áp dụng ở lần đồng bộ tới."
  - Revoke (`:900`): "Đã lưu thu hồi quyền. Agent chặn ở lần đồng bộ tới."
  - Bật/tắt theo dõi tệp (`:780`): "Đã lưu thay đổi theo dõi tệp. Agent áp dụng ở lần đồng bộ tới."
  - Thu hồi thông tin xác thực Agent (`:937`): "Đã thu hồi thông tin xác thực Agent."
- Lệnh lỗi thì giữ nguyên `showFailure` như hiện tại.

### 3.4 Tài liệu

- `docs/LAB_ACCEPTANCE_GUIDE.md`:
  - `:55` (E21): xóa câu "Ghi `NOT EXECUTED` cho đến nghiệm thu tổng", vì đây chính là hướng dẫn nghiệm thu tổng.
  - `:56` (bảng E22): đổi "Cả ba unit" thành "Cả bốn unit".
  - E22 bước 1 (`:85`, `:91`): thêm `usbshield-file-monitor` vào lệnh `is-active` và đổi "Cả ba unit" thành "Cả bốn unit". Bước 2 (kill USBGuard) giữ ba unit.
  - E21 bước 1 (`:63`): nếu `findmnt` trả giá trị khác `ntfs3` (ví dụ `fuseblk`), ghi **UNSUPPORTED** kèm FSTYPE cho E21. Dùng USB NTFS đã được tháo an toàn.
  - E21 `:61` đã có "Giữ cửa sổ Desktop được chọn". Bổ sung lý do vào chính câu đó: tiến độ live chỉ cập nhật khi cửa sổ Desktop đang được chọn (thiết kế ở `admin-desktop/DESIGN.md`).
  - E23 (`:104-107`): thêm `/api/admin/file-activity/live` vào danh sách route đo ở bước 2, kèm ví dụ ngắn đăng nhập phiên bằng `curl -c/-b` lấy CSRF token rồi gọi GET.
- `docs/IT_SETUP_GUIDE.md:66`: thêm `usbshield-file-monitor` vào lệnh `is-active` sau reboot và đổi "Cả ba dịch vụ" thành "Cả bốn dịch vụ".
- `docs/DEVELOPER_GUIDE.md:70`: đổi "V12" thành "V13".
- `docs/adr/0005-usb-file-activity.md:63`: ghi rằng cách udisks2 mount NTFS sẽ được kiểm ở E21 bước 1 và ghi UNSUPPORTED nếu không phải `ntfs3`. Gói không cấu hình udisks2.
- `BLUEPRINT.md:115`: thêm `usb_file_activity`, `usb_file_activity_receipts` và V13 vào danh sách bảng.
- `BLUEPRINT.md:151` và `docs/adr/0004-desktop-windows-installation.md:13`: thêm trang **Hoạt động tệp** vào danh sách trang Desktop.
- `docs/ARCHITECTURE.md:7`: nêu PostgreSQL lưu cả hoạt động tệp USB.
- `docs/adr/0002-policy-sync-revoke.md:49`: thêm một câu: "một việc" của helper là điều khiển trạng thái runtime của một HASH lưu trữ đang cắm (`REVOKE1` chặn, `ALLOW1` mở khi đã có managed allow rule), không nhận rule hay lệnh quản trị.
- `docs/API.md` mục hoạt động tệp (`:48-70`): thêm link tới `AgentFileActivityController`, `FileActivityLiveController`, `AdminFileActivityController` như các nhóm route khác.

## 4. Các bước

1. **Outbox.** Thêm test mới trong `client-agent/src/test/java/com/group/usbshield/agent/outbox/`. Test đọc mtime thư mục spool ngay sau `spool()` đầu tiên, gọi `drainOutbox`, rồi dùng `Files.setLastModifiedTime` đặt mtime về đúng giá trị đã đọc. Sau đó kiểm `spool()` kế tiếp với hạn mức 1 vẫn trả `true`. Test phải RED trên code cũ và GREEN sau khi sửa §3.1. Không sửa assertion của test hiện có.
2. **`.deb`.** Sửa `prerm` và `postrm` theo §3.2. Nếu `packaging/tests/` có test unit cho maintainer script thì thêm ca `upgrade` không disable monitor. Nếu không có, chỉ chạy `bash -n`.
3. **Desktop.** Thêm test trong `DesktopViewTest`: sau Allow thành công, `#notice` hiện thông báo của §3.3. Test RED trước khi sửa. Thêm ca reload lỗi (không phải 401) và kiểm thông điệp lỗi có thông báo đã lưu ở đầu.
4. **Tài liệu.** Sửa theo §3.4.

## 5. Kiểm chứng tự động

- Agent: `mvn -B -ntp -f client-agent/pom.xml test`. Toàn suite PASS, test mới RED trước khi sửa.
- Desktop trên JDK 21: `mvn -B -ntp -f admin-desktop/pom.xml test`. Toàn suite PASS, cùng `python -B admin-desktop/tools/check_design.py`.
- `bash -n packaging/agent-deb/DEBIAN/prerm packaging/agent-deb/DEBIAN/postrm`.
- Link Markdown không gãy sau khi sửa tài liệu.
- CI sau push: 8/8. Client Agent (Windows) phải PASS ngay lượt đầu.

## 6. Nghiệm thu native

NOT EXECUTED trong slice, để đến nghiệm thu tổng:
- E22 bước 1 kiểm bốn unit sau reboot.
- Gỡ gói rồi `systemctl restart usbguard` không cần reboot: USBGuard lên được. Thêm thành một dòng ở E22 bước 3 hoặc mục gỡ gói hiện có.
- Allow/Revoke trên Desktop hiện thông báo của §3.3.

## 7. Tài liệu

Theo §3.4. Không có sơ đồ nào phải đổi. Không thêm ADR mới.

## 8. Bàn giao

- `git rm` plan này, stage toàn bộ candidate.
- Chạy gate `python -B .codex/check.py --baseline <sha> --scope …` với đủ 9 scope ở §2.
- Reviewer nội bộ: architecture (outbox, Desktop) và qa-release (`.deb`, tài liệu). Họ phải chấp nhận đúng fingerprint đó.
- Ghi `.codex/handoff/repo-review-fixes-candidate.md` gồm baseline, fingerprint, test RED/GREEN và kết quả lệnh ở §5, rồi dừng chờ Claude.
