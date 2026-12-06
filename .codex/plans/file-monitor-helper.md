# Plan: helper theo dõi tệp USB (fanotify)

## 1. Mục tiêu và quyết định Owner

Phần đầu của D09 theo [ADR 0005](../../docs/adr/0005-usb-file-activity.md): helper root `usbshield-file-monitor` trên Ubuntu ghi bản ghi hoạt động tệp USB vào hàng đợi bền vững. Slice này chưa gửi lên Central (slice `file-activity-sync`) và chưa có giao diện (slice `file-activity-desktop`). Tính năng chia thành ba slice để mỗi slice là một candidate với tối đa ba vòng review như AGENTS.md.

Quyết định Owner (03/12/2026):

- theo dõi hai chiều, kèm thao tác đọc và chạy tệp trên USB;
- chỉ NTFS (`ntfs3`);
- helper chạy root với `CAP_SYS_ADMIN`, `CAP_DAC_READ_SEARCH` và `CAP_SYS_PTRACE`;
- hàng đợi 64 MiB hoặc 20.000 bản ghi;
- gộp các lần đọc trong 60 s và gộp theo thư mục;
- chỉ suy luận nguồn/đích trong `/home/<user>`.

Thứ tự: sau slice `cleanup-hardening`.

## 2. Scope

`--scope` được phép:

- `.codex/plans/file-monitor-helper.md`
- `packaging/file-monitor/` (mới)
- `packaging/agent-deb/` (gồm `DEBIAN/postrm` mới), `packaging/scripts/build-deb.sh`, `packaging/scripts/build-deb.ps1`, `packaging/tests/`
- `.github/workflows/ci.yml`, `.codex/HARNESS.md` (bảng job CI)
- `docs/IT_SETUP_GUIDE.md`, `docs/ARCHITECTURE.md`, `docs/DEVELOPER_GUIDE.md`, `docs/LAB_ACCEPTANCE_GUIDE.md`

Ngoài scope: Java, schema, Desktop.

Dependency: không thêm runtime dependency ngoài thư viện chuẩn C++ và `libc`. Gói `ntfs-3g` chỉ được cài trong CI để tạo ổ test.

Dừng và hỏi Owner nếu:

- bước 0 cho thấy udisks2 trên Noble mount NTFS bằng `ntfs-3g` theo mặc định, và cách duy nhất là đổi cấu hình udisks2 cho toàn máy;
- ntfs3 không mã hóa được file handle cho `FAN_REPORT_FID` hoặc `FAN_REPORT_DFID_NAME`;
- cần quyền ngoài ba capability trên;
- test tích hợp cho thấy nhóm fanotify của home vẫn tràn hàng đợi kernel khi chỉ bật trong lúc có lần chép;
- helper không thể resolve tên mà không giữ fd lâu dài trên USB (Tháo USB an toàn sẽ thất bại).

## 3. Thiết kế

**Bước 0 — udisks2.** Làm trước mọi code. Trong CI, tải `.deb` `udisks2` và `libblockdev-fs` của Noble, hoặc đọc source gói, để xác định driver mặc định cho NTFS: `ntfs3`, hay `ntfs`/`ntfs-3g`. Ghi bằng chứng vào candidate file. Nếu không phải `ntfs3` thì dừng theo mục 2.

**Cấu trúc.** C++17, `Makefile` theo mẫu `packaging/revoke-helper/Makefile`, `-Wall -Wextra -Werror`. Lõi thuần gồm phân loại, ghép tiến trình, gộp, trạng thái, mã hóa bản ghi và hàng đợi. Lõi tách khỏi lớp hệ thống (fanotify, `/proc`, mountinfo, sysfs) để test bằng sự kiện giả trên CI.

**Mount và thiết bị.**

- Đọc `/proc/self/mountinfo` và theo dõi thay đổi bằng `poll`.
- Một mount hợp lệ khi fstype là `ntfs3` và nguồn là block device.
- Ánh xạ thiết bị: lấy `maj:min` trong mountinfo, đọc `/sys/dev/block/<maj:min>`, rồi đi ngược tới node USB Mass Storage để lấy cổng, VID:PID và serial. Không dùng `/dev`, vì unit có `PrivateDevices=yes`.
- USB mount bằng `fuseblk` hoặc filesystem khác sinh một bản ghi `UNSUPPORTED` cho mỗi lần mount.
- Hai mount hợp lệ cùng fsid (USB nhân bản) thì không phân biệt được. Mọi bản ghi của fsid đó mang `device.ambiguous: true`. Test lõi có ca này.

