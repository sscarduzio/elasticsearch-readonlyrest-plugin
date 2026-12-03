#!/usr/bin/env bash
# Tests the E2E_EXECUTION_MODE switch of run_e2e_tests: in-place runs the suite on this host
# (run_e2e_tests_in_place), delegated starts it in the e2e repo through the helpers of the e2e tests
# clone (dispatch_e2e_tests). An unset or unknown mode stops before the clone.
#
# The clone and the suite are stubbed: the test needs no network and no Docker.

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT="$SCRIPT_DIR/../.."
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

# shellcheck disable=SC1091
source "$REPO_ROOT/ci/e2e-tests-lib.sh"

LOG="$TEST_ROOT/log"
CLONE="$TEST_ROOT/clone"

# A clone with the delegated helpers, unless CLONE_WITHOUT_LIB is set. The stub dispatch returns
# DISPATCH_STATUS.
clone_e2e_tests_repo() {
  echo "clone $*" >> "$LOG"
  mkdir -p "$CLONE/ci"
  if [ -z "${CLONE_WITHOUT_LIB:-}" ]; then
    cat > "$CLONE/ci/targeted-e2e-lib.sh" <<'EOF'
dispatch_targeted_e2e_run() { echo "dispatch $*" >> "$LOG"; return "${DISPATCH_STATUS:-0}"; }
EOF
  fi
  echo "$CLONE"
}
run_e2e_against_dev_images() { echo "in-place $*" >> "$LOG"; }

run_case() {
  : > "$LOG"
  rm -rf "$CLONE"
  local status=0
  run_e2e_tests 9.1.0 RORDEV-1 develop 321-2 > "$TEST_ROOT/out" 2>&1 || status=$?
  echo "$status"
}

test_in_place_runs_the_suite_on_this_host() {
  local status
  status=$(E2E_EXECUTION_MODE=in-place run_case)
  [ "$status" = 0 ] || fail "in-place returned $status: $(cat "$TEST_ROOT/out")"
  [ "$(cat "$LOG")" = $'clone RORDEV-1 develop\nin-place '"$CLONE"' 9.1.0 run-321-2' ] || fail "log: $(cat "$LOG")"
}

test_delegated_starts_the_suite_in_the_e2e_repo() {
  local status
  status=$(E2E_EXECUTION_MODE=delegated run_case)
  [ "$status" = 0 ] || fail "delegated returned $status: $(cat "$TEST_ROOT/out")"
  [ "$(cat "$LOG")" = $'clone RORDEV-1 develop\ndispatch 9.1.0 RORDEV-1 develop run-321-2' ] || fail "log: $(cat "$LOG")"
  [ ! -e "$CLONE" ] || fail "the clone is still there"

  status=$(E2E_EXECUTION_MODE=delegated DISPATCH_STATUS=5 run_case)
  [ "$status" = 5 ] || fail "a failed e2e run returned $status"
}

test_delegated_needs_the_helpers_in_the_clone() {
  local status
  status=$(E2E_EXECUTION_MODE=delegated CLONE_WITHOUT_LIB=1 run_case)
  [ "$status" = 3 ] || fail "a clone without the helpers returned $status"
  grep -qF "The e2e tests clone has no ci/targeted-e2e-lib.sh." "$TEST_ROOT/out" || fail "out: $(cat "$TEST_ROOT/out")"
  ! grep -q '^in-place' "$LOG" || fail "ran in place: $(cat "$LOG")"
}

test_an_unset_or_unknown_mode_stops_before_the_clone() {
  local status mode
  for mode in '' remote; do
    if [ -n "$mode" ]; then
      status=$(E2E_EXECUTION_MODE=$mode run_case)
    else
      status=$(unset E2E_EXECUTION_MODE; run_case)
    fi
    [ "$status" = 1 ] || fail "mode '$mode' returned $status"
    grep -qF "ERROR: E2E_EXECUTION_MODE is '$mode'. Expected 'in-place' or 'delegated'." "$TEST_ROOT/out" ||
      fail "out: $(cat "$TEST_ROOT/out")"
    [ ! -s "$LOG" ] || fail "mode '$mode' made calls: $(cat "$LOG")"
  done
}

test_in_place_runs_the_suite_on_this_host
test_delegated_starts_the_suite_in_the_e2e_repo
test_delegated_needs_the_helpers_in_the_clone
test_an_unset_or_unknown_mode_stops_before_the_clone

echo "e2e-execution-mode.test.sh: all tests passed"
