#!/usr/bin/env bash
# Mutation testing (PIT) for one unit. Report only: surviving mutants never fail it.
#
#   scripts/mutation.sh 13            example 13 (or the full exNN_name)
#   scripts/mutation.sh common        the harness, without common.structures
#   scripts/mutation.sh structures    common.structures, tested by every example that uses them
#   scripts/mutation.sh --list        all units with code to mutate, as a JSON array (the CI matrix)
#
# The report is in target/pit-reports/ (index.html, mutations.xml). See docs/testing.md.
set -euo pipefail
cd "$(dirname "$0")/.."
arg="${1:?usage: mutation.sh <NN|exNN_name|common|structures|--list>}"

# Some examples are only a Demo: their algorithm is a shared structure, mutated as `structures`.
has_code() {
  [[ -n $(find "$1" -name '*.java' ! -name 'Demo*.java' ! -name package-info.java -print -quit) ]]
}

if [[ "$arg" == --list ]]; then
  printf '["common","structures"'
  for d in src/main/java/handbook/ex[0-9][0-9]_*/; do
    if has_code "$d"; then printf ',"%s"' "$(basename "$d")"; fi
  done
  printf ']\n'
  exit 0
fi

# Demos print a walkthrough; mutating their output lines says nothing about the tests.
excluded="handbook.*.Demo*"
case "$arg" in
  common)
    classes="handbook.common.*"
    excluded="handbook.common.structures.*"
    tests="handbook.common.*"
    ;;
  structures)
    # A structure's tests live in the example that teaches it, so use every example's tests too.
    classes="handbook.common.structures.*"
    tests="handbook.common.*,handbook.ex*"
    ;;
  *)
    name=""
    num="${arg#ex}"; num="${num%%_*}"
    [[ "$num" =~ ^[0-9]+$ ]] && printf -v num '%02d' "$((10#$num))"
    for d in src/main/java/handbook/ex"${num}"_*/; do
      [[ -d "$d" ]] && { name=$(basename "$d"); break; }
    done
    [[ -n "$name" ]] || { echo "no unit matching '$arg'" >&2; exit 2; }
    has_code "src/main/java/handbook/$name" || {
      echo "$name has nothing to mutate but its Demo; its algorithm is in: mutation.sh structures" >&2
      exit 2
    }
    classes="handbook.$name.*"
    tests="handbook.$name.*"
    ;;
esac

MVN=(./mvnw -B -ntp)
if [[ -x "${MVN_SLOT:-}" ]]; then MVN=("$MVN_SLOT" "${MVN[@]}"); fi
# A report left by an earlier run must never pass for this one.
rm -rf target/pit-reports
exec "${MVN[@]}" -Pmutation test-compile org.pitest:pitest-maven:mutationCoverage \
  -Djacoco.skip=true \
  -DtargetClasses="$classes" -DexcludedClasses="$excluded" -DtargetTests="$tests"
