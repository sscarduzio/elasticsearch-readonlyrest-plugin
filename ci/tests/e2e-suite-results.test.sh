#!/usr/bin/env bash
# Tests what the in-place mode does with the results of the suite: it shows the per-spec table on
# ROR_RUN_SUMMARY_FILE, uploads the Cypress artifacts only after a failure and only with ROR_S3_*,
# and deletes the e2e tests clone at the end.
#
# The clone, the runner and the uploader are stubs: the test needs no network, no Docker and no S3.

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT="$SCRIPT_DIR/../.."
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

# A copy of the lib, so the uploader next to it is a stub that logs its arguments.
mkdir -p "$TEST_ROOT/ci"
cp "$REPO_ROOT/ci/e2e-tests-lib.sh" "$REPO_ROOT/ci/log.sh" "$TEST_ROOT/ci/"
cat > "$TEST_ROOT/ci/upload-cypress-artifacts-to-s3.sh" <<'EOF'
#!/usr/bin/env bash
echo "upload $*" >> "$UPLOAD_LOG"
EOF
chmod +x "$TEST_ROOT/ci/upload-cypress-artifacts-to-s3.sh"

export UPLOAD_LOG="$TEST_ROOT/upload.log"
SUMMARY="$TEST_ROOT/summary.md"
CLONE="$TEST_ROOT/clone"

# shellcheck disable=SC1091
source "$TEST_ROOT/ci/e2e-tests-lib.sh"

# A clone whose runner exits with RUNNER_STATUS. It writes the table, unless RUNNER_NO_RESULTS is set.
clone_e2e_tests_repo() {
  mkdir -p "$CLONE"
  cat > "$CLONE/runner.sh" <<'EOF'
#!/usr/bin/env bash
if [ -z "${RUNNER_NO_RESULTS:-}" ]; then
  mkdir -p results/videos
  printf '| spec | result |\n' > results/e2e-summary.md
fi
exit "${RUNNER_STATUS:-0}"
EOF
  chmod +x "$CLONE/runner.sh"
  echo "$CLONE"
}

# Runs the in-place mode in a subshell, as run-pipeline.sh runs it. Echoes its return code.
run_case() {
  : > "$UPLOAD_LOG"
  : > "$SUMMARY"
  local status=0
  (
    export ROR_ACTIVATION_KEY=key ROR_RUN_SUMMARY_FILE="$SUMMARY"
    run_e2e_tests_in_place 9.1.0 RORDEV-1 develop 321-2
  ) > "$TEST_ROOT/out" 2>&1 || status=$?
  echo "$status"
}

test_a_passing_suite_shows_the_table_and_uploads_nothing() {
  local status
  status=$(ROR_S3_ACCESS_KEY_ID=id run_case)
  [ "$status" = 0 ] || fail "a pass returned $status: $(cat "$TEST_ROOT/out")"
  [ "$(cat "$SUMMARY")" = '| spec | result |' ] || fail "summary: $(cat "$SUMMARY")"
  [ ! -s "$UPLOAD_LOG" ] || fail "a pass uploaded: $(cat "$UPLOAD_LOG")"
  [ ! -e "$CLONE" ] || fail "the clone is still there"
}

test_a_failed_suite_shows_the_table_and_uploads_the_artifacts() {
  local status
  status=$(ROR_S3_ACCESS_KEY_ID=id RUNNER_STATUS=7 run_case)
  [ "$status" = 7 ] || fail "a failure returned $status"
  [ "$(cat "$SUMMARY")" = '| spec | result |' ] || fail "summary: $(cat "$SUMMARY")"
  [ "$(cat "$UPLOAD_LOG")" = "upload $CLONE/results e2e_9.1.0" ] || fail "upload: $(cat "$UPLOAD_LOG")"
  [ ! -e "$CLONE" ] || fail "the clone is still there"
}

test_a_failure_without_s3_or_results_uploads_nothing() {
  local status
  status=$(unset ROR_S3_ACCESS_KEY_ID; RUNNER_STATUS=7 run_case)
  [ "$status" = 7 ] || fail "a failure without S3 returned $status"
  grep -qF "Skipping the Cypress artifact upload (ROR_S3_* not configured)." "$TEST_ROOT/out" ||
    fail "out: $(cat "$TEST_ROOT/out")"
  [ ! -s "$UPLOAD_LOG" ] || fail "uploaded without S3: $(cat "$UPLOAD_LOG")"

  status=$(ROR_S3_ACCESS_KEY_ID=id RUNNER_STATUS=7 RUNNER_NO_RESULTS=1 run_case)
  [ "$status" = 7 ] || fail "a failure without results returned $status"
  grep -qF "No Cypress artifacts under $CLONE/results" "$TEST_ROOT/out" || fail "out: $(cat "$TEST_ROOT/out")"
  [ ! -s "$UPLOAD_LOG" ] || fail "uploaded without results: $(cat "$UPLOAD_LOG")"
  [ ! -s "$SUMMARY" ] || fail "summary without results: $(cat "$SUMMARY")"
}

test_a_passing_suite_shows_the_table_and_uploads_nothing
test_a_failed_suite_shows_the_table_and_uploads_the_artifacts
test_a_failure_without_s3_or_results_uploads_nothing

echo "e2e-suite-results.test.sh: all tests passed"
