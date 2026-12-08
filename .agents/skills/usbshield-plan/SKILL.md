---
name: usbshield-plan
description: Write or update an Owner-approved USBShield implementation plan in .codex/plans/ that Codex can execute without re-deriving design decisions.
---

Claude writes plans. Codex executes them. Read [AGENTS.md](../../../AGENTS.md), the relevant [blueprint](../../../BLUEPRINT.md) sections and ADRs, then trace the real entry points with the [architecture skill](../usbshield-architecture/SKILL.md). Ground every path, class and command in the current source. Put durable design decisions in `docs/adr/` and link them. Keep the plan an executable task list, not a review or test report.

Create `.codex/plans/<slice>.md` with these sections:

1. **Mục tiêu và quyết định Owner.** Outcome in one paragraph, approved decisions and links to ADRs.
2. **Scope.** Allowed paths, each a `--scope` value for `.codex/check.py`, always including `.codex/plans/<slice>.md` itself because the candidate deletes it. Forbidden changes and stop gates such as unapproved schema, privilege or dependency changes. Name the slice that must be committed first, if any. The baseline is the `vinhkhang` HEAD when Codex starts the slice, after its prerequisite is committed and while the plan is still present; Codex records it in the candidate file.
3. **Thiết kế.** Entry points, ports/adapters, data contracts, migrations, error and retry behavior, security boundaries. Name the classes and files to add or change and why.
4. **Các bước.** Small ordered steps, each with files, the behavior to add, and the test that fails first. Keep steps independently verifiable.
5. **Kiểm chứng tự động.** Exact commands that CI or Codex runs and expected outcomes.
6. **Nghiệm thu native.** Cases to append to the [lab acceptance guide](../../../docs/LAB_ACCEPTANCE_GUIDE.md) for the consolidated run by the native tester. Mark them NOT EXECUTED in the slice.
7. **Tài liệu.** Guides, API contract and diagrams to update with the code.
8. **Bàn giao.** Stage the full candidate including `git rm` of this plan, run the gate, have Codex's reviewer subagents accept that fingerprint ([implement skill](../usbshield-implement/SKILL.md) step 7), write `.codex/handoff/<slice>-candidate.md` and wait for Claude review.

Ask the Owner when a decision is missing instead of choosing silently. Review the plan with a read-only subagent, then commit and push it before Codex starts. While Codex holds a candidate, Claude does not edit tracked files. A correction to the plan goes into a **Plan amendment** section of `.codex/handoff/<slice>-review.md`, which Codex treats as part of the plan. When Codex asks before staging a candidate, the review file carries only the amendment and does not count as a review round. A change that needs a new Owner decision stops the slice.
