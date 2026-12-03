# Sourced, never executed.

# The e2e helpers. Together they run the Cypress e2e suite (docker env) against dev Docker images
# of both ROR plugins. Three entry points, one responsibility each:
#
#   order_e2e_kbn_images — order the ROR KBN images from the other repo, and wait for them
#   build_e2e_es_image   — build the ROR ES image
#   run_e2e_tests        — run the suite, in the mode that E2E_EXECUTION_MODE selects
#
# run_e2e_tests_locally runs the suite against the working tree of a developer:
# ci/run-e2e-tests-locally.sh.
#
# e2e_elk_version_for_module answers one more question, for a caller that shapes a matrix: the ELK
# version of one ES module.
#
# Both images carry a per-run tag (run-<build id>). Every entry point takes that build id as an
# argument, and none of them makes one up: the two repos must name the same images. Who creates the
# build id, and why a re-run must not change it: ci/CI.md#e2e-tests.
#
# The ROR KBN dispatch and wait helpers are not here. They live in the e2e repo, and a clone of it
# loads them: https://github.com/beshu-tech/readonlyrest-e2e-tests/blob/develop/ci/prebuild-images-lib.sh
# That file owns the cross-repo contract: image names, tag shape, workflow inputs, and the rule that
# the dispatch and the wait share a shell. Change how images are named or dispatched there, not here.
# This file holds only what belongs to this repo: the ROR ES image and the test suite.
# Note: docker_image_exists is defined in the shared file and replaces the copy in ci-lib.sh.

_E2E_LIB_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=ci/log.sh
source "$_E2E_LIB_DIR/log.sh"

E2E_TESTS_REPO="https://github.com/beshu-tech/readonlyrest-e2e-tests.git"
# Path to the shared helpers in the e2e tests clone.
E2E_PREBUILD_IMAGES_LIB="ci/prebuild-images-lib.sh"
# Path to the helpers that start the suite in the e2e repo (the delegated mode), in the clone.
E2E_TARGETED_LIB="ci/targeted-e2e-lib.sh"
# The script of the e2e repo that checks out its branch for our branches.
E2E_CHECKOUT_BRANCH="ci/checkout-matching-branch.sh"

# Per-run image tag. Every entry point reads it from here, so they all name the same images.
e2e_run_tag() {
  if [ "$#" -ne 1 ] || [ -z "$1" ]; then
    ci_log "Usage: e2e_run_tag <build id>"
    return 1
  fi
  echo "run-$1"
}

# Says why, and returns 2, when the ELK version $1 is not X.Y.Z or X.Y.Z-suffix.
_e2e_valid_elk_version() {
  [[ $1 =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[a-zA-Z0-9]+)?$ ]] && return 0
  ci_log "'$1' is not an ELK version. The format is X.Y.Z."
  return 2
}

# Clones the e2e tests repo into a temporary directory, and prints its path. The e2e repo picks its
# branch for our two branches: the target, and the fallback this change is based on. Its script for
# that is on its default branch, which the clone takes.
clone_e2e_tests_repo() {
  if [ "$#" -ne 2 ]; then
    ci_log "Usage: clone_e2e_tests_repo <target branch> <fallback branch>"
    return 1
  fi

  local E2E_DIR
  E2E_DIR=$(mktemp -d) || return 2

  if ! git clone --quiet --depth 1 "$E2E_TESTS_REPO" "$E2E_DIR" >&2; then
    ci_log "Cannot clone $E2E_TESTS_REPO."
    return 3
  fi
  if [ ! -x "$E2E_DIR/$E2E_CHECKOUT_BRANCH" ]; then
    ci_log "$E2E_TESTS_REPO has no $E2E_CHECKOUT_BRANCH on its default branch."
    return 3
  fi
  "$E2E_DIR/$E2E_CHECKOUT_BRANCH" "$1" "$2" >&2 || return 3
  echo "$E2E_DIR"
}

# Load the ROR KBN pre-build helpers (dispatch_kbn_prebuild_image and wait_for_kbn_prebuild_images)
# from the e2e tests repo clone.
load_kbn_prebuild_helpers() {
  if [ "$#" -ne 1 ]; then
    ci_log "Usage: load_kbn_prebuild_helpers <e2e tests dir>"
    return 1
  fi

  local LIB="$1/$E2E_PREBUILD_IMAGES_LIB"
  if [ ! -f "$LIB" ]; then
    ci_log "The e2e tests clone ($1) has no $E2E_PREBUILD_IMAGES_LIB."
    ci_log "$E2E_TESTS_REPO owns the ROR KBN dispatch and wait helpers. The e2e branch in the clone is older than they are, so merge or rebase it."
    return 2
  fi

  # shellcheck source=/dev/null
  . "$LIB" || return 3
}