**fanotify.** Dùng ba nhóm riêng, mỗi nhóm `fanotify_init(FAN_CLASS_NOTIF | <cờ báo cáo>, O_RDONLY | O_CLOEXEC)`, không dùng `FAN_UNLIMITED_QUEUE`, để kernel báo `FAN_Q_OVERFLOW` riêng cho từng nhóm.

`FAN_REPORT_DFID_NAME` một mình chỉ cho handle của thư mục cha và tên, không cho handle của chính tệp. Thiết kế cần handle của tệp (ghép tệp tạm đổi tên, đo dung lượng, tiến độ trực tiếp), nên cờ báo cáo là:

| Nhóm | Cờ báo cáo | Lý do |
| --- | --- | --- |
| USB mục thư mục | `FAN_REPORT_DFID_NAME_TARGET` (gồm `FAN_REPORT_FID` và `FAN_REPORT_TARGET_FID`, kernel ≥ 5.17; Noble 6.8) | `CREATE`/`DELETE`/`MOVED_*` mang cả handle của tệp hoặc thư mục con bị tác động |
| USB tệp | `FAN_REPORT_DFID_NAME \| FAN_REPORT_FID` | Mỗi sự kiện tệp mang handle của tệp, thư mục cha và tên. Mask thêm `FAN_OPEN_EXEC` để tách thao tác chạy |
| Home | `FAN_REPORT_DFID_NAME \| FAN_REPORT_FID` | Lấy dung lượng tệp đích để so với tệp USB |

Một sự kiện có nhiều bản ghi thông tin (`FAN_EVENT_INFO_TYPE_FID`, `DFID_NAME`, và với đổi tên là `OLD_DFID_NAME`/`NEW_DFID_NAME` nếu có). Parser duyệt theo `hdr.len` và bỏ qua loại không biết. Sự kiện của chính helper bị bỏ. Không dùng `FAN_EVENT_ON_CHILD` (không có tác dụng với mark filesystem) và không dùng ignore mark: `FAN_MARK_IGNORE` với `FAN_ONDIR` vẫn bỏ sự kiện của tệp thường, sẽ làm mất `READ`.

- **Nhóm USB mục thư mục:** `FAN_MARK_FILESYSTEM` cho mỗi mount hợp lệ, mask `FAN_CREATE | FAN_DELETE | FAN_MOVED_FROM | FAN_MOVED_TO | FAN_ONDIR`.
- **Nhóm USB tệp:** `FAN_MARK_FILESYSTEM` cho mỗi mount hợp lệ, mask `FAN_OPEN | FAN_OPEN_EXEC | FAN_MODIFY | FAN_CLOSE_WRITE | FAN_CLOSE_NOWRITE`, **không** có `FAN_ONDIR`, nên liệt kê thư mục không sinh sự kiện.
- Tràn hàng đợi của một trong hai nhóm USB sinh `GAP` phạm vi `usb`. Tệp tạm được đổi tên ghép giữa hai nhóm theo file handle trong cửa sổ 2 s.
- **Nhóm home:** chỉ đánh dấu khi có ít nhất một lần chép USB đang `ACTIVE` hoặc một PID có hoạt động USB trong 5 s gần nhất. Gỡ mark 5 s sau khi hết.
  - Mark `FAN_MARK_FILESYSTEM` trên filesystem chứa `/home`, chỉ với `FAN_CLOSE_WRITE`. Sự kiện này dùng cho chiều USB → Máy. Nguồn của chiều Máy → USB lấy từ `/proc/<pid>/fd`, không cần sự kiện home.
  - Nhóm home tràn chỉ sinh `GAP` phạm vi `home`: mất suy luận `USB_TO_HOST`, không mất sự kiện USB.

**Không giữ fd trên USB.** Mọi fd, kể cả `O_PATH`, giữ mount và làm **Tháo USB an toàn** thất bại với `EBUSY`.

