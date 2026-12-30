#!/usr/bin/env bash
# Acceptance checks for the nightly workflow (.github/workflows/acceptance.yml).
#
#   scripts/acceptance.sh checks    clean verify (10 min limit), RunAll, each demo alone under 10 s
#   scripts/acceptance.sh seed N    the full test suite with seed number N (seed = 1000003 * N)
#
# One JSON line per check goes to acceptance-results/results.jsonl, with the logs of what failed
# beside it. ACCEPTANCE_ARCH names the machine in the report (default: uname -m). Exits 1 if a
# check failed.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 2
out=acceptance-results
rm -rf "$out" # an earlier run's results must not pass for this one's
arch="${ACCEPTANCE_ARCH:-$(uname -m)}"
mkdir -p "$out"
failed=0

# record NAME EXIT SECONDS LOG DETAIL
record() {
  local ok=true
  # A failed download tested nothing: leave the result missing, so the next night runs again.
  if [[ "$2" != 0 ]] \
    && grep -qE 'Could not (resolve|transfer)|Non-resolvable|PluginResolutionException|Failed to fetch|Failed to validate Maven distribution|failed to un(zip|tar)' "$4"; then
    failed=1
    echo "$1: Maven could not download what it needs; no result recorded" >&2
    return
  fi
  if [[ "$2" != 0 ]]; then
    ok=false
    failed=1
    tail -n 2000 "$4" > "$out/$1.log"
  fi
  jq -cn --arg arch "$arch" --arg name "$1" --argjson ok "$ok" --argjson seconds "$3" \
    --arg detail "$5" '{arch: $arch, name: $name, ok: $ok, seconds: $seconds, detail: $detail}' \
    >> "$out/results.jsonl"
  echo "$1 ok=$ok seconds=$3 $5"
}

# run LIMIT_SECONDS LOG COMMAND...: show the output as it comes and keep it in LOG, so a hung check
# leaves its log behind. Returns the command's exit code (124 or 137 when the limit stopped it).
run() {
  local limit="$1" log="$2"
  shift 2
  timeout -k 10 "$limit" "$@" 2>&1 | tee "$log"
  return "${PIPESTATUS[0]}"
}
stopped() { [[ "$1" == 124 || "$1" == 137 ]]; }
now() { date +%s.%N; }
since() { awk -v a="$1" -v b="$(now)" 'BEGIN { printf "%.1f", b - a }'; }
# The failing tests and Surefire's totals, on one line.
test_detail() {
  grep -E '^\[ERROR\]   [A-Za-z]|^\[(INFO|ERROR|WARNING)\] Tests run: [0-9]+, F[^-]*$' "$1" \
    | sed 's/^\[[A-Z]*\] *//' | head -n 8 | tr '\n' ';' | cut -c1-600
}

case "${1:-}" in
  checks)
    log=$(mktemp)
    start=$(now)
    run 600 "$log" ./mvnw -B -ntp clean verify
    rc=$?
    record verify "$rc" "$(since "$start")" "$log" "$(stopped "$rc" && echo 'over 10 minutes; ')$(test_detail "$log")"

    demos=(src/main/java/handbook/ex[0-9][0-9]_*/Demo.java)
    log=$(mktemp)
    start=$(now)
    run 600 "$log" java -cp target/classes handbook.RunAll
    rc=$?
    last=$(tail -n 1 "$log")
    [[ "$last" == "${#demos[@]} passes, 0 failures" ]] || rc=$((rc == 0 ? 1 : rc))
    record runall "$rc" "$(since "$start")" "$log" "$last"

    for d in "${demos[@]}"; do
      name=$(basename "$(dirname "$d")")
      log=$(mktemp)
      start=$(now)
      timeout 10 java -cp target/classes "handbook.$name.Demo" > "$log" 2>&1
      rc=$?
      detail=""
      if [[ $rc == 124 ]]; then
        detail="not finished in 10 s"
      elif [[ $rc != 0 ]]; then
        detail="exit $rc"
      fi
      record "demo-$name" "$rc" "$(since "$start")" "$log" "$detail"
    done
    ;;
  seed)
    n="${2:?usage: acceptance.sh seed N}"
    seed=$((1000003 * n))
    log=$(mktemp)
    start=$(now)
    # 15 minutes: inside the job's 20, so a hang is still recorded with its seed.
    run 900 "$log" ./mvnw -B -ntp test -Dhandbook.seed="$seed"
    rc=$?
    detail="seed=$seed; $(stopped "$rc" && echo 'not finished in 15 minutes; ')$(test_detail "$log")"
    # A run that never used the seed tested nothing about it.
    if [[ $rc == 0 ]] && ! grep -q "handbook.seed=$seed " "$log"; then
      rc=1
      detail="seed=$seed was not picked up by the tests"
    fi
    record "seed-$n" "$rc" "$(since "$start")" "$log" "$detail"
    ;;
  *)
    echo "usage: acceptance.sh checks | seed N" >&2
    exit 2
    ;;
esac
exit "$failed"
