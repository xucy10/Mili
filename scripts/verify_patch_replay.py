#!/usr/bin/env python3
"""反向回放校验补丁链（不需要 Gradle / 不需要内存反编译）。

原理：当前生成源码树 = 补丁链正序应用后的最终状态。从最终状态**倒序**执行
`git apply -R <patch>`，如果每一个都能干净回退，则说明补丁内容与最终树完全一致，
等价于"正序链在基线上可以应用"。全程只操作树的副本，不动工作区。

用法：
    python3 scripts/verify_patch_replay.py \
        --tree mili-server/src/minecraft/java \
        --patches mili-server/minecraft-patches/features \
        --workdir .tmp-replay

    # 多组一起验证（NMS / 框架 / API 三棵树）
    python3 scripts/verify_patch_replay.py --preset all

副本默认留在 --workdir 下（体积较大），校验完成后请自行删除。
"""
from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
from pathlib import Path

PRESETS = {
    # 名称: (最终源码树, 补丁 features 目录)
    # NOTE: the tree path must be the directory that *contains* the patch's `a/` prefix.
    # NMS patches use bare package roots (a/net/minecraft/...), while the Paper/API sets use
    # a/src/main/java/..., so those two presets point at the project root, not at src/.
    # Pointing them at src/ makes git apply silently match nothing and report a false pass.
    "nms": ("mili-server/src/minecraft/java", "mili-server/minecraft-patches/features"),
    "paperserver": ("paper-server", "mili-server/paper-patches/features"),
    "paperapi": ("paper-api", "mili-api/paper-patches/features"),
}


def first_target(patch: Path) -> str | None:
    """First file path touched by a patch, as referenced relative to the tree root."""
    for line in patch.read_text(encoding="utf-8", errors="replace").splitlines():
        if line.startswith("+++ b/"):
            return line[len("+++ b/"):].strip()
        if line.startswith("--- a/") and line != "--- a/dev/null":
            return line[len("--- a/"):].strip()
    return None


def replay_one(name: str, tree: Path, patches: Path, workdir: Path) -> bool:
    if not tree.exists():
        print(f"[{name}] SKIP: tree not found: {tree}")
        return True
    if not patches.exists():
        print(f"[{name}] SKIP: patch dir not found: {patches}")
        return True

    copy = workdir / name
    if copy.exists():
        shutil.rmtree(copy)
    workdir.mkdir(parents=True, exist_ok=True)
    shutil.copytree(tree, copy)

    patch_files = sorted(patches.glob("*.patch"), reverse=True)

    # Guard against the failure mode seen with the old src/-relative presets: when the
    # copied tree does not contain the patch's target path, git apply -R matches nothing
    # and still exits 0. Fail loudly instead of reporting a false pass.
    for patch in patch_files:
        target = first_target(patch)
        if target is None:
            continue
        if not (copy / target).exists():
            print(f"[{name}] FAILED precheck: {patch.name} targets '{target}' which is "
                  f"missing from the copied tree - wrong --tree/preset path?")
            return False

    applied = 0
    for patch in patch_files:
        result = subprocess.run(
            ["git", "apply", "-R", str(patch.resolve())],
            cwd=copy,
            capture_output=True,
            text=True,
        )
        if result.returncode != 0:
            print(f"[{name}] FAILED at {patch.name} ({applied}/{len(patch_files)} reversed)")
            print(result.stderr.strip()[:2000])
            return False
        applied += 1
    print(f"[{name}] OK: {applied}/{len(patch_files)} patches reversed cleanly")
    return True


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--tree", help="final generated source tree to replay from")
    parser.add_argument("--patches", help="directory of *.patch files applied to that tree")
    parser.add_argument("--workdir", default=".tmp-replay", help="scratch copy location")
    parser.add_argument("--preset", action="append", choices=sorted(PRESETS) + ["all"])
    args = parser.parse_args()

    root = Path(__file__).resolve().parent.parent
    workdir = root / args.workdir

    jobs = []
    if args.preset:
        names = list(PRESETS) if "all" in args.preset else args.preset
        jobs = [(n, root / PRESETS[n][0], root / PRESETS[n][1]) for n in names]
    elif args.tree and args.patches:
        jobs = [("custom", root / args.tree, root / args.patches)]
    else:
        parser.error("provide --preset, or both --tree and --patches")

    ok = all(replay_one(name, tree, patches, workdir) for name, tree, patches in jobs)
    if ok:
        print("\nAll patch chains replayed cleanly (reverse). The forward chain is consistent.")
        print(f"NOTE: scratch copies left under {workdir} - remove them when done.")
        return 0
    print("\nPatch replay failed: fix the reported patch (or the generated tree) before shipping.", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
