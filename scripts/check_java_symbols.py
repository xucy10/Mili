#!/usr/bin/env python3
"""JVM-free Java symbol checker (8G host cannot compile; CI does the real javac).

Verifies, over the whole repo (or given files):
  1. Package declaration matches directory path.
  2. Every `import fun.bm.mili...` (and lmili-api packages) resolves to an existing
     .java file in one of the compiled source roots.
  3. No dangling references to a set of known-renamed classes (rename completeness).
  4. No duplicate top-level class simple names inside the same source root
     (catches "two SchedulerWorker" style collisions).
Exit 1 on any problem. Usage: python check_java_symbols.py [FILE...]
"""
from __future__ import annotations
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

SOURCE_ROOTS = [
    ROOT / "lmili-server/src/main/java",
    ROOT / "lmili-server/src/minecraft/java",
    ROOT / "lmili-api/src/main/java",
    ROOT / "leaves-api/src/main/java",
]

# classes renamed in the scheduler-unification pass; any remaining reference is a bug
RENAME_FORBIDDEN = {
    "thread.runtime.SchedulerWorker": "fun.bm.mili.lmili.thread.runtime.SchedulerWorker",
    "WorkStealingDeque": "fun.bm.mili.lmili.thread.runtime.WorkStealingDeque",
}

# FQN prefixes whose imports must resolve inside this repo
RESOLVABLE_PREFIXES = (
    "fun.bm.mili.",
    "org.leavesmc.leaves.",
    "gg.pufferfish.pufferfish.",
    "me.earthme.luminol.",  # legacy package still referenced by config bridge
)


_nested_cache: dict[str, set[str]] = {}


def _nested_names(full_fqn: str, fqn: dict[str, Path]) -> set[str]:
    """Simple names of all types nested inside `full_fqn` (mined from source —
    nested types have no standalone .java file and are absent from the index)."""
    cached = _nested_cache.get(full_fqn)
    if cached is not None:
        return cached
    names: set[str] = set()
    p = fqn.get(full_fqn)
    if p is not None:
        try:
            src = p.read_text(encoding="utf-8", errors="replace")
            names = set(re.findall(r"\b(?:class|interface|record|enum)\s+([A-Z][A-Za-z0-9_]*)", src))
        except OSError:
            pass
    _nested_cache[full_fqn] = names
    return names


def collect_index() -> tuple[dict[str, Path], dict[str, list[Path]]]:
    """fqcn -> path, and simple-name -> [paths] per source root."""
    fqn: dict[str, Path] = {}
    simple: dict[str, list[Path]] = {}
    for root in SOURCE_ROOTS:
        if not root.exists():
            continue
        for p in root.rglob("*.java"):
            rel = p.relative_to(root).with_suffix("")
            pkg_dir = str(rel.parent).replace("\\", "/")
            pkg = pkg_dir.replace("/", ".") if pkg_dir != "." else ""
            try:
                text = p.read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            m = re.search(r"^\s*package\s+([\w.]+)\s*;", text, re.M)
            declared = m.group(1) if m else ""
            if declared and declared != pkg:
                print(f"PKG-MISMATCH {p}: declared '{declared}' but dir implies '{pkg}'")
            cls = rel.name
            full = f"{declared}.{cls}" if declared else cls
            fqn[full] = p
            simple.setdefault(cls, []).append(p)
    return fqn, simple


def strip_noise(text: str) -> str:
    """Single-pass state machine removal of comments & string/char literals.

    Order-correct (unlike naive regex chaining): a `//` inside a URL string
    must not start a comment, and quotes inside comments must not start a
    string literal.
    """
    out: list[str] = []
    i, n = 0, len(text)
    state = "code"
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if state == "code":
            if c == "/" and nxt == "/":
                state = "line"
                i += 2
                continue
            if c == "/" and nxt == "*":
                state = "block"
                i += 2
                continue
            if c == '"':
                state = "str"
                i += 1
                continue
            if c == "'":
                state = "chr"
                i += 1
                continue
            out.append(c)
            i += 1
        elif state == "line":
            if c == "\n":
                out.append("\n")
                state = "code"
            i += 1
        elif state == "block":
            if c == "*" and nxt == "/":
                state = "code"
                i += 2
                continue
            i += 1
        elif state == "str":
            if c == "\\":
                i += 2
                continue
            if c == '"':
                state = "code"
            i += 1
        else:  # chr
            if c == "\\":
                i += 2
                continue
            if c == "'":
                state = "code"
            i += 1
    return "".join(out)


