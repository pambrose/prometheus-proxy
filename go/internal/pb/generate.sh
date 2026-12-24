#!/usr/bin/env bash
# Generates the agent's protobuf messages from the repository's proxy_service.proto, into the directory given:
#   generate.sh <protoc> <directory>
# `make go-proto` runs it with the protoc the Makefile pins, and `make go-check` fails when its output isn't what's
# checked in. The generator comes from the google.golang.org/protobuf that go.mod requires.
#
# The proto has no package, so its messages would register under bare names, AgentInfo and HeaderData among them, and a
# program that links another message of the same name panics as it starts. The copy generated from has a package and a
# file name of its own, which changes no bytes of a message, but does change the service's path, so client.go writes the
# calls by hand, at the path the proxy serves.
set -euo pipefail

protoc=$1
out=$2
here=$(cd "$(dirname "$0")" && pwd)
source=$here/../../../src/main/proto/proxy_service.proto
copy=prometheus_proxy/goagent/proxy_service.proto

if grep -q '^package ' "$source"; then
  echo "Error: $source has a package now, so the calls' paths in client.go have changed" >&2
  exit 1
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/proto/$(dirname "$copy")" "$work/out" "$out"
awk '{ print } /^syntax = / { print "\npackage prometheus_proxy.goagent;" }' "$source" > "$work/proto/$copy"
(cd "$here" && go build -o "$work/protoc-gen-go" google.golang.org/protobuf/cmd/protoc-gen-go)
"$protoc" --plugin="protoc-gen-go=$work/protoc-gen-go" --proto_path="$work/proto" \
  --go_out="$work/out" --go_opt=paths=source_relative \
  --go_opt="M$copy=github.com/pambrose/prometheus-proxy/go/internal/pb" "$copy"
cp "$work/out/${copy%.proto}.pb.go" "$out/"
