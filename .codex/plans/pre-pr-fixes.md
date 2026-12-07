# Plan: sửa trước PR vinhkhang → main

## 1. Mục tiêu và quyết định Owner

Review tổng trước PR (Claude, 07/12/2026, HEAD `7936489`) tìm ra một rủi ro CI đỏ và một chỗ luồng chính E21 dễ trượt. Slice này sửa hai việc đó cùng ba việc nhỏ Owner chọn, để `vinhkhang` sẵn sàng merge vào `main`.

Quyết định Owner 07/12/2026:

- Sửa bài tải để p95 admin không tính mẫu đo trong khoảng phục hồi sau restart. Giữ nguyên các ngưỡng.
- USB → Máy: sửa tài liệu E21 và thêm vá helper nhỏ, dùng tiến trình đã lưu khi tiến trình thật đã thoát. Không bật theo dõi home thường trực.
- Theo dõi thêm `/tmp` và `/var/tmp`, nhưng chỉ khi chúng cùng filesystem với `/home`. Không theo dõi `/dev/shm`, tmpfs hay ổ mạng. Thay phần phạm vi `/home/<user>` (Owner 03/12/2026) trong [ADR 0005](../../docs/adr/0005-usb-file-activity.md).
- Desktop đang poll trang Hoạt động tệp mà nhận 401 thì về màn đăng nhập.
- Ghi ngưỡng p95 của route live vào tài liệu.
- Chỉ làm luồng chính, theo mục "Mức độ" của AGENTS.md.

**Thứ tự:** sau `file-activity-live` (`7936489`), CI #28 đã xanh.

## 2. Scope

`--scope` được phép:

- `.codex/plans/pre-pr-fixes.md`
- `packaging/file-monitor/`, `packaging/tests/`
- `admin-server/src/test/`
- `admin-desktop/src/main/`, `admin-desktop/src/test/`
- `docs/`, `diagrams/`

Ràng buộc:

- Không đổi code `admin-server/src/main` hoặc `client-agent/`. Không migration, không thêm dependency, không đổi quyền hay capability của unit.
- Không đổi ngưỡng p95 trong `HundredAgentsLoadTest`.
- Dừng và báo Owner nếu phần vá helper phải đổi quy tắc ghép `closeWrite` thiếu starttime (`Core::mergeUnknownClose`, ADR 0005 dòng 57).

## 3. Thiết kế

### 3.1 Bài tải (`admin-server/src/test/.../load/HundredAgentsLoadTest.java`)

`Operator.read` (khoảng dòng 564-569) hiện chỉ kiểm `withinWorkload(began)`. Mẫu đo trong 30 s sau khi Central restart (JIT lạnh, 100 Agent gửi bù) vẫn vào `adminTimes`. Đó là nguyên nhân `/file-activity/live` lên 350 ms ở CI #28 và `/file-activity` lên khoảng 1,13 s ở CI #23 và #27.

- Vẫn gửi request và vẫn kiểm mã 200 như cũ.
- Chỉ bỏ việc ghi thời gian vào `adminTimes` khi `inRecovery(began)`. Cách này khớp với chỗ lỗi transport đã được miễn trong cùng khoảng.
- `peakLiveItems` vẫn cập nhật.
- In thêm số mẫu đã bỏ của mỗi route vào dòng log tổng kết.
- Stop gate: nếu sau khi bỏ các mẫu phục hồi mà p95 vẫn vượt ngưỡng ở lượt chạy local hoặc CI, không đổi thêm gì. Báo số liệu trong candidate file và chờ Claude.

### 3.2 Helper: tiến trình đã thoát (`packaging/file-monitor/`)

Khi chép USB → Máy bằng một tiến trình thoát ngay sau khi đóng tệp (ví dụ `cp` trong terminal), helper đọc `/proc/<pid>/stat` lúc tiến trình đã mất:

- `file-monitor.cpp:400-402` (nhánh home): `processStart` thất bại nên sự kiện home bị bỏ.
- `file-monitor.cpp:451-453` (nhánh USB): `closeRead` nhận tiến trình không rõ starttime nên không khớp với `reads_` hay `homeWrites_` của tiến trình đã biết.

