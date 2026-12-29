#!/usr/bin/env bash

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
# The version the docs site gives (make site-version): the last release, or, from a version bump until its release is
# out, the next one. Not the gradle.properties version: between releases that's a -SNAPSHOT or the next version.
# Fail fast, as make does when the site doesn't give one version, rather than pass Docker a bad image reference.
VERSION=$(make -s --no-print-directory -C "$SCRIPT_DIR/.." site-version) || exit 1
IMAGE="pambrose/prometheus-agent:${VERSION}"

# Docker Hub has no image of a release that isn't out yet: say so, rather than leave it to docker run's pull error. An
# image Docker has already, or a Docker Hub that can't be reached, goes on to docker run, which runs the one or reports
# the other.
if ! docker image inspect "$IMAGE" >/dev/null 2>&1 &&
  docker manifest inspect "$IMAGE" 2>&1 >/dev/null | grep -q 'no such manifest'; then
  echo "ERROR: $IMAGE isn't on Docker Hub yet: the docs give release $VERSION, which isn't out. make docker-build" \
    "builds prometheus-agent:local from this checkout." >&2
  exit 1
fi

# The agent joins the proxy's Docker network (bin/docker-proxy.sh), as the Docker page's Basic Usage runs them, and
# connects to the proxy by its container name, or to PROXY_HOSTNAME when it's set. Its admin port is published on this
# machine's 127.0.0.1 only; it serves its own metrics through the proxy, at /agent_metrics, so its metrics port stays
# off. The config is the release's, which the image runs.
NETWORK=prometheus-proxy-net
docker network inspect "$NETWORK" >/dev/null 2>&1 || docker network create "$NETWORK" >/dev/null || exit 1

# Docker gives a container the HTTP proxy its own config names (~/.docker/config.json), if any, which can't find
# another container by its name, so the agent connects to the proxy's container directly. It reaches a PROXY_HOSTNAME
# that's set as Docker's config says.
PROXY_ENV=(--env "PROXY_HOSTNAME=${PROXY_HOSTNAME:-prometheus-proxy}")
if [ -z "${PROXY_HOSTNAME:-}" ]; then
  PROXY_ENV+=(--env NO_PROXY=prometheus-proxy)
fi

docker run --rm --network "$NETWORK" -p 127.0.0.1:8093:8093 \
  --env AGENT_CONFIG="https://raw.githubusercontent.com/pambrose/prometheus-proxy/${VERSION}/examples/simple.conf" \
  "${PROXY_ENV[@]}" \
  "$IMAGE"
