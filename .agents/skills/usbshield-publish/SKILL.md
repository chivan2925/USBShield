---
name: usbshield-publish
description: Publish an accepted USBShield slice by exact-candidate commit and normal push to the authorized vinhkhang remote, then confirm CI.
---

Require Owner authorization for the slice, an accepted independent review of the exact fingerprint and every applicable gate. Owner has authorized commit and normal push to `origin vinhkhang` for accepted slices. Run the staged candidate gate in the [harness](../../../.codex/HARNESS.md) with `--reviewed-fingerprint`. Check current branch, repository identity, both origin URLs and push permission. Refresh and compare upstream against the approved baseline before commit and again before push. The author of the slice publishes it: Codex for implementation plans, Claude for harness, docs and plans.

Commit only the verified index. For a Codex slice that index already contains the deletion of `.codex/plans/<slice>.md`. Inspect the new commit, verify clean state and ensure only the expected commit is ahead. Use a normal `git push origin vinhkhang`, then run `git ls-remote origin refs/heads/vinhkhang` to confirm publication. Check the CI run for that SHA on GitHub Actions. A red CI blocks the next slice until the author of the failing slice fixes it. Stop on unexpected changes, failed gates, divergence or operational blockers. Report local and remote SHA with actual outcomes. When delegated, use the authorized GitHub connector to create or merge a vinhkhang-to-main PR. Shell PR mutations remain blocked. Deferred native gates stay NOT EXECUTED until the consolidated acceptance.