# Get the ELK version for an e2e module: the newest ES version it supports.
e2e_elk_version_for_module() {
  if [ "$#" -ne 1 ] || [ -z "$1" ]; then
    ci_log "Usage: e2e_elk_version_for_module <es module>"
    return 1
  fi

  local MODULE=$1 VERSION
  local VERSION_FILE="${MODULE}/build/es-modules/newest-version.txt"
  # rm first: a failed gradle run must yield an error, never a stale version from a previous run.
  rm -f "$VERSION_FILE"
  ./gradlew --quiet ":${MODULE}:printNewestEsVersionForModule" </dev/null >&2 || {
    ci_log "Cannot resolve the newest ES version of module '$MODULE'."
    return 2
  }
  if [ ! -s "$VERSION_FILE" ]; then
    ci_log "':${MODULE}:printNewestEsVersionForModule' wrote no version."
    return 3
  fi
  VERSION=$(cat "$VERSION_FILE")

  echo "$VERSION"
}

# Reports why the ROR KBN order failed. One line, to the log and to the job summary. The shared lib
# already printed its own diagnosis. This adds the one sentence, and the link, that a reader of the
# job list needs. They do not have to open the step log.
#
# The dispatch and the wait reuse the same small exit codes for different faults. Codes 3 and 4 mean
# one thing to the dispatch and another to the wait. So the phase is part of the lookup.
# Usage: _report_kbn_order_failure <dispatch|wait> <exit code> <run url>
_report_kbn_order_failure() {
  local PHASE=$1 CODE=$2 RUN_URL=${3:-} REASON

  if [ "$PHASE" = dispatch ]; then
    case "$CODE" in
      1) REASON="no run tag names its run, so the dispatch did not start" ;;
      3) REASON="the dispatch of the ROR KBN pre-build workflow failed (check that it exists on the default branch of the ROR KBN repo, and that its inputs match)" ;;
      4) REASON="the dispatch started a run, but this job cannot identify it — that build continues, so re-run this job" ;;
      *) REASON="the dispatch of the ROR KBN pre-build failed (exit $CODE)" ;;
    esac
  else
    case "$CODE" in
      3) REASON="no ROR KBN pre-build run exists to follow" ;;
      4) REASON="the ROR KBN pre-build run did not end before the wait timeout" ;;
      5) REASON="the ROR KBN pre-build run succeeded, but the registry has no image for at least one version" ;;
      6) REASON="the ROR KBN pre-build run failed, and the fault is in the ROR KBN repo, not here" ;;
      7) REASON="this job cannot query the registry (rate limit, login or network), so it cannot verify the images" ;;
      8) REASON="this job cannot read the ROR KBN pre-build run — check that ROR_GH_TOKEN still grants actions:read" ;;
      *) REASON="the wait for the ROR KBN pre-build failed (exit $CODE)" ;;
    esac
  fi

  local LINE="This job did not order the KBN dev images: $REASON."
  [ -n "$RUN_URL" ] && LINE="$LINE Run: $RUN_URL"

  ci_log "$LINE"
  ci_log "The e2e test jobs are skipped, because there is nothing to test against."
  ci_log "Re-run the failed jobs. That re-runs this job, and places a new order under the same run tag. The ES images already published stay valid."

  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    {
      echo "### ❌ $LINE"
      echo ""
      echo "The ROR KBN repo builds the ROR KBN dev images. This job orders them and waits for them."
      echo "A failure here is about that build, not about the e2e suite."
    } >> "$GITHUB_STEP_SUMMARY"
  fi
}

