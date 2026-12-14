# USBShield agent harness

Đọc [AGENTS.md](../AGENTS.md) và [BLUEPRINT.md](../BLUEPRINT.md) trước khi chạy. Script dưới đây cần Git và Python 3.11+ (standard library). Trên Ubuntu dùng `python3` thay `python`.

## Vai trò và luồng một slice

1. Owner duyệt scope. Claude viết `.codex/plans/<slice>.md` theo [skill plan](../.agents/skills/usbshield-plan/SKILL.md), review bằng subagent rồi commit và push plan. Có thể commit nhiều plan cùng lúc. Mỗi plan ghi slice phải xong trước nó. Baseline của slice là HEAD `vinhkhang` khi Codex bắt đầu slice đó.
2. Codex đọc plan, triển khai, chạy test, stage candidate (gồm `git rm` file plan) và chạy gate. Codex gọi subagent reviewer read-only trong `.codex/agents/` (vai trò theo delta) review đúng fingerprint đó, sửa findings, test lại, stage lại và cho review lại delta, tối đa ba vòng nội bộ. Vòng ba chưa chấp nhận thì dừng và báo Owner. Khi reviewer chấp nhận, Codex ghi `.codex/handoff/<slice>-candidate.md` gồm fingerprint cuối, vai trò reviewer đã gọi, findings và cách xử lý. Không có subagent thì ghi `SUBAGENT_UNAVAILABLE` và dừng chờ Owner.
3. Ở vòng đầu, Claude kiểm fingerprint trùng với bản reviewer của Codex đã chấp nhận; từ vòng hai, Claude kiểm fingerprint mới khớp bản vòng trước cộng delta ghi trong candidate file. Sau đó Claude review candidate theo plan đã commit (`git show HEAD:.codex/plans/<slice>.md`), ghi `.codex/handoff/<slice>-review.md` và báo trong chat. Sửa plan giữa chừng đi qua mục **Plan amendment** của file review. Tối đa ba vòng của Claude. Delta sửa theo finding của Claude đi thẳng về Claude re-review.
4. Khi Claude chấp nhận đúng fingerprint, Codex commit đúng index đó, push `origin vinhkhang` và kiểm CI. CI đỏ do tác giả slice sửa.
5. Sau slice cuối, tester native chạy [hướng dẫn nghiệm thu](../docs/LAB_ACCEPTANCE_GUIDE.md) một lần.

Owner báo cho từng agent khi agent kia đã xong. Thư mục `.codex/handoff/` được gitignore. Mỗi file ghi trạng thái hiện tại, không ghi lịch sử. Khi một agent đang giữ candidate, agent kia không sửa file được track.

## Năng lực theo client

| Capability | Codex | Claude Code |
| --- | --- | --- |
| Instructions | Root `AGENTS.md` | `CLAUDE.md` nạp `AGENTS.md` |
| Skills | `.agents/skills/` | Đọc theo link trong `AGENTS.md` |
| Reviewers | `.codex/agents/*.toml` | `.claude/agents/usbshield-reviewer.md` với vai trò lấy từ `.codex/agents/` |
| Hook shell | `.codex/hooks.json`, tool `Bash` | `.claude/settings.json`, tool `Bash` và `PowerShell` |
| Rules/permissions | `.codex/rules/usbshield.rules` | `permissions.deny` trong `.claude/settings.json` |

Cả hai hook gọi chung [guard.py](guard.py). Codex cần trusted repo và hook trust: trên Desktop mở Settings → Hooks hoặc Review hooks, trên CLI dùng /hooks. Claude Code nạp hook project khi mở phiên và có thể yêu cầu duyệt khi file đổi. Kiểm rules Codex bằng `codex execpolicy check --rules .codex/rules/usbshield.rules -- git reset --hard HEAD`. Chạy probe này dưới dạng lệnh độc lập từ repo root. Codex chỉ phân tích phần sau `--` như dữ liệu, và guard cho phép đúng mẫu probe này.

Guard so mẫu lệnh phổ biến. Nó không xử lý mọi wrapper, alias, shell expansion hoặc công cụ ngoài shell, và có thể chặn nhầm lệnh chỉ chứa chuỗi giống lệnh nguy hiểm. Khi đó, ghi nội dung vào file bằng công cụ Write/Edit rồi chạy file. Hook Claude chặn (exit 2) nếu không chạy được Python hoặc guard lỗi. `Read(**/.env.*)` cũng chặn Claude đọc `.env.example` bằng công cụ Read. Quyền OS/sandbox, branch protection, scope và kiểm tra candidate vẫn áp dụng. Hook không tự thực thi lệnh được kiểm tra, không sửa file và không tự xuất bản.

## CI

[ci.yml](../.github/workflows/ci.yml) chạy khi push lên `vinhkhang` hoặc `main`, khi mở PR vào `main` và khi chạy tay:

| Job | Nội dung |
| --- | --- |
| Harness and packaging scripts | Test guard và gate, design contract JavaFX, verifier VMware, cú pháp shell, preflight danh tính dịch vụ, thứ tự boot USBGuard, deadline listener revoke, nâng cấp socket revoke và khôi phục sau restart |
| Revoke helper | Build và test helper C++ trên Ubuntu 24.04 |
| USB file monitor | Build và test helper C++, kiểm unit và thử mount NTFS3 mô phỏng nếu runner hỗ trợ. Gói Agent dùng chính binary đã test |
| Client Agent | `mvn test` trên Ubuntu 24.04 và Windows |
| Admin Server | `mvn test` với PostgreSQL 18 tạm thời trong CI |
| 100 Agent load | Một bài JUnit riêng trên Ubuntu 24.04 với PostgreSQL 18. Log ghi độ trễ, HTTP 503, sự kiện và ACK cuối |
| Admin Desktop | `mvn test` trên Windows, gồm smoke FXML |

Một số runner hosted mount `/run` với `noexec`, vì vậy test gọi script qua `/bin/sh` hoặc đặt tệp cần thực thi dưới `/var/tmp`.

CI không thay nghiệm thu native với USB thật, USBGuard, LAN/TLS hay bộ cài Windows. Xem kết quả tại tab Actions của repository.

## Kiểm tra trước commit

```text
python -B .codex/test_guard.py
python -B .codex/check.py --baseline <sha> --scope <path-or-dir/> [--scope ...]
python -B .codex/check.py --baseline <sha> --scope <...> --reviewed-fingerprint <sha256>
```

Lặp `--scope` cho từng file hoặc prefix thư mục trong plan. Stage đúng delta trên `vinhkhang`, bao gồm file mới. Gate kiểm baseline, branch, origin, scope, đường dẫn link tương đối, secret heuristic và whitespace. Gate in SHA-256 của staged binary diff để giao cho reviewer. Trước commit, chạy lại với `--reviewed-fingerprint`.

Giao diện Central JavaFX dùng [skill thiết kế](../.agents/skills/usbshield-design/SKILL.md) và [design contract](../admin-desktop/DESIGN.md). Chạy `python -B admin-desktop/tools/check_design.py` cho kiểm tra source.

Khi Owner giao tạo hoặc merge PR, dùng GitHub connector có quyền và xác minh head `vinhkhang`, base `main`. Shell guard vẫn chặn các lệnh tạo/merge PR.
