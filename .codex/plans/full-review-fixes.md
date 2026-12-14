# full-review-fixes — sửa sau review toàn repo

## 1. Mục tiêu và quyết định Owner

Review toàn repo ở `vinhkhang@4562c93` không tìm thấy BLOCKER hay MAJOR. Slice này sửa các finding MINOR và đồng bộ tài liệu. Thay đổi chính là trường hợp chép USB → Máy bị cắt ngang. Khi đó hiện chưa có bản ghi nào cho biết lần chép bị gián đoạn:
- Lần chép một tệp: dòng **Đang chép** biến mất.
- Lần chép thư mục: dòng gộp có thể hiện **Đã xong** dù chưa chép hết.

Quyết định Owner ngày 14/12/2026:
1. **FA-1 (Q5 a).** Khi volume USB biến mất, helper phát bản ghi `INTERRUPTED/UNKNOWN` cho các lần chép USB → Máy đang hiện tiến độ. Bản ghi này cũng đánh dấu dòng thư mục USB → Máy tương ứng. Agent gắn nguyên nhân `REVOKED`/`UNPLUGGED` như chiều Máy → USB. Central nhận trạng thái mới này.
2. **Q2 b.** Giữ trần live dùng chung cho mọi workspace và nâng lên 200 máy. Mỗi lần bỏ snapshot vì hết chỗ phải log WARN, có giới hạn tần suất.
3. **Q1 b.** `git rm` hai script không có consumer: `packaging/tests/check-usbshield-core.sh` và `packaging/tests/test-notifier-ipc-ubuntu.sh`.
4. **Q3 a.** Giữ nguyên cơ chế SKIP của test tích hợp NTFS3 trên CI.
5. **Q4 a.** Purge `.deb` giữ nguyên hành vi hiện tại. Chỉ ghi hành vi này vào IT_SETUP_GUIDE.
6. **Q6 b.** Xóa thư mục trên USB vẫn sinh mỗi mục một dòng **Xóa**. Chỉ ghi hành vi này vào tài liệu.
7. **Ngưỡng tải live (Owner 14/12/2026, hướng 1).**
   - Job `100 Agent load` ở commit `4ac41cc` fail ba lần liên tiếp chỉ vì p95 của `/file-activity/live` là 300,67 ms, trong khi ngưỡng là < 300 ms (`HundredAgentsLoadTest.java:636`). Mọi chỉ số khác đều đạt.
   - Vòng đọc Admin chỉ đọc route live khoảng 40 lần, nên p95 tính trên ít mẫu và dao động mạnh.
   - Nâng ngưỡng p95 của route live lên 500 ms, bằng ngưỡng p95 heartbeat. Ngưỡng 1000 ms của các route Admin khác giữ nguyên.
   - Owner cho phép bắt đầu slice dù CI của baseline đỏ vì đúng lỗi này. CI sau khi push slice phải xanh.
8. Hai sửa nhỏ ở Agent:
   - Live snapshot gửi lỗi thì phải được gửi lại.
   - Phản hồi không 2xx từ Central được log WARN kèm mã HTTP.

Liên quan: [ADR 0005](../../docs/adr/0005-usb-file-activity.md).

Ngoài phạm vi:
- Gộp các dòng **Xóa** khi xóa thư mục.
- Các NIT code S-2…S-6, A-3…A-6, D-1, P-2…P-5 (trừ phần tài liệu nêu ở §7).
- Migration, đổi schema DB, thêm dependency, đổi giao diện Desktop.

## 2. Scope

Baseline là HEAD `vinhkhang` lúc Codex bắt đầu, khi plan này đã có trên nhánh. Không có slice nào phải xong trước.

CI của baseline được phép đỏ, nhưng chỉ khi job `100 Agent load` là job duy nhất fail và lý do duy nhất là assert p95 `/file-activity/live` < 300 ms (§1 mục 7). Nếu có job khác fail hoặc assert khác fail, dừng và báo.

