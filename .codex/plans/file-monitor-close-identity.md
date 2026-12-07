# Plan: một lần `cp` vào USB chỉ tạo một bản ghi

## 1. Mục tiêu và quyết định Owner

Hiện một lần `cp` vào USB có thể sinh hai transfer `HOST_TO_USB` cho cùng tệp:

- Transfer A có danh tính (người dùng, chương trình, đường dẫn nguồn), mở từ `MODIFY` khi `cp` còn sống. Nó kết thúc `UNKNOWN/STALE` sau 30 giây.
- Transfer B không rõ danh tính, kết thúc `DONE`. Nó mở từ `CLOSE_WRITE` mà helper xử lý sau khi `cp` đã thoát và `/proc/<pid>/stat` đã mất.

Bằng chứng: test `anUnknownCloseDoesNotCompleteAnotherProcessGeneration` (`packaging/file-monitor/core-test.cpp:226`) và log CI #15. Trong log, mark home chỉ được gỡ khoảng 40 giây sau `cp`, vì transfer A giữ `watchesHome()` (`packaging/file-monitor/core.cpp:400`).

Owner duyệt hướng sửa ngày 07/12/2026, trước `file-activity-sync`. Theo đó, `CLOSE_WRITE` không rõ danh tính chỉ hoàn tất một transfer đang mở khi thỏa cả hai điều kiện:

- có đúng một transfer cùng FID;
- tiến trình ghi của transfer đó (PID, starttime) được xác minh là đã chết.

Slice cần Security review. Plan này thêm ba điều kiện chặt hơn để giảm rủi ro gán nhầm danh tính: transfer chưa đóng, PID của sự kiện đóng trùng PID của tiến trình ghi, và chưa thấy thế hệ tiến trình nào mới hơn của PID đó (mục 3). Rủi ro còn lại được ghi ở mục Bảo mật. Ba điều kiện này chỉ thu hẹp quy tắc Owner đã duyệt. Mọi trường hợp không thỏa giữ đúng hành vi hiện tại.

Quy tắc phân bổ là quyết định thiết kế lâu dài, nên được ghi vào [ADR 0005](../../docs/adr/0005-usb-file-activity.md).

Owner (07/12/2026) duyệt thêm vào slice này việc sửa bản ghi tóm tắt thư mục. Hiện với `HOST_TO_USB`, bản ghi `COPY_DIRECTORY` luôn được phát với `state = ACTIVE` dù mọi tệp đã `DONE`:

- `core.cpp:271` đặt `ACTIVE` trước `assignGroup`;
- `core.cpp:246` chép bản ghi đó làm tóm tắt;
- `core.cpp:349` giữ nguyên trạng thái tóm tắt khi một tệp `DONE`.

