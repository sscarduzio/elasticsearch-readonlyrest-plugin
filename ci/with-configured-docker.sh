#!/bin/bash
# Runs a command with Docker configured by ci/configure-docker.sh, then logs out of every registry.
# A self-hosted runner keeps ~/.docker/config.json, so a login that stays there is readable by later jobs.
#
#   ci/with-configured-docker.sh ci/run-pipeline.sh
#
# The script exits with the status of the command. It logs out also when the command fails or the job is cancelled.

set -uo pipefail

if [ "$#" -eq 0 ]; then
  echo "Usage: $0 <command> [arguments...]" >&2
  exit 2
fi

_ror_docker_logout() {
  docker logout >/dev/null 2>&1 || true
  docker logout ghcr.io >/dev/null 2>&1 || true
}
trap _ror_docker_logout EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# On failure, configure-docker.sh exits this shell, and the EXIT trap still logs out.
# shellcheck source=ci/configure-docker.sh
source "$(dirname "${BASH_SOURCE[0]}")/configure-docker.sh"

"$@"