Scope gate (mỗi dòng là một `--scope`):
- `.codex/plans/full-review-fixes.md`
- `packaging/file-monitor/`
- `packaging/tests/check-usbshield-core.sh`
- `packaging/tests/test-notifier-ipc-ubuntu.sh`
- `admin-server/src/main/java/com/group/usbshield/server/fileactivity/`
- `admin-server/src/test/`
- `client-agent/src/main/java/com/group/usbshield/agent/sync/`
- `client-agent/src/test/java/com/group/usbshield/agent/sync/`
- `docs/`
- `diagrams/deployment.svg`
- `diagrams/policy-sync.svg`
- `README.md`

Không được:
- Thêm migration hoặc đổi check constraint. Cột `state` và `cause` của `usb_file_activity` (V13) không có check theo hướng chép, và `agent_cause` đã cho phép `REVOKED`/`UNPLUGGED` khi `INTERRUPTED/UNKNOWN`.
- Đổi Desktop, unit systemd, maintainer script, quyền helper hay dependency.
- Đổi định dạng queue (schema vẫn là 1).

Stop gate:
- Cần migration hoặc đổi schema để Central nhận bản ghi mới: dừng và báo.
- Bản ghi `INTERRUPTED` USB → Máy xuất hiện cả khi không có lần chép, ví dụ chỉ mở xem tệp trên USB: dừng và báo.

## 3. Thiết kế

### 3.1 Helper: chép USB → Máy bị cắt ngang (FA-1)

Lần chép USB → Máy đang chạy nằm trong `Core::openReads_`. Bản ghi của nó đã có các trường sau:
- `direction=USB_TO_HOST`, `operation=COPY`.
- `sourceSize`: dung lượng trên USB.
- Khi `sampleLive` tìm được đích (`core.cpp:483-494`): `transferId` mới, `homePath` và `size` (đã chép).

Hiện `Core::removeVolume` (`core.cpp:563-569`) xóa các mục này mà không phát bản ghi nào. Sửa thành, với mỗi `openReads_` thuộc volume bị gỡ:
- **Không có `transferId`:** xóa như cũ. Lần mở này chưa từng hiện là lần chép, ví dụ chỉ mở xem tệp.
- **Có `transferId`:**
  1. Lấy bản sao của `live.record`, đặt `type="OP"`, `evidence="INFERRED"`. Giữ `transferId`, `homePath`, `size`, `sourceSize`, `actor` và `device`.
  2. Gọi `assignGroup(processKey, groupEvent, record)`, với `groupEvent.volume` là volume bị gỡ và `groupEvent.now = now`, giống `observeHome` (`core.cpp:265-277`).
  3. Gọi `finish({record, now, {}, group}, "INTERRUPTED", "UNKNOWN", timestamp, now)`. `finish` đã gửi bản ghi, giảm `active`, tăng `fileCount` và chép trạng thái lỗi sang dòng nhóm (`core.cpp:395-415`). `advance` gửi dòng `COPY_DIRECTORY` khi `fileCount > 1` như cũ.

Giới hạn đã biết, được ghi vào ADR theo §7:
- **Nhóm hết hạn trước khi tệp bị cắt.** Nhóm USB → Máy chỉ còn mở trong `copyWindow` (5 giây) sau tệp xong gần nhất (`core.cpp:11`, `:413`, `:455-458`). Nếu tệp bị cắt chép lâu hơn khoảng đó, dòng thư mục cũ đã được gửi với **Đã xong**, còn tệp bị cắt hiện thành dòng **Bị gián đoạn** riêng. `assignGroup` chỉ trả key khi nhóm tồn tại hoặc vừa được tạo, nên `groups_.at` an toàn và không đếm trùng.
- **Sự kiện đóng tới trước khi helper thấy mount mất.** Nếu helper xử lý `closeRead` của tệp USB trước, `transferId` chuyển sang `reads_` (`core.cpp:159-160`). Khi đó lần chép kết thúc qua `observeHome` thành **Không đầy đủ** không có nguyên nhân, hoặc không để lại dòng nào nếu không có sự kiện đóng phía máy. Thứ tự này chỉ kiểm được trên máy thật (B5).

