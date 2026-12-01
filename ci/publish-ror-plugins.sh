#!/bin/bash
#
# Function library for publishing ROR plugins (build once per ES module, repackage for each supported version).
# Sourced by ci/run-pipeline.sh.

# The owner of the public repo. Every other owner runs a copy of it.
PUBLIC_REPOSITORY_OWNER=sscarduzio

# The status of publish_version_artifacts and publish_module when an S3 upload fails. The uploader
# has already retried every transient answer, so publish_es_major does not build the module again.
PUBLISH_UPLOAD_FAILED=5

cleanup_docker_and_build() {
  # On the shared box the daemon also serves the readonlyrest_kbn runners, which hold running ELK
  # stacks. The full sweep below would delete them, so reclaim only what this build left behind.
  if is_shared_docker_host; then
    ci_log "Shared docker host, so this cleanup removes only dangling images and the build cache."
    docker image prune -f || true
    docker builder prune -f --keep-storage "${BUILDX_KEEP_STORAGE:-5GB}" || true
    find . -type d -name build -prune -exec rm -rf {} + 2>/dev/null || true
    return 0
  fi

  # Exclude the container this script is running inside (prevents self-removal in DinD setups).
  local SELF_ID
  SELF_ID=$(hostname 2>/dev/null || true)
  local containers_to_remove
  if [ -n "$SELF_ID" ]; then
    containers_to_remove=$(docker ps -aq | grep -v "^${SELF_ID}" || true)
  else
    containers_to_remove=$(docker ps -aq || true)
  fi
  [ -n "$containers_to_remove" ] && echo "$containers_to_remove" | xargs docker rm -f || true
  docker builder prune -af || true
  docker system prune -af --volumes || true
  find . -type d -name build -prune -exec rm -rf {} + 2>/dev/null || true
}

# Emits one ES module name per line for the given generation (newest module first).
# The task writes the list to build/es-modules/es<major>x.txt; read THAT, never gradle stdout
# (configuration-time build-script logging can pollute it even under --quiet).
list_es_modules() {
  local es_major=$1
  local modules_file="build/es-modules/es${es_major}x.txt"
  # rm first: a failed gradle run must yield an error, never a stale list from a previous run.
  rm -f "$modules_file"
  ./gradlew printEsModules "-PesMajor=$es_major" --quiet </dev/null >&2 || return 1
  cat "$modules_file"
}

# Emits two lines: the base ES versions on line 1 (one per group of the module), all supported
# versions on line 2. Both are space-separated.
list_es_module_versions() {
  local module=$1
  local versions_file="${module}/build/es-modules/versions.txt"
  rm -f "$versions_file"
  ./gradlew ":${module}:printEsVersionsForModule" --quiet </dev/null >&2 || return 1
  cat "$versions_file"
}

# Prints the versions from $3.. that still need publishing, one per line. It leaves out a version
# whose tag the file $2 holds. An empty file keeps every version, which is what s3_plugins_upload hands
# over: that mode writes no tag.
#   $1 ror_version  $2 file of origin tags  $3.. versions
pending_versions() {
  local ror_version=$1 origin_tags_file=$2
  shift 2
  local versions=("$@") version git_tag

  # An unreadable file would leave every version pending, and a release would publish them all again.
  if [ ! -r "$origin_tags_file" ]; then
    ci_log "Cannot read the tag list at $origin_tags_file."
    return 1
  fi

  for version in "${versions[@]}"; do
    git_tag=$(release_tag "$ror_version" "$version")
    if grep -qFx "$git_tag" "$origin_tags_file"; then
      ci_log "$git_tag is already on origin, so this run skips ES $version."
    else
      printf '%s\n' "$version"
    fi
  done
}

# True when $1 is one of the base versions $2..
is_base_version() {
  local version=$1 base
  shift
  for base in "$@"; do
    [ "$base" = "$version" ] && return 0
  done
  return 1
}

