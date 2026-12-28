#!/usr/bin/env bash
# Tests `toolchains-image.sh select` and `commit-tag` with a stubbed curl (no network).

set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO_ROOT="$SCRIPT_DIR/../.."
TEST_ROOT=$(mktemp -d)
trap 'rm -rf "$TEST_ROOT"' EXIT

fail() { echo "FAIL: $*" >&2; exit 1; }

mkdir -p "$TEST_ROOT/work/ci/toolchains" "$TEST_ROOT/bin"
cp "$REPO_ROOT/ci/toolchains/toolchains-image.sh" "$TEST_ROOT/work/ci/toolchains/"
cp "$REPO_ROOT/ci/log.sh" "$TEST_ROOT/work/ci/"
printf 'plugins {}\n' > "$TEST_ROOT/work/build.gradle"

# The mirror's content: one platform manifest (config + 2 layers) and two indexes that point at it, each
# with an attestation manifest the mirror does not hold. Files are named by their real digest.
REG="$TEST_ROOT/reg"
mkdir -p "$REG"
blob() { printf 'sha256:%064d' "$1"; }
store() { local d; d="sha256:$(printf '%s' "$1" | sha256sum | cut -d' ' -f1)"; printf '%s' "$1" > "$REG/$d"; echo "$d"; }
PLATFORM=$(store "{\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"config\":{\"digest\":\"$(blob 1)\"},\"layers\":[{\"digest\":\"$(blob 2)\"},{\"digest\":\"$(blob 3)\"}]}")
index() {
  store "{\"mediaType\":\"application/vnd.oci.image.index.v1+json\",\"manifests\":[{\"digest\":\"$PLATFORM\",\"platform\":{\"os\":\"linux\",\"architecture\":\"amd64\"}},{\"digest\":\"$(blob 9$1)\",\"annotations\":{\"vnd.docker.reference.type\":\"attestation-manifest\"}}]}"
}
COMMIT_DIGEST=$(index 1)
DEVELOP_DIGEST=$(index 2)
export REG COMMIT_DIGEST DEVELOP_DIGEST MIRROR_LOG="$TEST_ROOT/mirror.log"

