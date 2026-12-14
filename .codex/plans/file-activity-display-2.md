# file-activity-display-2 — tiến độ khi thao tác trong VM và hiển thị gọn hơn

## 1. Mục tiêu và quyết định Owner

Thành viên test bản `r1-lab-eb07314` (VirtualBox, USB DataTraveler 2.0) và gửi ảnh Desktop. Các chức năng chính đã chạy. Đối chiếu ảnh với code, còn năm điểm cần sửa:
- Chép tệp 1 GB nhưng không thấy dòng **Đang chép**. Desktop chỉ poll khi cửa sổ Desktop đang được chọn (`DesktopController.java:562-563`, `:599-603`). Người test thao tác trong cửa sổ VM, nên Desktop ngừng cập nhật suốt lúc chép. Thanh tiến độ và nhãn `Đang chép 45% · đã chép/tổng` đã có sẵn (`FileActivityView.java:245-263`).
- Chi tiết thao tác Di chuyển hiện **Đường dẫn trên USB** trước **Đường dẫn cũ trên USB**, đọc bị ngược.
- Chi tiết hiện cả **Chương trình** (tên `comm` bị cắt, ví dụ `gnome-text-edit`) lẫn **Tệp thực thi**, trong khi cột bảng đã dùng tên đầy đủ.
- Dung lượng hiện số byte đầy đủ (ảnh chụp hiện `1,073,741,824 B`), khó đọc.
- Files (`nautilus`) tự đọc thử tệp khi làm mới thư mục, sinh dòng **Đọc trên USB** cho `test-1gb.bin` với Dung lượng 1 GB. Người xem dễ hiểu nhầm là đã đọc cả tệp.

Quyết định Owner 14/12/2026:
1. Desktop poll khi cửa sổ đang hiện và không bị thu nhỏ, không cần được chọn. Giữ nhịp 2 giây và giãn 10 giây khi lỗi.
2. Với đổi tên và di chuyển, hiện **Đường dẫn cũ trên USB** trước rồi **Đường dẫn mới trên USB**. Thao tác khác giữ **Đường dẫn trên USB**.
3. Bỏ dòng **Tệp thực thi** trong chi tiết. Dòng **Chương trình** dùng tên đầy đủ như cột bảng.
4. Dung lượng hiện dạng B/KB/MB/GB (cơ số 1024, như Windows) ở bảng, chi tiết và dòng đang chép.
5. Helper không phát bản ghi `READ` khi chương trình là `nautilus`.

Ngoài phạm vi: đổi API, DB hay dữ liệu đã lưu (`exe` vẫn lưu và trả về như cũ), đổi bố cục hay số cột.

## 2. Scope

Baseline là HEAD `vinhkhang` lúc Codex bắt đầu, khi plan này đã có trên nhánh (tree trùng `main@eb07314` cộng plan).

Scope gate (mỗi dòng là một `--scope`):
- `.codex/plans/file-activity-display-2.md`
- `packaging/file-monitor/`
- `admin-desktop/src/main/`
- `admin-desktop/src/test/`
- `admin-desktop/DESIGN.md`
- `docs/`

Không được: đổi Agent, Central, migration hay API; đổi CSS, bố cục hay số cột; thêm dependency.

Stop gate: lọc `nautilus` làm mất bản ghi chép USB → Máy hoặc Máy → USB do Files thực hiện thì dừng và báo.

## 3. Thiết kế

### 3.1 Poll khi cửa sổ còn hiện

`DesktopController.focusedWorkspace()` (`:599-603`) đổi thành điều kiện: `workspace.isVisible()`, window khác null, `window.isShowing()`, và nếu window là `Stage` thì `!stage.isIconified()`. Đổi tên method cho đúng nghĩa (ví dụ `visibleWorkspace()`). Các điều kiện khác của `pollFileActivity` (`:562-563`) giữ nguyên. Nếu có listener focus chỉ để khởi động lại poll, đổi sang listener cho `iconified`/`showing`.

### 3.2 Nhãn đường dẫn

`FileActivityView.detail` (`:323-332`):
- Có `previousUsbPath`: in **Đường dẫn cũ trên USB: /…** rồi **Đường dẫn mới trên USB: /…**.
- Không có: in **Đường dẫn trên USB: /…** như hiện tại.

`LOSSY_LABELS` khóa theo tên trường nên không cần thêm khóa. Với `usbPath`, cảnh báo lossy giữ nhãn "Đường dẫn trên USB".

### 3.3 Chương trình

- Dòng **Chương trình** trong chi tiết dùng `programName(row)` (`:270-273`).
- Bỏ `.append(field("Tệp thực thi", row.exe()))`.
- Trong `LOSSY_LABELS`, đổi nhãn của `exe` thành "Chương trình" để cảnh báo vẫn có nghĩa.

### 3.4 Dung lượng dễ đọc