# Verifies bytecode reuse, builds the zip of each base version, then repackages and publishes every
# ES version from the base zip of its group. Release mode leaves out a version origin already tagged.
# It builds the base zips all the same, because a repackage starts from them. s3_plugins_upload publishes
# every version.
#   $1 mode (s3_plugins_upload|release)  $2 ror_version  $3 module
publish_module() {
  local mode=$1 ror_version=$2 module=$3
  local dist_dir="${module}/build/distributions"
  # The scratch space of one module run: the ES jars of the repackage, and the tag list. The trap
  # removes it on every exit path, an early return included.
  local module_tmp_dir
  module_tmp_dir=$(mktemp -d)

  trap 'if [ -n "${module_tmp_dir:-}" ]; then rm -rf "$module_tmp_dir"; fi' RETURN

  local base_versions versions
  { read -r -a base_versions; read -r -a versions; } < <(list_es_module_versions "$module")
  if [ "${#base_versions[@]}" -eq 0 ] || [ "${#versions[@]}" -eq 0 ]; then
    ci_log "Module $module has no ES version."
    return 1
  fi

  ci_log "Module $module owns ${#versions[@]} versions, and builds from base ES ${base_versions[*]}: ${versions[*]}."

  # Publish newest-to-oldest so the most recent version is available first.
  mapfile -t versions < <(printf '%s\n' "${versions[@]}" | tac)

  # Fresh on every attempt: a retry of this module must see the tags an earlier attempt already
  # wrote, or it rebuilds and re-uploads a version this run already published.
  local origin_tags_file="$module_tmp_dir/origin-tags.txt"
  : > "$origin_tags_file"
  if [ "$mode" = release ]; then
    origin_tags "$(release_tag "$ror_version" '*')" > "$origin_tags_file" || return 1
  fi

  # Checking is a git query. Building and repackaging costs minutes. Filtering here, before any
  # build, skips that cost for every version already published.
  local pending_output
  pending_output=$(pending_versions "$ror_version" "$origin_tags_file" "${versions[@]}") || return 1
  local -a pending=()
  [ -n "$pending_output" ] && mapfile -t pending <<< "$pending_output"

  if [ "${#pending[@]}" -eq 0 ]; then
    ci_log "Module $module has every version on origin, so this run builds nothing."
    return 0
  fi

  ci_log "Module $module publishes ${#pending[@]} of them: ${pending[*]}."

  if ! ./gradlew ":${module}:verifyRepackageBytecodeNewest" </dev/null; then
    return 1
  fi

  # One compile per group. Each ES version compiles into its own class dirs, so a base never picks up
  # classes compiled against another ES version (see readonlyrest.plugin-common-conventions).
  local base_version
  for base_version in "${base_versions[@]}"; do
    if ! ./gradlew ":${module}:buildRorPluginZip" "-PesVersion=${base_version}" </dev/null; then
      ci_log "The base build of $module failed at ES $base_version."
      return 1
    fi
  done

  local version
  for version in "${pending[@]}"; do
    # The repackage takes the base of the target's group.
    if ! is_base_version "$version" "${base_versions[@]}"; then
      if ! ./gradlew ":${module}:repackageRorPluginForVersion" \
            "-PtargetVersion=${version}" "-PesJarsDir=${module_tmp_dir}" </dev/null; then
        ci_log "The repackage of $module failed at ES $version."
        return 1
      fi
    fi

    local zip="${dist_dir}/readonlyrest-${ror_version}_es${version}.zip"

    local publish_status=0
    publish_version_artifacts "$mode" "$ror_version" "$module" "$version" "$zip" || publish_status=$?
    if [ "$publish_status" -ne 0 ]; then
      ci_log "The publish of $module ES $version failed."
      return "$publish_status"
    fi

    if [ "$mode" = "release" ] && ! tag "$(release_tag "$ror_version" "$version")"; then
      ci_log "Cannot tag $module ES $version."
      return 1
    fi

    # Skip deleting a base zip — later iterations need it for repackaging.
    if ! is_base_version "$version" "${base_versions[@]}"; then
      rm -f "$zip" "${zip}.sha512"
    fi
  done
  # Safe to delete the base zips now that all repackaging is done.
  local base_zip
  for base_version in "${base_versions[@]}"; do
    base_zip="${dist_dir}/readonlyrest-${ror_version}_es${base_version}.zip"
    rm -f "$base_zip" "${base_zip}.sha512"
  done

  if [ "$mode" = "release" ]; then
    find "$module" -type d -name build -prune -exec rm -rf {} + 2>/dev/null || true
    docker buildx prune -f --keep-storage "${BUILDX_KEEP_STORAGE:-5GB}" >/dev/null 2>&1 || true
  fi

  return 0
}

