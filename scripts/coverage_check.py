#!/usr/bin/env python3
"""Check line coverage for chosen packages only, from JaCoCo's jacoco.csv.

A partial run (one example) cannot meet a whole-project gate, so each unit is held to the target on
its own package instead.

A prefix may exclude a sub-package with "!": handbook.common!handbook.common.structures. A shared
structure's tests live in the example that teaches it, so the whole-project run covers it, not the
common unit.

Usage: coverage_check.py CSV MINIMUM PACKAGE_PREFIX [PACKAGE_PREFIX ...]
Exit 0 if every prefix has code and meets the minimum, 1 otherwise.
"""
import csv
import sys


def under(package, prefix):
    return package == prefix or package.startswith(prefix + ".")


def check(csv_path, minimum, prefixes):
    covered, missed = {p: 0 for p in prefixes}, {p: 0 for p in prefixes}
    with open(csv_path, newline="") as fh:
        for row in csv.DictReader(fh):
            for p in prefixes:
                include, *excluded = p.split("!")
                if under(row["PACKAGE"], include) and not any(under(row["PACKAGE"], e) for e in excluded):
                    covered[p] += int(row["LINE_COVERED"])
                    missed[p] += int(row["LINE_MISSED"])
    ok = True
    for p in prefixes:
        total = covered[p] + missed[p]
        if total == 0:
            print(f"FAIL {p}: no instrumented code found (did its tests run?)")
            ok = False
            continue
        ratio = covered[p] / total
        status = "ok  " if ratio >= minimum else "FAIL"
        ok &= ratio >= minimum
        print(f"{status} {p}: {covered[p]}/{total} lines = {ratio:.1%} (target {minimum:.0%})")
    return ok


if __name__ == "__main__":
    if len(sys.argv) < 4:
        sys.exit(__doc__)
    sys.exit(0 if check(sys.argv[1], float(sys.argv[2]), sys.argv[3:]) else 1)
