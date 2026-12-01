#!/usr/bin/env bash
# Tests the guard that stops a second publish of a critical version: refuse_published_critical_version
# in ci/publish-ror-plugins.sh, and the S3 answer it relies on, s3_has_objects_with_prefix in ci/ci-lib.sh.
# A critical version has no tag, so the zips in S3 are the only record of a publish. An unknown answer
# must stop the publish, never read as "nothing there".
#
# curl is stubbed on PATH, and the Gradle kind is a function: the test needs no network and no build.

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT="$SCRIPT_DIR/../.."
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

ci_log() { echo "[CI] $*" >&2; }

# The two functions under test. ci-lib.sh runs Gradle when it loads, so the test takes only the function.
# shellcheck disable=SC1090
source "$REPO_ROOT/ci/publish-ror-plugins.sh"
eval "$(sed -n '/^s3_has_objects_with_prefix() {$/,/^}$/p' "$REPO_ROOT/ci/ci-lib.sh")"
declare -F s3_has_objects_with_prefix >/dev/null || fail "s3_has_objects_with_prefix not found in ci/ci-lib.sh"

# ── s3_has_objects_with_prefix, with a stubbed curl ──────────────────────────────────────────────
mkdir -p "$TEST_ROOT/bin"
cat > "$TEST_ROOT/bin/curl" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' "$*" > "$(dirname "$(dirname "$0")")/args"
printf '%s' "${CURL_BODY:-}"
exit "${CURL_STATUS:-0}"
STUB
chmod +x "$TEST_ROOT/bin/curl"

list_answer() { printf '<ListBucketResult><KeyCount>%s</KeyCount></ListBucketResult>' "$1"; }

ask_s3() {
  STATUS=0
  OUTPUT=$(
    export PATH="$TEST_ROOT/bin:$PATH" ROR_S3_ACCESS_KEY_ID=AK ROR_S3_SECRET_ACCESS_KEY=SK \
           ROR_S3_BUCKET=bucket ROR_S3_ENDPOINT_URL=https://dgp.example/ ROR_S3_PATH_ARTIFACTS=builds/
    export "$@"
    s3_has_objects_with_prefix '1.74.0-critical1/readonlyrest-1.74.0-critical1_es7.' 2>&1
  ) || STATUS=$?
}

test_s3_no_key_answers_false() {
  ask_s3 CURL_BODY="$(list_answer 0)"
  [[ $STATUS -eq 0 && "$OUTPUT" == false ]] || fail "KeyCount 0 must print false, got $STATUS: $OUTPUT"
}

test_s3_a_key_answers_true() {
  local count
  for count in 1 10; do
    ask_s3 CURL_BODY="$(list_answer "$count")"
    [[ $STATUS -eq 0 && "$OUTPUT" == true ]] || fail "KeyCount $count must print true, got $STATUS: $OUTPUT"
  done
}

test_s3_an_answer_without_a_count_fails() {
  local body
  for body in '' '<Error><Code>AccessDenied</Code></Error>'; do
    ask_s3 CURL_BODY="$body"
    [[ $STATUS -ne 0 && "$OUTPUT" != false ]] || fail "the answer '$body' must fail and never read as false, got $STATUS: $OUTPUT"
  done
}

test_s3_a_failing_request_fails() {
  ask_s3 CURL_STATUS=22 CURL_BODY='<Error><Code>SlowDown</Code></Error>'
  [[ $STATUS -ne 0 ]] || fail "a curl failure must fail the function, got: $OUTPUT"
}

test_s3_the_request_lists_one_key_under_the_store_prefix_and_the_key_prefix() {
  ask_s3 CURL_BODY="$(list_answer 0)"
  local args
  args=$(cat "$TEST_ROOT/args")
  [[ "$args" == *"max-keys=1"* ]] || fail "the request must list one key: $args"
  [[ "$args" == *"prefix=builds/1.74.0-critical1/readonlyrest-1.74.0-critical1_es7."* ]] \
    || fail "the prefix must hold the store prefix and the key prefix: $args"
}

# The guard tests below replace s3_has_objects_with_prefix with a stub, so these run first.
test_s3_no_key_answers_false
test_s3_a_key_answers_true
test_s3_an_answer_without_a_count_fails
test_s3_a_failing_request_fails
test_s3_the_request_lists_one_key_under_the_store_prefix_and_the_key_prefix

# ── refuse_published_critical_version, with stubbed kind and S3 answer ───────────────────────────
# The guard runs in a command substitution, so the stub records its calls in a file.
plugin_version_kind() { [ "${STUB_KIND:-}" != fail ] || return 1; echo "$STUB_KIND"; }
plugin_artifact_full_name() { [ "${STUB_NAME:-}" != fail ] || return 1; echo "readonlyrest-1.74.0-critical1_es$1"; }
s3_has_objects_with_prefix() {
  printf '%s\n' "$1" >> "$TEST_ROOT/s3calls"
  [ "${STUB_S3:-}" != fail ] || return 1
  echo "$STUB_S3"
}

guard() {
  : > "$TEST_ROOT/s3calls"
  STATUS=0
  OUTPUT=$(refuse_published_critical_version 1.74.0-critical1 7 2>&1) || STATUS=$?
  S3_CALLS=$(wc -l < "$TEST_ROOT/s3calls")
  S3_PREFIX=$(head -1 "$TEST_ROOT/s3calls")
}

test_guard_a_release_and_a_pre_release_skip_s3() {
  local kind
  for kind in release pre_release; do
    STUB_KIND=$kind STUB_S3=true guard
    [[ $STATUS -eq 0 ]] || fail "a $kind version must pass, got $STATUS: $OUTPUT"
    [[ $S3_CALLS -eq 0 ]] || fail "a $kind version must not ask S3"
  done
}

test_guard_a_new_critical_version_passes_and_asks_for_the_zips_of_its_major() {
  STUB_KIND=critical STUB_S3=false guard
  [[ $STATUS -eq 0 ]] || fail "a critical version with no zips must pass, got $STATUS: $OUTPUT"
  [[ "$S3_PREFIX" == "1.74.0-critical1/readonlyrest-1.74.0-critical1_es7." ]] || fail "wrong prefix: $S3_PREFIX"
}

test_guard_a_published_critical_version_stops() {
  STUB_KIND=critical STUB_S3=true guard
  [[ $STATUS -ne 0 ]] || fail "a critical version with zips in S3 must stop"
  [[ "$OUTPUT" == *"Bump the criticalN number"* ]] || fail "the message must tell what to do: $OUTPUT"
}

test_guard_an_unknown_answer_stops() {
  STUB_KIND=critical STUB_S3=fail guard
  [[ $STATUS -ne 0 ]] || fail "an S3 failure must stop the publish"
  STUB_KIND=fail STUB_S3=false guard
  [[ $STATUS -ne 0 ]] || fail "a failing kind must stop the publish"
  STUB_KIND=critical STUB_S3=false STUB_NAME=fail guard
  [[ $STATUS -ne 0 ]] || fail "a failing artifact name must stop the publish"
}

test_guard_a_release_and_a_pre_release_skip_s3
test_guard_a_new_critical_version_passes_and_asks_for_the_zips_of_its_major
test_guard_a_published_critical_version_stops
test_guard_an_unknown_answer_stops

echo "critical-version-guard.test.sh: all tests passed"
