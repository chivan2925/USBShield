---
name: usbshield-intake
description: Start or resume an authorized USBShield slice by reconciling the actor, Owner scope or plan, Git baseline, worktree and acceptance gates.
---

Read [repository instructions](../../../AGENTS.md), [blueprint](../../../BLUEPRINT.md), the slice plan in `.codex/plans/` when one exists, and any Owner authorization in the chat. Identify your role (Claude: harness, docs, plans and review; Codex: implementation of a plan). Resolve both configured remote URLs, verify canonical identity, fetch and compare local/remote SHAs. Check for staged, unstaged and untracked changes, and read `.codex/handoff/` to see whether the other agent holds a candidate. Record baseline, actor, allowed paths, tests, evidence and where to stop. On resume, confirm what the previous candidate actually contained, the review round count and whether evidence still applies.

Stop for unverified remote, wrong branch, divergence, a dirty worktree that is not your own frozen candidate, a candidate held by the other agent, conflicting scope or a missing Owner decision. After finishing or blocking, report the next step in chat with actor, scope, gate and required authorization.
