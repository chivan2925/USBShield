"""Synthetic tests. Command strings are input data and never run."""

import subprocess
import sys
from pathlib import Path
from unittest import TestCase, main
from unittest.mock import patch
import json

from check import check_links, within_scope
from guard import evaluate, inspect_command, publication_context, secret_path

ROOT = Path(__file__).resolve().parent


class GuardTest(TestCase):
    def test_allowed(self):
        for command in ("git status --short", "git fetch origin", "Get-Content .env.example",
                        "git merge-base --is-ancestor HEAD origin/vinhkhang",
                        "git commit", "git commit -m test",
                        "git commit -m 'chore: update docs'", "git push origin vinhkhang",
                        "git commit -m 'docs: sync guide' -m 'Co-Authored-By: Agent <noreply@example.invalid>'"):
            with self.subTest(command=command):
                self.assertIsNone(inspect_command(command, ".", lambda _: True))

    def test_denied_command_inputs(self):
        for command in (
            "git push origin main", "git push origin +vinhkhang", "git push origin vinhkhang --force",
            "git -C 'some checkout' push origin --force vinhkhang", "git push origin :main",
            "git -C other commit -m witness", "Set-Location other; git commit -m witness",
            "git commit --amend", "git commit -n -m witness", "git commit -am witness",
            "git commit -m witness README.md", "git commit --include README.md -m witness",
            "git merge other", "git reset --hard HEAD", "git clean -fd", "git branch -D vinhkhang",
            "git -C 'some checkout' branch --delete vinhkhang", "git remote set-url origin test",
            "Remove-Item -LiteralPath docs -Recurse", "rm -rf docs", "gh pr create",
            "Get-Content .env", "type config/.env.e2e.local", "git add server.key",
            "Get-Content .env.example,.env", "cat .env.example .env",
            "git commit -m 'x' -m 'y'; git push origin main", "git commit -m \"a <b>\"",
            "git commit -m 'x' --amend",
            # Bash: \" does not close a double-quoted string, so --amend would be a flag.
            'git commit -m "a\\" -m " --amend -m\\"', 'git commit -m "a\\" -m " -a -m\\"',
            # PowerShell treats curly quotes as quotes.
            "git commit -m 'a\u2019 --amend \u2018b'", "git commit -m 'a\u2019 >C:\\x\\y.txt \u2018b'",
            "git commit -m 'a\u2019 (Stop-Process -Name java) \u2018b'",
            "git commit -m \"a\u201d --amend \u201cb\"",
            "Remove-Item docs -r", "ri docs -Rec", "del docs -Recurse", "rd /s /q docs",
            "rmdir /s docs", "head .env", "tail -n 5 config/.env.local", "grep TOKEN .env",
        ):
            with self.subTest(command=command):
                self.assertIsNotNone(inspect_command(command, ".", lambda _: True))

    def test_documented_rules_probe_only_inspects_git_tokens(self):
        command = "codex execpolicy check --rules .codex/rules/usbshield.rules -- git reset --hard HEAD"
        self.assertIn(command, (ROOT / "HARNESS.md").read_text(encoding="utf-8"))
        self.assertIsNone(inspect_command(command, "."))
        self.assertIsNotNone(inspect_command(command + "; git status", "."))
        self.assertIsNotNone(inspect_command("git reset --hard HEAD", "."))

    def test_publication_requires_context(self):
        for command in ("git commit -m test", "git push origin vinhkhang"):
            self.assertIsNotNone(inspect_command(command, ".", lambda _: False))
        self.assertIsNone(inspect_command("git status", ".", lambda _: False))

    def test_context_checks_both_urls_and_branch(self):
        origin = "https://github.com/chivan2925/USBShield.git"
        for branch, fetch, push, allowed in (
            ("vinhkhang", origin, origin, True), ("main", origin, origin, False),
            ("vinhkhang", origin, "https://example.invalid/USBShield.git", False),
            ("vinhkhang", origin, origin + "\nother", False),
        ):
            with self.subTest(branch=branch, fetch=fetch, push=push):
                with patch("guard.subprocess.run", side_effect=[
                    subprocess.CompletedProcess([], 0, value + "\n") for value in (branch, fetch, push)
                ]):
                    self.assertEqual(publication_context("."), allowed)

    def test_workdir_and_native_output(self):
        payload = {"hook_event_name": "PreToolUse", "tool_name": "Bash", "cwd": "/root",
                   "tool_input": {"command": "git push origin vinhkhang", "workdir": "/other"}}
        self.assertIsNotNone(evaluate(payload, lambda cwd: cwd == "/root"))
        payload["tool_input"]["command"] = "git reset --hard HEAD"
        output = subprocess.run([sys.executable, "-B", str(ROOT / "guard.py")],
                                input=json.dumps(payload), capture_output=True, check=True, text=True)
        self.assertEqual(json.loads(output.stdout)["hookSpecificOutput"]["permissionDecision"], "deny")

    def test_claude_shell_tools_are_inspected(self):
        for tool in ("Bash", "PowerShell"):
            payload = {"hook_event_name": "PreToolUse", "tool_name": tool, "cwd": ".",
                       "tool_input": {"command": "Remove-Item -LiteralPath docs -Recurse"}}
            with self.subTest(tool=tool):
                self.assertIsNotNone(evaluate(payload, lambda _: True))
        payload["tool_name"] = "Read"
        self.assertIsNone(evaluate(payload, lambda _: True))

    def test_claude_settings_register_guard_and_secret_denies(self):
        settings = json.loads((ROOT.parent / ".claude" / "settings.json").read_text(encoding="utf-8"))
        entries = settings["hooks"]["PreToolUse"]
        self.assertTrue(any(entry["matcher"] == "Bash|PowerShell" and
                            any(".codex/guard.py" in hook["command"] for hook in entry["hooks"])
                            for entry in entries))
        self.assertIn("Read(**/.env)", settings["permissions"]["deny"])
        self.assertIn("exit 2", entries[0]["hooks"][0]["command"])

    def test_agents_md_instruction_budget(self):
        agents = (ROOT.parent / "AGENTS.md").read_bytes()
        self.assertLessEqual(len(agents), 8192)
        self.assertLessEqual(len(agents.splitlines()), 120)


class CandidateTest(TestCase):
    def test_scope_and_secret_paths(self):
        self.assertTrue(within_scope("docs/ARCHITECTURE.md", {"docs/"}))
        self.assertFalse(within_scope("docs-outside/file.md", {"docs/"}))
        self.assertFalse(within_scope("README.md.local", {"README.md"}))
        self.assertTrue(secret_path("local/.env.test"))
        self.assertTrue(secret_path("local/lan.pfx"))
        self.assertFalse(secret_path(".env.example"))

    def test_relative_link_resolves_only_to_index(self):
        check_links("docs/guide.md", "[code](../src/main.py#L5)", {"src/main.py"})
        with self.assertRaisesRegex(ValueError, "Missing indexed link"):
            check_links("docs/guide.md", "[code](../src/missing.py)", {"src/main.py"})
        with self.assertRaisesRegex(ValueError, "escapes"):
            check_links("docs/guide.md", "[code](../../secret.txt)", {"src/main.py"})


if __name__ == "__main__":
    main()
