#!/usr/bin/env bash
# Tests for ci/configure-docker.sh (Docker Hub + optional GHCR authentication).

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT="$SCRIPT_DIR/../.."
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

make_stubs() {
  local dir="$TEST_ROOT/$RANDOM"
  mkdir -p "$dir/bin"
  cat > "$dir/bin/docker" <<'EOF'
#!/usr/bin/env bash
stdin_val=$(cat)
echo "docker $* stdin=$stdin_val" >> "$TEST_LOG"
if [ "${FAIL_GHCR:-0}" = 1 ] && [[ "$*" == *"ghcr.io"* ]]; then
  echo "unauthorized" >&2
  exit 1
fi
echo "Login Succeeded"
EOF
  chmod +x "$dir/bin/docker"
  : > "$dir/log"
  echo "$dir"
}

test_docker_hub_only() {
  local dir out
  dir=$(make_stubs)
  out=$(
    PATH="$dir/bin:$PATH" TEST_LOG="$dir/log" \
    DOCKER_REGISTRY_USER=hubuser DOCKER_REGISTRY_PASSWORD=hubpass \
    env -u GHCR_TOKEN -u GITHUB_ACTIONS \
    bash -c 'source "$1/ci/configure-docker.sh" && with_configured_docker sh -c "printf %s \"\$DOCKER_AUTH_CONFIG\""' _ "$REPO_ROOT" </dev/null
  )
  grep -qx 'docker login -u hubuser --password-stdin stdin=hubpass' "$dir/log" \
    || fail "expected Docker Hub login: $(cat "$dir/log")"
  [ "$(grep -c "^docker login" "$dir/log")" -eq 1 ] || fail "unexpected extra logins: $(cat "$dir/log")"
  echo "$out" | jq -e '.auths["https://index.docker.io/v1/"].auth and (.auths["ghcr.io"] | not)' >/dev/null \
    || fail "unexpected DOCKER_AUTH_CONFIG: $out"
}

test_docker_hub_and_ghcr() {
  local dir out
  dir=$(make_stubs)
  out=$(
    PATH="$dir/bin:$PATH" TEST_LOG="$dir/log" \
    DOCKER_REGISTRY_USER=hubuser DOCKER_REGISTRY_PASSWORD=hubpass GHCR_TOKEN=ghpat \
    env -u GITHUB_ACTIONS \
    bash -c 'source "$1/ci/configure-docker.sh" && with_configured_docker sh -c "printf %s \"\$DOCKER_AUTH_CONFIG\""' _ "$REPO_ROOT" </dev/null
  )
  grep -qx 'docker login -u hubuser --password-stdin stdin=hubpass' "$dir/log" \
    || fail "expected Docker Hub login: $(cat "$dir/log")"
  grep -qx 'docker login ghcr.io -u x-access-token --password-stdin stdin=ghpat' "$dir/log" \
    || fail "expected GHCR login: $(cat "$dir/log")"
  echo "$out" | jq -e '.auths["https://index.docker.io/v1/"].auth and .auths["ghcr.io"].auth' >/dev/null \
    || fail "expected both registries in DOCKER_AUTH_CONFIG: $out"
}

test_failed_ghcr_login_stops_job() {
  local dir status=0
  dir=$(make_stubs)
  PATH="$dir/bin:$PATH" TEST_LOG="$dir/log" FAIL_GHCR=1 \
    DOCKER_REGISTRY_USER=hubuser DOCKER_REGISTRY_PASSWORD=hubpass GHCR_TOKEN=badpat \
    env -u GITHUB_ACTIONS \
    bash -c 'source "$1/ci/configure-docker.sh" && with_configured_docker true' _ "$REPO_ROOT" </dev/null >/dev/null 2>&1 || status=$?
  [ "$status" -eq 1 ] || fail "expected exit 1 on failed GHCR login, got $status"
}

# with_configured_docker: logs in, runs the command, logs out, and keeps the command status.
test_with_configured_docker_logs_out_after_success() {
  local dir status=0
  dir=$(make_stubs)
  PATH="$dir/bin:$PATH" TEST_LOG="$dir/log" \
    DOCKER_REGISTRY_USER=hubuser DOCKER_REGISTRY_PASSWORD=hubpass GHCR_TOKEN=ghpat \
    env -u GITHUB_ACTIONS \
    bash -c 'source "$1/ci/configure-docker.sh" && shift && with_configured_docker "$@"' _ "$REPO_ROOT" bash -c 'echo "cmd ran" >> "$TEST_LOG"' </dev/null >/dev/null 2>&1 || status=$?
  [ "$status" -eq 0 ] || fail "expected exit 0, got $status: $(cat "$dir/log")"
  [ "$(sed -n 3p "$dir/log")" = "cmd ran" ] || fail "command must run after both logins: $(cat "$dir/log")"
  grep -qx 'docker logout stdin=' "$dir/log" || fail "expected Docker Hub logout: $(cat "$dir/log")"
  grep -qx 'docker logout ghcr.io stdin=' "$dir/log" || fail "expected ghcr.io logout: $(cat "$dir/log")"
}

test_with_configured_docker_keeps_command_status_and_logs_out() {
  local dir status=0
  dir=$(make_stubs)
  PATH="$dir/bin:$PATH" TEST_LOG="$dir/log" \
    DOCKER_REGISTRY_USER=hubuser DOCKER_REGISTRY_PASSWORD=hubpass \
    env -u GHCR_TOKEN -u GITHUB_ACTIONS \
    bash -c 'source "$1/ci/configure-docker.sh" && shift && with_configured_docker "$@"' _ "$REPO_ROOT" bash -c 'exit 7' </dev/null >/dev/null 2>&1 || status=$?
  [ "$status" -eq 7 ] || fail "expected the command status 7, got $status"
  grep -qx 'docker logout stdin=' "$dir/log" || fail "expected logout after a failed command: $(cat "$dir/log")"
}

test_with_configured_docker_logs_out_when_login_fails() {
  local dir status=0
  dir=$(make_stubs)
  PATH="$dir/bin:$PATH" TEST_LOG="$dir/log" FAIL_GHCR=1 \
    DOCKER_REGISTRY_USER=hubuser DOCKER_REGISTRY_PASSWORD=hubpass GHCR_TOKEN=badpat \
    env -u GITHUB_ACTIONS \
    bash -c 'source "$1/ci/configure-docker.sh" && shift && with_configured_docker "$@"' _ "$REPO_ROOT" bash -c 'echo "cmd ran" >> "$TEST_LOG"' </dev/null >/dev/null 2>&1 || status=$?
  [ "$status" -eq 1 ] || fail "expected exit 1 on a failed login, got $status"
  ! grep -q 'cmd ran' "$dir/log" || fail "the command must not run after a failed login"
  grep -qx 'docker logout stdin=' "$dir/log" || fail "expected Docker Hub logout after a failed login: $(cat "$dir/log")"
}

for t in $(declare -F | awk '{print $3}' | grep '^test_'); do
  "$t"
  echo "ok - $t"
done