Chiều Máy → USB (`closeVolume`) giữ nguyên. Bản ghi `OP` vẫn có `transferId`. `json-record.cpp` đã ghi `state` và `cause` cho mọi loại bản ghi, nên không cần đổi.

### 3.2 Central: nhận `OP COPY USB_TO_HOST` bị gián đoạn

`FileActivityRecord.parse`, nhánh `OP` không phải summary (`FileActivityRecord.java:55-56`): đổi `completed(state) && cause.isEmpty()` thành `finalState(state, cause, Set.of())`. Như vậy chiều này chấp nhận `DONE` hoặc `INCOMPLETE` không có cause, hoặc `INTERRUPTED/UNKNOWN`. Chiều này vẫn bắt buộc `evidence=INFERRED` và vẫn từ chối `UNKNOWN` kèm cause.

Các phần sau đã tổng quát, không cần sửa:
- `completesLive` (`FileActivityIngest.java:109-111`) xóa mục live cùng `transferId`.
- `agentCause` được lưu theo `interrupted()`.
- Desktop hiện nhãn trạng thái chung (`FileActivityView.java:308-316`).

### 3.3 Agent

- `QueuedFileActivity.validate` không kiểm `state`, nên giữ nguyên. `FileActivityEvidence.attribute` gán nguyên nhân cho mọi bản ghi `INTERRUPTED/UNKNOWN` (`FileActivityEvidence.java:185-187`), nên chiều USB → Máy được hưởng ngay.
- **A-1, `FileActivityLive.java:117-121`.** Chỉ gán `lastGeneration = revision` và `refreshAt = now.plus(REFRESH)` khi `delivered == true`. Gửi lỗi thì giữ giá trị cũ, để lượt sau (sau `backoffUntil`) gửi lại cùng generation, kể cả snapshot rỗng.
- **A-2, `AdminServerClient.readSyncResponse` (`:287-293`).** Khi phản hồi không 2xx:
  - Log WARN dạng `Central returned HTTP {status} for {route}`. Không log header, body hay token.
  - Chỉ log khi mã khác lần log trước. Các lần lặp lại log ở mức debug.
  - Gặp 2xx thì reset mã đã nhớ.

  Truyền tên route (`heartbeat`, `policy`) từ caller. Heartbeat và policy có thể chạy trên hai thread, nên nhớ mã theo từng route, ví dụ mỗi route một `AtomicInteger`. Chuỗi debug ở `HeartbeatCoordinator.java:226` có thể đổi thành `Heartbeat response unavailable`.

### 3.4 Central: trần live (Q2 b)

`FileActivityLiveStore`:
- Đổi `MAX_ENDPOINTS` từ 100 thành 200.
- Khi `replace` hoặc `complete` bỏ snapshot vì `hasRoom` trả false, tăng một bộ đếm. Log WARN tối đa một lần mỗi 60 giây theo `clock`, nội dung `File activity live snapshot dropped: endpoint limit 200 reached ({count} since last warning)`, rồi reset bộ đếm.
- Không log workspace hay endpoint. Không đổi chữ ký public.

### 3.5 Xóa script không consumer (Q1 b)

`git rm` hai script ở §2. Sau khi xóa, `git grep` tên hai tệp phải không còn kết quả. Bước CI `Shell syntax` dùng `git ls-files`, nên không cần sửa workflow.

## 4. Các bước