# Stub curl. Reads STUB_COMMIT_STATUS, STUB_DEVELOP_STATUS (Docker Hub), STUB_MIRROR_STATUS (every mirror
# manifest), STUB_FAIL_MANIFEST, STUB_FAIL_BLOB, STUB_TIMEOUT_BLOB and STUB_CORRUPT (one mirror part).
cat > "$TEST_ROOT/bin/curl" <<'STUB'
#!/usr/bin/env bash
url="${@: -1}" out=/dev/stdout prev=
for a in "$@"; do [ "$prev" = -o ] && out=$a; prev=$a; done
hub_head() {
  if [ "$1" = "200" ]; then
    printf 'HTTP/2 200\r\ndocker-content-digest: %s\r\n\r\n200\n' "$2"
  else
    printf 'HTTP/2 %s\r\n\r\n%s\n' "$1" "$1"
  fi
}
case "$url" in
  https://auth.docker.io/token*)
    printf '{"token":"fake-token"}\n'
    ;;
  https://registry-1.docker.io/v2/*/manifests/*-commit-*)
    hub_head "${STUB_COMMIT_STATUS:-200}" "$COMMIT_DIGEST"
    ;;
  https://registry-1.docker.io/v2/*/manifests/*-develop)
    hub_head "${STUB_DEVELOP_STATUS:-200}" "$DEVELOP_DIGEST"
    ;;
  https://mirror.gcr.io/v2/*/manifests/sha256:*)
    d=${url##*/}
    echo "manifest $d" >> "$MIRROR_LOG"
    if [ "${STUB_MIRROR_STATUS:-200}" != 200 ]; then printf '%s' "$STUB_MIRROR_STATUS"
    elif [ "$d" = "${STUB_FAIL_MANIFEST:-}" ] || [ ! -f "$REG/$d" ]; then printf '{"errors":[]}' > "$out"; printf 404
    else
      cat "$REG/$d" > "$out"
      [ "$d" != "${STUB_CORRUPT:-}" ] || printf ' ' >> "$out"
      printf 200
    fi
    ;;
  https://mirror.gcr.io/v2/*/blobs/sha256:*)
    d=${url##*/}
    echo "blob $d" >> "$MIRROR_LOG"
    if [ "$d" = "${STUB_TIMEOUT_BLOB:-}" ]; then printf '000'; exit 28
    elif [ "$d" = "${STUB_FAIL_BLOB:-}" ]; then printf '{"errors":[{"message":"Quota exceeded"}]}' > "$out"; printf 429
    else printf 'x' > "$out"; printf 206
    fi
    ;;
  *)
    echo "unexpected curl url: $url" >&2
    exit 1
    ;;
esac
STUB
chmod +x "$TEST_ROOT/bin/curl"

export PATH="$TEST_ROOT/bin:$PATH"
cd "$TEST_ROOT/work"

# 1. commit-tag ignores comments and blank lines, changes on real content.
tag1=$(ci/toolchains/toolchains-image.sh commit-tag)
printf '\n// comment\n# hash comment\nplugins {}\n' > build.gradle
tag2=$(ci/toolchains/toolchains-image.sh commit-tag)
[ "$tag1" = "$tag2" ] || fail "comment/blank lines changed commit-tag: $tag1 vs $tag2"
printf 'plugins { id "base" }\n' > build.gradle
tag3=$(ci/toolchains/toolchains-image.sh commit-tag)
[ "$tag1" != "$tag3" ] || fail "real change did not change commit-tag"

hub3="${tag3%:*}@$COMMIT_DIGEST"

run_select() {
  local out
  : > "$MIRROR_LOG"
  out=$(ci/toolchains/toolchains-image.sh select)
  IMAGE=$(sed -n 's/^image=//p' <<<"$out")
  MISSING=$(sed -n 's/^commit_image_missing=//p' <<<"$out")
}

# 2. Commit image exists and the mirror serves every part: config and both layers, no attestation.
STUB_COMMIT_STATUS=200 STUB_MIRROR_STATUS=200 run_select
[ "$IMAGE" = "mirror.gcr.io/beshultd/ror-ci-toolchains@$COMMIT_DIGEST" ] || fail "case 2 image=$IMAGE"
[ "$MISSING" = "false" ] || fail "case 2 missing=$MISSING"
probed=$(sed -n 's/^blob //p' "$MIRROR_LOG" | sort | tr '\n' ' ')
[ "$probed" = "$(blob 1) $(blob 2) $(blob 3) " ] || fail "case 2 probed blobs: $probed"
! grep -q "$(blob 91)" "$MIRROR_LOG" || fail "case 2 asked for the attestation manifest"

# 3. Mirror off -> Docker Hub, commit image by digest.
STUB_COMMIT_STATUS=200 ROR_DOCKER_HUB_MIRROR=false run_select
[ "$IMAGE" = "$hub3" ] || fail "case 3 image=$IMAGE expected=$hub3"
[ "$MISSING" = "false" ] || fail "case 3 missing=$MISSING"

# 4. Mirror 404 -> falls back to Docker Hub, commit image by digest.
STUB_COMMIT_STATUS=200 STUB_MIRROR_STATUS=404 run_select
[ "$IMAGE" = "$hub3" ] || fail "case 4 image=$IMAGE expected=$hub3"
[ "$MISSING" = "false" ] || fail "case 4 missing=$MISSING"

# 5. Commit image missing (404) -> develop image via mirror, commit_image_missing=true.
STUB_COMMIT_STATUS=404 STUB_DEVELOP_STATUS=200 STUB_MIRROR_STATUS=200 run_select
[ "$IMAGE" = "mirror.gcr.io/beshultd/ror-ci-toolchains@$DEVELOP_DIGEST" ] || fail "case 5 image=$IMAGE"
[ "$MISSING" = "true" ] || fail "case 5 missing=$MISSING"

# 6-9. The mirror serves the index but not a part a pull reads -> Docker Hub, commit image by digest.
STUB_FAIL_BLOB=$(blob 3) run_select
[ "$IMAGE" = "$hub3" ] || fail "case 6 (layer 429) image=$IMAGE"
STUB_FAIL_MANIFEST=$PLATFORM run_select
[ "$IMAGE" = "$hub3" ] || fail "case 7 (platform manifest 404) image=$IMAGE"
STUB_TIMEOUT_BLOB=$(blob 1) run_select
[ "$IMAGE" = "$hub3" ] || fail "case 8 (config timeout) image=$IMAGE"
STUB_CORRUPT=$PLATFORM run_select
[ "$IMAGE" = "$hub3" ] || fail "case 9 (wrong manifest bytes) image=$IMAGE"

echo "PASS: toolchains-image select and commit-tag"
