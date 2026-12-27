# The Rust demo's vending machine (../README.md), which docker/compose.yml builds. Its Cargo.toml takes the agent from
# this checkout's rust/ by path, which comes in as the named build context `agent`, since this directory is the build
# context and rust/ is outside it.

# The oldest Rust the agent supports, the one rust/Cargo.toml gives (RustAgentDocsTest). Its target is musl, which it
# links into the program, so the program needs nothing of the image it runs in.
FROM rust:1.88-alpine@sha256:9dfaae478ecd298b6b5a039e1f2cc4fc040fc818a2de9aa78fa714dea036574d AS build
# musl's headers, for the C in the agent's TLS library
RUN apk add --no-cache musl-dev
# The whole of rust/ but its build files (rust/.dockerignore), so nothing here changes with the crate's files. agent is
# the named build context above, not a stage, which hadolint can't see.
# hadolint ignore=DL3022
COPY --from=agent . /src/rust/
# As deep as in the repository, where Cargo.toml's path finds the agent
WORKDIR /src/demos/rust/app
COPY . .
# The caches keep cargo's downloads and compiled crates between builds, so a build after an edit compiles only the agent
# and the machine. Cargo tells a changed file by its time, so a build from another checkout, whose files may be older,
# would take the program the cache holds: the touch has it always compile those two.
RUN --mount=type=cache,target=/usr/local/cargo/registry --mount=type=cache,target=/src/demos/rust/app/target \
    touch src/main.rs /src/rust/src/lib.rs \
    && cargo build --release --locked \
    && cp target/release/vending-machine /vending-machine

# An empty image: the program is one static file. It has no shell, so `demo.sh sockets` reads the machine's sockets from
# a container that shares its network.
FROM scratch
COPY --from=build /vending-machine /vending-machine
USER 1001:1001
# No EXPOSE: the machine listens on no port. Its agent connects out to the proxy.
ENTRYPOINT ["/vending-machine"]
