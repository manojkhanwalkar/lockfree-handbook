#!/usr/bin/env bash
# Run only the tests a change needs, then check coverage for just those packages.
#
#   scripts/test-example.sh 13            example 13 (matches the exNN_ prefix)
#   scripts/test-example.sh ex13_msqueue  the same, by full name
#   scripts/test-example.sh common        the shared harness
#   scripts/test-example.sh changed       whatever the diff against origin/main affects
#   scripts/test-example.sh all           everything, with the whole-project 95% gate
#
# Spotless and Checkstyle are skipped here (run `./mvnw spotless:apply checkstyle:check` before
# you commit); Error Prone still runs in the compiler. CI runs both on every PR.
set -euo pipefail
cd "$(dirname "$0")/.."
arg="${1:?usage: test-example.sh <NN|exNN_name|common|changed|all>}"
MVN=(./mvnw -B -q)
if [[ -x "${MVN_SLOT:-}" ]]; then MVN=("$MVN_SLOT" "${MVN[@]}"); fi

if [[ "$arg" == all ]]; then
  exec "${MVN[@]}" verify
fi

if [[ "$arg" == changed ]]; then
  sel=$(python3 scripts/select_tests.py --base "${2:-origin/main}" --format json)
  if python3 -c 'import json,sys; sys.exit(0 if json.loads(sys.argv[1])["full"] else 1)' "$sel"; then
    echo "The change touches the build or shared code: running everything."
    exec "${MVN[@]}" verify
  fi
  mapfile -t tests < <(python3 -c 'import json,sys; [print(u["test"]) for u in json.loads(sys.argv[1])["units"]]' "$sel")
  mapfile -t pkgs < <(python3 -c 'import json,sys; [print(u["pkg"]) for u in json.loads(sys.argv[1])["units"]]' "$sel")
elif [[ "$arg" == common ]]; then
  tests=("handbook/common/**"); pkgs=("handbook.common!handbook.common.structures")
else
  name=""
  num="${arg#ex}"; num="${num%%_*}"
  [[ "$num" =~ ^[0-9]+$ ]] && printf -v num '%02d' "$((10#$num))"
  for d in src/main/java/handbook/ex"${num}"_*/; do
    [[ -d "$d" ]] && { name=$(basename "$d"); break; }
  done
  [[ -n "$name" ]] || { echo "no example matching '$arg'" >&2; exit 2; }
  tests=("handbook/$name/**"); pkgs=("handbook.$name")
fi

if [[ ${#tests[@]} -eq 0 ]]; then
  echo "No example or common code changed: nothing to test (RulesTest still runs in CI)."
  exit 0
fi
echo "Testing: ${pkgs[*]}"
tests+=("RulesTest")
"${MVN[@]}" verify -Dspotless.check.skip=true -Dcheckstyle.skip=true -Dcoverage.minimum=0 \
  -Dtest="$(IFS=,; echo "${tests[*]}")"
python3 scripts/coverage_check.py target/site/jacoco/jacoco.csv 0.95 "${pkgs[@]}"
