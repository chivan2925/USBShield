# Plan: dịch vụ Ubuntu tự chạy sau boot và cửa sổ bộ cài Windows

## 1. Mục tiêu và quyết định Owner

Sau khi khởi động lại Ubuntu (VMware), `usbguard`, `usbshield-revoke.socket` và `usbshield-agent` tự chạy, không có ordering cycle. Bộ cài Windows không làm mất thông báo cuối khi tự nâng quyền. Owner yêu cầu sửa cả hai lỗi (03/12/2026). Ca native E22 trong [nghiệm thu tổng](../../docs/LAB_ACCEPTANCE_GUIDE.md).

Thứ tự: slice đầu tiên, không phụ thuộc slice khác.

## 2. Scope

`--scope` được phép:

- `.codex/plans/boot-installer.md`
- `packaging/revoke-helper/usbshield-revoke.socket`
- `packaging/revoke-helper/usbshield-revoke-check.sh`
- `packaging/usbguard/40-usbshield-boot-policy.conf`
- `packaging/systemd/usbshield-agent.service`
- `packaging/agent-deb/DEBIAN/postinst`
- `packaging/tests/`
- `packaging/windows/Install-USBShield.ps1`
- `packaging/windows/Install-USBShield.cmd`
- `.github/workflows/ci.yml`
- `docs/IT_SETUP_GUIDE.md`, `docs/LAB_ACCEPTANCE_GUIDE.md`, `docs/ARCHITECTURE.md`, `docs/DEVELOPER_GUIDE.md`

Không đổi: Java, schema, helper C++, quyền USBGuard ACL, cấu hình Nginx (slice `scale-100` sửa Nginx). Dừng và hỏi Owner nếu cần thêm runtime dependency, đổi `WantedBy` của Agent, thấy unit `usbguard.service` gốc của Noble có `Restart=` khác giả định ở mục 3, hoặc test `test-systemd-restart.sh` cho thấy socket hay Agent không về `active` dù có `RestartMode=direct`.

## 3. Thiết kế

**Nguyên nhân.** Socket dùng default dependencies nên có `Before=sockets.target`. Socket `Requires/After=usbguard.service`. `usbguard.service` có `After=basic.target`, mà `basic.target` sau `sockets.target`. systemd xóa một job để phá vòng, nên có thể mất `usbguard`, socket hoặc Agent. Reviewer đã tái hiện bằng `systemd-analyze verify` trên systemd 255 với unit stub.

**Socket** `packaging/revoke-helper/usbshield-revoke.socket`, phần `[Unit]` và `[Install]` thành:

```ini
[Unit]
Description=USBShield Revoke socket
DefaultDependencies=no
Requires=sysinit.target usbguard.service
After=sysinit.target usbguard.service
PartOf=usbguard.service
Conflicts=shutdown.target
Before=shutdown.target

[Install]
WantedBy=usbguard.service
```

`[Socket]` giữ nguyên. `WantedBy=usbguard.service` để `systemctl stop usbguard; systemctl start usbguard` kéo socket lên lại.

**Agent** `packaging/systemd/usbshield-agent.service`: thêm `Wants=usbshield-revoke.socket` và `usbshield-revoke.socket` vào `After=`, để Revoke lúc khôi phục sớm không nhận `BACKEND_UNAVAILABLE`. Giữ `Requires=usbguard.service`.

**Chờ IPC** `usbshield-revoke-check.sh` `wait_for_listener`: đổi 20 vòng × 0,25 s thành hạn chót 30 s tính bằng giây đầu tiên của `/proc/uptime` (đồng hồ đơn điệu; VMware có thể chỉnh giờ hệ thống lúc boot nên không dùng `date +%s`). Vẫn ngủ 0,25 s mỗi vòng và giữ mọi phép kiểm hiện có. Tách phép so sánh hạn chót thành hàm thuần nhận thời điểm bắt đầu, hiện tại và giới hạn để test được bằng cách source hàm; không giả `date`/`sleep` qua `PATH` vì script gọi bằng đường dẫn tuyệt đối.