Thay `size` (`:384-386`) và `liveSize` (`:258-263`) bằng một hàm chung:
- Dưới 1024 thì in `n B`.
- Còn lại chia 1024 tới KB, MB, GB, TB. Định dạng `vi-VN`, tối đa 1 chữ số thập phân, bỏ `,0`.
- Ví dụ: `4 B`, `1 KB`, `483,2 MB`, `1 GB`. `null` thì `—`.

Nhãn live giữ dạng `Đang chép 45% · 483,2 MB/1 GB`. Khi thiếu tổng thì `Đang chép · 483,2 MB`.

### 3.5 Bỏ READ của nautilus

Trong `Core::emitRead` (`core.cpp:217-221`), cạnh bộ lọc `.goutputstream-`, thêm `if (record.actor.program == "nautilus") return;`. Không lọc ở `closeRead` hay `reads_`, để suy luận chép USB → Máy (`:249-277`) và ghép `homeWrites_` vẫn chạy.

## 4. Các bước

1. **Helper.** Test trong `core-test.cpp`, phải RED trước khi sửa:
   - `nautilus` đọc một tệp trên USB và không ghi tệp nào trên máy: sau cửa sổ 5 giây, không có bản ghi `READ`.

   Hai test giữ hành vi (đã GREEN):
   - `nautilus` đọc tệp trên USB rồi ghi vào home: vẫn ra `COPY` `USB_TO_HOST`.
   - `gnome-text-editor` đọc tệp trên USB: vẫn ra `READ`.
2. **Desktop.** Test trong `DesktopViewTest` (hoặc test hiện có cho `FileActivityView`):
   - chi tiết Di chuyển có **Đường dẫn cũ trên USB: /abc.txt** đứng trước **Đường dẫn mới trên USB: /chivan 2/abc.txt**. Sửa assert hiện có ở `:216-217`;
   - chi tiết Đọc có **Đường dẫn trên USB:**, không có **Tệp thực thi**, và **Chương trình: gnome-text-editor** khi `exe=/usr/bin/gnome-text-editor`, `program=gnome-text-edit`;
   - dung lượng: `4` ra `4 B`, `1073741824` ra `1 GB`, `506658816` ra `483,2 MB`, `null` ra `—`;
   - điều kiện poll: tách logic thành hàm tĩnh có thể test (ví dụ nhận `showing`, `iconified`), test rằng cửa sổ hiện nhưng không được chọn vẫn poll, còn thu nhỏ thì không. Nếu cách hiện tại không test được mà không mở JavaFX thật, ghi lý do trong candidate.
3. **Tài liệu.** Theo §7.

## 5. Kiểm chứng tự động

- WSL: `make -C packaging/file-monitor all test`.
- Desktop trên JDK 21: `mvn -B -ntp -f admin-desktop/pom.xml test` và `python -B admin-desktop/tools/check_design.py`.
- Không chạy song song nhiều bài nặng. CI sau push phải xanh 8/8, fixture NTFS3 chạy thật.

## 6. Nghiệm thu native

E21 trong `docs/LAB_ACCEPTANCE_GUIDE.md`:
- Bước chuẩn bị 4 (`:91`): bỏ câu phải bấm vào cửa sổ Desktop. Thay bằng: đặt cửa sổ VM và Desktop cạnh nhau, không thu nhỏ Desktop.
- Bước 3 và 4: bỏ việc "bấm vào cửa sổ Desktop".
- Bước 6: Rename cho **Đường dẫn cũ trên USB: /tai-lieu.txt** rồi **Đường dẫn mới trên USB: /tai-lieu-moi.txt**.
- Nếu có ví dụ dung lượng dạng byte thì đổi theo §3.4.

NOT EXECUTED trong slice.

## 7. Tài liệu

- `docs/ADMIN_GUIDE.md:22`: "số byte" thành "dung lượng (B/KB/MB/GB)".
- `docs/ADMIN_GUIDE.md:28`, `docs/adr/0005-usb-file-activity.md:48`, `admin-desktop/DESIGN.md:25`: đổi "khi cửa sổ được chọn" thành "khi cửa sổ đang hiện và không bị thu nhỏ". Ở ADR và DESIGN, đổi "số byte" thành "dung lượng (B/KB/MB/GB)".
- `docs/LAB_ACCEPTANCE_GUIDE.md`: theo §6.
- `packaging/file-monitor/README.md` và ADR 0005: thêm một câu rằng helper không ghi READ của `nautilus` và `.goutputstream-*`. Nói rõ hệ quả: lần chép bằng Files mà helper không suy ra được nơi chép tới (nguồn mơ hồ, `core.cpp:257`, hoặc đích ngoài vùng người dùng hay trong thư mục ẩn, `:250`) trước đây ra READ, nay không để lại bản ghi.

## 8. Bàn giao

- `git rm` plan này, stage toàn bộ candidate, chạy gate với đủ scope ở §2.
- Reviewer nội bộ: linux-usb (helper) và architecture (Desktop, tài liệu). Cả hai phải chấp nhận đúng fingerprint đó.
- Ghi `.codex/handoff/file-activity-display-2-candidate.md` gồm baseline, fingerprint, test RED/GREEN và kết quả lệnh ở §5, rồi dừng chờ Claude.
