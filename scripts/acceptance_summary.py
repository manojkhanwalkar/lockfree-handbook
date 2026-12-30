#!/usr/bin/env python3
"""Turn the acceptance results into one Markdown summary.

Usage: acceptance_summary.py --arch NAME... --seeds N --demos UNIT... -- DIR

Reads every results.jsonl under DIR (written by scripts/acceptance.sh). Exits 1 if a check failed or
an expected one has no result (its job died, timed out or never started).
"""
import argparse
import json
import os
import sys
from pathlib import Path


def load(root):
    results = {}
    for f in sorted(Path(root).rglob("results.jsonl")):
        for line in f.read_text(encoding="utf-8").splitlines():
            r = json.loads(line)
            results[(r["arch"], r["name"])] = r
    return results


def summarize(results, archs, seeds, demos):
    """Return (markdown, list of failures)."""
    failures = []

    def get(arch, name):
        r = results.get((arch, name))
        if r is None:
            failures.append(f"{arch}: {name}: no result (the job failed, timed out or did not run)")
        elif not r["ok"]:
            failures.append(f"{arch}: {name}: {r['detail'] or 'failed'}")
        return r

    def one(arch, name):
        r = get(arch, name)
        return "no result" if r is None else f"{'PASS' if r['ok'] else 'FAIL'} ({r['seconds']:.0f} s)"

    rows = {"Clean verify (limit 10 min)": [], "RunAll": [], "Demos alone, under 10 s": [],
            f"Full test suite, {seeds} seeds": []}
    for arch in archs:
        verify, runall, alone, seeded = rows.values()
        verify.append(one(arch, "verify"))
        runall.append(one(arch, "runall"))
        found = {d: get(arch, f"demo-{d}") for d in demos}
        passed = sum(1 for r in found.values() if r and r["ok"])
        slowest = max((r for r in found.values() if r), key=lambda r: r["seconds"], default=None)
        note = f", slowest {slowest['name'][5:]} {slowest['seconds']:.1f} s" if slowest else ""
        alone.append(f"{passed}/{len(demos)}{note}")
        runs = [get(arch, f"seed-{n}") for n in range(1, seeds + 1)]
        seeded.append(f"{sum(1 for r in runs if r and r['ok'])}/{seeds} passed")
    lines = [f"| Check | {' | '.join(archs)} |", "|---|" + "---|" * len(archs)]
    lines += [f"| {name} | {' | '.join(cells)} |" for name, cells in rows.items()]
    if failures:
        lines += ["", "**Failures**", ""] + [f"- {f}" for f in failures]
        lines += ["", "Replay a seed with `./mvnw test -Dhandbook.seed=SEED`."]
    else:
        lines += ["", "All checks passed."]
    return "\n".join(lines) + "\n", failures


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--arch", nargs="+", required=True)
    ap.add_argument("--seeds", type=int, required=True)
    ap.add_argument("--demos", nargs="+", required=True)
    ap.add_argument("dir")
    a = ap.parse_args(argv)
    results = load(a.dir)
    text, failures = summarize(results, a.arch, a.seeds, a.demos)
    print(text, end="")
    # For the workflow's "Results complete" step, which the nightly gate relies on: a failed check
    # still counts as a result, a missing one does not.
    names = ["verify", "runall"] + [f"demo-{d}" for d in a.demos]
    names += [f"seed-{n}" for n in range(1, a.seeds + 1)]
    complete = all((arch, name) in results for arch in a.arch for name in names)
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as f:
            f.write(f"complete={str(complete).lower()}\n")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