- fd đường dẫn dùng cho `fanotify_mark` được đóng ngay sau khi mark.
- Để resolve file handle bằng `open_by_handle_at(mount_fd, ...)`, helper mở gốc mount bằng `O_PATH | O_DIRECTORY | O_CLOEXEC` cho mỗi lô sự kiện đọc từ fanotify, resolve, rồi đóng trước khi chờ lô tiếp theo. fd tệp mở bằng handle dùng `O_PATH` (mở để đọc sẽ tự sinh `FAN_OPEN`/`FAN_CLOSE_NOWRITE` trong nhóm USB tệp) và đóng ngay sau `fstat`.
- Mount biến mất thì bỏ mark của mount đó, không mở lại.
- Test lõi: sau mỗi lô, bộ đếm fd đang mở trên USB về 0. Test tích hợp: `umount` thành công khi helper đang chạy và vừa xử lý sự kiện.

**Ghép tiến trình và phân loại** (ADR 0005 mục 3, 4):

- Khi một PID mở hoặc sửa tệp USB, helper đọc:
  - `/proc/<pid>/stat` để lấy `starttime` (trường 22). Tách các trường sau dấu `)` cuối cùng, vì `comm` (trường 2) do người dùng đặt và có thể chứa khoảng trắng hoặc `)`;
  - `/proc/<pid>/status` để lấy UID;
  - `comm`;
  - `readlink /proc/<pid>/exe`;
  - `/proc/<pid>/fd` để tìm tệp đang mở dưới `/home/<user>` của UID ≥ 1000.

  Bảng tiến trình dùng khóa (PID, `starttime`) cho mọi việc: cache UID/`comm`/`exe`, gộp đọc 60 s, ghép 5 s cho `HOST_TO_USB`/`USB_TO_HOST`, và khóa `EXEC`. Một PID được dùng lại có `starttime` khác nên là tiến trình khác. Bảng có giới hạn LRU 4.096 mục (PID, `starttime`).

  Giới hạn chấp nhận: thông báo fanotify là bất đồng bộ. Nếu kernel cấp lại PID giữa lúc sự kiện xảy ra và lúc helper đọc `/proc`, helper đọc nhầm tiến trình mới. Với `pid_max` thường là 4.194.304 trên Noble thì rất hiếm. Ghi giới hạn này vào `packaging/file-monitor/README.md`, và ghi giá trị `/proc/sys/kernel/pid_max` của máy khi nghiệm thu.
- `EXEC` (Chạy trên USB, Owner chọn 03/12/2026): `FAN_OPEN_EXEC` trên tệp USB. Khóa của một lần chạy là (PID, thời điểm bắt đầu của tiến trình, handle của tệp). Thời điểm bắt đầu là trường `starttime` (trường 22) trong `/proc/<pid>/stat`, để một PID được dùng lại không bị gộp vào `EXEC` cũ. Kernel gửi `FAN_OPEN` cùng sự kiện; với script có shebang chạy trực tiếp (`./x.sh`), trình thông dịch còn mở lại chính tệp đó trong cùng PID. Mọi `FAN_OPEN` và `FAN_CLOSE_NOWRITE` khác của cùng khóa được gộp vào `EXEC` đó và không sinh `READ`, bất kể cách bao lâu, miễn là khóa còn trong bảng PID (LRU 4.096). Vì vậy lần đóng khi tiến trình thoát không sinh `READ` dù chương trình chạy lâu hơn 60 s. Khi `/proc/<pid>/stat` không còn đọc được (tiến trình đã thoát và được thu hồi): chỉ `FAN_OPEN` và `FAN_CLOSE_NOWRITE` được gộp vào `EXEC` đang có của cùng handle thuộc mục mới nhất của PID đó. Mọi trường hợp khác, kể cả `FAN_OPEN_EXEC`, tạo mục mới với `starttime`, người dùng và chương trình không rõ, không lấy danh tính của mục cũ. Mỗi mục không rõ `starttime` là riêng biệt (dùng số thứ tự tổng hợp thay `starttime`). Các mục này không khớp nhau khi gộp đọc 60 s hay ghép 5 s, và chỉ được tìm tới qua quy tắc mục mới nhất ở trên. Vì vậy tiến trình đã thu hồi mà chạy lại cùng tệp trong 60 s sinh hai bản ghi `EXEC`; chấp nhận được. Các lần chạy lại cùng tệp bởi cùng tiến trình trong 60 s gộp như đọc. Script chạy qua trình thông dịch (`bash x.sh`, `python3 x.py`) là đọc, nên ghi `READ`. USB mount `noexec` thì kernel từ chối chạy và không có bản ghi `EXEC`.
- Đích ngoài `/home/<user>` (ví dụ `/tmp`, `/var/tmp`, `/dev/shm`, ổ mạng GVfs, USB khác) không được suy luận (Owner chọn 03/12/2026): chép từ USB ra đó chỉ ghi `READ` với tên tệp, chương trình và người dùng.
- `HOST_TO_USB`: tiến trình ghi tệp USB. Nguồn là tệp home mà cùng tiến trình (PID, `starttime`) đang mở để đọc: `INFERRED` nếu thấy, `UNKNOWN` nếu không.
- `USB_TO_HOST` cần đủ ba điều kiện:
  - cùng tiến trình (PID, `starttime`) đọc tệp USB và có `CLOSE_WRITE` một tệp home trong vòng 5 s;
  - tên gốc trùng hoặc dung lượng bằng tệp USB;
  - đường dẫn đích không nằm dưới thư mục ẩn nào của home (`/home/<u>/.*`, ví dụ `.cache`, `.local`, `.config`).

  Thiếu một điều kiện thì ghi bản ghi `READ`. Test lõi phải có các ca:
  - ảnh thu nhỏ của GNOME Files;
  - `recently-used.xbel`;
  - đích bị đổi tên khi trùng ("(copy)") nhưng dung lượng khớp.
