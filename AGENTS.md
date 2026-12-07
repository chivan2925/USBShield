# Làm việc với USBShield

## Vai trò

- **Owner:** duyệt scope, quyết định thiết kế và quyền xuất bản.
- **Claude Code:** review và cập nhật harness, tài liệu, viết plan/spec trong `.codex/plans/`, review candidate của Codex. Không viết code sản phẩm khi Owner chưa giao riêng.
- **Codex:** triển khai đúng plan đã duyệt, chạy test, cho subagent reviewer của mình review candidate và sửa, rồi dừng ở staged candidate để Claude review, sau đó commit và push.
- **Tester native:** một thành viên chạy nghiệm thu thật trên Central Windows và Ubuntu **một lần sau khi hoàn thành mọi slice**, theo [hướng dẫn nghiệm thu](docs/LAB_ACCEPTANCE_GUIDE.md).
- **CI GitHub Actions** chạy test tự động trên Windows và Ubuntu thay Owner. Xem [harness](.codex/HARNESS.md).

## Mức độ (Owner 07/12/2026)

- USBShield là đồ án môn học, không có người dùng thật. Không lấy "ảnh hưởng người dùng thật" làm lý do mở rộng scope.
- Plan, code và test tập trung vào luồng chính. Không theo đuổi edge case nhỏ (ví dụ tên tệp quá N ký tự) qua nhiều vòng sửa.
- Reviewer chỉ chặn khi có lỗi luồng chính, lỗ hổng bảo mật rõ ràng, mất dữ liệu, hoặc test/CI đỏ. Phần còn lại ghi là nit không chặn. Mục tiêu là ACCEPT ngay vòng đầu nếu luồng chính đúng.
- Tester native chỉ nghiệm thu luồng cơ bản. Hướng dẫn nghiệm thu chỉ ghi ca cơ bản.
- Nếu repo có `graphify-out/`, dùng `graphify query` để khoanh vùng trước khi đọc rộng. Với Java, ưu tiên công cụ symbol của Serena nếu có.

## Nhánh và phạm vi

- Chỉ làm trên `vinhkhang` tại `chivan2925/USBShield` (ID `1384491487`).
- Xác minh `git status`, branch, URL fetch/push, fetch và remote refs trước khi sửa.
- URL canonical là `https://github.com/chivan2925/USBShield.git`. Dừng nếu còn remote cũ.
- Owner cập nhật remote nếu cần. Dừng khi diverged, dirty tree ngoài candidate đang làm hoặc scope xung đột.
- Chỉ làm slice Owner cấp quyền. Plan ghi scope, thứ tự và stop gate.
- Giữ nguyên user edits. Cấm force-push, reset phá hủy và push trực tiếp lên main.
- Đọc [BLUEPRINT.md](BLUEPRINT.md), mục 14 và skill liên quan trước khi làm.
- Source/test mô tả baseline. Blueprint mô tả mục tiêu và ghi rõ quyết định còn mở.
- Claude và Codex dùng chung thư mục repo. Không sửa file được track khi agent kia đang giữ candidate.

## Dependency direction và bảo mật

- Giữ ranh giới Central, Agent Ubuntu, USBGuard, helper đặc quyền và notifier.
- Domain/use case giữ invariant. HTTP, DB, USBGuard, IPC, fanotify và UI là adapter.
- Giữ behavior cũ khi refactor và kiểm tra qua entry point thực.
- Khi viết hoặc refactor code, áp dụng skill `usbshield-implement`.
- Khi đổi giao diện JavaFX, áp dụng skill `usbshield-design` và đọc `admin-desktop/DESIGN.md`.
- Owner (03/12/2026): giữ nguyên khung, bố cục và phong cách giao diện hiện có. Trang mới dùng cùng khung và phong cách. Chỉ được đổi số cột và nội dung từng cột, và chỉ sửa giao diện khi tính năng hoặc lỗi cần.
- Policy owner là Server. Agent reconcile snapshot và báo version/health.
- ACK của rules và actual block trên thiết bị đang cắm cần chứng cứ riêng.
- Workspace, endpoint và quyền lấy từ identity phía Server.
- Không mở admin API local. Notifier IPC chỉ dùng để gửi thông báo.
- Helper đặc quyền chỉ làm đúng một việc, nhận input đã kiểm và không nhận lệnh quản trị.
- Giữ TLS/CA/SAN, least privilege, durable state và outbox theo contract.
- Không in/commit secret, token, private key, dữ liệu DB hay nội dung file người dùng.
- Không reset dữ liệu, cài thêm runtime dependency hoặc đổi schema ngoài plan đã duyệt.

## Plan và bàn giao

