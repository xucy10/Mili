#!/usr/bin/env python3
"""检查构建脚本引用的补丁目录是否真实存在。

paperweight 对不存在的 patchesDir 是静默跳过的（任务显示 "Applied 0 patches"），
所以补丁集被改名/移动后构建不会报错，直到有人检查产物才发现补丁没进去。
本脚本让这类断裂立刻失败。

豁免目录列在 KNOWN_INERT 中，每条必须写明为何故意留空。
用法：python3 scripts/check_build_refs.py [仓库根目录]
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else ".").resolve()

# 故意惰性/刻意不存在的引用：key = 构建脚本中写的相对路径，value = 豁免理由
KNOWN_INERT = {
    "mili-server/folia-patches": (
        "deliberately inert: paperweight derives a 'minecraft' patchDir for the "
        "active fork that already applies mili-server/minecraft-patches; pointing "
        "this slot at it would apply the whole series twice (see the long comment "
        "in mili-server/build.gradle.kts)"
    ),
    "folia-server/paper-patches": (
        "upstream slot for the folia fork's own Paper patch set; those changes are "
        "already in the Folia source tree, so nothing needs to be applied here "
        "(paperweight skips the missing directory silently and the build is correct)"
    ),
}

# Source directories that intentionally do not exist on disk. Gradle ignores them silently;
# each entry documents why they are harmless so a *new* missing srcDir still fails the build.
KNOWN_INERT_SRCDIR = {
    "../paper-api/src/main/resources":
        "mili-api has no bundled resources; the API jar ships no resource files",
    "src/main/resources":
        "mili-api declares an empty resources source set; the directory was never created",
    "../folia-server/src/main/java":
        "leftover reference to the upstream submodule tree; mili-server compiles from the "
        "generated paper-server/minecraft sources instead",
    "../folia-server/src/main/resources":
        "same as above; no resources are consumed from the submodule",
    "../folia-server/src/test/java":
        "no upstream tests are compiled into mili-server",
    "../folia-server/src/test/resources":
        "no upstream test resources are compiled into mili-server",
}

DIR_PATTERN = re.compile(r'patchesDir\s*=\s*(?:rootDirectory|rootProject|project)?\.?dir\(\s*"([^"]+)"\s*\)')
FILE_PATTERN = re.compile(r'patchesDir\s*=\s*(?:rootDirectory|rootProject|project)?\.?file\(\s*"([^"]+)"\s*\)')

# source set directories: silently ignored by Gradle when missing, which once hid a whole
# upstream module (folia-api was referenced for months without ever being generated).
SRCDIR_PATTERN = re.compile(r'\bsrcDir\s*\(\s*(?:file\(\s*)?"([^"]+)"')

# Only the effective build scripts are checked: build.gradle.kts.base / .patch are the
# upstream template and the delta applied to produce it, so their historic references
# (e.g. luminol-server/*) never reach paperweight at build time.
BUILD_SCRIPT_GLOBS = ("**/build.gradle.kts",)


def submodule_roots(root: Path) -> list[Path]:
    """Paths declared in .gitmodules.

    Build scripts inside a submodule belong to the upstream project (e.g. Folia's own
    multi-module tree, which references sibling modules such as folia-api/ and
    folia-checkstyle/). Those references cannot be resolved against this repository's
    root, and paperweight reads its templates straight from the configured upstream ref,
    so the submodule content is not ours to validate here.
    """
    gitmodules = root / ".gitmodules"
    roots = []
    if gitmodules.is_file():
        for line in gitmodules.read_text(encoding="utf-8").splitlines():
            match = re.match(r"\s*path\s*=\s*(.+?)\s*$", line)
            if match:
                roots.append((root / match.group(1)).resolve())
    return roots


def iter_build_scripts(root: Path):
    seen = set()
    submodules = submodule_roots(root)
    for pattern in BUILD_SCRIPT_GLOBS:
        for path in root.glob(pattern):
            parts = set(path.parts)
            # 跳过构建产物与 Gradle 缓存，避免把生成的脚本当源码检查
            if ".gradle" in parts or "build" in parts or ".worktrees" in parts:
                continue
            resolved = path.resolve()
            if any(resolved == sub or sub in resolved.parents for sub in submodules):
                continue
            if path.is_file() and path not in seen:
                seen.add(path)
                yield path


def main() -> int:
    missing = []
    inert = []
    checked = 0
    srcdir_checked = 0
    srcdir_missing = []
    for script in sorted(iter_build_scripts(ROOT)):
        text = script.read_text(encoding="utf-8")
        script_dir = script.parent
        for lineno, line in enumerate(text.splitlines(), start=1):
            match = DIR_PATTERN.search(line) or FILE_PATTERN.search(line)
            if match:
                rel = match.group(1)
                target = ROOT / rel
                checked += 1
                if target.exists():
                    continue
                if rel in KNOWN_INERT:
                    inert.append((script.relative_to(ROOT), lineno, rel, KNOWN_INERT[rel]))
                    continue
                missing.append((script.relative_to(ROOT), lineno, rel))

            src = SRCDIR_PATTERN.search(line)
            if src:
                # srcDir paths are relative to the project that declares them
                rel = src.group(1)
                target = (script_dir / rel).resolve()
                srcdir_checked += 1
                if target.exists():
                    continue
                if rel in KNOWN_INERT_SRCDIR:
                    inert.append((script.relative_to(ROOT), lineno, "srcDir " + rel, KNOWN_INERT_SRCDIR[rel]))
                    continue
                srcdir_missing.append((script.relative_to(ROOT), lineno, rel))

    for script, lineno, rel, reason in inert:
        print(f"[INERT] {script}:{lineno} -> {rel} ({reason})")
    print(f"checked {checked} patchesDir and {srcdir_checked} srcDir references across build scripts")

    problems = []
    if missing:
        print("\nmissing patchesDir targets:", file=sys.stderr)
        for script, lineno, rel in missing:
            print(f"  {script}:{lineno} -> {rel}", file=sys.stderr)
        problems.append("patchesDir")
    if srcdir_missing:
        print("\nmissing srcDir targets (Gradle ignores these silently):", file=sys.stderr)
        for script, lineno, rel in srcdir_missing:
            print(f"  {script}:{lineno} -> {rel}", file=sys.stderr)
        problems.append("srcDir")
    if problems:
        return 1
    print("all referenced targets exist (or are documented as inert)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
