# Embedded Go agent, with an agent protocol spec and conformance suite

## Intent

Only JVM apps can embed the agent; a service in any other language needs a standalone JVM agent beside it. An embedded
Go agent lets a Go program serve its metrics through the proxy with no metrics port. Go comes first because its gRPC
library is first-rate and many exporters are written in it, and because a small Go binary could later answer the cost of
"a JVM's memory and startup time" that the Alternatives page concedes to PushProx.

Nobody has asked for it in an issue, so the first release is small on purpose, to find out whether people want it.

## Goals

- A Go program embeds the agent with a few lines, and its metrics reach Prometheus through an unchanged proxy.
- CI proves on every pull request that the Go agent and the checkout's proxy work together.
- What an agent must do is written down, and checked by a suite that any later implementation can run.

## Non-goals, for v0.1

- Scraping URLs, a standalone binary, a config file.
- Agent screens, path takeover notices and reclaim, metric filters, discovery, tracing, and the agent's own metrics.

## Constraints

- The proxy doesn't change. It already supports agents that leave out the notices and the dashboard relay, as 4.6.0
  does (`ContainersLegacyAgentTest`). Without notices, an agent whose exclusive path is taken over isn't told, and takes
  it back when it next reconnects, which the docs must say.
- The proto has no `package`, so generated Go messages would register under bare names (`AgentInfo`, `HeaderData`) in the
  host's binary, and a clash there panics at startup. The messages are generated from a copy with a package and a unique
  file name, which changes no bytes of a message but does change the service's path, so the client stubs are written by
  hand against `/ProxyService/<method>`.
- Go takes a module's license only from a file named `LICENSE`, and the repository's is `LICENSE.txt`, so `go/` has a
  copy.

## Approaches

- **Language: Go (chosen)**, over Python, whose agent would fit web apps with several worker processes badly, and
  Node.js or .NET, which are plausible later. The rest can use a standalone agent.
- **Home: this repository, in `go/` (chosen)**, over a repository of its own, so one pull request can change the proxy
  and the agent, and CI tests the two together. The module is `github.com/pambrose/prometheus-proxy/go`, with its own
  tags, `go/v0.1.0` and so on.
- **Scope: embedded only (chosen)**, over also scraping URLs or shipping a standalone binary, which is a larger promise
  to keep than an experiment warrants.

## Decided

- Package `agent`, in `go/agent`: `agent.New(agent.Config{...})` fails on a bad setting, and `Run(ctx)` reconnects until
  its context is cancelled. `Connected()` and `ProxyEndpoint()` are for a health check, and `ConfigFromEnv()` reads the
  variables `fromEnvironment()` does.
- A path takes an `http.Handler`, which every Go metrics library has, so the module depends only on gRPC and protobuf.
- Defaults match `config/config.conf`, but for four scrapes at once instead of one, so a slow handler doesn't hold up
  the rest.
- The agent never harms its host: a handler's panic fails only its scrape, and one that outlasts its scrape is left, and
  not called again until it returns.
- Three pull requests: the protocol document and the conformance suite, which runs against the JVM agent first; the Go
  agent, with CI; then the docs, after which the first version is tagged. A tag alone publishes a Go module, with no
  GitHub release, which could take "Latest" from the proxy's.

## Left to the builder

- The files within `go/`, and how the agent's goroutines are arranged.
- The conformance program's arguments, which `docs/AGENT_PROTOCOL.md` gives.

## After v0.1

If people use it: takeover notices first, then a standalone Go binary. Another language starts from the same document
and suite.