- Claude viết plan theo skill `usbshield-plan` trong `.codex/plans/<slice>.md`. Quyết định thiết kế lâu dài nằm trong `docs/adr/`.
- Baseline của slice là HEAD `vinhkhang` khi Codex bắt đầu, sau khi slice đứng trước đã được commit. Candidate gồm `git rm` file plan.
- Trạng thái candidate và kết quả review nằm ở `.codex/handoff/` (gitignored, chỉ local).
- Codex ghi `<slice>-candidate.md`. Claude ghi `<slice>-review.md`, kể cả Plan amendment. Không commit thư mục này.
- Owner báo cho từng agent khi agent kia đã xong. CI đỏ do tác giả slice sửa.

## Tài liệu và sơ đồ

- `docs/` dành cho Markdown sản phẩm/kỹ thuật đang được duy trì. Không lưu report review/test.
- Ngoại lệ fixture phải có consumer thực tế.
- Đồng bộ guide và flowchart cùng thay đổi code. Gắn nhãn baseline/target rõ ràng.
- Duy trì sơ đồ USB insert/enforcement/event/notifier, Admin policy/pull/ACK và file monitor.
- Theo quy trình mục 14.2 khi vẽ hoặc sửa sơ đồ.
- Evidence, review và kết quả test ở chat của agent. Giữ lịch sử qua Git.

## Kiểm chứng và review

- Chạy test sát scope. Ghi command, môi trường, SHA/candidate và kết quả thật.
- Phân biệt PASS, FAIL, SKIP, NOT EXECUTED, UNSUPPORTED và CONFIGURED_NOT_VERIFIED.
- Owner đã hoãn mọi gate native đến nghiệm thu tổng. Ghi NOT EXECUTED và bổ sung ca vào hướng dẫn nghiệm thu.
- Sau khi implement và test, stage candidate (bao gồm file mới) và chạy gate trong harness.
- Slice của Codex: trước khi giao Claude, Codex gọi subagent reviewer read-only (`.codex/agents/`, chọn vai trò theo delta) review đúng candidate đã stage, sửa findings, test lại và cho review lại delta, tối đa ba vòng nội bộ. Ở vòng đầu của Claude, candidate phải đúng fingerprint đã được reviewer của Codex chấp nhận; từ vòng hai, fingerprint mới phải khớp bản vòng trước cộng delta ghi trong candidate file. Sau đó Claude là reviewer độc lập, tối đa ba vòng riêng. Delta sửa theo finding của Claude đi thẳng về Claude re-review.
- Slice của Claude: Claude gọi subagent read-only theo mục 14.4.
- Review code/test theo SOLID, Design Patterns, Clean Architecture và Clean Code khi có tác động cụ thể.
- Gửi baseline, fingerprint, exact diff, acceptance, test evidence và giới hạn quyền.
- Xác nhận reviewer đọc đúng candidate. Không chỉnh candidate khi reviewer đang đọc.
- Xử lý findings trong scope, test lại và re-review delta cuối.
- Tối đa ba vòng review mỗi slice, tính cả review đầu (với slice của Codex: ba vòng nội bộ của Codex và ba vòng của Claude, tính riêng). Nếu vòng ba chưa chấp nhận, dừng trước publication và báo Owner.
- Reviewer báo severity và path/line. Reviewer không sửa/commit/push.
- Nếu không có reviewer độc lập, ghi SELF_REVIEW_ONLY hoặc SUBAGENT_UNAVAILABLE và dừng trước publication.

## Xuất bản

- Theo [hướng dẫn harness](.codex/HARNESS.md) để chạy gate trên staged candidate.
- Kiểm tra scope, index, branch, canonical remote, quyền push và kết quả review/test.
- Owner đã cho phép commit và normal push `origin vinhkhang` sau khi review đạt và mọi gate còn áp dụng đạt.
- Xác minh remote SHA và kết quả CI sau push. CI đỏ chặn slice kế tiếp.
- Khi được giao, tạo/merge PR `vinhkhang` → `main` qua GitHub connector có quyền.
- Dừng ở cuối slice. Báo next step với actor, scope, gate và authorization.

## Skills

- [Intake và resume](.agents/skills/usbshield-intake/SKILL.md)
- [Viết plan cho Codex](.agents/skills/usbshield-plan/SKILL.md)
- [Kiến trúc và bảo mật](.agents/skills/usbshield-architecture/SKILL.md)
- [Viết và refactor code](.agents/skills/usbshield-implement/SKILL.md)
- [Thiết kế JavaFX](.agents/skills/usbshield-design/SKILL.md)
- [Verification và evidence](.agents/skills/usbshield-verify/SKILL.md)
- [Review độc lập](.agents/skills/usbshield-review/SKILL.md)
- [Đồng bộ docs và sơ đồ](.agents/skills/usbshield-docs/SKILL.md)
- [Commit và push](.agents/skills/usbshield-publish/SKILL.md)
