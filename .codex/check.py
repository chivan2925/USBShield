"""Validate an explicitly staged USBShield candidate without changing Git or files."""

import argparse
import hashlib
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from urllib.parse import unquote

from guard import publication_context, secret_path

LINK = re.compile(r"\]\((?:<([^>]+)>|([^)\s]+))(?:\s+\"[^\"]*\")?\)")
SECRET_CONTENT = re.compile(
    rb"-----BEGIN [A-Z ]*PRIVATE KEY-----|"
    rb"\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{30,}|AKIA[A-Z0-9]{16})\b"
)


def git(*args):
    result = subprocess.run(["git", *args], check=True, capture_output=True)
    return result.stdout


def names(*args):
    return set(git(*args).decode("utf-8").rstrip("\0").split("\0")) - {""}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def within_scope(path, scope):
    return any(path == item or (item.endswith("/") and path.startswith(item))
               for item in scope)


def index_blob(path):
    return git("show", ":" + path)


def check_links(path, body, index):
    fenced = False
    for number, line in enumerate(body.splitlines(), 1):
        if line.lstrip().startswith(("\x60\x60\x60", "~~~")):
            fenced = not fenced
        if fenced:
            continue
        for match in LINK.finditer(line):
            target = (match[1] or match[2]).split("#", 1)[0]
            if not target or re.match(r"^(?:https?://|mailto:)", target):
                continue
            parent = PurePosixPath(path).parent
            normalized = []
            for part in (parent / unquote(target)).parts:
                if part == "..":
                    require(bool(normalized), f"Link escapes repo at {path}:{number}")
                    normalized.pop()
                else:
                    normalized.append(part)
            dest = "/".join(normalized)
            require(dest in index or any(p.startswith(dest + "/") for p in index),
                    f"Missing indexed link target at {path}:{number}: {target}")


def check_candidate(baseline, scope, reviewed=None):
    require(git("rev-parse", "HEAD").decode().strip() == baseline,
            "HEAD must match the reviewed baseline.")
    require(publication_context(Path.cwd()), "Expected vinhkhang and both canonical origin URLs.")
    require(not names("diff", "--name-only", "-z"), "Unstaged tracked changes exist.")
    require(not names("ls-files", "--others", "--exclude-standard", "-z"),
            "Untracked paths exist.")
    delta = names("diff", "--cached", "--name-only", "--no-renames", "-z")
    index = names("ls-files", "-z")
    require(bool(delta), "Stage the authorized candidate first.")
    for path in sorted(delta):
        require(not secret_path(path), f"Candidate includes a secret path: {path}")
        require(within_scope(path, scope), f"Path outside authorized scope: {path}")
        if path not in index:
            continue
        blob = index_blob(path)
        require(not SECRET_CONTENT.search(blob), f"Possible secret in indexed content: {path}")
        if path.endswith(".md"):
            check_links(path, blob.decode("utf-8"), index)
    # BLUEPRINT.md keeps intentional Markdown hard breaks (two trailing spaces).
    git("diff", "--cached", "--check", "--", ".", ":(exclude)BLUEPRINT.md")
    git("-c", "core.whitespace=-blank-at-eol", "diff", "--cached", "--check", "--", "BLUEPRINT.md")
    patch = git("-c", "core.quotePath=true", "diff", "--cached", "--binary", "--full-index",
                "--no-renames", "--no-ext-diff", "--no-textconv", "--no-color",
                "--diff-algorithm=myers", "--src-prefix=a/", "--dst-prefix=b/")
    fingerprint = hashlib.sha256(patch).hexdigest()
    if reviewed is not None:
        require(fingerprint == reviewed, "Candidate changed since review.")
    print(f"PASS staged scope and static integrity ({len(delta)} paths)")
    print(f"candidate-sha256 {fingerprint}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", required=True, help="Exact approved baseline SHA")
    parser.add_argument("--scope", action="append", required=True,
                        help="Exact file or directory prefix ending in /; repeat")
    parser.add_argument("--reviewed-fingerprint", help="Require the independently reviewed digest")
    args = parser.parse_args()
    try:
        check_candidate(args.baseline, args.scope, args.reviewed_fingerprint)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        if isinstance(error, subprocess.CalledProcessError):
            # Git errors may carry lines of a patch. Do not echo possible secret content.
            print("FAIL Git check. Inspect command status locally without exposing patch content.",
                  file=sys.stderr)
        else:
            print(f"FAIL {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