Sửa:

- Thêm `Core::exitedProcess(int pid, Seconds now) const` trả `std::optional<Process>`. Trả về khi đủ cả ba điều kiện:
  - lấy mục mới nhất của PID trong `recent_` có starttime đã biết;
  - mục đó có `now - lastUsb <= copyWindow` hoặc `tracksRead`, `uid >= 1000` và username không rỗng;
  - `gone_(pid, start)` xác nhận thế hệ đó đã kết thúc.

  Nếu không đủ thì trả rỗng.
- Nhánh home: khi `processStart` thất bại thì `actor = core_.exitedProcess(pid, now)`.
- Nhánh USB: chỉ dùng `exitedProcess` khi `processStart` thất bại và mask của notice có `FAN_CLOSE_NOWRITE` nhưng không có `FAN_CLOSE_WRITE` hay `FAN_MODIFY`.
  - Mọi kind trong một notice dùng chung `event.process` (`file-monitor.cpp:472-478`).
  - Notice gộp có `closeWrite` vẫn phải đi `mergeUnknownClose` (`core.cpp:121`).
  - Các loại sự kiện khác giữ nguyên.
- Hai trường hợp sau vẫn có thể chỉ ra READ. Ghi vào tài liệu, không sửa thêm.
  - Tệp rất nhỏ, vì mark home chỉ được tạo sau lô sự kiện USB đầu tiên.
  - `cp` thoát đúng giữa lúc đọc lô và lúc `publishLive` trong một lần chép dài hơn 5 s, vì `sampleLive` đã xóa mục đọc của tiến trình đã thoát.

### 3.3 Helper: `/tmp` và `/var/tmp`

`inUserHome` (`core.cpp:72`) đang chặn mọi đường dẫn ngoài `/home/<user>/`. Nó được gọi ở `core.cpp:248,284,323`, `file-monitor.cpp:446` và `kernel-evidence.cpp:205`.

- Thay bằng một predicate chung, ví dụ `inUserArea(process, path)`. Predicate nhận `/home/<user>/`, `/tmp/` và `/var/tmp/`, và giữ nguyên điều kiện `uid >= 1000` và username.
- Dùng predicate này ở cả năm chỗ gọi.
- **Cùng filesystem:**
  - Mark home vốn chỉ thấy filesystem chứa `/home` (`file-monitor.cpp:352`), nên sự kiện home ngoài filesystem đó tự không tới.
  - Riêng `findHomeFile` (`kernel-evidence.cpp`) cần thêm điều kiện: tệp ở `/tmp` hay `/var/tmp` chỉ được nhận khi `st_dev` của tệp bằng `st_dev` của `/home`. Như vậy tiến độ live không hiện cho tệp trên tmpfs, nơi không bao giờ có bản ghi kết thúc.
- **Mount fd cho nhánh home (`file-monitor.cpp:407`):**
  - Hiện handle home được mở tương đối với `open("/home")`.
  - Unit có `ProtectHome=read-only`, nên trong namespace của helper `/home` là một bind mount có gốc là thư mục `/home`. Tệp ở `/tmp` hay `/var/tmp` nằm ngoài gốc đó, nên `readlink /proc/self/fd/N` không ra `/tmp/...` và sự kiện bị bỏ ở dòng 446.
  - Sửa: khi `st_dev("/") == st_dev("/home")` thì mở `/` làm mount fd cho nhánh home; nếu không thì giữ `/home`, và lúc đó `/tmp`, `/var/tmp` không cùng filesystem với `/home` nên tự nằm ngoài phạm vi.
  - Không đổi unit hay quyền. Kiểm bằng fixture chạy unit thật (bước 5).
- `hiddenDirectory` (`core.cpp:31`) bắt đầu dò từ vị trí 6, vốn dành cho `/home/`. Sửa để nó bỏ qua thư mục ẩn đúng với cả ba gốc, ví dụ `/tmp/.cache/x`.
- Không đổi tên trường `homePath` trong JSON, Agent hay Central. Tài liệu ghi rõ trường này là đường dẫn trên máy và có thể nằm trong `/tmp` hoặc `/var/tmp`.