# Orders the ROR KBN dev images. Call it one time for a whole run.
#
# Dispatches ONE ROR KBN pre-build for all the versions, then waits for it in the SAME shell. The
# two steps must share a shell: the shared lib finds a dispatched run by its title, in the seconds
# around the dispatch. Only the shell that dispatched the run can name it.
#
# Args: <elk versions> <target branch> <fallback branch> <build id>
#   elk versions    — the ELK versions to order (space-separated X.Y.Z)
#   target branch   — branch to build the ROR KBN plugin from
#   fallback branch — branch this change is based on. The e2e repo picks its branch for the two
#                     branches.
#   build id        — names the images this order produces; see the header
order_e2e_kbn_images() {
  if [ "$#" -ne 4 ]; then
    ci_log "Usage: order_e2e_kbn_images <elk versions> <target branch> <fallback branch> <build id>"
    return 1
  fi

  local ELK_VERSIONS=$1
  local TARGET_BRANCH=$2
  local FALLBACK_BRANCH=$3
  local RUN_TAG
  RUN_TAG=$(e2e_run_tag "$4") || return $?

  if [ -z "${ELK_VERSIONS// /}" ]; then
    ci_log "No ELK version to order ROR KBN images for. The caller passes the list."
    return 2
  fi

  # How long to wait for the WHOLE order. One run builds the versions one after another. A wait
  # that outlasts the caller can report nothing: the caller is stopped at its own timeout, and the
  # diagnosis below never reaches the log. So the caller sets ROR_KBN_WAIT_TIMEOUT_SECONDS, and
  # keeps it well below the time it gives itself. The default below applies to a local run.
  local WAIT_TIMEOUT=${ROR_KBN_WAIT_TIMEOUT_SECONDS:-7200}
  export ROR_KBN_WAIT_TIMEOUT_SECONDS=$WAIT_TIMEOUT

  ci_log "Ordering the e2e ROR KBN dev images: ELK [$ELK_VERSIONS], run tag $RUN_TAG, wait up to ${WAIT_TIMEOUT}s."

  # Clone the e2e repo only to load the shared dispatch and wait helpers. The test jobs clone it
  # again, for the runner.
  local E2E_DIR
  E2E_DIR=$(clone_e2e_tests_repo "$TARGET_BRANCH" "$FALLBACK_BRANCH") || return $?
  # Delete the clone on every exit path. The path is expanded into the trap now, because E2E_DIR is
  # local and no longer exists when the trap runs.
  trap "rm -rf '$E2E_DIR'" EXIT
  load_kbn_prebuild_helpers "$E2E_DIR" || return $?

  # One dispatch for all versions. It is dispatched even if the image exists, so that the per-run tag
  # is always applied.
  local STATUS=0
  dispatch_kbn_prebuild_image "$ELK_VERSIONS" "$TARGET_BRANCH" "$RUN_TAG" || STATUS=$?
  if [ "$STATUS" -ne 0 ]; then
    _report_kbn_order_failure dispatch "$STATUS" "${ROR_KBN_PREBUILD_RUN_URL:-}"
    return "$STATUS"
  fi

  # The wait follows ROR_KBN_PREBUILD_RUN_ID. The dispatch set it in this shell. The wait ends when
  # the run ends. Then it checks the registry for every image.
  wait_for_kbn_prebuild_images "$ELK_VERSIONS" "$RUN_TAG" || STATUS=$?
  if [ "$STATUS" -ne 0 ]; then
    _report_kbn_order_failure wait "$STATUS" "${ROR_KBN_PREBUILD_RUN_URL:-}"
    return "$STATUS"
  fi
}

# Publishes this repo's ROR ES dev image under the per-run tag. Call it one time for each ELK
# version.
#
# It goes through publish_ror_es_prebuild_plugin, as a plain pre-build publish does, so the
# sha-frozen-image skip applies: if the image for this commit already exists, that helper only adds
# the tag in the registry.
# Args: <elk version> <build id>
build_e2e_es_image() {
  if [ "$#" -ne 2 ]; then
    ci_log "Usage: build_e2e_es_image <elk version> <build id>"
    return 1
  fi

  local RUN_TAG
  RUN_TAG=$(e2e_run_tag "$2") || return $?

  ci_log "Building the ROR ES dev image: ELK $1, run tag $RUN_TAG."
  publish_ror_es_prebuild_plugin "$1" "$RUN_TAG"
}

