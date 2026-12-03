#!/usr/bin/env -S bash -e

# Runs the e2e suite for one ES module against this working tree. The CI toolchains image builds the
# ROR ES image of the working tree into the local Docker daemon, and does not push it. The ROR KBN
# repo builds the ROR KBN image of the current branch. The suite then runs on this host.
#
# Usage: ci/run-e2e-tests-locally.sh <es module, e.g. es94x>
# Needs: docker, node with corepack, gh, jq, ROR_ACTIVATION_KEY, and ROR_GH_TOKEN or a `gh` login
#        with read:packages (`gh auth refresh -s read:packages`).

cd "$(dirname "$0")/.."

E2E_ES_MODULE=${1:-}
PROBLEMS=()
[ -n "$E2E_ES_MODULE" ] && [ -f "$E2E_ES_MODULE/gradle.properties" ] ||
  PROBLEMS+=("Give the ES module to test, for example es94x. '$E2E_ES_MODULE' is not a module of this repo.")
for TOOL in docker node corepack gh jq; do
  command -v "$TOOL" >/dev/null || PROBLEMS+=("'$TOOL' is not installed.")
done
[ -n "${ROR_ACTIVATION_KEY:-}" ] ||
  PROBLEMS+=("ROR_ACTIVATION_KEY is not set. Set it to a ROR PRO or Enterprise activation key: the e2e stack needs it.")
if [ -z "${ROR_GH_TOKEN:+set}" ]; then
  ROR_GH_TOKEN=$(gh auth token 2>/dev/null) || ROR_GH_TOKEN=""
  [ -n "$ROR_GH_TOKEN" ] ||
    PROBLEMS+=("ROR_GH_TOKEN is not set, and gh has no login. Set it, or run 'gh auth login' and 'gh auth refresh -s read:packages': the token starts the ROR KBN pre-build and pulls its image from ghcr.io.")
fi
E2E_TARGET_BRANCH=$(git branch --show-current 2>/dev/null) || E2E_TARGET_BRANCH=""
[ -n "$E2E_TARGET_BRANCH" ] ||
  PROBLEMS+=("No branch is checked out. The ROR KBN image and the e2e tests take their branch from it.")

if [ "${#PROBLEMS[@]}" -gt 0 ]; then
  printf 'ERROR: %s\n' "${PROBLEMS[@]}" >&2
  exit 1
fi

export ROR_GH_TOKEN ROR_ACTIVATION_KEY
# shellcheck source=ci/e2e-tests-lib.sh
source ci/e2e-tests-lib.sh
run_e2e_tests_locally "$E2E_ES_MODULE" "$E2E_TARGET_BRANCH" "local-$(date +%s)"