- Sự kiện home của PID không có hoạt động USB trong 5 s bị bỏ trước khi resolve tên.
- `INCOMPLETE`: lúc đóng, dung lượng đích nhỏ hơn nguồn.
- `INTERRUPTED`, cause `UNKNOWN`: mount hoặc block device biến mất khi lần chép còn `ACTIVE`. Agent sẽ điền cause sau.
- `FAN_Q_OVERFLOW` của nhóm USB sinh một `GAP`, và mọi lần chép `ACTIVE` thành `UNKNOWN/OVERFLOW`.
- Tệp tạm được đổi tên: giữ `CLOSE_WRITE` thêm 2 s, rồi ghép với `FAN_MOVED_TO` (nhóm mục thư mục) theo handle của chính tệp: FID trong sự kiện `CLOSE_WRITE` (nhờ `FAN_REPORT_FID`) bằng target FID trong sự kiện `MOVED_TO` (nhờ `FAN_REPORT_TARGET_FID`).
- Gộp:
  - nhiều lần đọc cùng tệp bởi cùng tiến trình (PID, `starttime`) trong 60 s tính là một lần;
  - chép thư mục thành một dòng có `groupId`, số tệp và tổng dung lượng, kèm bản ghi từng tệp.

**Mã hóa bản ghi.** Đây là hợp đồng với Agent, ghi trong `packaging/file-monitor/README.md`:

- JSON Lines UTF-8, một bản ghi trên một dòng, kết thúc bằng `\n`.
- Escape theo RFC 8259 dạng `\uXXXX` mọi ký tự U+0000–U+001F, U+007F, U+2028, U+2029, cùng `"` và `\`. Bản ghi không bao giờ chứa byte xuống dòng thô.
- Tên hoặc đường dẫn không phải UTF-8 hợp lệ: trường văn bản giữ bản đã thay byte lỗi bằng U+FFFD, kèm trường `<field>B64` (base64 của byte gốc) và cờ `<field>Lossy: true`.
- Giới hạn độ dài:
  - tên tệp ≤ 255 byte;
  - đường dẫn ≤ 4.096 byte;
  - `program` và `exe` ≤ 256 byte;
  - một dòng ≤ 16 KiB.

  Vượt giới hạn thì cắt và đặt `truncated: true`. Agent và Central kiểm lại cùng giới hạn.
- Các trường:
  - `schema: 1`, `eventId` (UUID), `transferId`, `type` (`START`/`FINISH`/`OP`/`GAP`/`UNSUPPORTED`);
  - `operation`, `direction` (`HOST_TO_USB`/`USB_TO_HOST`/`READ`/`EXEC`/`ON_USB`), `evidence`, `state`, `cause`;
  - `usbPath`, `homePath`, `fileName`, `sizeBytes`, `sourceSizeBytes`;
  - `linuxUsername`, `program`, `exe`, `groupId`, `fileCount`, `occurredAt`;
  - `device {port, vidPid, serial, ambiguous}`.
- `FINISH` mang đủ mọi trường của `START` cùng `transferId` cộng trạng thái cuối, để Central dựng được dòng khi `START` bị mất hoặc tới sau.
- Test bắt buộc: tên chứa `\n{"type":"FINISH"}`, `"`, `\`, byte 0xFF và U+2028. Mỗi ca vẫn ra đúng một dòng và giải mã lại đúng giá trị.