1. **Helper.** Thêm test vào `packaging/file-monitor/core-test.cpp`. Ba test đầu phải RED trước khi sửa:
   - `aUsbToHostLiveCopyIsInterruptedWhenTheVolumeGoes`:
     - Tiến trình uid ≥ 1000 mở một tệp trên USB.
     - `sampleLive` với `Destination` trả đích trong home, để tệp có `transferId`.
     - Gọi `removeVolume`.
     - Kỳ vọng đúng một bản ghi `OP COPY USB_TO_HOST`, `evidence=INFERRED`, `INTERRUPTED/UNKNOWN`, cùng `transferId` và `homePath` đích.
   - `aUsbToHostFolderSummaryIsInterruptedWhenTheVolumeGoes`:
     - Hai tệp của cùng thư mục chép xong qua `observeHome`, cùng một nhóm.
     - Trong vòng 5 giây sau tệp thứ hai, tệp thứ ba được mở và có live `transferId`.
     - Gọi `removeVolume`, rồi `advance` qua cửa sổ.
     - Kỳ vọng dòng `COPY_DIRECTORY` có `state=INTERRUPTED`, `cause=UNKNOWN`, `fileCount=3`.
   - `anOpenUsbFileWithoutLiveIdentityLeavesNoRecordOnRemoval`: mở tệp trên USB nhưng chưa có đích, rồi gọi `removeVolume`. Kỳ vọng không có bản ghi mới.
   - Test thứ tư khóa hành vi đã có, nên GREEN ngay. `aHostToUsbFolderSummaryIsInterruptedWhenTheVolumeGoes` (FA-3):
     - Một tệp đã đóng, một tệp đang ghi.
     - Gọi `removeVolume`, rồi `advance`.
     - Kỳ vọng dòng gộp `INTERRUPTED/UNKNOWN` với `fileCount=2`.

   Sau đó sửa `core.cpp` theo §3.1. Chỉ thêm khai báo vào `core.hpp` nếu cần.
2. **Central.** Trong `FileActivityAgentIntegrationTest`. Lỗi từng phần tử trả HTTP 200 kèm `result` theo phần tử (`docs/API.md:54`, `FileActivityAgentIntegrationTest.java:231`). HTTP 422 chỉ dành cho lô hỏng.
   - Phải RED trước khi sửa: Agent gửi `OP COPY USB_TO_HOST` `INTERRUPTED/UNKNOWN`, `evidence=INFERRED`, có `transferId` và `agentCause=REVOKED`. Kỳ vọng HTTP 200 với `$[0].result == "ACCEPTED"`. Danh sách Admin có dòng `state=INTERRUPTED`, `agentCause=REVOKED`, `recordKey` bằng `transferId`. Mục live cùng `transferId` bị xóa.
   - GREEN ngay, dùng để khóa contract: cùng bản ghi với `state=UNKNOWN`, `cause=STALE`. Kỳ vọng HTTP 200 với `$[0].result == "INVALID"`.

   Sau đó sửa `FileActivityRecord` theo §3.2.
3. **Central live.** Trong `FileActivityLiveStoreTest`:
   - 200 endpoint khác nhau đều được nhận, endpoint thứ 201 bị bỏ khi 200 mục còn hạn. Test phải RED với trần 100.
   - Endpoint đã có snapshot vẫn được thay snapshot khi store đầy.

   Sau đó sửa theo §3.4. Test log WARN là tùy chọn. Nếu không test, ghi lý do trong candidate.
4. **Agent.**
   - `FileActivityLiveTest`, phải RED trước khi sửa: lần gửi đầu trả false. Sau khi qua backoff, lượt kế tiếp gửi lại cùng generation. Lặp lại với snapshot rỗng.
   - `FileActivityEvidenceTest`: thêm ca `OP COPY USB_TO_HOST INTERRUPTED/UNKNOWN` sau lượt Revoke `CONFIRMED`, kỳ vọng cause `REVOKED`. Test này GREEN ngay, dùng để khóa contract.
   - `AdminServerClientContractTest`: heartbeat trả 401 hai lần thì có một WARN chứa `401`, và log không chứa giá trị token. Nếu không bắt log được mà không thêm dependency, chỉ test rằng giá trị trả về vẫn là `Optional.empty()` và ghi lý do trong candidate.

   Sau đó sửa theo §3.3.
5. **Bài tải.** Trong `admin-server/src/test/java/com/group/usbshield/server/load/HundredAgentsLoadTest.java:636`, đổi ngưỡng p95 của `LIVE_ROUTE` từ `300d` thành `500d`. Không đổi tải, chu kỳ đọc hay các ngưỡng khác. Bước này không có test RED vì chính nó là test. Kiểm chứng bằng job CI `load` sau push.
6. **Packaging.** Xóa hai script theo §3.5.
7. **Tài liệu.** Theo §6 và §7.

## 5. Kiểm chứng tự động