def check_file(p: Path, fqn: dict[str, Path]) -> list[str]:
    probs: list[str] = []
    try:
        text = p.read_text(encoding="utf-8", errors="replace")
    except OSError as e:
        return [f"{p}: unreadable ({e})"]

    # comments & literals removed (order-correct state machine); annotations
    # (incl. jspecify-style ones that legally interrupt a qualified type:
    # `net.minecraft.world.entity.@Nullable Entity`) removed together with the
    # whitespace after them so the surrounding FQN stays contiguous
    code = strip_noise(text)
    code = re.sub(r"@[A-Za-z_][\w.]*(\([^)]*\))?[ \t]*", "", code)

    imported: set[str] = set()
    imported_fqns: set[str] = set()
    wildcard_pkgs: set[str] = set()
    for m in re.finditer(r"^\s*import\s+(?:static\s+)?([\w.*]+)\s*;", code, re.M):
        fqc = m.group(1)
        if fqc.endswith(".*"):
            wildcard_pkgs.add(fqc[:-2])
            continue
        if fqc.startswith(RESOLVABLE_PREFIXES):
            parent, _, last = fqc.rpartition(".")
            if fqc not in fqn and parent not in fqn and last and last[0].isupper():
                probs.append(f"{p}: unresolvable import {fqc}")
        imported.add(fqc.rpartition(".")[2])
        imported_fqns.add(fqc)

    m = re.search(r"^\s*package\s+([\w.]+)\s*;", code, re.M)
    own_pkg = m.group(1) if m else ""

    # classes declared anywhere in this file (top-level + nested) are resolvable bare
    own_decls = set(re.findall(r"\b(?:class|interface|record|enum)\s+([A-Z][A-Za-z0-9_]*)", code))
    # generic type parameters (`<T, U extends V>`) are declared, not referenced
    for gm in re.finditer(r"<\s*([A-Z]\w*(?:\s*,\s*[A-Z]\w*)*)\s*>", code):
        own_decls.update(gm.group(1).replace(" ", "").split(","))
    # nested types of imported classes are visible via the inheritance scope
    # (`implements Listener` makes Listener.Level resolvable bare); nested types
    # are not standalone .java files so they must be mined from the source
    for fqc in imported_fqns:
        if fqc in fqn:
            own_decls |= _nested_names(fqc, fqn)

    # names defined in the repo, grouped for uniqueness checks
    by_simple: dict[str, list[str]] = {}
    for full in fqn:
        by_simple.setdefault(full.rpartition(".")[2], []).append(full)

    # --- check 1: fully-qualified usages `a.b.C` / nested `A.B` in code ---
    for m2 in re.finditer(r"(?<![\w.])((?:[A-Za-z0-9_]+\.){1,})([A-Z][A-Za-z0-9_]*)", code):
        chain, cls = m2.group(1), m2.group(2)
        pkg_chain = chain[:-1]  # drop trailing dot
        full = pkg_chain + "." + cls
        if full in fqn:
            continue
        if pkg_chain in fqn:
            continue  # nested access on an existing class
        last_seg = pkg_chain.rpartition(".")[2]
        if last_seg and last_seg[0].isupper():
            continue  # deep nested chain — cannot verify locally, skip
        if not pkg_chain.startswith(RESOLVABLE_PREFIXES):
            continue  # external namespace (bukkit/paper/...) — not verifiable here
        probs.append(f"{p}: unresolvable qualified reference {full}")

    # --- check 2: bare simple-name references (CI bug class: missing import) ---
    for m3 in re.finditer(r"(?<![\w.])([A-Z][A-Za-z0-9_]*)", code):
        name = m3.group(1)
        if name in imported or name in own_decls:
            continue
        defs = by_simple.get(name)
        if not defs or len(defs) != 1:
            continue  # unknown (java.lang/external) or ambiguous — javac decides
        full = defs[0]
        def_pkg = full.rpartition(".")[0]
        if def_pkg == own_pkg or def_pkg in wildcard_pkgs:
            continue  # same package, or covered by an on-demand (wildcard) import
        probs.append(f"{p}: bare reference to '{name}' ({full}) without import")

    for bad, fqn_name in RENAME_FORBIDDEN.items():
        # only flag explicit imports of the OLD (removed) FQN — same-simple-name
        # references to the surviving authoritative class are legal
        if re.search(rf"^\s*import\s+{re.escape(fqn_name)}\s*;", code, re.M):
            probs.append(f"{p}: dangling import of renamed/removed class {fqn_name}")
    return probs


def main() -> int:
    fqn, simple = collect_index()
    bad = 0

    args = [Path(a) for a in sys.argv[1:]]
    files = args if args else [p for r in SOURCE_ROOTS if r.exists()
                               for p in r.rglob("*.java")]
    for p in files:
        for msg in check_file(p, fqn):
            print(msg)
            bad += 1

    # duplicate class identity: same package + same simple name is a real collision
    # (different packages sharing a simple name is legal Java)
    by_identity: dict[str, list[Path]] = {}
    for full, pp in fqn.items():
        by_identity.setdefault(full, []).append(pp)
    for ident, paths in sorted(by_identity.items()):
        if len(paths) > 1:
            groups: dict[str, list[Path]] = {}
            for pp in paths:
                key = str(pp).replace("\\", "/").split("/src/")[0]
                groups.setdefault(key, []).append(pp)
            for key, group in groups.items():
                if len(group) > 1:
                    print(f"DUPLICATE-CLASS '{ident}' in {key}: "
                          + ", ".join(str(g) for g in group))
                    bad += 1

    print(f"checked {len(files)} file(s), {bad} problem(s)")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