**Hàng đợi bền vững** `/var/lib/usbshield-file-monitor/queue/`:

- Segment JSON Lines, ghi bằng `write` + `fdatasync`. Segment mới tạo bằng tệp tạm, rename, rồi fsync thư mục.
- Giới hạn 64 MiB hoặc 20.000 bản ghi. Luôn giữ chỗ cho `FINISH` của mọi `START` đang mở và cho một `GAP`. Khi gần đầy chỉ ghi `FINISH`/`GAP`. Khi đầy, ghi `GAP` rồi bỏ bản ghi mới tới khi có chỗ.
- Khi khởi động:
  - cắt bỏ dòng cuối không kết thúc bằng `\n` (ghi dở khi mất điện);
  - đóng mọi `START` chưa có `FINISH` thành `UNKNOWN/RESTART`.
- Agent bỏ qua dòng cuối chưa có `\n` (ghi trong README).
- Helper xóa segment đã nằm hoàn toàn trước cursor.

**Thư mục và tệp do Agent ghi.** Helper chạy `User=root`, `Group=usbshield`. Chỉ `tmpfiles.d` của gói tạo và đặt quyền cho cây thư mục; unit không dùng `StateDirectory=` (systemd sẽ đặt lại chủ sở hữu/mode và tranh với tmpfiles) mà dùng `ReadWritePaths=/var/lib/usbshield-file-monitor`. Helper kiểm chủ sở hữu và mode lúc khởi động, sai thì từ chối chạy.

| Đường dẫn | Chủ:nhóm | Mode | Ai ghi |
| --- | --- | --- | --- |
| `/var/lib/usbshield-file-monitor` | root:usbshield | 0750 | — |
| `queue/` | root:usbshield | 0750 | helper (Agent đọc) |
| `agent/` | root:usbshield | 0770 | Agent: `cursor`, `enabled` |
| `state/` | root:root | 0700 | helper: giá trị cờ cuối |

Helper đọc tệp trong `agent/`:

- Mở với `O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC`.
- `fstat` phải cho thấy tệp thường, chủ là user `usbshield`, kích thước ≤ 64 byte.
- Nội dung chỉ được parse thành số (cursor: ID segment và offset) hoặc `0`/`1` (cờ). Không bao giờ dùng làm đường dẫn.
- Tệp sai thì bỏ qua và tăng bộ đếm lỗi.

**Cờ bật/tắt.**

- Helper đọc `agent/enabled`.
- Thiếu tệp đó thì dùng giá trị cuối đã lưu trong `state/enabled`. Thiếu cả hai (máy chưa đăng ký) thì **không thu**. Mặc định bật đến từ policy của Central, do Agent ghi sau khi đăng ký (slice `file-activity-sync`).
- Mỗi lần đổi, helper lưu giá trị vào `state/enabled` (tạm + rename + fsync), nên trạng thái tắt vẫn giữ sau reboot.
- Khi tắt:
  - đóng các lần chép `ACTIVE` thành `UNKNOWN/DISABLED`;
  - ngừng ghi bản ghi mới;
  - gỡ các mark.

**Unit** `packaging/file-monitor/usbshield-file-monitor.service`. Tên mới, tránh `usbshield-file-activity.service` mà postinst dòng 354-360 đang dọn.

- Phụ thuộc:
  - `WantedBy=multi-user.target`, giữ default dependencies;
  - không `Requires`/`BindsTo` `usbguard` hoặc Agent.