### 3.4 Desktop: 401 khi đang poll (`DesktopController.java`)

`pollFileActivity` có `setOnFailed` (khoảng dòng 584) chỉ hiện "Cập nhật lúc …" và lùi 10 s.

- Khi lỗi là `DesktopBackend.RequestFailure` với status 401: dừng poll, gọi `showLogin()` và hiện đúng thông điệp "Phiên đã hết hiệu lực. Hãy đăng nhập lại." như `showFailure`.
- Tách một helper dùng chung để không lặp chuỗi. Các lỗi khác giữ hành vi cũ.

## 4. Các bước

1. **Bài tải:** sửa `Operator.read` và dòng log. Kiểm bằng một lượt `HundredAgentsLoadTest` trên Docker Ubuntu + PostgreSQL 18. Ghi số mẫu đã bỏ và p95 từng route.
2. **`exitedProcess`:** thêm test C++ vào `core-test.cpp`, phải FAIL trước khi có hàm:
   - Tiến trình đã biết mở tệp USB, rồi `gone_` trả true. `exitedProcess` trả actor.
   - Hàm trả rỗng khi `gone_` trả false, khi quá `copyWindow` và không còn `tracksRead`, và khi uid < 1000.
   - `homeClose` rồi `closeRead`, cả hai mang starttime lấy từ `exitedProcess`, tạo đúng một OP `USB_TO_HOST` `COPY`.
3. **Nối `exitedProcess` vào `file-monitor.cpp`:** dùng ở hai nhánh trong 3.2.
4. **Predicate `/tmp`, `/var/tmp`:** thêm test C++ cho các trường hợp sau.
   - `observeHome` nhận `/var/tmp/x` và `/tmp/x`.
   - Đường dẫn `/tmp/.cache/x` và `/var/tmp/.x/y` bị bỏ.
   - `/etc/x` bị bỏ.
   - HOST_TO_USB nhận nguồn trong `/var/tmp`.
   - `kernel-evidence-test.cpp`: thêm ca cho điều kiện `st_dev` nếu fixture tạo được. Nếu không tạo được thì ghi lý do trong candidate file.
5. **Fixture tích hợp** (`packaging/tests/test-file-monitor-integration.sh`), thêm hai stage dùng chung helper đang chạy:
   - Đặt hai stage trước stage "Wait for home mark removal" (khoảng dòng 314), để các assertion về mark home vẫn đúng.
   - Tạo tệp nguồn bằng cách ghi trực tiếp lên USB trong fixture, ví dụ `head -c` từ `/dev/urandom`. Tệp phải vừa ảnh NTFS 96 MiB (dòng 145) cạnh tệp 16 MiB hiện có. Không xóa `fixture-copy`, vì stage live (dòng 363) và assertion HOST_TO_USB (dòng 451) còn dùng tệp này. Nâng cỡ ảnh ở dòng 145 cho đủ chỗ tệp 64 MiB, hoặc dùng tệp 32 MiB nếu ảnh hiện tại đủ chỗ.
   - `runuser -u "$lab_user" -- cp` tệp đó từ USB về `$lab_home`, không `sleep`. Kỳ vọng một bản ghi `USB_TO_HOST` `COPY`.
   - Làm tương tự với đích `/var/tmp/<tên>` khi `/var/tmp` cùng `st_dev` với `/home` trên runner. Nếu khác `st_dev`, in `SKIP` kèm lý do. In `homePath` mà helper ghi để dễ chẩn đoán khi FAIL.
   - Xóa tệp thử sau stage.
   - Nếu stage `cp` chập chờn trên runner, không thêm `sleep` để che. Báo trong candidate file và hỏi Claude.
