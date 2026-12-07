#!/usr/bin/env bash
# Builds and runs the example nginx gRPC reverse proxy from this directory's Dockerfile and nginx.conf.
# Point grpc_pass in nginx.conf at your proxy's agent port before running it.
#
# nginx.conf serves plaintext, so the agents' calls, and their tokens, cross the network as they are. Its port is
# therefore published on this host's 127.0.0.1 unless PUBLISH_ADDRESS names another address. Before publishing it for
# agents on other hosts, serve TLS on its listener, as https://prometheus-proxy.com/advanced/#tls-at-nginx does.
set -euo pipefail

cd "$(dirname "$0")"
docker build -t prometheus-proxy-nginx .
docker run --rm -p "${PUBLISH_ADDRESS:-127.0.0.1}:50440:50440" prometheus-proxy-nginx
