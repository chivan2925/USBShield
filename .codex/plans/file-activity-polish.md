# file-activity-polish — sửa hiển thị Hoạt động tệp sau lượt test thật

## 1. Mục tiêu và quyết định Owner

Thành viên test bản `r1-lab-142ebc8` trên Ubuntu thật và gửi ảnh Desktop. Đối chiếu với code, mình tìm ra bốn vấn đề:
- Đổi tên và di chuyển dùng chung nhãn **Đổi tên/di chuyển**, và bản ghi không có tên cũ. Helper chỉ gửi đường dẫn mới (`packaging/file-monitor/core.cpp:38-52`, `:378-383`).
- `Đường dẫn USB: abc.txt` khó hiểu. Nhãn **Đường dẫn home** sai từ khi phạm vi có thêm `/tmp` và `/var/tmp`.
- Cột **Chương trình** hiện `comm` bị kernel cắt ở 15 ký tự (`gnome-text-edit`). Tên đầy đủ có sẵn trong trường `exe`.
- Files đọc tệp tạm `.goutputstream-*` của trình soạn thảo trước khi tệp được đổi tên, sinh dòng **Đọc trên USB** rác.

Quyết định Owner 12/12/2026:
- Tách nhãn **Đổi tên** và **Di chuyển**, và hiện tên cũ. Thêm trường `previousUsbPath` từ helper đến Desktop, kèm migration V14.
- Chi tiết dùng **Đường dẫn trên USB** (thêm `/` ở đầu để chỉ gốc USB) và **Đường dẫn trên máy**. Ẩn dòng nào trống.
- Giữ cột **Chương trình** nhưng hiện tên đầy đủ lấy từ `exe`.
- Helper bỏ qua bản ghi đọc của tệp tạm `.goutputstream-*`.

Ngoài phạm vi: tooltip JavaFX hiện chậm, nhãn **Chép Máy → USB** khi lưu thẳng từ trình soạn thảo, VirtualBox.

## 2. Scope

Thứ tự: làm sau `ccda458` (tree trùng `main@142ebc8`). Baseline là HEAD `vinhkhang` lúc Codex bắt đầu, khi plan này đã có trên nhánh.

Scope gate (mỗi dòng là một `--scope`):
- `.codex/plans/file-activity-polish.md`
- `packaging/file-monitor/`
- `packaging/tests/`
- `client-agent/src/main/java/com/group/usbshield/agent/sync/`
- `client-agent/src/test/`
- `admin-server/src/main/java/com/group/usbshield/server/fileactivity/`
- `admin-server/src/main/resources/db/migration/`
- `admin-server/src/test/`
- `admin-desktop/src/main/`
- `admin-desktop/src/test/`
- `docs/`
- `admin-server/ops/`
- `BLUEPRINT.md`

Không được:
- đổi tên trường JSON/API hiện có (`usbPath`, `homePath`, `program`, `exe`) hay cột DB hiện có;
- đổi quyền unit, ACL hay dependency;
- đổi bố cục, số cột hay CSS của Desktop (chỉ đổi nội dung ô và nhãn chi tiết);
- sửa migration V1–V13.

Stop gate:
- Thêm `previousUsbPath` mà phải đổi `schema` của bản ghi helper (đang là `1`) hoặc làm Agent/Central cũ từ chối bản ghi thì dừng và báo.
- Lọc `.goutputstream-*` mà ảnh hưởng tới việc gộp "ghi tệp tạm rồi đổi tên" thành một dòng thì dừng và báo.

## 3. Thiết kế

### 3.1 Tên cũ khi đổi tên hoặc di chuyển

- **Helper.**
  - Thêm `std::string previousUsbPath` vào `Record` (`core.hpp:33-51`).
  - Trong `Core::directoryEvent` (`core.cpp:378-383`), khi có `previous` trong `moves_` và phát `RENAME` hoặc `MOVE`, gán `record.previousUsbPath = previous->second.path`. `MOVE_TO` không có tên cũ nên để trống.
  - `encodeRecord` (`json-record.cpp:121-148`) ghi `previousUsbPath` bằng `textField` với giới hạn 4096 như `usbPath`, chỉ khi khác rỗng. Ở `:135`, đổi `/ 2` thành `/ 3` để ba trường đường dẫn chia ngân sách và tổng dòng vẫn dưới `maxLine`. Agent cũng giới hạn một dòng 16K (`FileActivityQueue.java:20`). Lossy được đánh dấu như các trường khác.
  - Giữ `schema` là `1`. Trường mới là trường tùy chọn.
