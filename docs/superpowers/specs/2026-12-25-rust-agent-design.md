# Embedded Rust Agent

## Intent

Only JVM and Go programs can embed the agent; a Rust program needs a standalone JVM agent beside it. A supported Rust
agent lets one serve its metrics through the proxy with no metrics port. `docs/AGENT_PROTOCOL.md` and
`AgentConformanceTest` were written for this, and the Go agent (`go/`,
[its design](2026-12-23-go-agent-design.md)) is the model.

Nobody has asked for it in an issue, and every later protocol change is made three times. So the crate stays 0.x, and the
shared document and suite, not copies between agents, define what it must do.

## Goals

- A Rust program embeds the agent with a few lines, and its metrics reach Prometheus through an unchanged proxy.
- It has the Go agent's features: failover, TLS, tokens, an HTTP proxy, consolidated mode, path takeover notices, and
  native histograms.
- CI proves that it and the checkout's proxy work together.

## Non-Goals, for v0.1

- As in Go: scraping URLs, a standalone binary, a config file, metric filters, discovery, tracing, its own metrics, and
  its dashboard on the proxy.
- Async closures, and an HTTP proxy that is itself reached over TLS.

## Decided

- **Home:** this repository, in `rust/`, as the crate `prometheus-proxy-agent`, which is also the root of a workspace with
  two unpublished members, the conformance program and the messages' generator.
- **A path takes a closure**, so any metrics library works, and the optional `prometheus-client` feature takes that
  library's `Registry`.
- **`run` takes the agent by value,** so it can't run twice, and Go's "already running" error and its fresh start for a
  second run aren't needed.
- **No tonic type is public.** tonic is 0.x, so its breaking releases mustn't be the crate's.
- **Rust 1.88**, tonic's own floor, is the oldest supported.
- **Generated messages are checked in,** without the proto's comments, so users need no `protoc` and an edit to a comment
  changes nothing here.

## Traps the Design Avoids

| Trap | What the agent does |
|:-----|:--------------------|
| A tonic `Channel` dials again by itself after a drop, though the agent's ID belongs to one connection | Uses a new `Channel` for each attempt, with a connector that dials once and then refuses, which ends the connection |
| nginx, or the proxy, has an old connection take no more calls while its streams go on, so its scrapes would hide that its heartbeats and registrations fail | Dials again if the proxy's transport filter is off, where each call names its agent, and connects again if it's on |
| tokio waits for `spawn_blocking` tasks at shutdown, so a hung source would keep the program from exiting | Runs each call to a source on a plain thread; one that fails to start is a 503 |
| tonic ignores `HTTPS_PROXY` | Opens the tunnel itself, reading `NO_PROXY` by the rules in `NoProxy.kt` |
| hyper-util's `Tunnel` drops bytes that come right behind the HTTP proxy's answer, as a plaintext proxy's first frame does | Reads the answer with its own code, and keeps what follows |
| With `panic = "abort"`, a source's panic ends the program | Can't be prevented, so the docs say so. Otherwise a panic is a 503 |
| `prometheus-client`'s protobuf needs `protoc` on the user's machine | The feature also turns on `protobuf-protox` |
| Its OpenMetrics encoder refuses a histogram with only native buckets | Falls back to Prometheus's text, which gives the count and sum |
| `tracing` prints text it's given as it is, so the proxy's could forge a log line | Logs it cut, as a value `tracing` escapes |
| A server sends a stream's headers only with its first message, so opening one can wait for as long as it's quiet | Opens each stream as it's first read, beside everything else |

## The Work

Five pull requests: two more conformance cases (#865), the agent, its load farm (`LOAD_AGENT=rust`), its docs and release
target, and its demo.