**Drop-in** `40-usbshield-boot-policy.conf`:

- `[Unit]`: `StartLimitIntervalSec=120s`, `StartLimitBurst=5` (ghi rõ, không dựa vào mặc định).
- `[Service]`: `TimeoutStartSec=60s`, `Restart=on-failure`, `RestartSec=2s`, `RestartMode=direct` (systemd 254+, Noble có 255). `RestartMode=direct` giữ unit không qua trạng thái failed/inactive khi tự chạy lại, nên Agent (`Requires=usbguard.service`) và socket (`PartOf`) không bị dừng theo.
- Trước khi thêm `Restart`, kiểm unit gốc trong gói `usbguard` 1.1.2+ds-6build2 (tải `.deb` trong CI hoặc đọc source gói). Nếu unit gốc đã có `Restart` khác, ghi vào candidate và giữ giá trị an toàn hơn.

**Agent hồi phục khi usbguard lỗi lần đầu.** Mục tiêu: `usbguard` khởi động lỗi lần đầu rồi tự chạy lại được thì socket và Agent cuối cùng đều `active`, không cần thao tác tay. Agent giữ `Restart=on-failure` hiện có. Kiểm bằng test systemd thật trên runner (mục 4 bước 3).

**postinst** (quanh dòng 410, đang là `systemctl enable --now usbshield-revoke.socket`), theo thứ tự:

1. Nếu tồn tại `/etc/systemd/system/usbshield-revoke.socket.d/10-boot-order.conf` là tệp thường (không phải symlink) và nội dung khớp từng byte bản drop-in trong IT_SETUP_GUIDE, xóa tệp rồi `rmdir --ignore-fail-on-non-empty` thư mục (chỉ `rmdir`, không xóa đệ quy). Nếu khác, giữ nguyên và in cảnh báo.
2. `systemctl daemon-reload`.
3. `systemctl reenable usbshield-revoke.socket` để bỏ link cũ trong `sockets.target.wants`, rồi `systemctl start usbshield-revoke.socket`.

**Bộ cài Windows.** `Install-USBShield.ps1` dòng 45-54 nâng quyền bằng `Start-Process -Verb RunAs -Wait`, cửa sổ con đóng khi xong:

- **Log do tiến trình có quyền Admin tạo.** Thêm tham số `-LogId` (GUID, kiểm bằng regex) và `-PauseOnExit`. Tiến trình không có quyền sinh GUID và truyền cả hai sang tiến trình con. Tiến trình có quyền Admin (kể cả khi đã chạy sẵn bằng Admin như runner CI; không có `-LogId` thì tự sinh) tạo thư mục `%ProgramData%\USBShield-setup-logs` với ACL chỉ Administrators/SYSTEM ghi, Users đọc, rồi tạo `setup-<LogId>.log` bằng `FileMode.CreateNew`. Người dùng thường có thể tạo trước thư mục này trong ProgramData, nên nếu thư mục đã tồn tại thì chỉ dùng khi nó không phải reparse point, chủ sở hữu là Administrators hoặc SYSTEM và không có ACE cho phép ghi với người dùng không phải Admin; ngược lại in lý do ra console (chưa có log để xem) và thoát mã 10. Thư mục vừa tạo cũng được kiểm lại chủ sở hữu và ACL ngay sau khi tạo, vì người dùng thường có thể tạo trước trong khoảng giữa lần kiểm và lần tạo. Sau khi mở tệp log, kiểm đường dẫn thật của handle (`GetFinalPathNameByHandle`) nằm đúng trong thư mục đó, sai thì đóng và từ chối. Không ghi log vào `%TEMP%` của người dùng từ tiến trình Admin. Thư mục này tách khỏi `%ProgramData%\USBShield` vì script yêu cầu thư mục đó chưa tồn tại (dòng 82).
- Transcript bắt đầu ngay khi tiến trình chạy với quyền Admin, trước mọi phép kiểm có thể throw (Windows 11, IPv4, CIDR, payload), và dừng trong `finally`. Nếu có `-PauseOnExit` và `-not [Console]::IsInputRedirected`, chờ `Read-Host 'Nhấn Enter để đóng'`.
- Tiến trình cha sau `-Wait` in đường dẫn log và 20 dòng cuối.
- **Mã thoát** do script tự đặt, bọc thân script trong `try/catch` cấp cao nhất:

  | Mã | Khi nào | `Install-USBShield.cmd` in |
  | --- | --- | --- |
  | 0 | Thành công | — |
  | 1 | Do `pwsh` đặt khi không chạy được script (execution policy chặn, tham số sai). Script không tự dùng mã này. | Gợi ý kiểm checksum, unblock ZIP, giải nén ra thư mục mới |
  | 3 | Hủy UAC (`InvalidOperationException` / `Win32Exception` 1223 khi `Start-Process -Verb RunAs`) | "Đã hủy xác nhận quyền Windows" |
  | 4 | `Assert-LocalPayloadScripts` thấy script trong gói bị đánh dấu tải về | Gợi ý unblock ZIP như mã 1 |
  | 10 | Mọi lỗi cài đặt khác | "Xem log ở đường dẫn phía trên" |

  `Install-USBShield.cmd` chờ `pause` với mọi mã khác 0, để người double-click đọc được thông báo.

  Ghi vào candidate file mã thực tế mà `pwsh -File` trả khi execution policy chặn (CI chạy thử, mục 4 bước 6).
- Trong `catch` duy nhất của thân cài đặt (dòng 333), xóa `bootstrap.pw` nếu còn và `Env:PGPASSWORD`, trước khi archive thư mục dở dang.
- Transcript chỉ chứa output host. Không in mật khẩu; `psql` vẫn nhận qua stdin.

## 4. Các bước

1. Thêm `packaging/tests/test-systemd-boot-order.sh`: chép socket, `usbshield-revoke@.service`, Agent unit và stub `usbguard.service` dạng Noble (`WantedBy=basic.target`, default dependencies, `Type=exec`) vào thư mục tạm mode 0644, mô phỏng enable bằng drop-in `Wants=` trên `basic.target`, `usbguard.service`, `multi-user.target`. Chạy `SYSTEMD_UNIT_PATH="$tmp:" systemd-analyze verify --man=no default.target` và fail nếu output khớp `ordering cycle|deleted to break` (exit code của verify vẫn là 0 khi có cycle). Có negative control: chạy với nội dung socket hiện tại phải thấy cycle. Test fail trước khi sửa socket.
2. Sửa socket, Agent unit. Test bước 1 pass.
3. Sửa `wait_for_listener` và drop-in. Test hàm hạn chót bằng cách source hàm thuần. Thêm `packaging/tests/test-systemd-restart.sh` chạy với `sudo` trên runner ubuntu-24.04 (systemd là PID 1): cài vào `/run/systemd/system` các unit stub tên riêng (không đụng `usbguard` thật) gồm stub usbguard kèm drop-in mới; stub socket và stub Agent có cùng quan hệ phụ thuộc như unit thật. Hai ca: (a) stub lỗi ở `ExecStartPost` lần start đầu (cùng đường với `--wait-ready`) rồi lần sau chạy được; (b) stub đã `active` thì bị `systemctl kill -s KILL` tiến trình chính, giống ca E22. Mỗi ca kiểm socket và Agent stub đều `active` trong 30 s. Đối chứng: bỏ `RestartMode=direct` và ghi kết quả quan sát được vào candidate. Dọn unit stub trong `trap`. Runner không cho `sudo` thì ghi NOT EXECUTED.
4. Sửa postinst: reenable, start, dọn drop-in khắc phục. `bash -n` pass.
5. Bộ cài: tham số, log Admin, transcript, pause, bảng mã thoát, dọn bootstrap. Thêm `Install-USBShield.ps1`, `New-USBShieldAdmin.ps1`, `Build-USBShieldInstaller.ps1` vào danh sách parse trong `verify-windows.ps1` (khoảng dòng 346).
6. CI:
   - job `harness`: chạy `bash packaging/tests/test-systemd-boot-order.sh` và `sudo bash packaging/tests/test-systemd-restart.sh` (runner ubuntu-24.04 có systemd 255).
   - job `desktop` (windows-latest, runner đã có quyền Admin): bước `pwsh` parse ba script Windows, rồi chạy `Install-USBShield.ps1 -CentralAddress 203.0.113.1 -AgentCidr 203.0.113.0/24 -LogId <guid> -PauseOnExit` với stdin chuyển hướng và timeout 60 s. Không có `payload/` nên script phải thất bại sớm. Kiểm: mã thoát 10, không treo, `%ProgramData%\USBShield-setup-logs\setup-<guid>.log` tồn tại và chứa lỗi.
   - Bước nào chạy `Install-USBShield.cmd` thì chuyển stdin từ `NUL` để `pause` không treo job.
   - Cùng job: chép script ra thư mục tạm, thêm stream `Zone.Identifier` với `ZoneId=3`, chạy bằng `pwsh -ExecutionPolicy RemoteSigned -File` và ghi mã thoát quan sát được. Kiểm `.cmd` xử lý đúng mã đó.