- **Agent.** Thêm `"previousUsbPath", 4096` vào `TOP` của `QueuedFileActivity` (`client-agent/.../sync/QueuedFileActivity.java:13-15`) để validate. Reviewer plan đã xác nhận Agent cũ chỉ kiểm trường nó biết (`:41`, `:50-65`) và chuyển nguyên JSON (`FileActivityForwarder.java:188`). Central cũ chỉ đọc `TEXT_LIMITS` (`FileActivityRecord.java:74-92`) và bỏ qua trường lạ. Vì vậy trộn phiên bản không làm hỏng luồng chính.
- **Central.**
  - Migration mới `V14__file_activity_previous_path.sql`: `ALTER TABLE usb_file_activity ADD COLUMN previous_usb_path text;`.
  - `FileActivityRecord` thêm giới hạn 4096 cho `previousUsbPath`. `TEXT_LIMITS` (`:19-22`) đã có 10 cặp, nên chuyển sang `Map.ofEntries`. `FileActivityIngest` thêm cột vào danh sách và `addValue`. `AdminFileActivityQuery` đọc cột và trả `previousUsbPath` trong JSON.
  - Cột rỗng với dữ liệu cũ.
- **Desktop.**
  - `CentralData.FileActivity` thêm `previousUsbPath`.
  - `FileActivityView.operation` (`:276-281`): `RENAME` → **Đổi tên**; `MOVE`, `MOVE_TO`, `MOVE_FROM` → **Di chuyển**.
  - Chi tiết thêm **Đường dẫn cũ trên USB** khi có.
  - `DemoFileActivity` thêm `previousUsbPath` cho dòng đổi tên mẫu.

### 3.2 Nhãn đường dẫn

`FileActivityView.detail` (`:309-319`):
- **Đường dẫn trên USB**: hiện `/` + `usbPath`.
- **Đường dẫn cũ trên USB**: hiện `/` + `previousUsbPath`.
- **Đường dẫn trên máy**: hiện `homePath`.

Dòng trống thì không in. Sửa nhãn tương ứng trong `LOSSY_LABELS` (`:35-38`) và thêm `previousUsbPath`. Map này đã có 10 cặp, nên chuyển sang `Map.ofEntries`.

### 3.3 Cột Chương trình

Thêm helper Desktop: nếu `exe` có giá trị thì lấy phần sau dấu `/` cuối cùng, ngược lại dùng `program`. Dùng ở ô bảng lịch sử (`:261`). Dòng live không có `exe` (`CentralData.java:52-55`), nên ô live (`:205`) giữ `program`. Khi đã có dòng lịch sử, bảng dùng `cells(history)` (`:196`) nên tên đầy đủ hiện ra. Chi tiết giữ cả **Chương trình** và **Tệp thực thi**.

### 3.4 Bỏ qua tệp tạm `.goutputstream-*`

Helper không phát bản ghi `READ` khi tên tệp (basename của `usbPath`) bắt đầu bằng `.goutputstream-`. Lọc trong `Core::emitRead` (`core.cpp:217-220`, gọi từ `:239`, `:243`, `:427`, `:572`). Không lọc ở nhánh `closeRead` (`:157`) để `reads_` vẫn còn cho suy luận USB → Máy (`:249-277`) và ghép `homeWrites_` (`:163-176`). Gộp ghi tệp tạm rồi đổi tên đi qua `transfers_` và `movedTo` (`:361-377`), không qua READ.

## 4. Các bước

1. **Helper.** Test trong `core-test.cpp`, phải RED trước khi sửa:
   - đổi tên trong cùng thư mục cho `RENAME` có `previousUsbPath` đúng;
   - di chuyển sang thư mục khác cho `MOVE` có `previousUsbPath`;
   - đọc `.goutputstream-ABC` không ra bản ghi `READ` (RED); đọc `tai-lieu.txt` vẫn ra (test giữ hành vi, đã GREEN). READ chỉ phát sau cửa sổ 5 giây, nên test phải cho thời gian trôi ít nhất 5 giây.

   Test `json-record` cho `previousUsbPath` được ghi và escape đúng. Mở rộng test dòng dài nhất ở `queue-test.cpp:67` với `previousUsbPath`.
