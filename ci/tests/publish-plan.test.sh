#!/usr/bin/env bash
# Tests publish_plan: one row for each event, version kind and branch. A wrong
# answer publishes a release as a pre-release, publishes a critical version from CI, or the reverse.

set -euo pipefail
TEST_ERR_FILE=$(mktemp)
trap 'rm -f "$TEST_ERR_FILE"' EXIT

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# shellcheck disable=SC1091
source "$SCRIPT_DIR/../publish-ror-plugins.sh"

fail() { echo "FAIL: $*" >&2; exit 1; }

# The kind comes from Gradle in a real run. The test gives it by hand.
plugin_version_kind() { [ "$STUB_KIND" != fail ] || return 1; echo "$STUB_KIND"; }
STUB_KIND=release

# event kind branch expected. `error` means the plan fails with a GitHub error message.
ROWS='
workflow_dispatch release     master  release
workflow_dispatch release     develop error
workflow_dispatch pre_release master  error
workflow_dispatch pre_release develop error
workflow_dispatch critical    master  critical
workflow_dispatch critical    develop critical
workflow_run      release     master  release
workflow_run      release     develop none
workflow_run      pre_release master  error
workflow_run      pre_release develop pre_release
workflow_run      critical    master  none
workflow_run      critical    develop none
'

# The public repo follows the table. A copy follows it for critical versions and fails for every other kind.
count=0
for owner in sscarduzio a-copy; do
  while read -r event kind branch expected; do
    [ -n "$event" ] || continue
    count=$((count + 1))
    [ "$owner" = sscarduzio ] || [ "$kind" = critical ] || expected=error
    status=0
    STUB_KIND=$kind
    actual=$(publish_plan "$event" "$branch" "$owner" 2>"$TEST_ERR_FILE" ) || status=$?
    if [ "$expected" = error ]; then
      [ "$status" -ne 0 ] || fail "$owner: $event $kind on $branch must fail, printed '$actual'"
      [ -z "$actual" ] || fail "$owner: $event $kind on $branch must print nothing on failure, printed '$actual'"
      grep -q '^::error::' "$TEST_ERR_FILE" || fail "$owner: $event $kind on $branch must write a GitHub error"
    else
      [ "$status" -eq 0 ] || fail "$owner: $event $kind on $branch must pass, failed: $(cat "$TEST_ERR_FILE")"
      [ "$actual" = "$expected" ] || fail "$owner: $event $kind on $branch: expected '$expected', got '$actual'"
    fi
  done <<< "$ROWS"
done
[ "$count" -eq 24 ] || fail "the table has $count rows for two owners, expected 24"

# Any other input fails: only master and develop reach the plan, so an unknown branch, an unknown event,
# a missing argument and a version without a kind are errors, not a quiet "publish nothing".
for args in "workflow_run feature/x sscarduzio" "workflow_dispatch feature/x sscarduzio" "push master sscarduzio" "workflow_run master" "workflow_run"; do
  status=0
  STUB_KIND=release
  # shellcheck disable=SC2086
  publish_plan $args >/dev/null 2>&1 || status=$?
  [ "$status" -ne 0 ] || fail "publish_plan $args must fail"
done
status=0
STUB_KIND=fail
publish_plan workflow_run master sscarduzio >/dev/null 2>&1 || status=$?
[ "$status" -ne 0 ] || fail "a version without a kind must fail"

echo "publish-plan.test.sh: all tests passed"