# Uploads the Cypress failure artifacts to S3. A failed upload does not change the test result.
# Usage: upload_e2e_artifacts <e2e tests dir> <elk version>
upload_e2e_artifacts() {
  local E2E_DIR=$1
  local ELK_VERSION=$2

  if [ -z "${ROR_S3_ACCESS_KEY_ID:-}" ]; then
    ci_log "Skipping the Cypress artifact upload (ROR_S3_* not configured)."
    return 0
  fi

  # The e2e repo writes the artifacts under results/. When the stack does not start, Cypress does
  # not run and results/ does not exist. This message tells that case from an upload that did not run.
  if [ ! -d "$E2E_DIR/results" ]; then
    ci_log "No Cypress artifacts under $E2E_DIR/results: the suite failed before it made any."
    return 0
  fi

  ci_log "Uploading the Cypress artifacts to S3."
  "$_E2E_LIB_DIR/upload-cypress-artifacts-to-s3.sh" "$E2E_DIR/results" "e2e_${ELK_VERSION}" || true
}

# Shows the per-spec table that the e2e runner writes: in the log, and on ROR_RUN_SUMMARY_FILE
# when it is set.
# Usage: e2e_show_summary <table file>
e2e_show_summary() {
  echo ""
  cat "$1"
  # The table only reports a result, so a failed write gives a warning, not an error.
  if [ -n "${ROR_RUN_SUMMARY_FILE:-}" ]; then
    cat "$1" >> "$ROR_RUN_SUMMARY_FILE" ||
      ci_log "WARN: could not write the run summary to $ROR_RUN_SUMMARY_FILE"
  fi
}

# Runs the Cypress suite from a clone of the e2e tests repo, against dev images of both plugins.
# Usage: run_e2e_against_dev_images <e2e tests dir> <elk version> <run tag>
run_e2e_against_dev_images() {
  if [ "$#" -ne 3 ]; then
    ci_log "Usage: run_e2e_against_dev_images <e2e tests dir> <elk version> <run tag>"
    return 1
  fi

  local E2E_DIR=$1
  local ELK_VERSION=$2
  local RUN_TAG=$3

  if [ -z "${ROR_ACTIVATION_KEY:-}" ] || [[ "${ROR_ACTIVATION_KEY}" == '$('* ]]; then
    ci_log "ROR_ACTIVATION_KEY is empty, or the shell did not expand it. The e2e Cypress tests need it."
    ci_log "Define ROR_ACTIVATION_KEY as a secret variable in the CI."
    return 2
  fi

  # Apply resource limits only on hosts with less than 12 GB memory. The limits prevent Kibana
  # OOM-kills on small hosts, but are unnecessary on large runners.
  local apply_limits=false
  local mem_kb
  mem_kb=$(awk '/^MemTotal:/ {print $2}' /proc/meminfo 2>/dev/null || echo 0)
  if [ "${mem_kb:-0}" -gt 0 ] && [ "$mem_kb" -lt 12000000 ]; then
    apply_limits=true
  fi
  ci_log "Running the e2e tests: ELK $ELK_VERSION, image tag $RUN_TAG (MemTotal=${mem_kb}kB, APPLY_RESOURCE_LIMITS=$apply_limits)."
  local E2E_EXIT_CODE=0
  (
    cd "$E2E_DIR" || exit 1
    APPLY_RESOURCE_LIMITS="$apply_limits" ./runner.sh \
      --run e2e \
      --env docker \
      --elk "$ELK_VERSION" \
      --ror-es "$RUN_TAG" \
      --ror-kbn "$RUN_TAG" \
      --mode dev
  ) || E2E_EXIT_CODE=$?

  # The caller deletes the clone, so show the table now.
  if [ -f "$E2E_DIR/results/e2e-summary.md" ]; then
    e2e_show_summary "$E2E_DIR/results/e2e-summary.md"
  fi

  # A failing spec is otherwise unreproducible without a full re-run of this (up to 120 min) job.
  if [ "$E2E_EXIT_CODE" -ne 0 ]; then
    upload_e2e_artifacts "$E2E_DIR" "$ELK_VERSION"
  fi

  return "$E2E_EXIT_CODE"
}

