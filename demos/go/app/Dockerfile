# The Go demo's food truck (../README.md), which docker/compose.yml builds. Its module takes the agent from this
# checkout's go/ (go.mod's replace), which comes in as the named build context `agent`, since this directory is the
# build context and go/ is outside it.

# The oldest Go the agent supports (go/go.mod).
FROM golang:1.26-alpine@sha256:4d2cf55d41880773be5cf6ad35fbdd53d3555d44e476a7892594482eac973bbe AS build
# agent is the named build context above, not a stage, which hadolint can't see
# hadolint ignore=DL3022
COPY --from=agent go.mod go.sum /src/go/
# hadolint ignore=DL3022
COPY --from=agent agent /src/go/agent
# hadolint ignore=DL3022
COPY --from=agent internal/pb /src/go/internal/pb
# As deep as in the repository, where go.mod's replace finds the agent
WORKDIR /src/demos/go/app
COPY go.mod go.sum *.go ./
# The caches keep Go's downloads and compiled packages between builds, so a second make up builds in seconds. Without
# cgo, the program needs nothing of the image it runs in.
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /foodtruck .

# An empty image: the program is one static file. It has no shell, so `demo.sh sockets` reads the truck's sockets from a
# container that shares its network.
FROM scratch
COPY --from=build /foodtruck /foodtruck
USER 1001:1001
# No EXPOSE: the truck listens on no port. Its agent connects out to the proxy.
ENTRYPOINT ["/foodtruck"]
