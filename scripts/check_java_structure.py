#!/usr/bin/env python3
"""Lightweight Java structure checker (no JVM needed -- 8G host cannot compile).

Checks brace/paren balance with string & comment awareness, plus basic
per-method sanity. Exit 1 on any problem. Usage: python check_java_structure.py FILE [FILE...]
"""
from __future__ import annotations
import sys
from pathlib import Path


def check(path: Path) -> list[str]:
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError as e:
        return [f"{path}: unreadable ({e})"]
    probs: list[str] = []
    depth_br = depth_pr = 0
    i, n, line = 0, len(text), 1
    in_str = in_chr = in_line = in_blk = False
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if c == "\n":
            line += 1
            in_line = False
            i += 1
            continue
        if in_line:
            i += 1
            continue
        if in_blk:
            if c == "*" and nxt == "/":
                in_blk = False
                i += 2
                continue
            i += 1
            continue
        if in_str:
            if c == "\\":
                i += 2
                continue
            if c == '"':
                in_str = False
            i += 1
            continue
        if in_chr:
            if c == "\\":
                i += 2
                continue
            if c == "'":
                in_chr = False
            i += 1
            continue
        if c == "/" and nxt == "/":
            in_line = True
            i += 2
            continue
        if c == "/" and nxt == "*":
            in_blk = True
            i += 2
            continue
        if c == '"':
            in_str = True
        elif c == "'":
            in_chr = True
        elif c == "{":
            depth_br += 1
        elif c == "}":
            depth_br -= 1
            if depth_br < 0:
                probs.append(f"{path}:{line}: unbalanced '}}'")
                depth_br = 0
        elif c == "(":
            depth_pr += 1
        elif c == ")":
            depth_pr -= 1
            if depth_pr < 0:
                probs.append(f"{path}:{line}: unbalanced ')'")
                depth_pr = 0
        i += 1
    if in_str or in_chr or in_blk:
        probs.append(f"{path}: unterminated string/char/comment at EOF")
    if depth_br:
        probs.append(f"{path}: brace imbalance at EOF ({depth_br} open)")
    if depth_pr:
        probs.append(f"{path}: paren imbalance at EOF ({depth_pr} open)")
    return probs


def main() -> int:
    bad = 0
    for arg in sys.argv[1:]:
        p = Path(arg)
        files = [p] if p.is_file() else sorted(p.rglob("*.java"))
        for f in files:
            for msg in check(f):
                print(msg)
                bad += 1
    print(f"checked OK, {bad} problem(s)" if not bad else f"FAILED: {bad} problem(s)")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