# Clones the e2e repo and runs the suite on this host: the in-place mode of run_e2e_tests.
#
# Both dev images must already be in the registry: order_e2e_kbn_images waited for the ROR KBN one,
# and build_e2e_es_image published the ROR ES one.
# Args: <elk version> <target branch> <fallback branch> <build id>
#   elk version     — ELK version to test (X.Y.Z)
#   target branch   — branch of this change
#   fallback branch — branch this change is based on. The e2e repo picks its branch for the two
#                     branches.
#   build id        — names the images to test; see the header
run_e2e_tests_in_place() {
  if [ "$#" -ne 4 ]; then
    ci_log "Usage: run_e2e_tests_in_place <elk version> <target branch> <fallback branch> <build id>"
    return 1
  fi

  local ELK_VERSION=$1
  local TARGET_BRANCH=$2
  local FALLBACK_BRANCH=$3
  local RUN_TAG
  RUN_TAG=$(e2e_run_tag "$4") || return $?
  _e2e_valid_elk_version "$ELK_VERSION" || return $?

  ci_log "Running the e2e tests: ELK $ELK_VERSION, run tag $RUN_TAG."

  local E2E_DIR
  E2E_DIR=$(clone_e2e_tests_repo "$TARGET_BRANCH" "$FALLBACK_BRANCH") || return $?
  # See order_e2e_kbn_images for why the trap goes here, and why the path is expanded now.
  trap "rm -rf '$E2E_DIR'" EXIT

  run_e2e_against_dev_images "$E2E_DIR" "$ELK_VERSION" "$RUN_TAG"
}

# Runs the suite in the e2e repo: the delegated mode of run_e2e_tests. The e2e repo owns the
# workflow, so the helpers that dispatch and follow its run come from a clone of that repo:
# ci/targeted-e2e-lib.sh, dispatch_targeted_e2e_run.
# Usage: dispatch_e2e_tests <elk version> <target branch> <fallback branch> <build id>
#   Arguments as for run_e2e_tests_in_place.
# Needs: ROR_GH_TOKEN with actions:write on the e2e repo, gh, jq.
# Returns: 3 when the clone has no helpers. Otherwise the code of dispatch_targeted_e2e_run.
dispatch_e2e_tests() {
  if [ "$#" -ne 4 ]; then
    ci_log "Usage: dispatch_e2e_tests <elk version> <target branch> <fallback branch> <build id>"
    return 1
  fi

  local ELK_VERSION=$1
  local TARGET_BRANCH=$2
  local FALLBACK_BRANCH=$3
  local RUN_TAG
  RUN_TAG=$(e2e_run_tag "$4") || return $?
  _e2e_valid_elk_version "$ELK_VERSION" || return $?

  local E2E_DIR
  E2E_DIR=$(clone_e2e_tests_repo "$TARGET_BRANCH" "$FALLBACK_BRANCH") || return $?
  if [ ! -f "$E2E_DIR/$E2E_TARGETED_LIB" ]; then
    ci_log "The e2e tests clone has no $E2E_TARGETED_LIB. The delegated mode needs it."
    rm -rf "$E2E_DIR"
    return 3
  fi
  # shellcheck source=/dev/null
  source "$E2E_DIR/$E2E_TARGETED_LIB" || { rm -rf "$E2E_DIR"; return 3; }
  rm -rf "$E2E_DIR"

  dispatch_targeted_e2e_run "$ELK_VERSION" "$TARGET_BRANCH" "$FALLBACK_BRANCH" "$RUN_TAG"
}

# Entry point for the `e2e_tests` job. Runs the suite for one ELK version against the dev images in
# the registry. E2E_EXECUTION_MODE selects where the suite runs:
#   in-place  — this host runs the stack and the suite: run_e2e_tests_in_place.
#   delegated — the e2e repo runs it, and this leg waits for it: dispatch_e2e_tests.
# Usage: run_e2e_tests <elk version> <target branch> <fallback branch> <build id>
#   Arguments as for run_e2e_tests_in_place.
# Needs: what the selected mode needs. Returns 1 for an unset or unknown mode.
run_e2e_tests() {
  case "${E2E_EXECUTION_MODE:-}" in
    in-place)
      run_e2e_tests_in_place "$@" ;;
    delegated)
      dispatch_e2e_tests "$@" ;;
    *)
      ci_log "ERROR: E2E_EXECUTION_MODE is '${E2E_EXECUTION_MODE:-}'. Expected 'in-place' or 'delegated'."
      return 1 ;;
  esac
}

