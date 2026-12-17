# ADR 0005 — Theo dõi hoạt động tệp trên USB

**Trạng thái** — D09 đã triển khai bản ghi kết quả, cờ bật/tắt theo máy trạm và tiến độ chép hai chiều. Nghiệm thu tổng theo [E21](../LAB_ACCEPTANCE_GUIDE.md#kiểm-hoạt-động-tệp-trên-usb-e21) còn chờ thực hiện.

## Bối cảnh

Owner mở lại việc theo dõi tệp, thay quyết định D04/D08 ngày 30/11/2026. Pilot cũ dùng Linux Audit và đã được gỡ ở V10. Pilot đó phụ thuộc `auditd`, sinh nhiều bản ghi ngoài phạm vi và thường chỉ kết luận được "chưa xác định". Linux không có sự kiện "sao chép". Hệ thống chỉ thấy một tiến trình đọc tệp này và ghi tệp khác, nên hướng sao chép là suy luận có bằng chứng, không phải quan sát trực tiếp.

## Quyết định

1. **Phạm vi thiết bị.** Chỉ USB lưu trữ đã được Allow, mount bằng driver kernel `ntfs3` trên Ubuntu 24.04 amd64. Filesystem khác hoặc NTFS qua FUSE (`ntfs-3g`) được báo `UNSUPPORTED_FILESYSTEM` và không thu dữ liệu.
2. **Cơ chế.** Một helper C++ chạy root dưới unit `usbshield-file-monitor.service`, tách khỏi Agent, dùng fanotify chế độ FID (`FAN_REPORT_DFID_NAME`):
   - Đánh dấu filesystem của mỗi mount USB hợp lệ cho tạo, xóa, đổi tên/di chuyển, mở, chạy (`FAN_OPEN_EXEC`), sửa (`FAN_MODIFY`, chỉ để biết tệp đang ghi), đọc xong (`CLOSE_NOWRITE`) và ghi xong (`CLOSE_WRITE`). Sự kiện mang handle của chính tệp (`FAN_REPORT_FID`), không chỉ thư mục cha.
   - Một nhóm fanotify riêng đánh dấu filesystem chứa `/home` cho `CLOSE_WRITE`, chỉ trong lúc theo dõi hoạt động USB gần đây. Hàng đợi kernel của nhóm này tràn thì chỉ mất suy luận USB → Máy, không mất sự kiện USB. Helper lọc theo PID trước khi resolve tên và chỉ giữ sự kiện của tài khoản có UID ≥ 1000 khi đường dẫn nằm trong phạm vi theo dõi và ghép được với hoạt động USB của cùng tiến trình.
   - Khi một tiến trình bắt đầu ghi hoặc đọc tệp USB, helper đọc `/proc/<pid>/fd` và `fdinfo` để tìm tệp nguồn hoặc đích đang mở trong phạm vi theo dõi, lấy dung lượng, vị trí ghi, `comm` và đường dẫn `exe`. Helper bỏ qua tệp nằm trong thư mục ẩn như `.local` và `.cache` trước khi xét tính duy nhất. Nếu còn nhiều đường dẫn phù hợp, helper bỏ qua lần suy luận đó. Việc này cần `CAP_SYS_PTRACE` (Owner duyệt 03/12/2026). Helper chỉ đọc danh sách tệp đang mở và metadata, không đọc nội dung.
   - Helper không giữ fd nào trên USB giữa hai lần đo, để **Tháo USB an toàn** không bị chặn.
   - Quyền tối thiểu: `CAP_SYS_ADMIN` cho fanotify, `CAP_DAC_READ_SEARCH` cho `open_by_handle_at`, `CAP_SYS_PTRACE` cho `/proc/<pid>/fd`. Helper không nhận lệnh từ người dùng hay từ mạng. Enforcement USB không phụ thuộc helper.
3. **Phân loại.**

   | Thao tác | Hướng | Mức bằng chứng |
   | --- | --- | --- |
   | Ghi tệp trên USB, kèm tệp nguồn trên máy nếu ghép được | `HOST_TO_USB` (Máy → USB) | `OBSERVED` cho tệp đích, nguồn `INFERRED` hoặc `UNKNOWN` |
   | Đọc tệp USB và cùng tiến trình ghi xong một tệp trong phạm vi theo dõi trong 5 giây. Tên hoặc dung lượng trùng, đích nằm ngoài thư mục ẩn | `USB_TO_HOST` (USB → Máy) | `INFERRED` |
   | Đọc tệp USB mà không ghép được đích trên máy, sau khi áp dụng bộ lọc đọc độc lập | `READ` (Đọc trên USB) | `OBSERVED` |
   | Chạy tệp thực thi trên USB (Owner chọn 03/12/2026) | `EXEC` (Chạy trên USB) | `OBSERVED` |
   | Tạo thư mục, xóa, đổi tên, di chuyển trong USB | `ON_USB` | `OBSERVED` |

   Mỗi bản ghi có tên tệp, đường dẫn tương đối trong USB, đường dẫn trên máy khi có, dung lượng, thời điểm, tài khoản Linux, tên chương trình và HASH USB. Bản ghi đổi tên hoặc di chuyển trên USB có thêm đường dẫn cũ tương đối so với gốc USB khi helper ghép được hai đầu thao tác. Sao chép thư mục được gộp thành một dòng có số tệp và tổng dung lượng, giữ chi tiết từng tệp. Đọc lặp lại cùng tệp bởi cùng tiến trình trong 60 giây được gộp làm một. Helper bỏ qua bản ghi đọc độc lập của `nautilus` (Files) và của tệp có tên bắt đầu bằng `.goutputstream-`. Ghi ra tệp tạm rồi đổi tên được gộp thành một dòng theo tên cuối.
4. **Trạng thái một lần chép.**

   | Trạng thái | Khi nào |
   | --- | --- |
   | `ACTIVE` (Đang ghi/Đang đọc) | Đã thấy mở hoặc sửa, chưa đóng |
   | `DONE` (Đã xong) | `CLOSE_WRITE`/`CLOSE_NOWRITE` và dung lượng khớp nguồn hoặc không có nguồn để so |
   | `INCOMPLETE` (Không đầy đủ) | Đóng nhưng dung lượng đích nhỏ hơn nguồn, ví dụ USB đầy |
   | `INTERRUPTED` (Bị gián đoạn) | Áp dụng cho cả hai chiều khi mount hoặc thiết bị biến mất trước khi đóng. Với USB → Máy, helper chỉ ghi khi đã thấy dung lượng tệp đích tăng. Nguyên nhân `REVOKED` nếu Agent vừa chặn đúng HASH đó, `UNPLUGGED` nếu USBGuard báo rút, còn lại `UNKNOWN` |
   | `UNKNOWN` (Không rõ) | Helper hoặc máy khởi động lại khi còn `ACTIVE` (`RESTART`), hàng đợi kernel tràn (`OVERFLOW`), tắt theo dõi giữa chừng (`DISABLED`), hoặc không có cập nhật quá 30 giây (`STALE`) |

   Tiến độ USB → Máy chỉ nhận đích cùng tên tệp trên USB và nằm ngoài thư mục ẩn. Nếu Files đổi tên đích vì trùng tên, lần chép không có dòng tiến độ hay bản ghi gián đoạn. Khi chép xong, helper vẫn có thể ghép bản ghi theo dung lượng.

   Để ghi gián đoạn USB → Máy, helper phải thấy dung lượng tại cùng đường dẫn đích tăng qua ít nhất hai lần lấy mẫu, cách nhau khoảng một giây. Nếu USB mất ngay sau khi bắt đầu chép, helper có thể đã hiện tiến độ nhưng chưa đủ mẫu để ghi gián đoạn.

   Dòng thư mục USB → Máy nhận trạng thái gián đoạn nếu nhóm còn mở lúc helper phát hiện mất mount, trong cửa sổ 5 giây sau tệp xong gần nhất. Nếu nhóm đã hết hạn, tệp bị cắt có thể hiện thành dòng riêng. Nếu sự kiện đóng tệp trên USB đến trước khi helper phát hiện mất mount, lần chép có thể hiện **Không đầy đủ** mà không có nguyên nhân, hoặc không có dòng nếu thiếu sự kiện đóng tệp trên máy.

   "Đã xong" nghĩa là chương trình đã ghi xong. Dữ liệu có thể còn trong bộ nhớ đệm của Ubuntu cho tới khi tháo USB an toàn. Thu hồi hoặc rút USB lúc đó vẫn có thể làm hỏng tệp. Giao diện ghi rõ điều này.
5. **Định danh USB.** Helper tìm thiết bị qua `maj:min` của mount trong `/sys/dev/block` và gửi cổng USB, VID:PID và serial. Agent ánh xạ sang HASH bằng snapshot USBGuard của chính nó (`via-port` trong rule thiết bị). Không ánh xạ được, hoặc hai USB nhân bản cùng định danh filesystem, thì để `UNKNOWN`.
6. **Hàng đợi và gửi lên Central.**
   - Bản ghi bắt đầu và kết thúc của mỗi lần chép đi qua hàng đợi bền vững riêng của helper, giới hạn 64 MiB hoặc 20.000 sự kiện, tách khỏi outbox sự kiện USB. Hàng đợi luôn giữ chỗ cho bản ghi kết thúc của mọi lần chép đang mở. Khi đầy, helper ghi một mốc gián đoạn và tiếp tục khi có chỗ.
   - Mỗi bản ghi là một dòng JSON. Mọi ký tự điều khiển trong tên tệp được escape, tên không phải UTF-8 được giữ thêm dạng base64, và độ dài có giới hạn. Helper, Agent và Central cùng kiểm các giới hạn này, nên tên tệp không thể chèn bản ghi giả.
   - Agent đọc theo thứ tự, gửi qua Agent API bằng credential của endpoint, ghi cursor trong tệp riêng sau khi xử lý xong lô. Helper chỉ xóa mục đã qua cursor. Central chống trùng theo `eventId` kèm digest nội dung, lấy workspace từ credential, và cho cùng kết quả dù bản ghi kết thúc tới trước bản ghi bắt đầu.
   - Helper ghi tiến độ chép hai chiều vào `/run/usbshield-file-monitor/live.json` tối đa mỗi giây khi có thay đổi. Agent đọc mỗi 2 giây trên luồng riêng và gửi lại mỗi 10 giây nếu còn mục đang chép. Central giữ ảnh chụp từng máy trong bộ nhớ theo workspace, với hạn 30 giây. Mất LAN thì bỏ tiến độ. Bản ghi kết thúc vẫn được gửi khi nối lại.
7. **Bật/tắt.** Mỗi máy trạm có cờ theo dõi tệp trong policy snapshot, **mặc định bật**. Admin đổi trong chi tiết máy trạm, việc đổi cờ được ghi audit và tăng revision. Agent ghi cờ cho helper bằng tệp tạm rồi đổi tên, lúc khởi động (từ checkpoint bền vững), khi khôi phục offline và trước khi ACK. Helper lưu giá trị cuối trong thư mục trạng thái riêng, nên thiếu tệp cờ là giữ giá trị cuối và trạng thái tắt còn sau reboot. Máy chưa đăng ký (chưa từng có cờ) thì helper không thu. Khi tắt, các bản ghi đã thu trước đó vẫn được gửi.
8. **Lưu trữ tại Central.** Giữ 30 ngày tính từ lúc nhận hoặc tối đa 200.000 bản ghi mỗi workspace, chạm mức nào trước thì dọn theo mức đó. Dọn hằng ngày và ghi số bản ghi đã dọn. Không xuất dữ liệu và không đọc nội dung tệp.
9. **Hiển thị.** Desktop có trang **Hoạt động tệp** với tìm kiếm, bộ lọc và 15 dòng lịch sử mỗi trang. Trang cập nhật khoảng 2 giây một lần khi cửa sổ đang hiện và không bị thu nhỏ. Cột **Trạng thái** hiện thanh tiến độ và dung lượng (B/KB/MB/GB/TB, cơ số 1024). Khi có tổng dung lượng, thanh hiện thêm phần trăm. Dòng tạm ở trang đầu không có lọc dùng cùng khóa với bản ghi lịch sử khi bản ghi tới. Dòng gộp mở được chi tiết từng tệp.

## Hệ quả

- Xóa thư mục trên USB sinh một dòng **Xóa** cho thư mục và từng tệp hoặc thư mục con bị xóa. Chép thư mục có thư mục con vào USB sinh thêm dòng **Tạo thư mục** cho mỗi thư mục con được tạo.
- Chọn nhiều tệp rồi chép vào một thư mục con trên USB có thể được gộp thành **Chép thư mục (N tệp)** mang tên thư mục đích. Chép vào gốc USB không gộp theo cách này. Chép trong cùng USB hiện là **Chép Máy → USB** với bằng chứng `UNKNOWN`.
- Phạm vi suy luận gồm `/home/<user>`, cùng `/tmp` và `/var/tmp` nếu chúng cùng filesystem với `/home` (Owner duyệt 07/12/2026). Đích trên `/dev/shm`, tmpfs, ổ mạng hoặc USB khác nằm ngoài phạm vi và có thể chỉ hiện **Đọc trên USB** nếu lượt đọc qua bộ lọc.
- Kết quả chép USB → Máy khi đã xong cần ghép được sự kiện đóng tệp ghi trên máy với sự kiện đọc USB. Suy luận đích qua `/proc` phục vụ tiến độ và ghi nhận gián đoạn. Nếu thiếu sự kiện đóng tệp trên máy hoặc ghép mơ hồ, lượt đọc của `nautilus` bị bộ lọc đọc độc lập loại và lần chép có thể không có dòng kết quả.
- Home đặt trên máy chủ mạng (NFS, thường gặp khi dùng tài khoản tập trung) có thể không theo dõi được bằng fanotify. Khi đó mất suy luận USB → Máy; bản ghi trên USB không đổi. Nghiệm thu dùng home trên ổ cục bộ.
- Script chạy qua trình thông dịch được ghi là Đọc. USB mount `noexec` không có bản ghi Chạy vì kernel từ chối chạy.

- Hướng `USB_TO_HOST` và đường dẫn nguồn của `HOST_TO_USB` là suy luận. Chúng có thể thiếu khi ứng dụng chép qua tiến trình khác (ví dụ dịch vụ GVfs), khi tệp nhỏ đóng quá nhanh, khi ghi qua `mmap` hoặc khi hàng đợi kernel tràn. Giao diện phải phân biệt `OBSERVED`, `INFERRED` và `UNKNOWN`.
- Helper có thể không ghép được lần chép tệp rất nhỏ nếu tệp đã đóng trước khi helper đánh dấu filesystem chứa `/home`. Với sự kiện đóng bên máy và `CLOSE_NOWRITE` trên USB, `exitedProcess` có thể lấy lại thế hệ PID gần nhất đã biết trong cache khi xác minh nó đã thoát. Lần chép dài cũng có thể không ghép được nếu tiến trình thoát giữa hai lô sự kiện và lượt lấy mẫu tiến độ đã dọn ứng viên. Trong các trường hợp đó, chỉ những lượt đọc qua bộ lọc mới có thể để lại dòng **Đọc trên USB**.
- Khi chương trình thoát trước lúc helper đọc được tiến trình, `CLOSE_WRITE` thiếu starttime chỉ được ghép nếu có đúng một transfer cùng volume và FID và transfer đó còn mở. PID phải trùng, writer phải là thế hệ có starttime đã biết gần nhất của PID trong cache và helper phải xác minh thế hệ đó đã kết thúc. Sự kiện đóng thiếu starttime không đủ điều kiện ghép được ghi riêng với danh tính không rõ. Nếu một tiến trình helper chưa thấy tái dùng PID, ghi cùng tệp và thoát trong độ trễ xử lý khi transfer còn mở, thao tác có thể được gán danh tính và nguồn của writer trước.
- `FAN_MODIFY` sinh một sự kiện cho mỗi lần ghi. Helper chỉ dùng nó để biết tệp nào đang ghi, rồi đo dung lượng bằng `fstat` tối đa mỗi giây cho tập tệp đang chạy có giới hạn.
- Đánh dấu filesystem chứa `/home` sinh nhiều sự kiện trong lúc có lần chép USB. Helper chỉ bật mark này khi cần, lọc theo PID trong bộ nhớ có giới hạn và báo gián đoạn khi quá tải. Hiệu năng được đo trong CI và nghiệm thu native.
- Hai USB nhân bản cắm cùng lúc có cùng định danh filesystem nên không phân biệt được. Bản ghi của chúng có USB `UNKNOWN`.
- fanotify không báo khi ntfs3 mất thiết bị. Helper theo dõi mountinfo và sysfs để phát hiện USB bị chặn hoặc rút.
- Gói Agent không cấu hình udisks2. Kiểm cách udisks2 trên Ubuntu 24.04 mount NTFS ở [phần chuẩn bị của E21](../LAB_ACCEPTANCE_GUIDE.md#kiểm-hoạt-động-tệp-trên-usb-e21). Nếu FSTYPE khác `ntfs3`, ghi **UNSUPPORTED** kèm FSTYPE.
- Nếu USB được mount thủ công dưới `/home`, helper chưa phân biệt FD trên mount đó với FD của tệp đích trong thư mục người dùng. Luồng nghiệm thu dùng mount của udisks dưới `/media/<user>`.
- Tên tệp có thể là dữ liệu nhạy cảm. Chỉ Admin của workspace sở hữu máy trạm được đọc. Log của helper và Agent không ghi tên tệp. Gỡ gói với purge xóa hàng đợi.
- Các giới hạn của bản ghi và luồng hiện hành nằm trong [kiến trúc](../ARCHITECTURE.md#helper-theo-dõi-tệp-usb) và [hướng dẫn Admin](../ADMIN_GUIDE.md#hoạt-động-tệp).