# Pushes the ES+ROR Docker image for one version
push_ror_docker_image() {
  local es_version=$1 module=$2
  local base_image="docker.elastic.co/elasticsearch/elasticsearch:${es_version}"
  local base_image_state

  base_image_state=$(docker_image_state "$base_image") || return 4
  if [ "$base_image_state" = absent ]; then
    # Elastic published no image for some ES patch versions. There is no base to build on, so a
    # skip is correct here, not an error.
    ci_log "Elastic published no base image for ES $es_version, so this run skips the ES+ROR image."
    return 0
  fi

  # This build pulls base images and pushes the result, so a registry can answer 429. Only such
  # a failure is repeated. A broken build fails at once.
  if ! retry_with_backoff --retry-if is_docker_registry_error \
       ./gradlew ":${module}:pushRorDockerImage" "-PesVersion=$es_version" "-PreusePackagedZip" </dev/null; then
    ci_log "Cannot publish the ROR Docker image for ES $es_version."
    return 4
  fi
  # Reclaim the ES base image layers pulled by BuildKit — each version is ~1.5 GB and
  # they don't share layers, so keeping them in the cache has no benefit and exhausts disk.
  docker buildx prune -f --keep-storage "${BUILDX_KEEP_STORAGE:-1GB}" >/dev/null 2>&1 || true
}

# Publishes one already-derived version: S3 upload + (release) Docker image. Tagging is the
# caller's job. Returns PUBLISH_UPLOAD_FAILED when the S3 upload fails, and 1 on any other failure.
publish_version_artifacts() {
  local mode=$1 ror_version=$2 module=$3 es_version=$4 zip=$5

  # publish always - even if this is not a release
  if ! ci/upload-files-to-s3.sh "$zip" "${zip}.sha512" "${ror_version}/"; then
    ci_log "The S3 upload of $module ES $es_version failed."
    return "$PUBLISH_UPLOAD_FAILED"
  fi

  if [ "$mode" = "release" ]; then
    if ! push_ror_docker_image "$es_version" "$module"; then
      ci_log "The docker release of $module ES $es_version failed."
      return 1
    fi
  fi

  return 0
}

# Prints one of `release`, `pre_release`, `critical` or `none`. Fails, with a GitHub error on
# standard error, when a manual run has nothing to publish, a branch carries a wrong version, or
# the version has no kind. Only master and develop reach it.
#   $1 event (workflow_dispatch|workflow_run)  $2 branch
#
# A manual run (workflow_dispatch) publishes what it was asked for, or fails. A CI run
# (workflow_run) publishes what the branch holds, or nothing.
publish_plan() {
  if [ "$#" -ne 3 ]; then
    echo "::error::Usage: publish_plan <event> <branch> <repository owner>" >&2
    return 1
  fi
  local event=$1 branch=$2 owner=$3 kind
  kind=$(plugin_version_kind) || { echo "::error::cannot tell the kind of the version." >&2; return 1; }

  # Releases and pre-releases come only from the public repo; a copy can publish critical versions only.
  if [ "$owner" != "$PUBLIC_REPOSITORY_OWNER" ] && [ "$kind" != critical ]; then
    echo "::error::This repo is a copy (owner '$owner'). A copy publishes only X.Y.Z-criticalN versions, and this version is a $kind." >&2
    return 1
  fi

  case "$event:$kind:$branch" in
    *:pre_release:master)
      echo "::error::master carries a pre-release version. See docs/dev/branching.md." >&2
      return 1 ;;

    workflow_dispatch:release:master)  echo release ;;
    workflow_dispatch:release:develop)
      echo "::error::develop carries a release version, which publishes nothing from there. A release runs from master." >&2
      return 1 ;;
    workflow_dispatch:pre_release:develop)
      echo "::error::develop carries a pre-release. A pre-release publishes from CI only." >&2
      return 1 ;;
    workflow_dispatch:critical:master | workflow_dispatch:critical:develop) echo critical ;;

    workflow_run:release:master)       echo release ;;
    workflow_run:release:develop)      echo none ;;
    workflow_run:pre_release:develop)  echo pre_release ;;
    workflow_run:critical:master | workflow_run:critical:develop) echo none ;;

    *)
      echo "::error::No plan for the event '$event', the version kind '$kind' and the branch '$branch'." >&2
      return 1 ;;
  esac
}