- Khởi động lại: `Restart=on-failure`, `RestartSec=5s`, `StartLimitIntervalSec=300s`, `StartLimitBurst=5`.
- Quyền:
  - `User=root`, `Group=usbshield`;
  - `CapabilityBoundingSet=CAP_SYS_ADMIN CAP_DAC_READ_SEARCH CAP_SYS_PTRACE`;
  - `NoNewPrivileges=yes`;
  - `ReadWritePaths=/var/lib/usbshield-file-monitor` (cây thư mục do tmpfiles tạo), `UMask=0027`.
- Hardening:
  - `ProtectSystem=strict`;
  - `ProtectHome=read-only` (không dùng `yes`, vì sẽ che `/home`);
  - `PrivateNetwork=yes`, `RestrictAddressFamilies=AF_UNIX AF_NETLINK`;
  - `PrivateDevices=yes`;
  - `ProtectKernelTunables=yes`, `ProtectKernelModules=yes`, `ProtectControlGroups=yes`;
  - `RestrictNamespaces=yes`, `RestrictSUIDSGID=yes`;
  - `LockPersonality=yes`, `MemoryDenyWriteExecute=yes`;
  - `SystemCallArchitectures=native`, `SystemCallFilter=@system-service fanotify_init fanotify_mark open_by_handle_at name_to_handle_at`;
  - `MemoryMax=128M`, `TasksMax=16`.
  - Không dùng `ProtectProc=invisible`.
- Mount propagation: namespace riêng của unit phải thấy mount USB mới dưới `/media`. Kiểm bằng test tích hợp (mount sau khi service đã chạy) và trong E21.
- Không log tên tệp. Log chỉ chứa bộ đếm và mã lỗi.

**Gói `.deb`.**

- build-deb thêm:
  - binary `/usr/libexec/usbshield/usbshield-file-monitor`;
  - unit;
  - tệp `tmpfiles.d`;
  - `DEBIAN/postrm` mới (hiện chỉ có `control`, `postinst`, `prerm`).
- postinst:
  - Chạy `systemd-tmpfiles --create` với tệp tmpfiles của gói trước khi enable/start helper (gói tự build, không có debhelper; thiếu cây thư mục thì `ReadWritePaths=` làm unit lỗi khi start).
  - Bật và start helper **sau** khối start Agent.
  - Helper lỗi chỉ in cảnh báo, không làm hỏng cài đặt hoặc nâng cấp Agent.
  - Nhánh Agent chưa cấu hình (thoát sớm khi chưa có `agent.env`) chỉ enable helper, không start. Helper vẫn không thu vì chưa có cờ.
- prerm: stop và disable helper.
- postrm `purge`: xóa `/var/lib/usbshield-file-monitor`.

## 4. Các bước

0. Kiểm udisks2 theo mục 3. Ghi kết quả. Dừng nếu không đạt.
1. Lõi helper và test viết trước, chạy bằng `make -C packaging/file-monitor test`. Các ca:
   - phân loại năm hướng (gồm `EXEC` không sinh thêm `READ`, kể cả chuỗi sự kiện của script shebang chạy trực tiếp, lần đóng khi tiến trình thoát sau hơn 60 s, PID được dùng lại với `starttime` khác thì sinh bản ghi riêng và không lấy danh tính cũ, tiến trình đã được thu hồi trước sự kiện đầu tiên thì có người dùng và chương trình không rõ, mục mới nhất của PID có handle khác thì không gộp, `comm` chứa `)` và khoảng trắng như `a) S 1 2` vẫn đọc đúng `starttime`); mở tệp thường trên USB vẫn sinh sự kiện, liệt kê thư mục thì không;
   - parser đọc sự kiện có bố cục như sự kiện thật (`FID` + `DFID_NAME`, target FID với `MOVED_*`, nhiều bản ghi thông tin, loại không biết);
   - ghép PID và bỏ hoạt động home không ghép được;
   - ghép `USB_TO_HOST` theo tên/dung lượng và loại thư mục ẩn;
   - gộp đọc 60 s, gộp thư mục, tệp tạm được đổi tên;
   - `INCOMPLETE`, `INTERRUPTED`, `OVERFLOW` của từng nhóm, `RESTART`, `DISABLED`;
   - fsid trùng;
   - không còn fd trên USB sau mỗi lô;
   - cờ: thiếu tệp, giá trị đã lưu, chưa từng có.
