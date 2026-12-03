---
name: usbshield-verify
description: Verify USBShield candidates with source-grounded automated tests, CI and explicitly deferred native evidence.
---

Use the plan acceptance, baseline and candidate paths as input. Select entry-point tests from the [Developer guide](../../../docs/DEVELOPER_GUIDE.md) and the CI jobs in the [harness](../../../.codex/HARNESS.md). Run locally what the environment supports and rely on CI for the rest after push. Observe actual output and exit status.

Report environment, commands, outcome, SHA/fingerprint and observed limits in chat and in the handoff file. Keep product acceptance distinct from documentation, packaging, unit and fixture checks. Owner deferred every native gate (real USB, USBGuard, TLS/LAN, Windows installer) to one consolidated run by the native tester after all slices. Record those cases as NOT EXECUTED and make sure the [lab acceptance guide](../../../docs/LAB_ACCEPTANCE_GUIDE.md) describes how to run them and what to expect. A Windows simulation or CI mock cannot show actual Ubuntu USBGuard behavior. DB tests target isolated test databases only. Stop before publication on a failed required gate or an unreviewed change.