2. **Agent.** Test validate chấp nhận bản ghi có `previousUsbPath` và từ chối khi vượt 4096.
3. **Central.** Test ingest lưu `previous_usb_path` và query trả `previousUsbPath`. Test migration V14 chạy trên PostgreSQL test như các migration trước. Sửa `FileActivityRemovalMigrationTest.java:49`: số migration chạy sau khi nâng từ V9 tăng từ 4 lên 5.
4. **Desktop.** Test `FileActivityView`/`DesktopViewTest`:
   - `RENAME` hiện **Đổi tên**, `MOVE` hiện **Di chuyển**;
   - chi tiết có **Đường dẫn cũ trên USB: /abc.txt**, **Đường dẫn trên USB: /abc-moi.txt**, không có dòng **Đường dẫn trên máy** khi trống;
   - cột Chương trình hiện `gnome-text-editor` khi `exe=/usr/bin/gnome-text-editor`, `program=gnome-text-edit`.
5. **Fixture.** `packaging/tests/test-file-monitor-integration.sh:226` đã có `mv` trên USB tạo `RENAME`. Kiểm thêm `previousUsbPath` của dòng đó. Không thêm stage mới.
6. **Tài liệu.** Theo §7.

## 5. Kiểm chứng tự động

- WSL: `make -C packaging/file-monitor all test`, `bash -n packaging/tests/test-file-monitor-integration.sh`, `bash packaging/tests/test-file-monitor-unit.sh`.
- `mvn -B -ntp -f client-agent/pom.xml test`.
- Central với PostgreSQL 18 test: `mvn -B -ntp -f admin-server/pom.xml test`.
- Desktop trên JDK 21: `mvn -B -ntp -f admin-desktop/pom.xml test` và `python -B admin-desktop/tools/check_design.py`.
- Không chạy song song nhiều bài nặng trên cùng máy. Không cần chạy lại bài tải 100 Agent, CI sẽ chạy.
- CI sau push: 8/8, fixture NTFS3 chạy thật.

## 6. Nghiệm thu native

Cập nhật E21 Phần A bước 6 trong `docs/LAB_ACCEPTANCE_GUIDE.md`: sau Rename, Desktop hiện **Đổi tên**, chi tiết có **Đường dẫn cũ trên USB: /tai-lieu.txt** và **Đường dẫn trên USB: /tai-lieu-moi.txt**. NOT EXECUTED trong slice.

## 7. Tài liệu

- `docs/API.md:60-64`: thêm `previousUsbPath` (tùy chọn, chỉ có với đổi tên/di chuyển). Nói rõ `usbPath` là đường dẫn tương đối so với gốc USB.
- `docs/adr/0005-usb-file-activity.md`: mục trường của bản ghi thêm đường dẫn cũ trên USB.
- `packaging/file-monitor/README.md:28`: thêm `previousUsbPath`.
- `docs/LAB_ACCEPTANCE_GUIDE.md`: theo §6.
- `admin-server/ops/POSTGRES_FLYWAY_BASELINE.md:3,7,21`: đổi "V1–V13"/"V13" thành V14 và thêm dòng V14 vào bảng migration (`:19`). `docs/DEVELOPER_GUIDE.md:70`: "V13" thành "V14". `BLUEPRINT.md:115`: thêm V14 vào câu về migration.

## 8. Bàn giao

- `git rm` plan này, stage toàn bộ candidate.
- Chạy gate với đủ scope ở §2.
- Reviewer nội bộ: linux-usb (helper), architecture (Agent, Central, migration, Desktop), qa-release (tài liệu, fixture). Họ phải chấp nhận đúng fingerprint đó.
- Ghi `.codex/handoff/file-activity-polish-candidate.md` gồm baseline, fingerprint, test RED/GREEN và kết quả lệnh ở §5, rồi dừng chờ Claude.