- WSL hoặc Ubuntu: `make -C packaging/file-monitor all test`.
- JDK 21:
  - `mvn -B -ntp -f client-agent/pom.xml test`
  - `mvn -B -ntp -f admin-server/pom.xml test`, với PostgreSQL 18 test theo DEVELOPER_GUIDE.
- Sau bước `git rm` plan ở §8.1: `git grep -n "check-usbshield-core\|test-notifier-ipc-ubuntu"` không có kết quả.
- `python -B .codex/test_guard.py` và gate ở §8.
- Không chạy bài tải 100 Agent ở máy local. Không chạy song song nhiều bài nặng.
- CI sau push phải xanh 8/8.

## 6. Nghiệm thu native

E21 trong `docs/LAB_ACCEPTANCE_GUIDE.md`:
- **Đoạn mở đầu (`:61`).** Đổi "Lệnh terminal chỉ dùng để kiểm trạng thái trong phần chuẩn bị" thành "Lệnh terminal chỉ dùng cho phần chuẩn bị, kiểm trạng thái và bước B4".
- **Chuẩn bị (`:95`).** Dặn giữ một bản `tai-lieu.txt` trên Windows để chép lại vào USB trước buổi trình bày.
- **Phần A (`:99`).** Thêm một câu: dòng **Đọc trên USB** của chương trình tạo ảnh xem trước (không phải `nautilus`) có thể xuất hiện khi mở thư mục USB, và đó là hành vi bình thường.
- **B2 (`:122`).** Đổi "chọn **Thu hồi quyền** trên Desktop" thành "mở trang **USB** và bấm **Thu hồi** trên dòng USB".
- **Thêm B5. Thu hồi quyền khi đang chép USB → Máy.**
  1. Sau B2, cắm USB vào Windows, chạy `chkdsk <ổ>: /f`, xóa `tep-lon.iso` dở dang trên USB nếu còn, tháo an toàn rồi cắm lại vào VM. Allow lại USB nếu cần.
  2. Copy/Paste `~/Demo/tep-lon.iso` vào USB và chờ **Đã xong**. Tháo an toàn, cắm lại vào VM để lần đọc lấy dữ liệu từ USB thật.
  3. Tạo thư mục `~/Nhan`. Kéo `tep-lon.iso` từ USB thả vào `~/Nhan`. Không thả vào `~/Demo`, vì tệp nguồn ở đó sẽ bị ghi đè. Khi Desktop hiện **Đang chép** ở chiều **Chép USB → Máy**, mở trang **USB** và bấm **Thu hồi**.
  4. Kỳ vọng: Desktop hiện **Chép USB → Máy · Bị gián đoạn · Thu hồi quyền** trên cùng dòng. Nếu Desktop hiện **Không đầy đủ** hoặc dòng biến mất, ghi FAIL kèm ghi chú kết quả thấy được (xem giới hạn ở §3.1).
  5. Sau ca: Allow lại, xóa thư mục `~/Nhan`, rồi làm bước `chkdsk`.
- Sửa đoạn "Sau Phần B" cho phù hợp. Cập nhật bảng E21 (`:55`) nếu nội dung nhắc tới các mục Phần B.

Tất cả các ca trên là NOT EXECUTED trong slice.

## 7. Tài liệu

- **`docs/adr/0005-usb-file-activity.md`**
  - Dòng `INTERRUPTED` trong bảng trạng thái (`:36`): ghi rõ áp dụng cho cả hai chiều. Chiều USB → Máy chỉ có bản ghi khi lần chép đã hiện tiến độ (helper đã xác định đích). Ghi luôn hai giới hạn ở §3.1:
    - Dòng thư mục USB → Máy chỉ nhận trạng thái gián đoạn khi tệp bị cắt bắt đầu trong khoảng 5 giây sau tệp xong trước đó.
    - Nếu sự kiện đóng tới trước khi mount mất, kết quả có thể là **Không đầy đủ** không có nguyên nhân.
  - Đoạn hiển thị gộp (`:28`) hoặc mục Hệ quả, thêm:
    - Xóa thư mục trên USB sinh một dòng **Xóa** cho mỗi tệp và thư mục con (Q6).
    - Chép thư mục có thư mục con sinh thêm dòng **Tạo thư mục** riêng cho mỗi thư mục con.
    - Chọn nhiều tệp rồi chép vào một thư mục con trên USB được gộp thành **Chép thư mục (N tệp)**, mang tên thư mục đích. Chép vào gốc USB thì không gộp.
    - Chép trong cùng USB hiện là **Chép Máy → USB** với bằng chứng `UNKNOWN`.
  - Mục 9 (`:48`): đơn vị thêm TB.
