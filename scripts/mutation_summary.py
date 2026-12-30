#!/usr/bin/env python3
"""Summarize PIT mutations.xml reports as a Markdown table, one row per package.

Usage: mutation_summary.py [--expect UNIT ...] REPORT_OR_DIR ...

Surviving mutants never fail this script (the job is report only). It exits 1 when a report cannot
be trusted: none found, no mutants, no mutant killed by a test (the tests did not run), mostly run
errors, or an expected unit without a report.
"""
import argparse
import os
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path


def find_reports(paths):
    reports = []
    for p in map(Path, paths):
        reports += sorted(p.rglob("mutations.xml")) if p.is_dir() else [p] if p.is_file() else []
    return reports


def read(report):
    """Return {package: Counter of PIT statuses} for one report."""
    packages = {}
    for m in ET.parse(report).getroot().iter("mutation"):
        package = m.findtext("mutatedClass", "").rpartition(".")[0]
        packages.setdefault(package, Counter())[m.get("status")] += 1
    return packages


def problem(counts):
    total = sum(counts.values())
    if total == 0:
        return "no mutants were generated"
    if counts["KILLED"] == 0:
        return "no mutant was killed by a test, so the tests probably did not run"
    if counts["RUN_ERROR"] * 2 > total:
        return f"{counts['RUN_ERROR']} of {total} mutants ended in a run error"
    return None


def row(name, c):
    total = sum(c.values())
    detected = c["KILLED"] + c["TIMED_OUT"] + c["MEMORY_ERROR"]
    other = total - c["KILLED"] - c["TIMED_OUT"] - c["SURVIVED"] - c["NO_COVERAGE"]
    viable = total - c["NON_VIABLE"]
    score = f"{100 * detected / viable:.0f}%" if viable else "-"
    return (f"| {name} | {total} | {c['KILLED']} | {c['TIMED_OUT']} | {c['SURVIVED']} "
            f"| {c['NO_COVERAGE']} | {other} | {score} |")


def summarize(reports, expect=()):
    """Return (markdown, list of problems)."""
    problems, packages = [], {}
    for report in reports:
        try:
            found = read(report)
        except ET.ParseError as e:
            problems.append(f"{report}: unreadable report ({e})")
            continue
        why = problem(sum(found.values(), Counter()))
        if why:
            problems.append(f"{report}: {why}")
        for package, counts in found.items():
            packages.setdefault(package, Counter()).update(counts)
    if not reports:
        problems.append("no mutations.xml report found")
    for unit in expect:
        package = "handbook." + ("common.structures" if unit == "structures" else unit)
        if package not in packages:
            problems.append(f"no mutants reported for unit {unit}")
    lines = [
        "| Package | Mutants | Killed | Timed out | Survived | No coverage | Other | Detected |",
        "|---|---:|---:|---:|---:|---:|---:|---:|",
    ]
    # Most survivors first: that is where to look.
    for package, counts in sorted(packages.items(), key=lambda kv: (-kv[1]["SURVIVED"], kv[0])):
        lines.append(row(package, counts))
    if packages:
        lines.append(row("**Total**", sum(packages.values(), Counter())))
    lines += [f"\n**Problem:** {p}" for p in problems]
    return "\n".join(lines) + "\n", problems


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--expect", nargs="*", default=[])
    ap.add_argument("paths", nargs="+")
    a = ap.parse_args(argv)
    text, problems = summarize(find_reports(a.paths), a.expect)
    print(text, end="")
    # For the workflow's "Results complete" step, which the nightly gate relies on.
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as f:
            f.write(f"complete={str(not problems).lower()}\n")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