7. Cập nhật tài liệu (mục 7).

## 5. Kiểm chứng tự động

- `bash packaging/tests/test-systemd-boot-order.sh` → PASS, negative control thấy cycle.
- `git ls-files -z '*.sh' packaging/agent-deb/DEBIAN/postinst packaging/agent-deb/DEBIAN/prerm | xargs -0 -n1 bash -n` → không lỗi.
- `python -B .codex/test_guard.py` → OK.
- CI đủ 6 job xanh, job desktop có bước bộ cài mới.

## 6. Nghiệm thu native

Cập nhật E22 trong LAB guide: bỏ nhãn lỗi đã biết, giữ lệnh kiểm, thêm `systemctl show usbshield-revoke.socket -p After -p WantedBy`, `ls /etc/systemd/system/*.wants/usbshield-revoke.socket`, kiểm nâng cấp từ bản cũ có drop-in khắc phục (drop-in bị xóa), một lần boot với VM 1 vCPU, và một ca `sudo systemctl kill -s KILL usbguard`: sau vài giây `usbguard`, `usbshield-revoke.socket` và `usbshield-agent` đều `active` mà không cần thao tác tay. Bỏ bước 5 trong "Cài Central và Agent" về áp dụng drop-in. Thêm ca bộ cài: chạy `Install-USBShield.cmd` bằng double-click (không phải terminal Admin), hủy UAC một lần (thông báo "Đã hủy xác nhận quyền Windows"), rồi đồng ý; thông báo cuối đọc được và log tồn tại trong `%ProgramData%\USBShield-setup-logs`. Ghi NOT EXECUTED trong slice.

## 7. Tài liệu

- IT_SETUP_GUIDE: bỏ mục "Dịch vụ không tự chạy... (lỗi đã biết)", thay bằng một dòng kiểm `systemctl is-active`. Bước cài Central: double-click được, log ở `%ProgramData%\USBShield-setup-logs`, bảng mã thoát.
- LAB_ACCEPTANCE_GUIDE: như mục 6.
- ARCHITECTURE: một câu về thứ tự boot `usbguard` → socket → Agent.
- DEVELOPER_GUIDE: thêm `test-systemd-boot-order.sh` và `test-systemd-restart.sh` vào danh sách test.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/boot-installer.md`, chạy gate với các scope ở mục 2, ghi `.codex/handoff/boot-installer-candidate.md` rồi dừng chờ Claude review.
