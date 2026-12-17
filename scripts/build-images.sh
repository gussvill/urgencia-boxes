#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
shopt -s nullglob

fail() {
    printf 'Image build aborted: %s\n' "$1" >&2
    exit 1
}

# Validate every build input before replacing any local tag.
for service in app assignments beds; do
    jars=()
    for file in "$service"/build/libs/*.jar; do
        [[ $file == *-plain.jar ]] || jars+=("$file")
    done
    [[ ${#jars[@]} == 1 && -f ${jars[0]} && -s ${jars[0]} && ! -L ${jars[0]} ]] ||
        fail "expected one bootJar for $service"
done
[[ -s web/dist/index.html && -d web/dist/assets ]] || fail "missing Vite build"
assets=(web/dist/assets/*.js)
(( ${#assets[@]} > 0 )) || fail "missing JavaScript assets"
[[ -z $(find web/dist -type l -print -quit) ]] || fail "unexpected link in Vite build"

# BuildKit resolves a tag even for a digest when using a preloaded offline cache.
# Only add a missing alias for the pinned image. Never replace an existing tag.
read -r _ nginx_ref _ < web/Dockerfile
if [[ "$nginx_ref" =~ ^nginx:[0-9]+[.][0-9]+[.][0-9]+-alpine@sha256:[0-9a-f]{64}$ ]]; then
    nginx_tag=${nginx_ref%@*}
    nginx_digest="nginx@${nginx_ref#*@}"
    if ! docker image inspect "$nginx_tag" >/dev/null 2>&1 &&
        docker image inspect "$nginx_digest" >/dev/null 2>&1; then
        docker image tag "$nginx_digest" "$nginx_tag"
    fi
fi

# Compose runs the :local tags. Move them only once every image has been built.
export BUILDX_NO_DEFAULT_ATTESTATIONS=1
# Images for publication set URGENCY_IMAGE_PLATFORM. A local start keeps the platform of the machine.
services=(app assignments beds web)
for service in "${services[@]}"; do
    docker build ${URGENCY_IMAGE_PLATFORM:+"--platform=$URGENCY_IMAGE_PLATFORM"} --pull=false --network=none \
        --tag "urgency-$service:next" "$service"
done
if [[ -n ${URGENCY_IMAGE_PLATFORM:-} ]]; then
    for service in "${services[@]}"; do
        platform=$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "urgency-$service:next")
        [[ $platform == "$URGENCY_IMAGE_PLATFORM" ]] || fail "urgency-$service was built for $platform"
    done
    printf 'The :local tags are now for %s. Run ./dev up to build them again for this machine.\n' "$URGENCY_IMAGE_PLATFORM" >&2
fi
for service in "${services[@]}"; do
    docker image tag "urgency-$service:next" "urgency-$service:local"
done
for service in "${services[@]}"; do
    docker image rm "urgency-$service:next" >/dev/null
done