# Runs a command in the CI toolchains image, as this user, in this working tree, with the Docker
# daemon of this host. The ES Gradle build needs the JDKs of that image.
# Usage: _e2e_in_toolchains_image <command> [<argument>...]
_e2e_in_toolchains_image() {
  local IMAGE SOCKET_GID
  IMAGE=$("$_E2E_LIB_DIR/toolchains/toolchains-image.sh" select | sed -n 's/^image=//p') || return 2
  [ -n "$IMAGE" ] || return 2
  SOCKET_GID=$(stat -c %g /var/run/docker.sock 2>/dev/null || stat -f %g /var/run/docker.sock) || return 2
  docker run --rm --user "$(id -u):$(id -g)" --group-add "$SOCKET_GID" -e HOME=/tmp \
    -v /var/run/docker.sock:/var/run/docker.sock -v "$PWD:$PWD" -w "$PWD" "$IMAGE" "$@"
}

# Builds the ROR ES image of this working tree into the local Docker daemon, and does not push it.
# The e2e runner uses a local image when the registry has none.
# Usage: _e2e_build_local_es_image <elk version> <dev image>
_e2e_build_local_es_image() {
  local NAMESPACE VERSION
  NAMESPACE=$(sed -n 's/^releaseDockerImageNamespace=//p' gradle.properties)
  VERSION=$(sed -n 's/^pluginVersion=//p' gradle.properties)
  _e2e_in_toolchains_image ./gradlew --no-daemon -q buildEsRorDockerImage "-PesVersion=$1" </dev/null || return $?
  docker tag "$NAMESPACE/elasticsearch-readonlyrest:$1-ror-$VERSION" "$2"
}

# Pulls a ROR KBN dev image from ghcr.io with ROR_GH_TOKEN, in a temporary Docker config. The login
# of the user does not change.
# Usage: _e2e_pull_dev_image <image>
_e2e_pull_dev_image() {
  local CONFIG STATUS=0
  CONFIG=$(mktemp -d) || return 2
  printf '%s' "$ROR_GH_TOKEN" | docker --config "$CONFIG" login ghcr.io -u x-access-token --password-stdin >/dev/null &&
    docker --config "$CONFIG" pull "$1" || STATUS=$?
  rm -rf "$CONFIG"
  return "$STATUS"
}

# Runs the suite for one ES module against this working tree: the developer run of
# ci/run-e2e-tests-locally.sh. The ROR KBN repo builds the ROR KBN image of the branch, while this
# host builds the ROR ES image. The suite then runs here.
# Usage: run_e2e_tests_locally <es module> <branch> <build id>
# Needs: docker, gh, jq, ROR_GH_TOKEN, ROR_ACTIVATION_KEY.
run_e2e_tests_locally() {
  if [ "$#" -ne 3 ]; then
    ci_log "Usage: run_e2e_tests_locally <es module> <branch> <build id>"
    return 1
  fi

  local MODULE=$1 BRANCH=$2 BUILD_ID=$3 ELK_VERSION RUN_TAG E2E_DIR ORDER_PID STATUS=0
  RUN_TAG=$(e2e_run_tag "$BUILD_ID") || return $?
  ELK_VERSION=$(_e2e_in_toolchains_image bash -c '. ci/e2e-tests-lib.sh && e2e_elk_version_for_module "$1"' _ "$MODULE") ||
    return $?

  E2E_DIR=$(clone_e2e_tests_repo "$BRANCH" "") || return $?
  # See order_e2e_kbn_images for why the trap goes here, and why the path is expanded now.
  trap "rm -rf '$E2E_DIR'" EXIT
  # For ror_es_dev_image and ror_kbn_dev_image: the e2e repo owns the image names.
  load_kbn_prebuild_helpers "$E2E_DIR" || return $?

  order_e2e_kbn_images "$ELK_VERSION" "$BRANCH" "" "$BUILD_ID" &
  ORDER_PID=$!
  _e2e_build_local_es_image "$ELK_VERSION" "$(ror_es_dev_image "$ELK_VERSION" "$RUN_TAG")" || STATUS=$?
  if [ "$STATUS" -ne 0 ]; then
    kill "$ORDER_PID" 2>/dev/null || true
    wait "$ORDER_PID" 2>/dev/null || true
    ci_log "ERROR: the ROR ES image build failed (exit $STATUS)."
    return "$STATUS"
  fi
  wait "$ORDER_PID" || return $?
  _e2e_pull_dev_image "$(ror_kbn_dev_image "$ELK_VERSION" "$RUN_TAG")" || return $?

  run_e2e_against_dev_images "$E2E_DIR" "$ELK_VERSION" "$RUN_TAG"
}
