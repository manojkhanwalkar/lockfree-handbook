#!/usr/bin/env python3
"""Should a nightly workflow run tonight? Only if code changed since it last ran its checks.

Usage: nightly_gate.py --workflow FILE.yml --marker "JOB NAME" PATH...

PATH is a file, or a directory ending in "/", that can change the result. Only a scheduled run is
ever skipped; any other event (a manual run) always runs. A scheduled run compares HEAD with the
commit of the newest run on main that concluded success or failure and whose marker job passed its
"Results complete" step. So a night that only skipped, or that broke before every result was in (a
failed download, say), does not count as tested. No such run, or any lookup error, means run.
Writes run=true|false to $GITHUB_OUTPUT and the reason to $GITHUB_STEP_SUMMARY.
"""
import argparse
import json
import os
import subprocess
import sys

DONE = ("success", "failure")
# The step the marker job runs only when every expected result exists.
COMPLETE = "Results complete"


def command(args):
    return subprocess.run(args, capture_output=True, text=True, check=True).stdout


def last_tested(repo, workflow, marker, current, sh):
    """Head SHA of the newest earlier run that executed the checks, or None."""
    runs = json.loads(sh(["gh", "api", f"repos/{repo}/actions/workflows/{workflow}/runs"
                          "?branch=main&status=completed&per_page=100"]))["workflow_runs"]
    for run in runs:
        if str(run["id"]) == current or run["conclusion"] not in DONE:
            continue
        jobs = json.loads(sh(["gh", "api", f"repos/{repo}/actions/runs/{run['id']}/jobs"
                              "?per_page=100"]))["jobs"]
        if any(j["name"] == marker
               and any(s["name"] == COMPLETE and s["conclusion"] == "success" for s in j["steps"])
               for j in jobs):
            return run["head_sha"]
    return None


def decide(event, repo, workflow, marker, current, paths, sh=command):
    """Return (run, reason)."""
    if event != "schedule":
        return True, f"started by {event}, not by the schedule"
    try:
        sha = last_tested(repo, workflow, marker, current, sh)
        if sha is None:
            return True, "no earlier run that executed the checks"
        changed = sh(["git", "diff", "--no-renames", "-z", "--name-only", sha, "HEAD"]).split("\0")
    except (OSError, subprocess.CalledProcessError, ValueError, KeyError) as e:
        return True, f"could not compare with the last run ({type(e).__name__}), so running"
    hits = [f for f in changed
            if any(f.startswith(p) if p.endswith("/") else f == p for p in paths)]
    if hits:
        more = f" and {len(hits) - 5} more" if len(hits) > 5 else ""
        return True, f"changed since {sha[:7]}: {', '.join(hits[:5])}{more}"
    return False, f"no code change since {sha[:7]}, the last commit that was checked"


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--workflow", required=True)
    ap.add_argument("--marker", required=True)
    ap.add_argument("paths", nargs="+")
    a = ap.parse_args(argv)
    env = os.environ
    run, reason = decide(env.get("GITHUB_EVENT_NAME", ""), env.get("GITHUB_REPOSITORY", ""),
                         a.workflow, a.marker, env.get("GITHUB_RUN_ID", ""), a.paths)
    text = f"**{'Running' if run else 'Skipped'}:** {reason}"
    print(text)
    for name, line in (("GITHUB_OUTPUT", f"run={str(run).lower()}"), ("GITHUB_STEP_SUMMARY", text)):
        if env.get(name):
            with open(env[name], "a", encoding="utf-8") as f:
                f.write(line + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