# Returns 1 when a critical version must not publish: its zips are in S3 already, or S3 cannot say.
# A critical version has no tag, so S3 is the only record of a publish, and a broken version ships as
# the next criticalN. The prefix names this ES major, so a leg never sees the zips of another leg.
#   $1 ror_version  $2 es major
refuse_published_critical_version() {
  local ror_version=$1 es_major=$2 kind artifact_name exists
  kind=$(plugin_version_kind) || return 1
  [ "$kind" = critical ] || return 0
  artifact_name=$(plugin_artifact_full_name "$es_major") || return 1
  # The dot ends the major: es1 never matches the zips of es10.
  exists=$(s3_has_objects_with_prefix "${ror_version}/${artifact_name}.") || return 1
  if [ "$exists" != false ]; then
    ci_log "S3 already holds the ES ${es_major}.x zips of ${ror_version}. Bump the criticalN number."
    return 1
  fi
}

# Drives all ES modules in a generation through the publish flow. A module that fails is built up
# to 3 times in total. A failed S3 upload is the exception: the uploader already retried it, and a
# new build does not change the answer of the storage.
# Usage: publish_es_major <es major> <s3_plugins_upload|release>
publish_es_major() {
  if [ "$#" -ne 2 ]; then
    ci_log "Usage: publish_es_major <es major> <s3_plugins_upload|release>"
    return 1
  fi
  local es_major=$1 mode=$2
  local ror_version
  ror_version=$(gradle_property pluginVersion) || return 1

  if [ "$mode" = "s3_plugins_upload" ]; then
    refuse_published_critical_version "$ror_version" "$es_major" || return 1
  fi

  export SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-$(git log -1 --format=%ct 2>/dev/null || echo 1704067200)}"

  # Capture first (process substitution would swallow a module-discovery failure into plain EOF).
  local modules
  modules=$(list_es_modules "$es_major") || { ci_log "Cannot list the es${es_major}x modules."; return 1; }

  if [ -z "$modules" ]; then
    ci_log "No es${es_major}x module exists, so there is nothing to $mode."
    return 1
  fi

  local module
  while IFS= read -r module; do
    [ -z "$module" ] && continue

    local attempt module_status
    for attempt in 1 2 3; do
      module_status=0
      time publish_module "$mode" "$ror_version" "$module" || module_status=$?
      if [ "$module_status" -eq 0 ]; then
        break
      fi
      if [ "$module_status" -eq "$PUBLISH_UPLOAD_FAILED" ]; then
        ci_log "Module $module stops on attempt $attempt: its S3 upload failed after the retries of the uploader."
        return 1
      fi
      if [ "$attempt" -lt 3 ]; then
        ci_log "Module $module failed on attempt $attempt of 3. The next attempt starts after a cleanup."
        log_disk_usage "before retry cleanup ($module attempt $attempt)"
        cleanup_docker_and_build
        log_disk_usage "after retry cleanup ($module attempt $attempt)"
      else
        ci_log "Module $module failed on all 3 attempts."
        return 1
      fi
    done
  done <<< "$modules"
}