Bản tóm tắt còn mang `transferId` của tệp đầu tiên, trái với hợp đồng `README.md:19` ("Other records have an empty transfer ID"). Phải sửa trước khi `file-activity-sync` đọc dữ liệu này.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-monitor-close-identity.md`
- `packaging/file-monitor/core.hpp`
- `packaging/file-monitor/core.cpp`
- `packaging/file-monitor/core-test.cpp`
- `packaging/file-monitor/kernel-evidence.hpp`
- `packaging/file-monitor/kernel-evidence.cpp`
- `packaging/file-monitor/kernel-evidence-test.cpp`
- `packaging/file-monitor/file-monitor.cpp`
- `packaging/file-monitor/README.md`
- `packaging/tests/test-file-monitor-integration.sh`
- `docs/adr/0005-usb-file-activity.md`
- `docs/LAB_ACCEPTANCE_GUIDE.md`

Ngoài scope:

- định dạng JSON, queue, cursor, giới hạn bộ nhớ, unit systemd, quyền, capability và dependency;
- mã Agent, Central và Desktop;
- mọi thời gian chờ `copyWindow`, `renameWindow`, `staleWindow`.

Slice trước phải xong: `ci-runner-noexec` (đã commit `48aef93`, CI run #19 xanh 8/8).

Dừng và hỏi Owner nếu:

- cần đổi định dạng bản ghi, thêm trường hoặc thêm trạng thái;
- cần đọc `/proc` ngoài `/proc/<pid>/stat`;
- không viết được bộ dò "đã chết" theo đúng định nghĩa ở mục 3.

## 3. Thiết kế

### Bộ dò tiến trình đã chết (adapter)

Thêm vào `kernel-evidence.hpp/.cpp` hàm `bool processGone(int pid, std::uint64_t start)`. Hàm chỉ trả `true` khi đã xác minh được:

- `open("/proc/<pid>/stat")` lỗi `ENOENT` hoặc `ESRCH`; hoặc
- `read()` lỗi `ESRCH` (tiến trình bị reap giữa lúc mở và đọc); hoặc
- đọc được và `parseStartTime` trả một giá trị khác `start`, nghĩa là PID đã được dùng lại.

`EINTR` thì thử lại. Mọi trường hợp khác trả `false`: `pid <= 0`, lỗi khác (`EACCES`, `EMFILE`, `ENOMEM`…), đọc thiếu, không parse được, starttime trùng. Tiến trình zombie vẫn có `stat` với starttime cũ, nên bị coi là còn sống. Trường hợp này không cần xử lý, vì khi đó sự kiện đóng đã có starttime và đi đường đã biết danh tính.

Hàm `read()` hiện có nuốt `errno`, nên `processGone` mở tệp bằng `open(O_RDONLY|O_CLOEXEC)` riêng, dùng lớp `Fd` có sẵn trong `file-descriptor.hpp`, để phân biệt `ENOENT`/`ESRCH` với lỗi khác.

### Port trong Core (domain)

- `Core` nhận thêm tham số `Gone`, kiểu `std::function<bool(int pid, std::uint64_t start)>`: `Core(Sink, Id, Gone)`. Core không tự đọc `/proc`.
- `file-monitor.cpp` truyền `processGone`. Test truyền một lambda điều khiển được, có đếm số lần gọi.

### Quy tắc ghép (`packaging/file-monitor/core.cpp`)

Khi `event.kind == Kind::closeWrite` và `!event.process.start`, kiểm tra ghép **ở đầu `Core::handle`**, ngay sau các phép lọc có sẵn ở dòng 112–114 và **trước** `processKey` (dòng 125). Như vậy việc tạo mục tiến trình cho chính sự kiện đóng không thể đẩy mục của writer ra khỏi cache, và phép ghép cũng nằm trước giới hạn `maxPending` (dòng 268) và trước `assignGroup`. Chỉ dùng transfer `T` nếu thỏa **tất cả**:

1. Trong `transfers_` có đúng một mục có `FileKey` bằng `{event.volume, event.handle}`, và đó là `T`. Có từ hai mục trở lên thì không ghép.
2. `T` chưa đóng (`!T.closedAt`). Transfer đã đóng và đang chờ `renameWindow` thì không ghép. Đây là cách hiểu chặt của "transfer đang mở" trong quyết định Owner.
3. Khóa tiến trình của `T` có starttime đã biết (`std::get<1>` là `true`).
4. PID trong khóa của `T` bằng `event.process.pid`, và `event.process.pid > 0`.
5. Trong cache tiến trình, mục mới nhất (theo `recent_`) **có starttime đã biết** của PID đó chính là khóa của `T`. Không có mục nào có starttime đã biết cho PID đó (ví dụ mục của writer đã bị loại khỏi cache do giới hạn `maxProcesses` hoặc ngân sách handle) thì không ghép. Điều kiện này giữ nguyên ý của test `anUnknownCloseDoesNotCompleteAnotherProcessGeneration`: đã thấy thế hệ mới hơn của PID thì không ghép.
6. `gone_(pid, start)` của `T` trả `true`. Chỉ gọi `gone_` sau khi điều kiện 1–5 đạt.

Khi ghép:

- Áp sự kiện đóng lên `T` như một `CLOSE_WRITE` có danh tính: cập nhật `size`, `timestamp`, `lastActivity`, `device.ambiguous`, và đặt `closedAt = event.now`.
- Không đổi `actor`, `homePath`, `sourceSize`, `evidence`, `transferId` hay group.
- Không phát `START` mới.
- `T` kết thúc qua `finishClosed` sau `renameWindow` như hiện nay, và vẫn nhận tên cuối từ `MOVED_TO` theo luật hiện có.

Khi không ghép, giữ nguyên hành vi hiện tại: transfer độc lập không rõ danh tính và `STALE` cho `T`.

Khi ghép thành công, `handle` trả về sau khi áp sự kiện lên `T`, không gọi `processKey` và không tạo mục tiến trình không rõ starttime.

### Bản ghi tóm tắt thư mục (`Core::assignGroup`, `Core::finish`)

- Khi tạo tóm tắt ở `assignGroup`, khởi tạo `state = "DONE"`, `cause` rỗng và `transferId` rỗng, bất kể bản ghi của tệp đầu tiên. Các trường khác giữ như hiện nay.
- Trong `finish`, chỉ ghi `group.record.cause = cause` khi `state != "DONE"`, cùng lúc với việc hạ trạng thái. Như vậy một tệp `DONE` đến sau không xóa nguyên nhân của tệp trước đó đã `INCOMPLETE`, `INTERRUPTED` hoặc `UNKNOWN`. Trạng thái tóm tắt là trạng thái không phải `DONE` gần nhất, như code hiện tại.
- Không đổi điều kiện phát (`fileCount > 1`), thời điểm phát hay `type = "OP"`.
- Với `USB_TO_HOST`, `transferId` đã rỗng, và `finish` chạy ngay sau `assignGroup` (`core.cpp:226-228`), nên kết quả phát ra không đổi.

### Bảo mật

- Bảo đảm thực sự đến từ điều kiện 1–5: cùng FID, chỉ một transfer, transfer chưa đóng, cùng PID, và cache chưa thấy thế hệ nào mới hơn của PID đó. Hai writer, fd kế thừa qua `fork` hay truyền qua `SCM_RIGHTS` đều bị điều kiện 1 hoặc 4 loại.
- Điều kiện 6 (`gone_`) chỉ để đáp ứng quy tắc Owner. Nó không chặn thêm trường hợp gán nhầm nào: nếu writer còn sống thì sự kiện đóng mang PID của nó chính là của nó.
- Rủi ro còn lại: PID của writer bị dùng lại bởi tiến trình X mà helper chưa từng thấy với starttime đã biết. X ghi và đóng cùng tệp rồi thoát hẳn, tất cả trong độ trễ xử lý của helper và trong lúc `T` còn mở (tối đa 30 giây). Khi đó thao tác của X được gán danh tính, chương trình và `homePath` của writer cũ. Hiện nay thao tác này được để không rõ danh tính. Trường hợp này cần quay vòng toàn bộ không gian PID trong vài giây, rất khó xảy ra với `pid_max=4194304` và khả dĩ hơn với `pid_max=32768` khi helper chậm. Chỉ tài khoản được mount cho phép ghi mới có thể là X. USBShield không kiểm soát tùy chọn mount trên máy thật (do udisks2 hoặc quản trị viên đặt). Với kiểu mount phổ biến `uid=<user>` không cho người khác ghi, đó là chính người dùng sở hữu hoặc root. Fixture integration dùng `umask=0077`. README và ADR ghi rõ giới hạn này. Bước 1 của E21 đã ghi `pid_max`.
- Lỗi đọc `/proc` không bao giờ được coi là "đã chết".
- Không thêm quyền, đường đọc mới ngoài `/proc/<pid>/stat`, hay dữ liệu người dùng vào log.

## 4. Các bước

1. **RED Core.** Thêm vào `core-test.cpp` (cập nhật fixture `Test` nhận lambda `gone` mặc định trả `false`):
   - `aCloseAfterTheWriterExitedCompletesItsTransfer`:
     - `MODIFY` có danh tính `(42,1)` kèm nguồn trong home dung lượng 128, rồi `CLOSE_WRITE` cùng FID, PID 42, không có starttime, `size=128`, với `gone` trả `true`. Nguồn phải không lớn hơn 128, nếu không `finishClosed` sẽ cho `INCOMPLETE` (`core.cpp:356`).
     - `gone` được gọi đúng một lần với `(42,1)`.
     - Sau `advance(6)`: đúng hai bản ghi, `START` và `FINISH DONE` cùng `transferId`. `FINISH` giữ `actor.username == "tester"` và `homePath` của nguồn, `size == 128`.
     - Sau `advance(40)`: không có bản ghi mới (không còn `STALE`), và `watchesHome()` trả `false` khi hết cửa sổ.
   - `aCloseIsNotMergedUnlessTheWriterIsVerifiedGone`: như trên nhưng `gone` trả `false`. `gone` được gọi đúng một lần, chứng tỏ điều kiện 1–5 đã đạt. Kết quả đúng như hiện tại: transfer độc lập không rõ danh tính, `DONE`, rồi `STALE` cho transfer có danh tính.
   - `aCloseIsNotMergedIntoAnAlreadyClosedTransfer`: writer `(42,1)` có `MODIFY` rồi `CLOSE_WRITE` có danh tính; trong `renameWindow`, thêm `CLOSE_WRITE` không rõ danh tính từ PID 42 cùng FID. Không ghép, `gone` không được gọi, hành vi như hiện tại.
   - `aCloseIsNotMergedWhenTheWriterLeftTheCache`: mục tiến trình của writer bị loại khỏi cache trong khi transfer còn mở, bằng cách cho 4.096 PID khác nhau đi qua để chạm giới hạn `maxProcesses`. Không dùng ngân sách handle, vì cách đó loại cả mục khác. Không ghép, `gone` không được gọi.
   - `aGroupedCopyFinishesDoneWhenClosesLoseIdentity`: hai tệp trong cùng thư mục, nguồn trong home cùng cấu trúc (như `cp -r`), mỗi tệp `MODIFY` có danh tính rồi `CLOSE_WRITE` không rõ danh tính, `gone` trả `true`. Bản ghi `COPY_DIRECTORY` có `fileCount == 2`. Hai tệp có cùng `groupId`, mỗi tệp có đúng một `FINISH DONE` giữ `tester` và `homePath` của nó, và không có `STALE`. Trạng thái của bản ghi tóm tắt chỉ được assert sau bước 3.
   - `aCloseFromAnotherPidIsNotMerged`: sự kiện đóng có PID 43. `gone` không được gọi.
   - `aCloseIsNotMergedWithTwoOpenTransfersOfTheSameFile`: hai writer có danh tính, PID 42 và PID 44, cùng FID; sự kiện đóng không rõ danh tính từ PID 42. Không ghép.
   - Giữ `anUnknownCloseDoesNotCompleteAnotherProcessGeneration`, chạy với `gone` trả `true`. Vẫn không ghép, vì PID 42 có thế hệ mới hơn `(42,2)`. `gone` không được gọi.
   - Tách `aUniqueClosedWriterGetsTheFinalName` thành hai biến thể. Với `gone` trả `false`: giữ kỳ vọng hiện tại. Với `gone` trả `true`: chỉ một transfer, `FINISH DONE` tên `x`, giữ danh tính `tester` và `homePath`, không có `STALE`.

   Chạy `make -C packaging/file-monitor all test` và ghi các test mới lỗi trước khi sửa. Các test kỳ vọng ghép phải lỗi. Các test kỳ vọng không ghép có thể đạt ngay, nhưng các assert về số lần gọi `gone` chỉ có nghĩa sau khi thêm port.
2. **GREEN Core.** Thêm `Gone` vào `core.hpp/.cpp`, rồi cài quy tắc ở mục 3. Toàn bộ test Core đạt.
3. **Tóm tắt thư mục.** RED trước trong `core-test.cpp`:
   - `aHostToUsbFolderSummaryFinishesDone`: hai tệp `HOST_TO_USB` trong cùng thư mục, có danh tính, cùng đóng có danh tính. Tóm tắt `COPY_DIRECTORY` có `state == "DONE"`, `cause` rỗng, `transferId` rỗng, `fileCount == 2`, và `groupId` trùng với hai tệp.
   - `aFolderSummaryKeepsTheCauseOfAnEarlierFailure`: tệp thứ nhất có nguồn lớn hơn dung lượng lúc đóng nên kết thúc `INCOMPLETE`, tệp thứ hai `DONE` sau đó. Thêm một biến thể mà tệp thứ nhất kết thúc `UNKNOWN/STALE` (không đóng quá 30 giây) trong khi tệp thứ hai vẫn có hoạt động rồi `DONE`. Tóm tắt giữ trạng thái và `cause` của tệp thứ nhất.
   - Kiểm lại một test `USB_TO_HOST` có nhóm (nếu có sẵn) vẫn cho tóm tắt như cũ.

   Chỉ `aHostToUsbFolderSummaryFinishesDone` và biến thể `STALE` phải lỗi trước khi sửa. Biến thể `INCOMPLETE` đạt ngay trên code hiện tại và dùng để giữ hành vi. Sau đó sửa `assignGroup` và `finish` như mục 3. Sau bước này, test `aGroupedCopyFinishesDoneWhenClosesLoseIdentity` assert thêm tóm tắt có `state == "DONE"`.
4. **Adapter.** Thêm `processGone` cùng test trong `kernel-evidence-test.cpp`, rồi nối vào `file-monitor.cpp`. Các test:
   - PID của chính test với starttime thật trả `false`; với starttime khác trả `true`.
   - Tiến trình con đã thoát nhưng chưa reap (zombie) trả `false`, dùng starttime đọc khi con còn chạy. Trước phép kiểm này, chờ con thoát bằng `waitid(P_PID, child, &info, WEXITED | WNOWAIT)` để chắc nó đã là zombie. Sau `waitpid`, cùng lời gọi trả `true`.
   - `pid <= 0` trả `false`.
5. **Integration.** Trong `packaging/tests/test-file-monitor-integration.sh`, ở khối assert cuối (sau bước chờ gỡ mark home, khi mọi transfer đã kết thúc), thêm:
   - đúng một bản ghi `START` và đúng một bản ghi `FINISH` có `direction == 'HOST_TO_USB'` và `fileName == 'fixture-copy'`, cùng `transferId`, và `FINISH` có `state == 'DONE'`;
   - không có bản ghi `fixture-copy` nào có `cause == 'STALE'`.

   Không assert danh tính, vì `MODIFY` có thể đều đến sau khi `cp` thoát. In thêm một dòng thông tin, ví dụ `fixture-copy identity: present|absent`.
6. **Tài liệu** như mục 7.

## 5. Kiểm chứng tự động

- `make -C packaging/file-monitor all test` trên WSL Ubuntu 24.04: PASS, gồm các test mới ở bước 1, 3 và 4. Sau đó `bash packaging/tests/test-file-monitor-unit.sh`: PASS.
- `bash -n packaging/tests/test-file-monitor-integration.sh`: PASS.
- Integration NTFS3 cần root, loop device và kernel có `ntfs3`. Chạy trên WSL nếu được. Không được thì ghi `NOT EXECUTED` và dựa vào job CI **USB file monitor**.
- `python -B .codex/test_guard.py`: OK.
- CI sau push: cả 8 job xanh, kể cả **USB file monitor** với assert mới ở bước 5. Ghi dòng `fixture-copy identity` và thời gian từ lúc `cp` tới lúc gỡ mark home (theo timestamp trong log CI), để so với khoảng 40 giây trước đây.

## 6. Nghiệm thu native

Thêm vào bước 2 của mục E21 trong `docs/LAB_ACCEPTANCE_GUIDE.md`:

> Với `cp` một tệp nhỏ vào USB, kiểm queue chỉ có một bản ghi `FINISH` cho tệp đó, trạng thái `DONE`, và không có bản ghi `STALE` sau 30 giây.

Ghi `NOT EXECUTED` cho tới nghiệm thu tổng.

## 7. Tài liệu

- `packaging/file-monitor/README.md`: thêm một câu về quy tắc ghép `CLOSE_WRITE` không rõ danh tính và các điều kiện ở mục 3. Mở rộng giới hạn tái dùng PID hiện có (`README.md:34`) để nói rằng phép ghép cũng chịu giới hạn này, theo rủi ro còn lại ở mục Bảo mật. Ở dòng `groupId`, `fileCount` (`README.md:25`), ghi rằng trạng thái của tóm tắt là `DONE` trừ khi có tệp kết thúc khác `DONE`, khi đó là trạng thái và nguyên nhân của tệp đó gần nhất.
- `docs/adr/0005-usb-file-activity.md`, mục Hệ quả: thêm một gạch đầu dòng. Nội dung: khi chương trình thoát trước lúc helper đọc được tiến trình, sự kiện đóng được gán cho transfer đang mở duy nhất của tệp đó nếu cùng PID, helper chưa thấy thế hệ nào mới hơn của PID đó và tiến trình ghi đã kết thúc; ngược lại bản ghi được để không rõ danh tính. Nếu PID bị dùng lại bởi một tiến trình helper chưa từng thấy, ghi cùng tệp trong độ trễ xử lý của helper, thao tác đó có thể bị gán cho tiến trình ghi trước.
- Chưa có sơ đồ file monitor trong `diagrams/`, nên slice này không vẽ sơ đồ.

## 8. Bàn giao

- Stage toàn bộ candidate kèm `git rm .codex/plans/file-monitor-close-identity.md`.
- Chạy gate với các scope ở mục 2.
- Cho subagent reviewer `security` và `linux-usb` review đúng fingerprint đó. Có thể thêm `qa-release` cho phần integration.
- Ghi `.codex/handoff/file-monitor-close-identity-candidate.md`, kèm bằng chứng RED/GREEN, rồi dừng chờ Claude review.