- **`docs/ADMIN_GUIDE.md:22-23`**
  - Đơn vị thêm TB.
  - **Bị gián đoạn** áp dụng cho cả hai chiều chép.
  - Thêm một câu về các dòng **Xóa** khi xóa thư mục.
- **`docs/API.md`**
  - `:15`: ghi `hostname` và `agentVersion` là tùy chọn.
  - `:52-56`: `OP COPY USB_TO_HOST` có thể ở trạng thái `INTERRUPTED/UNKNOWN` và nhận `agentCause`.
  - `:68`: giới hạn 200 máy.
- **`docs/ARCHITECTURE.md:81`**: 200 máy.
- **`docs/DEVELOPER_GUIDE.md:48`**: đổi "Ngưỡng p95 của `/api/admin/file-activity/live` là dưới 300 ms" thành "dưới 500 ms".
- **`docs/LAB_ACCEPTANCE_GUIDE.md:181`**: đổi "p95 dưới 300 ms cho `/api/admin/file-activity/live`" thành "dưới 500 ms".
- **`docs/DEVELOPER_GUIDE.md:32`**: bullet CI bổ sung các phần còn thiếu:
  - Job USB file monitor (unit và NTFS3).
  - Các bài kiểm boot order, listener deadline, socket upgrade và restart.
  - Build DEB.
  - Job `load`.
- **`docs/IT_SETUP_GUIDE.md`**: thêm mục ngắn "Gỡ cài đặt Agent" theo `packaging/agent-deb/DEBIAN/prerm` và `postrm`:
  - `apt remove` dừng dịch vụ, gỡ grant `usbshield-managed` và ACL.
  - `apt purge` xóa thêm `/var/lib/usbshield-file-monitor`.
  - Cả hai đều giữ `/etc/usbshield-agent/agent.env` và `/var/lib/usbshield-agent/` (credential đăng ký). Muốn xóa hết thì xóa tay hai đường dẫn này và thu hồi credential Agent trên Central.
  - Thêm một câu: không sửa tay `/etc/usbguard/rules.conf` sau khi cài. Rule `allow` lạ làm USBGuard không khởi động.
- **`packaging/file-monitor/README.md:25-27`**: `COPY` OP chiều `USB_TO_HOST` có thể là `INTERRUPTED/UNKNOWN`.
- **`README.md:9`**: đổi thành "nhấp đúp `Install-USBShield.cmd` rồi đồng ý UAC", thống nhất với IT_SETUP_GUIDE.
- **`diagrams/deployment.svg` và `diagrams/policy-sync.svg`**: thêm "Luồng hiện hành" vào `<desc>`. Nếu sơ đồ có dòng phụ đề thì thêm cả vào đó, như `file-monitor.svg:19`.

## 8. Bàn giao

1. `git rm` plan này, stage toàn bộ candidate (kể cả hai tệp bị xóa), rồi chạy `python -B .codex/check.py --baseline <sha>` với đủ các `--scope` ở §2.
2. Reviewer nội bộ:
   - linux-usb: helper.
   - security: Central và Agent.
   - qa-release: tài liệu, E21, ngưỡng tải ở §4 bước 5 và việc đổi 300 ms thành 500 ms trong tài liệu.

   Cả ba phải chấp nhận đúng fingerprint đó.
3. Ghi `.codex/handoff/full-review-fixes-candidate.md` gồm baseline, fingerprint, test RED/GREEN, kết quả các lệnh ở §5 và các mục NOT EXECUTED, rồi dừng chờ Claude.
