#!/usr/bin/env bash
# Tests ci/run-e2e-tests-locally.sh: it checks its prerequisites before it starts anything, and names
# each missing one. With all of them, it runs run_e2e_tests_locally for the module and the branch.
#
# The lib and the tools are stubs: the test needs no network, no Docker and no token.

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT="$SCRIPT_DIR/../.."
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

REPO="$TEST_ROOT/repo"
BIN="$TEST_ROOT/bin"
STEPS="$TEST_ROOT/steps.log"
mkdir -p "$REPO/ci" "$REPO/es94x" "$BIN"
cp "$REPO_ROOT/ci/run-e2e-tests-locally.sh" "$REPO/ci/"
touch "$REPO/es94x/gradle.properties"
cat > "$REPO/ci/e2e-tests-lib.sh" <<EOF
run_e2e_tests_locally() { echo "run \$1 \$2 \${3%%-*} key=\$ROR_ACTIVATION_KEY token=\$ROR_GH_TOKEN" >> "$STEPS"; }
EOF
git -C "$REPO" init -q -b feature/x
git -C "$REPO" -c user.name=t -c user.email=t@t commit -q --allow-empty -m init

# Only these tools are on PATH. The stub gh prints a token when GH_LOGIN is set.
for TOOL in dirname date git; do ln -s "$(command -v "$TOOL")" "$BIN/$TOOL"; done
printf '#!%s\n[ -n "${GH_LOGIN:-}" ] && echo "$GH_LOGIN"\n' "$(command -v bash)" > "$TEST_ROOT/gh"
chmod +x "$TEST_ROOT/gh"
add_tools() { for TOOL in docker node corepack jq; do ln -sf /bin/true "$BIN/$TOOL"; done; ln -sf "$TEST_ROOT/gh" "$BIN/gh"; }

# Runs the script with only the given variables. Writes its output to $TEST_ROOT/out, echoes its code.
run_local() {
  : > "$STEPS"
  local status=0
  env -i PATH="$BIN" "$@" "$(command -v bash)" "$REPO/ci/run-e2e-tests-locally.sh" "${MODULE-es94x}" \
    > "$TEST_ROOT/out" 2>&1 || status=$?
  echo "$status"
}

test_it_names_every_missing_prerequisite() {
  local status
  git -C "$REPO" checkout -q --detach
  status=$(MODULE=es00x run_local)
  [ "$status" = 1 ] || fail "returned $status: $(cat "$TEST_ROOT/out")"
  local expected
  for expected in "'es00x' is not a module of this repo." "'docker' is not installed." "'node' is not installed." \
    "'corepack' is not installed." "'gh' is not installed." "'jq' is not installed." "ROR_ACTIVATION_KEY is not set." \
    "ROR_GH_TOKEN is not set, and gh has no login." "No branch is checked out."; do
    grep -qF "$expected" "$TEST_ROOT/out" || fail "no '$expected' in: $(cat "$TEST_ROOT/out")"
  done
  [ ! -s "$STEPS" ] || fail "it ran: $(cat "$STEPS")"
}

test_it_runs_the_suite_for_the_module_and_the_branch() {
  local status
  git -C "$REPO" checkout -q feature/x
  add_tools
  status=$(run_local ROR_ACTIVATION_KEY=key GH_LOGIN=gh-login)
  [ "$status" = 0 ] || fail "returned $status: $(cat "$TEST_ROOT/out")"
  [ "$(cat "$STEPS")" = "run es94x feature/x local key=key token=gh-login" ] || fail "steps: $(cat "$STEPS")"

  status=$(run_local ROR_ACTIVATION_KEY=key ROR_GH_TOKEN=token GH_LOGIN=gh-login)
  [ "$status" = 0 ] || fail "returned $status: $(cat "$TEST_ROOT/out")"
  [ "$(cat "$STEPS")" = "run es94x feature/x local key=key token=token" ] || fail "steps: $(cat "$STEPS")"
}

test_it_names_every_missing_prerequisite
test_it_runs_the_suite_for_the_module_and_the_branch

echo "run-e2e-tests-locally.test.sh: all tests passed"