6. **Desktop 401:** thêm test vào `DesktopViewTest` (hoặc test controller hiện có), phải FAIL trước khi sửa. Backend giả trả `RequestFailure(401)` cho `fileActivityLive`. Sau một lượt poll, màn đăng nhập hiện, thông điệp đúng và poll dừng.
7. **Tài liệu:** theo mục 7.

## 5. Kiểm chứng tự động

- WSL Ubuntu: `make -C packaging/file-monitor all test`, `bash -n packaging/tests/test-file-monitor-integration.sh`, `bash packaging/tests/test-file-monitor-unit.sh`.
- `mvn -o -B -ntp -f admin-desktop/pom.xml test` trên Windows, GraalVM JDK 21.
- Docker Ubuntu, PostgreSQL 18: `mvn -o -B -ntp -f admin-server/pom.xml -Dusbshield.load=true '-Dtest=HundredAgentsLoadTest' test` một lượt.
- `python -B admin-desktop/tools/check_design.py`, `python -B .codex/test_guard.py`.
- Sau khi publish: CI đủ 8/8. Job USB file monitor phải chạy stage `cp` mới, không SKIP vì thiếu `ntfs3`.

## 6. Nghiệm thu native (NOT EXECUTED trong slice)

Sửa E21 trong `docs/LAB_ACCEPTANCE_GUIDE.md`:

- Bước 3: "Dùng GNOME Files chép một tệp ít nhất 100 MB từ USB về home. Desktop hiện **Chép USB → Máy · Đã xong**."
- Thêm bước ngay sau bước 3: "Trong terminal, chạy `cp` một tệp ít nhất 100 MB từ USB vào `/var/tmp`. Desktop hiện **Chép USB → Máy · Đã xong** với đường dẫn trong `/var/tmp`." Trước đó tester chạy `stat -c %d /home /var/tmp`. Nếu hai số khác nhau thì ghi UNSUPPORTED cho bước này.
- Đánh số lại các bước sau cho liền mạch.

## 7. Tài liệu

- **ADR 0005:** thay phạm vi `/home/<user>` bằng `/home/<user>`, `/tmp` và `/var/tmp` cùng filesystem với `/home` (Owner 07/12/2026). Ở mục giới hạn, ghi hai điều:
  - tệp rất nhỏ có thể chỉ hiện Đọc;
  - tiến trình đã thoát được ghép qua `exitedProcess` cho lần đọc USB và sự kiện home.
- **`docs/ADMIN_GUIDE.md` mục Hoạt động tệp:** một câu về hai giới hạn trên, và nơi đích có thể là `/tmp` hoặc `/var/tmp`.
- **`docs/ARCHITECTURE.md`, `packaging/file-monitor/README.md`, `docs/API.md`:** sửa chỗ nào nói đích USB → Máy chỉ trong home.
- **`diagrams/file-monitor.svg`:** sửa nếu sơ đồ ghi `/home`. Theo quy trình mục 14.2 của BLUEPRINT.
- **`docs/DEVELOPER_GUIDE.md:48`:** nêu workload live, ngưỡng p95 (route live dưới 300 ms, các route admin khác dưới 1 s) và việc bỏ mẫu trong 30 s sau restart.
- **`docs/LAB_ACCEPTANCE_GUIDE.md:106`:** nêu ngưỡng route live bên cạnh tiêu chí 1 s.

## 8. Bàn giao

Stage đủ candidate, gồm `git rm .codex/plans/pre-pr-fixes.md`, rồi chạy:

```
python -B .codex/check.py --baseline <HEAD lúc bắt đầu> --scope .codex/plans/pre-pr-fixes.md --scope packaging/file-monitor/ --scope packaging/tests/ --scope admin-server/src/test/ --scope admin-desktop/src/main/ --scope admin-desktop/src/test/ --scope docs/ --scope diagrams/
```

Reviewer nội bộ: linux-usb (helper và fixture), qa-release (bài tải, test và tài liệu), architecture (Desktop). Ghi `.codex/handoff/pre-pr-fixes-candidate.md` với baseline, fingerprint, p95 và số mẫu bỏ của bài tải, kết quả stage `cp`, rồi dừng chờ Claude.
