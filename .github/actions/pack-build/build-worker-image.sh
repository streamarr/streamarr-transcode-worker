#!/usr/bin/env bash
set -euo pipefail

image=${1:?Supply the local image name}
scripts=$(cd "$(dirname "$0")" && pwd)
# A preview runs the default branch's copy of these scripts on a pull request's checkout.
WORKER_CHECKOUT=$(cd "${WORKER_CHECKOUT:-$scripts/../../..}" && pwd)
export WORKER_CHECKOUT
cd "$WORKER_CHECKOUT"
revision=$(git rev-parse HEAD)
version=${2:-$("$scripts/evaluate-maven-expression.sh" project.version)}
contract=$("$scripts/evaluate-maven-expression.sh" buf.sdk.version)
buildpacks/ffmpeg/bin/prepare

pack_args=(--path .)
# Only share downloads. Maven settings can contain credentials, and Pack runs as
# its own user. Keep its writable copy behind a private temporary directory.
if [[ -n ${RUNNER_TEMP:-} && ( -d $HOME/.m2/repository || -d $HOME/.m2/wrapper/dists ) ]]; then
  cache="$(mktemp -d "$RUNNER_TEMP/pack-maven.XXXXXXXX")/.m2"
  mkdir -p "$cache/wrapper"
  for path in repository wrapper/dists; do
    [[ -d "$HOME/.m2/$path" ]] || continue
    cp -R "$HOME/.m2/$path" "$cache/$path"
  done
  chmod -R a+rwX "$cache"
  pack_args+=(--volume "$cache:/home/cnb/.m2:rw")
fi

pack build "$image" \
  --builder paketobuildpacks/ubuntu-noble-builder:0.0.250 \
  --buildpack paketo-buildpacks/java \
  --buildpack ./buildpacks/ffmpeg \
  --env BP_JVM_VERSION=25 \
  --env "BP_OCI_SOURCE=https://github.com/streamarr/streamarr-transcode-worker" \
  --env "BP_OCI_REVISION=$revision" \
  --env "BP_OCI_VERSION=$version" \
  --env "BP_IMAGE_LABELS=org.streamarr.contract.version=$contract" \
  --env 'BPE_APPEND_JAVA_TOOL_OPTIONS=--enable-native-access=ALL-UNNAMED' \
  --env 'BPE_DELIM_JAVA_TOOL_OPTIONS= ' \
  --env BPE_DEFAULT_LANG=C.UTF-8 \
  "${pack_args[@]}"

"$scripts/verify-ffmpeg-image.sh" "$image" "$version" \
  https://github.com/streamarr/streamarr-transcode-worker "$revision" "$contract"
