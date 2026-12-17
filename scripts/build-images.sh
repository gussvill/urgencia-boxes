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

export BUILDX_NO_DEFAULT_ATTESTATIONS=1
for service in app assignments beds web; do
    docker build --pull=false --network=none --tag "urgency-$service:local" "$service"
done
