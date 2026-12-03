---
name: usbshield-docs
description: Maintain USBShield README, baseline or target guides and product flow diagrams with a code or approved design change.
---

Read [blueprint §14](../../../BLUEPRINT.md#14-documentation-reset-living-documentation-diagrams-and-codex-harness) and verify source links, build entry points and claims against the same candidate as the code. Review out-of-tree consumers of docs before moving files. Preserve fixtures with proven consumers and report the exception in chat.

Update the audience-specific guide and required flowcharts together with changes in policy, event delivery or file monitoring. Show offline/retry paths where relevant. Label proposed behavior until it is implemented. Follow the approved diagram workflow in §14.2, verify upstream and revision before using external tools, render if available and check labels, direction, links and clipping. Explicitly report any fallback.

Write only what the target reader needs to operate or extend the current system. Implementation plans live in `.codex/plans/`, candidate and review state in the local `.codex/handoff/`, never in docs. Output living Markdown in docs and essential diagram assets outside it. Stop if a planned docs deletion breaks a fixture or if published behavior requires evidence unavailable in the environment. Record exceptions in chat.
