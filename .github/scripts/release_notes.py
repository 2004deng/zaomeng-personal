#!/usr/bin/env python3
"""Generate user-facing release notes from git commit subjects.

Conventional-commit subjects are grouped into Chinese sections; build, CI,
documentation, test and chore commits are intentionally left out so the
release page only shows changes a user can notice.

Usage:
    python3 .github/scripts/release_notes.py --since v2.1.5-personal.29
    python3 .github/scripts/release_notes.py --limit 20
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys

SECTIONS = (
    ("feat", "新功能"),
    ("fix", "修复"),
    ("perf", "性能优化"),
    ("refactor", "体验优化"),
)

IGNORED_TYPES = {
    "ci",
    "docs",
    "test",
    "tests",
    "chore",
    "build",
    "style",
    "wip",
}

TYPE_ALIASES = {
    "feature": "feat",
    "bugfix": "fix",
    "hotfix": "fix",
    "revert": "fix",
}

PREFIX = re.compile(r"^(?P<type>[A-Za-z]+)(?:\([^)]*\))?!?:\s*(?P<subject>.+)$")


def git_subjects(rev_range: str | None, limit: int) -> list[str]:
    command = ["git", "log", "--no-merges", "--pretty=%s"]
    if rev_range:
        command.append(rev_range)
    if limit > 0:
        command.append(f"-n{limit}")
    result = subprocess.run(command, text=True, capture_output=True, check=False)
    if result.returncode != 0:
        raise SystemExit(result.stderr.strip() or "git log failed")
    return [line.strip() for line in result.stdout.splitlines() if line.strip()]


def classify(subject: str) -> tuple[str, str] | None:
    match = PREFIX.match(subject)
    if not match:
        return "other", subject.strip()
    commit_type = match.group("type").lower()
    commit_type = TYPE_ALIASES.get(commit_type, commit_type)
    if commit_type in IGNORED_TYPES:
        return None
    title = match.group("subject").strip()
    if not title:
        return None
    known = {name for name, _ in SECTIONS}
    return (commit_type if commit_type in known else "other"), title


def build_notes(subjects: list[str], subject_limit: int = 120) -> str:
    buckets: dict[str, list[str]] = {}
    seen: set[tuple[str, str]] = set()
    for subject in subjects:
        classified = classify(subject)
        if classified is None:
            continue
        commit_type, title = classified
        title = title[:subject_limit].strip()
        key = (commit_type, title)
        if not title or key in seen:
            continue
        seen.add(key)
        buckets.setdefault(commit_type, []).append(title)

    if not buckets:
        return "本次更新主要是构建与文档维护，没有面向用户的改动。\n"

    lines = ["## 更新内容", ""]
    for commit_type, heading in SECTIONS:
        items = buckets.pop(commit_type, [])
        if not items:
            continue
        lines.append(f"### {heading}")
        lines.extend(f"- {item}" for item in items)
        lines.append("")

    others: list[str] = []
    for items in buckets.values():
        others.extend(items)
    if others:
        lines.append("### 其他")
        lines.extend(f"- {item}" for item in others)
        lines.append("")

    return "\n".join(lines).rstrip() + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--since", help="previous release tag (exclusive)")
    parser.add_argument("--limit", type=int, default=0, help="max commits to read")
    parser.add_argument("--subject-limit", type=int, default=120)
    args = parser.parse_args()

    rev_range = f"{args.since}..HEAD" if args.since else None
    subjects = git_subjects(rev_range, args.limit)
    sys.stdout.write(build_notes(subjects, args.subject_limit))


if __name__ == "__main__":
    main()
