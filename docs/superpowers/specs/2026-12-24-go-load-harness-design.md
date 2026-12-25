# The Go Agent in the Load Harness: Design

Date: 2026-12-24. Status: approved.

Follows [Embedded Go Agent](2026-12-23-go-agent-design.md).

## Why

The load harness runs only JVM agents, so nothing shows how the Go agent holds up with hundreds of agents, thousands of
paths, an overload, or restarts under load. The next step for it is the tag `go/v0.1.0`, which can't be moved or taken
back, so its problems should be found before then.

## Goals

- `make load-tests LOAD_AGENT=go` runs every scenario with Go agents, on the same proxy, driver, and gates as the JVM's,
  so the two reports compare directly.
- A run fails if the Go agents leave goroutines or heap behind in the program that embeds them.
- The Go agent has passed all four profiles, with the numbers in `docs/TESTING.md`.

## Not Goals

- Load tests on GitHub. No workflow changes, and the Load Tests workflow stays JVM only.
- A fleet that mixes JVM and Go agents.
- Gating what the JVM farm holds, or profiling the Go farm (`pprof`).
- Publishing Go numbers on the docs site.

## Approaches

1. **A Go farm that speaks the farms' stdin protocol (chosen).** The harness launches a Go program where it launched a
   JVM. Everything else stays as it is.
2. **Run the conformance program, one process an agent.** It needs no new program, but the large profile would need
   1,000 processes, and none of them can add, stop, or restart agents on command.
3. **A Go benchmark of its own.** It would repeat the driver, the gates, and the proxy's handling, and its numbers
   wouldn't compare with the JVM's.

## Design

**The farm** is `go/internal/loadfarm`, beside the conformance program and, like it, outside the public API. It takes
the proxy's endpoint as its argument, runs any number of agents in one process, and answers `FarmCommand`'s lines on
stdout. It starts and stops 16 agents at a time, as the JVM farm does, logs at WARN to stderr, and exits when its stdin
closes. It binds no port. `make load-tests` builds it to `build/go/loadfarm` when `LOAD_AGENT` is `go`.

**Paths.** The Go agent has no HTTP client, only in-process handlers. So a Go run serves every path from a handler, the
payload and concurrency scenarios' included, which the JVM serves from HTTP targets. A handler waits out the targets'
delay but stops when its scrape's context is done: one left running would have its path refused until it returned.

**The same work.** The harness gives each agent its number of scrapes at once, 1 for the fleet, so the Go agent's own
default of 4 doesn't apply and both agents face the same load. The report's wording changes from `maxConcurrentClients`
to "scrapes at once", which is true of both.

**Settings that don't apply** fail the run, naming themselves: `LOAD_TARGETS=http`, and `LOAD_FARM_HEAP`, which is a
JVM's `-Xmx`. `LOAD_JFR` records the proxy and the driver, and the report says so.

**The leak gate.** After each of the No Leaks scenario's four rounds, once its agents have stopped, each Go farm reports
its goroutines and its live heap. Over all the farms:

- Goroutines may end at most 10 above what the farms had as they launched, not above the first round: the scenarios
  before the rounds are the ones with timeouts, restarts under load, and chunks, and what those leave is already in the
  first round's count (changed after the review of the branch). One left by each of smoke's 10 agents would add 30.
- The heap may grow by at most 4 MiB from the first round to the last, the proxy's allowance.

The farm collects garbage twice before it reads the heap, since a `sync.Pool`, which holds the agent's gzip writers of
about a megabyte each, is only emptied by the second. A Go farm that doesn't answer fails the scenario. The JVM farm
refuses the command, and is never sent it.

**Keeping the two farms alike.** `go/internal/loadfarm/testdata/` holds a sample of the commands, the replies, and a
scrape's body. Kotlin and Go tests both check themselves against it.

**The report** names the agent and the Go version in its title and environment, and its directory is
`<profile>-go-<time>`.

## Tests

The farm's Go tests run in `make go-check`, so in CI's `go` job, in seconds. The harness's Kotlin specs run in
`unitTest`. The gate itself is checked by hand once: a farm changed to leave one goroutine for each agent it stops must
fail it.

## Measuring

Go at smoke, small, medium, and large, and the JVM at medium at the same commit, about 90 minutes, on the 18-core Mac
with nothing else running. If a gate fails because of the agent, the fix goes in this pull request, before the tag.

## Left to the Builder

The Go program's internal names, and the wording of errors and report rows.
