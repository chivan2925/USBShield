# Plan: Harness không chạy tệp thực thi dưới `/run`

## 1. Mục tiêu và quyết định Owner

Job **Harness and packaging scripts** đỏ chập chờn ở `test-systemd-restart.sh`, ca `direct/readiness` và `normal/readiness`. Dấu hiệu luôn giống nhau: unit giả lập USBGuard kết thúc `Result=exit-code`, `NRestarts=5` (direct) hoặc `2` (normal), và các unit không hồi phục trong 30 s. Hai ca `kill` vẫn đạt.

Owner (07/12/2026) duyệt làm thành slice riêng sau khi `file-monitor-helper` xanh.

Bằng chứng từ log CI đã lưu trong `target/file-monitor-ci-*/`:

- Cả bốn lần đỏ đều chạy trên runner có `Cloud: AWS`: run #13 lượt 1, run #15, run #17 lượt 1 và lượt 2.
- Fixture NTFS3 trước đây đặt helper dưới `/run`. Trên runner AWS (run #13 lượt 2), unit fixture lỗi ngay khi start. Trên runner Azure (run #13 lượt 1), log chỉ có exit 1 và lỗi `losetup`, không có lỗi start unit; lỗi ở bước chờ mark home chỉ thấy ở các lần chẩn đoán sau. Sau khi chuyển sang `/var/tmp` (commit `85b824d`), fixture chạy được trên AWS.
- Ca readiness chạy `ExecStartPost=+$work/readiness`, với `work=$(mktemp -d /run/usbshield-boot-test.XXXXXXXX)` (`packaging/tests/test-systemd-restart.sh:17` và `:120`). Nếu `/run` mount `noexec`, mỗi lần start lỗi `203/EXEC`, unit restart tới giới hạn rồi `failed`. Ca `kill` không exec tệp nào trong `$work`, nên vẫn đạt.

Giả thuyết: runner AWS mount `/run` với `noexec`, runner Azure thì không. Log hiện có chỉ cho thấy tương quan, chưa in tùy chọn mount. Dòng `Work mount options` thêm trong slice này sẽ xác nhận hoặc bác giả thuyết. Slice chỉ sửa test, không đổi gói hay unit sản phẩm.

## 2. Scope

`--scope` được phép:

- `.codex/plans/ci-runner-noexec.md`
- `packaging/tests/test-systemd-restart.sh`
- `.codex/HARNESS.md`

Ngoài scope: unit, policy USBGuard, postinst, mã sản phẩm. Không đổi `RestartMode=direct`, `StartLimit*` hay thời gian trong `packaging/usbguard/40-usbshield-boot-policy.conf`.

Slice trước phải xong: `file-monitor-helper` (đã commit `8fe475f`, job USB file monitor xanh ở run #17).

Dừng và báo Owner nếu sau khi sửa, bất kỳ ca readiness nào còn lỗi (`run_case` trả khác 0, tức script thoát khác 0), ở WSL hay CI, dù tùy chọn mount là gì. Kèm dòng `Work mount options`, cloud của runner, trạng thái `ExecStartPost` và journal của unit. Khi đó nguyên nhân khác hoặc rộng hơn giả thuyết này.

## 3. Thiết kế

Trong `test-systemd-restart.sh`:

- Ghi đường dẫn và tùy chọn mount của `$work` ra stdout ngay sau `mktemp`, ví dụ `printf 'Work %s mount options: %s\n' "$work" "$(findmnt -no OPTIONS --target "$work")"`. Đây là bằng chứng cho từng lần chạy CI. Tên thư mục cũng là tiền tố unit, dùng để tra `journalctl`.
- Chạy script readiness qua trình thông dịch có đường dẫn tuyệt đối, không exec tệp trong `$work`:
  `ExecStartPost=+/bin/sh <script> <flag>`.
  Nội dung script và cờ `readiness-failed` giữ nguyên, nên ngữ nghĩa ca test không đổi: lần start đầu lỗi, lần restart sau đạt.
- Giữ `$work` dưới `/run` để socket giả lập nằm cùng loại vị trí với socket sản phẩm. `ListenStream` không bắt buộc `/run`; đây là lựa chọn để test sát sản phẩm. Bỏ `chmod 0755` cho script vì không còn exec trực tiếp.
- Trong nhánh không hồi phục (`else` sau `wait_recovered`, kể cả ca `normal/readiness` vẫn đạt nhờ dòng 141), ngoài `show_states`, in `systemctl show -p ExecStartPost "$daemon"` (trường `status=` cho mã thoát của lần chạy readiness gần nhất), cho biết `$work/readiness-failed` có tồn tại không, và `journalctl -u "$daemon" -b --no-pager -n 40`. Không dùng `ExecMainCode`/`ExecMainStatus`, vì hai trường này phản ánh tiến trình `sleep` chính chứ không phải readiness. Unit chỉ chạy `sleep` và `/bin/sh`, nên journal không có dữ liệu người dùng.

Trong `.codex/HARNESS.md`, thêm một câu vào mục CI: test chạy trên runner hosted không exec tệp dưới `/run`, vì một số runner mount `/run` với `noexec`. Hãy gọi qua `/bin/sh` hoặc đặt tệp thực thi dưới `/var/tmp`.

## 4. Các bước

1. Chạy `grep -rn "/run" packaging/tests/ .github/workflows/`. Xác nhận chỉ `test-systemd-restart.sh` exec tệp dưới `/run`. Ghi kết quả vào candidate file.
2. RED bắt buộc khi WSL có systemd (nếu không có thì ghi `NOT EXECUTED` kèm lý do). `/run` của WSL nhiều khả năng không `noexec`, nên chạy script gốc không tái hiện được lỗi. Làm như sau:
   - Các lệnh dưới đây chạy với root. Mount một tmpfs riêng: `d=$(mktemp -d /var/tmp/usbshield-noexec.XXXXXXXX)` rồi `mount -t tmpfs -o noexec,nosuid,nodev tmpfs "$d"`. Không đụng `/run` thật của máy.
   - Chép script ra thư mục tạm ngoài repo. Trong bản sao, đổi dòng 10 `repo=` thành đường dẫn tuyệt đối của repo và dòng 17 `mktemp` sang `mktemp -d <đường dẫn tuyệt đối của $d>/usbshield-boot-test.XXXXXXXX`. Ghi giá trị cụ thể, vì `sudo bash` không kế thừa biến `$d` và `set -u` sẽ dừng script.
   - Chạy bản sao của script **chưa sửa**. Ca readiness phải lỗi; lấy bằng chứng `203/EXEC` từ `journalctl` của unit giả lập, không chỉ từ dòng `did not recover`.
   - Dọn bằng chuỗi luôn chạy dù bản sao lỗi, ví dụ `bash <bản sao>; umount "$d"; rmdir "$d"`.
   Bốn log CI ở mục 1 là bằng chứng RED bổ sung.
3. Sửa như mục 3. GREEN: áp cùng thay đổi lên bản sao noexec ở bước 2 và chạy lại, rồi chạy `sudo bash packaging/tests/test-systemd-restart.sh` trên WSL. Kỳ vọng ở mục 5.
4. Cập nhật `.codex/HARNESS.md`.

## 5. Kiểm chứng tự động

- `bash -n packaging/tests/test-systemd-restart.sh`
- `sudo bash packaging/tests/test-systemd-restart.sh` trên WSL có systemd, và bản sao noexec ở bước 2: script thoát 0. Ba ca `direct/readiness`, `direct/kill`, `normal/kill` in `returned to active`. Ca `normal/readiness` có thể in một trong hai dòng, vì script coi ca normal là đạt khi daemon active và `NRestarts>0` (`packaging/tests/test-systemd-restart.sh:141`). Smoke hardening đạt. Với bản sao noexec, journal không còn `203/EXEC`.
- `python -B .codex/test_guard.py` → OK.
- CI sau push: job Harness xanh ngay lượt đầu. Ghi cloud của runner và dòng `Work mount options` vào candidate file hoặc báo cáo sau push. Nếu runner là AWS, tùy chọn có `noexec` và các ca readiness vẫn đạt: PASS. Nếu runner là AWS nhưng tùy chọn không có `noexec`, ghi giả thuyết là chưa được xác nhận và báo Owner, dù job xanh. Nếu runner là Azure, ghi ca AWS là `CONFIGURED_NOT_VERIFIED` cho tới lần CI đầu tiên chạy trên AWS.

## 6. Nghiệm thu native

Không có ca native mới. Slice chỉ đổi test CI.

## 7. Tài liệu

- `.codex/HARNESS.md`: câu về `/run` `noexec` ở mục CI.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/ci-runner-noexec.md`. Chạy gate với các scope ở mục 2. Cho subagent reviewer `qa-release` review đúng fingerprint đó. Ghi `.codex/handoff/ci-runner-noexec-candidate.md`, kèm kết quả grep ở bước 1, bằng chứng RED/GREEN và cloud của runner nếu có, rồi dừng chờ Claude review.
