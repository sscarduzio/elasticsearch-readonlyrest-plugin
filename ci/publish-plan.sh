#!/bin/bash
#
# What a Release run publishes. Sourced by the discover job of .github/workflows/release.yml, and
# by its test. It reads nothing: the caller passes the three facts that decide.

# Prints one of `release`, `pre_release`, `critical` or `none`. Fails, with a GitHub error on
# standard error, when a manual run has nothing to publish or a branch carries a wrong version.
#   $1 event (workflow_dispatch|workflow_run)  $2 branch  $3 kind (release|pre_release|critical)
#
# The event comes first: a manual run (workflow_dispatch) must publish what it was asked for, or
# fail. A CI run (workflow_run) publishes what the branch holds, or nothing.
publish_plan() {
  if [ "$#" -ne 3 ]; then
    echo "::error::Usage: publish_plan <event> <branch> <kind>" >&2
    return 1
  fi
  local event=$1 branch=$2 kind=$3

  case "$event:$kind:$branch" in
    *:pre_release:master)
      echo "::error::master carries a pre-release version. See docs/dev/branching.md." >&2
      return 1 ;;

    workflow_dispatch:release:master) echo release ;;
    workflow_dispatch:critical:*)     echo critical ;;
    workflow_dispatch:pre_release:*)
      echo "::error::$branch carries a pre-release. A pre-release publishes from CI only." >&2
      return 1 ;;
    workflow_dispatch:release:*)
      echo "::error::$branch carries a release version, which publishes nothing from there. A release runs from master." >&2
      return 1 ;;

    workflow_run:release:master)      echo release ;;
    workflow_run:pre_release:*)       echo pre_release ;;
    workflow_run:release:* | workflow_run:critical:*) echo none ;;

    *)
      echo "::error::No plan for the event '$event', the version kind '$kind' and the branch '$branch'." >&2
      return 1 ;;
  esac
}
