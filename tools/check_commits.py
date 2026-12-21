#!/usr/bin/env python3
"""Check new main commits from the command line or as a standalone Git pre-push hook."""
import argparse
from pathlib import Path
import re
import subprocess
import sys


TITLE = re.compile(
    r"(?:feat|fix|perf|refactor|test|docs|build|ci|chore|style|revert)"
    r"\([a-z0-9]+(?:-[a-z0-9]+)*\)!?: "
    r"(?!(?i:wip\b|fixup!|squash!|amend!))[A-Za-z][ -~]*"
)


def git(*args):
    return subprocess.check_output(["git", *args], encoding="utf-8", errors="replace").rstrip("\n")


def check(base, tip):
    start, end = (git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}") for ref in (base, tip))
    if start == end:
        return
    # The remote tip may differ from the local tracking branch after a fetch or rewrite.
    git("merge-base", start, end)
    commits = git("log", "--no-show-signature", "--no-notes", "--format=%H%x00%P%x00%s",
                  start + ".." + end, "--")
    if not commits:
        raise SystemExit("拒绝将 main 回退到旧提交")
    rows = commits.split("\n")
    errors = []
    for row in rows:
        oid, parents, title = row.split("\0", 2)
        if len(parents.split()) != 1:
            errors.append(f"{oid[:10]} 请将合并记录整理为线性提交")
        elif len(title) > 72 or not TITLE.fullmatch(title):
            errors.append(f"{oid[:10]} 请使用不超过 72 字符的英文标题，如 fix(chat): preserve drafts")
    if errors:
        raise SystemExit("\n".join(errors))
    print(f"已核对 main 的 {len(rows)} 笔提交")


def pre_push():
    for line in sys.stdin:
        _, tip, target, base = line.split()
        if target != "refs/heads/main":
            continue
        if not tip.strip("0"):
            raise SystemExit("禁止删除 main")
        if base.strip("0"):
            check(base, tip)


if __name__ == "__main__":
    try:
        if Path(sys.argv[0]).name == "pre-push":
            pre_push()
        else:
            parser = argparse.ArgumentParser(description=__doc__)
            parser.add_argument("base")
            parser.add_argument("tip", nargs="?", default="HEAD")
            args = parser.parse_args()
            check(args.base, args.tip)
    except subprocess.CalledProcessError:
        raise SystemExit("无法核对提交范围，请获取远端历史并检查共同祖先") from None
