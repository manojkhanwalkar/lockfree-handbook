#!/usr/bin/env python3
"""Decide which tests a change needs. The 25 examples are independent of each other.

An example may import only the JDK, handbook.common and its own package (RulesTest enforces it), so
a change inside one example can only affect that example's tests. A change to a common class
affects the common tests plus exactly the examples whose sources mention that class, directly or
through another common class that uses it. Only a change to the build itself needs everything.

Usage:
  select_tests.py [--base REF] [--root DIR] [--format json|matrix|patterns] [FILE ...]

With no FILE, the changed files are `git diff --name-only REF...HEAD` (default REF: origin/main).
"""
import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

EXAMPLE = re.compile(r"(?:src/(?:main|test)/java/handbook/|docs/)(ex\d\d_[a-z0-9_]+)")
COMMON = re.compile(r"src/(?:main|test)/java/handbook/common/(.+)\.java$")
META_TEST = "src/test/java/handbook/RulesTest.java"
# Changing any of these can change every example's build or the selection itself.
FULL = (
    "pom.xml",
    ".mvn/",
    "checkstyle-suppressions.xml",
    ".github/workflows/ci.yml",
    "scripts/select_tests.py",
    "scripts/coverage_check.py",
    "scripts/test-example.sh",
    "mvnw",
)
IDENT = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")


def example_names(root):
    base = root / "src/main/java/handbook"
    return sorted(p.name for p in base.iterdir() if p.is_dir() and re.fullmatch(r"ex\d\d_[a-z0-9_]+", p.name)) if base.is_dir() else []


def idents(path):
    return set(IDENT.findall(path.read_text(encoding="utf-8", errors="replace")))


def common_classes(root):
    """Map each common class's simple name to its source files (main and test)."""
    found = {}
    for kind in ("main", "test"):
        base = root / f"src/{kind}/java/handbook/common"
        if base.is_dir():
            for p in base.rglob("*.java"):
                if p.name != "package-info.java":
                    found.setdefault(p.stem, []).append(p)
    return found


def affected_common(changed, classes):
    """Changed common classes plus every common class that (transitively) uses one."""
    uses = {name: set().union(*(idents(p) for p in paths)) & set(classes) - {name} for name, paths in classes.items()}
    affected = set(changed)
    grew = True
    while grew:
        grew = False
        for name, used in uses.items():
            if name not in affected and used & affected:
                affected.add(name)
                grew = True
    return affected


def select(files, root):
    files = [f for f in files if f]
    if any(f == x or f.startswith(x) for f in files for x in FULL):
        return {"full": True, "common": True, "examples": example_names(root), "reason": "build or selection changed"}
    existing = set(example_names(root))
    examples, common_changed, other_src = set(), set(), False
    run_common_tests = False
    for f in files:
        m = EXAMPLE.match(f)
        if m:
            if f.startswith("src/") and m.group(1) in existing:
                examples.add(m.group(1))  # a deleted example has no unit to run
            continue
        m = COMMON.match(f)
        if m:
            run_common_tests = True
            # Test-side helpers (a shared model, say) count too: examples' tests may use them.
            common_changed.add(Path(m.group(1)).name)
            continue
        if f.startswith("src/") and f != META_TEST:
            other_src = True  # for example RunAll: it touches every demo
    if other_src:
        return {"full": True, "common": True, "examples": example_names(root), "reason": "shared source changed"}
    if common_changed:
        classes = common_classes(root)
        hit = affected_common(common_changed & set(classes), classes)
        for ex in example_names(root):
            for kind in ("main", "test"):
                base = root / f"src/{kind}/java/handbook/{ex}"
                if base.is_dir() and any(idents(p) & hit for p in base.rglob("*.java")):
                    examples.add(ex)
    return {
        "full": False,
        "common": run_common_tests,
        "examples": sorted(examples),
        "reason": "selected by changed files",
    }


def units(sel):
    out = []
    if sel["common"]:
        out.append({"unit": "common", "test": "handbook/common/**", "pkg": "handbook.common!handbook.common.structures"})
    for ex in sel["examples"]:
        out.append({"unit": ex, "test": f"handbook/{ex}/**", "pkg": f"handbook.{ex}"})
    return out


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="origin/main")
    ap.add_argument("--root", default=".")
    ap.add_argument("--format", choices=["json", "matrix", "patterns"], default="json")
    ap.add_argument("files", nargs="*")
    a = ap.parse_args(argv)
    root = Path(a.root)
    # -z: NUL-separated, so unusual file names are not quoted; --no-renames: a moved file lists
    # both its old and its new path, so the example it left is tested too.
    files = a.files or subprocess.run(
        ["git", "-C", str(root), "diff", "--no-renames", "-z", "--name-only", f"{a.base}...HEAD"],
        capture_output=True, text=True, check=True,
    ).stdout.split("\0")
    sel = select(files, root)
    sel["units"] = units(sel)
    if a.format == "matrix":
        print(json.dumps({"include": sel["units"]}))
    elif a.format == "patterns":
        print(",".join(u["test"] for u in sel["units"]))
    else:
        print(json.dumps(sel, indent=2))


if __name__ == "__main__":
    sys.exit(main())