2. Mã hóa bản ghi và hàng đợi, kèm các test:
   - chèn bản ghi giả qua tên tệp, UTF-8 lỗi, giới hạn độ dài;
   - dòng cuối ghi dở;
   - giữ chỗ cho `FINISH`, đầy thì sinh `GAP`;
   - cursor xóa segment;
   - tệp `agent/` là symlink, quá lớn, sai chủ.
3. Lớp hệ thống (fanotify, mountinfo, sysfs, `/proc`), test bằng fixture sysfs/mountinfo giả như `kernel-evidence.hpp` của revoke helper. Thêm test tích hợp chạy `sudo` trên runner ubuntu-24.04 nếu kernel có module `ntfs3`:
   - tạo loop device bằng `mkfs.ntfs` (gói `ntfs-3g` chỉ trong CI), mount `ntfs3`;
   - tạo user `usbshield` và chạy `systemd-tmpfiles --create` với tệp tmpfiles của gói trước khi start helper;
   - ghi `agent/enabled` = `1` với chủ `usbshield` trước khi thao tác (chưa có cờ thì helper không thu);
   - ghi `x.tmp` rồi đổi tên thành `x`: đúng một bản ghi tên `x`;
   - chép tệp hai chiều, đọc, đổi tên, xóa, chạy một tệp thực thi và `./x.sh` có shebang trên USB (nếu mount test không `noexec`); kiểm có ít nhất một bản ghi `READ`, một `HOST_TO_USB`, và mỗi lần chạy đúng một `EXEC` không kèm `READ`;
   - đếm sự kiện nhóm home khi `cp` tệp lớn trong home;
   - mount sau khi service đã chạy, để kiểm mount propagation;
   - `umount` thành công khi helper đang chạy.

   Runner không đáp ứng thì ghi NOT EXECUTED.
4. Unit, `tmpfiles.d`, build-deb, postinst/prerm/postrm. Chạy `systemd-analyze verify` cho unit (dùng lại cách của `test-systemd-boot-order.sh`) và `bash -n`.
5. CI: job `file-monitor` build, test và chạy test tích hợp. build-deb trong CI nhận binary. Cập nhật bảng job trong `.codex/HARNESS.md`.
6. Tài liệu.

## 5. Kiểm chứng tự động

- `make -C packaging/file-monitor all test` → pass.
- Test tích hợp `sudo` trên CI → pass, hoặc NOT EXECUTED kèm lý do.
- `bash -n` cho script gói, `systemd-analyze verify` cho unit.
- `python -B .codex/test_guard.py` → OK.

## 6. Nghiệm thu native

Thêm vào E21 phần helper và ghi NOT EXECUTED trong slice. Slice `file-activity-desktop` sẽ viết lại toàn bộ E21.

- `findmnt -no FSTYPE` của USB ra `ntfs3`.
- Ghi giá trị `/proc/sys/kernel/pid_max` của máy (giới hạn PID được dùng lại ở mục 3).
- `systemctl is-active usbshield-file-monitor` ra `active`.
- Sau khi Agent đã đăng ký và ghi cờ, chép tệp thì hàng đợi có bản ghi. Chỉ đếm dòng, không chép nội dung ra ngoài máy.
- **Tháo USB an toàn** trong GNOME Files thành công khi helper đang chạy.
- CPU của helper khi chép tệp lớn trong home không liên quan USB.
- Tắt theo dõi rồi reboot khi không có LAN: không có bản ghi mới.

## 7. Tài liệu

- `packaging/file-monitor/README.md`: hợp đồng hàng đợi, cursor và cờ. Slice `file-activity-sync` dùng hợp đồng này.
- IT_SETUP_GUIDE: helper mới, lệnh `systemctl is-active usbshield-file-monitor`, yêu cầu `ntfs3`.
- ARCHITECTURE: ranh giới helper, Agent và USBGuard.
- DEVELOPER_GUIDE: build và test helper.

## 8. Bàn giao

Stage toàn bộ candidate kèm `git rm .codex/plans/file-monitor-helper.md`. Chạy gate với các scope ở mục 2. Ghi `.codex/handoff/file-monitor-helper-candidate.md`, kèm kết quả bước 0, rồi dừng chờ Claude review.
