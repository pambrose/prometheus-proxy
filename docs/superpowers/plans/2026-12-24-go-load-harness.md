# The Go Agent in the Load Harness: Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `make load-tests LOAD_AGENT=go` runs the load harness's nine scenarios with Go agents, and fails if they leave
goroutines or heap behind.

**Architecture:** A Go program, `go/internal/loadfarm`, takes the JVM agent farm's place and answers the same commands
on its stdin. The harness picks which to launch from `LOAD_AGENT`. The proxy, the driver, and the gates don't change,
but for one new gate on what the Go farms hold.

**Tech Stack:** Go 1.26 (the module's oldest), Kotlin, Kotest `StringSpec`, MockK, GNU Make 3.81.

**Spec:** `docs/superpowers/specs/2026-12-24-go-load-harness-design.md`

## Global Constraints

- Start once #848 is merged, on a branch `go-load-harness` from `origin/develop`, in the main checkout. No commits,
  pushes, or PRs until the user asks.
- `go/go.mod` gains no dependency: gRPC and protobuf alone.
- No file under `.github/` changes, and no load run is added to CI.
- A JVM run (`LOAD_AGENT` unset) sends its farms the same commands as before, and keeps the same gates.
- `LOAD_AGENT` is exactly `jvm` or `go`; the Makefile and the harness must agree on which values build and run the farm.
- Kotlin tests are `StringSpec`s with an `init` block. Name all of a call's arguments or none.
- Run no load test while another session is building or testing on this machine.

## Review Focus

1. Gradle run directly with `LOAD_AGENT=go` and no farm built: must fail naming `make load-tests` (Task 3).
2. `LOAD_AGENT=Go` or a typo: must fail naming the variable, never run the JVM or an old binary (Task 3).
3. The test JVM killed mid-run: the farm's stdin closes, and it must stop its agents and exit (Task 1).
4. A scrape that times out while its handler waits out the delay: the handler must return, or the path's next scrapes
   fail and the recovery gate with them (Task 1).
5. A Go farm that gives no answer, or a malformed one, to `held`: must fail the scenario, not skip the gate (Task 4).

---

### Task 1: The Go Farm

**Files:**
- Create: `go/internal/loadfarm/main.go`, `go/internal/loadfarm/main_test.go`
- Create: `go/internal/loadfarm/testdata/commands.txt`, `replies.txt`, `body.txt`

**Interfaces:**
- Produces: a program run as `loadfarm <proxy host:port>`, which prints `LOADFARM ok ready`, then answers each line of
  its stdin with `LOADFARM ok <verb>[ <detail>]` or `LOADFARM err <verb> <why>`, on one line.
- `held`'s detail is `<goroutines> <heap bytes>`; `cpu`'s is the process's user and system time in nanoseconds
  (`syscall.Getrusage`, so the files are `//go:build unix`).
- Agent `7`'s name is `load-agent-7`, and its path `2` is `load_a7_p2`.

`commands.txt`:

```
start 10 5 20 100 4 source
stop 3 1 2
restart 7
delay 1000
cpu
held
stopall
quit
```

`replies.txt`:

```
LOADFARM ok ready
LOADFARM ok start
LOADFARM ok cpu 2500000000
LOADFARM ok held 12 3456
LOADFARM err restart agent 9 isn't running
```

`body.txt`, agent 7's path 2 with 3 series:

```
# TYPE load_filler gauge
load_filler{s="0"} 0
load_filler{s="1"} 1
load_filler{s="2"} 2
# TYPE load_sentinel gauge
load_sentinel{agent="7",path="2"} 1
```

- [ ] **Step 1: Write the test data and the failing tests**

  With agents pointed at `127.0.0.1:1`, where nothing listens:

  - `TestParsesEveryCommand`: each line of `commands.txt` parses to its verb and values. A blank line is skipped; an
    unknown verb, a missing or negative number, and `start 0 1 1 1 1 http` each give an error that says why.
  - `TestRepliesAreTheHarnesss`: each line of `replies.txt` is what the farm writes for it. A newline in an error
    becomes a space.
  - `TestHandlerServesItsPathsBody`: the handler for 3 series, agent 7, path 2 writes `body.txt`, byte for byte; with 0
    series, only the last two lines.
  - `TestHandlerWaitsOutTheDelay`: with a 50 ms delay it answers no sooner. With a 1-minute delay and a request whose
    context is cancelled, it returns at once and writes nothing.
  - `TestStartsStopsAndRestartsAgents`: starting agents 0 to 4 twice fails the second time, naming one already running;
    `restart 2` succeeds; `restart 9` fails with `agent 9 isn't running`; `stop 9` succeeds, as the JVM farm's does.
  - `TestHoldsNothingOnceItsAgentsStop`: `held`'s goroutines after starting and stopping 20 agents equal those before.
  - `TestStopsItsAgentsWhenItsInputEnds`: `serve` on input that ends after a `start` returns, with no agent running.

- [ ] **Step 2: Run them and see them fail**

  Run: `cd go && go test ./internal/loadfarm`
  Expected: a build failure, since nothing they call exists.

- [ ] **Step 3: Write `main.go`**

  - One goroutine reads commands and answers each before the next. A command's agents are handled 16 at a time, and its
    reply gives the count that failed and the first failure.
  - An agent is `agent.New` with its paths' handlers and `MaxConcurrentScrapes` from the command, then `Run` on a
    goroutine. `start` doesn't wait for it to connect. Stopping cancels its context and waits for `Run` to return.
  - The filler for a number of series is made once and shared. A handler writes it, then the path's own line.
  - `held` waits until `runtime.NumGoroutine()` hasn't changed for half a second, or 5 seconds, then runs `runtime.GC()`
    twice and reads `HeapAlloc`.

- [ ] **Step 4: Run them and see them pass**

  Run: `make go-check`
  Expected: it passes, with `ok github.com/pambrose/prometheus-proxy/go/internal/loadfarm`.

### Task 2: One Protocol, Checked from Both Sides

**Files:**
- Modify: `src/test/kotlin/io/prometheus/load/support/FarmCommand.kt`, `AgentFarm.kt`
- Modify: `build.gradle.kts` (`checkedFiles`: the `go` tree also includes `**/testdata/**`)
- Test: `src/test/kotlin/io/prometheus/load/FarmCommandTest.kt`, `AgentFarmTest.kt`

**Interfaces:**
- Consumes: Task 1's `testdata`.
- Produces: `FarmCommand.Held`, a `data object` whose verb is `held`.

- [ ] **Step 1: Write the failing tests**

  - `FarmCommandTest`, "the commands should be those the Go farm's tests parse": the eight commands `commands.txt`
    gives, rendered, equal its lines. `Held` joins the list of commands that parse back.
  - `FarmCommandTest`, "the replies should be those the Go farm writes": `ok` and `err` give `replies.txt`'s lines.
  - `AgentFarmTest`, "a target's body should be the Go farm's":
    `FarmTargets.body(FarmTargets.filler(3), agent = 7, path = 2)` equals `body.txt`.
  - `AgentFarmTest`: the JVM farm answers `held` with an `err` that says only a Go farm tells what it holds.

- [ ] **Step 2: Run them and see them fail**

  Run: `./gradlew unitTest --tests '*FarmCommandTest' --tests '*AgentFarmTest'`
  Expected: a compile error, `Unresolved reference 'Held'`.

- [ ] **Step 3: Add `Held`, the JVM farm's refusal, and the Gradle input**

- [ ] **Step 4: Run them and see them pass**, with the same command. Then change a digit in `body.txt`, run it again
  without `--rerun`, and see `AgentFarmTest` fail, which shows the file is an input. Put the digit back.

### Task 3: `LOAD_AGENT`

**Files:**
- Modify: `src/test/kotlin/io/prometheus/load/support/LoadProfile.kt`, `FarmProcess.kt`, `LoadRun.kt`, `LoadReport.kt`
- Modify: `Makefile` (`.PHONY`, `LOAD_VARS`, `_load-farm`, `load-tests` and its help)
- Test: `LoadProfileTest.kt`, `FarmProcessTest.kt`, `LoadReportTest.kt`

**Interfaces:**
- Produces:
  - `enum class AgentKind { JVM, GO }`, with `word`, as `TargetMode` has, and `LoadProfile.agent: AgentKind = JVM`.
  - `LoadProfile.servedAs(targets: TargetMode): TargetMode`: `SOURCE` for Go, else `targets`. `LoadRun.startAgents`
    sends what it returns.
  - `FarmProcess.command(index: Int, profile: LoadProfile, proxyEndpoint: String, reportDir: File, logback: File,
    goFarm: File = GO_FARM): List<String>`, with `GO_FARM = File("build/go/loadfarm")`. `launch` takes the same
    arguments but `goFarm`, in place of its port, heap, and record flag.

- [ ] **Step 1: Write the failing tests**

  - `LoadProfileTest`:
    - No `LOAD_AGENT` gives `JVM`; `jvm` and `go` give theirs; `Go` and `rust` fail with
      `LOAD_AGENT must be jvm or go`.
    - `go` with `LOAD_TARGETS=http`, and with `LOAD_FARM_HEAP=1g`, each fail naming both variables. `go` with
      `LOAD_TARGETS=source` doesn't.
    - `servedAs(HTTP)` is `SOURCE` for Go and `HTTP` for the JVM.
    - `make -p -n _check-load-vars LOAD_AGENT=go` has the line `load-tests: _check-load-vars _load-farm`; without it,
      the line is `load-tests: _check-load-vars`, as now.
  - `FarmProcessTest`:
    - A Go profile's command is the farm's path and the proxy's endpoint, and nothing else.
    - A Go profile whose farm isn't there fails, with a message that has `make load-tests LOAD_AGENT=go`.
    - A JVM profile's command has its `-Xmx`, the classpath, `AgentFarm`, port `LOAD_TARGET_BASE_PORT + index`, and the
      endpoint, and the recording's flag only with `recordJfr`.
  - `LoadReportTest`:
    - A Go run's title is `# Load Report: smoke Profile, Go Agent`, and its directory `smoke-go-<time>`. A JVM run's are
      as now.
    - `LoadReport.environment` has an `Agents` row for each kind. Go's `Heaps` row gives the farms no heap, and its
      `Recordings` row names no `farm-N.jfr`.

- [ ] **Step 2: Run them and see them fail**

  Run: `./gradlew unitTest --tests 'io.prometheus.load.*'`
  Expected: a compile error, `Unresolved reference 'AgentKind'`.

- [ ] **Step 3: Implement it**

  In the Makefile, `load-tests: _check-load-vars $(if $(filter go,$(LOAD_AGENT)),_load-farm)`, and `_load-farm: _go`
  builds as `go-conformance` does, to `../build/go/loadfarm`. The report's Go version is `go env GOVERSION`, or "an
  unknown version" when that can't run.

- [ ] **Step 4: Run them and see them pass**, with the same command.

- [ ] **Step 5: See a Go fleet scraped**

  Run: `make load-tests LOAD_PROFILE=smoke LOAD_AGENT=go`
  Expected: `**Result: PASS** (9 of 9 scenarios passed)` under the Go title, and no panic in `farm-0.log`. A gate that
  fails here is a finding: find its cause before going on, and don't loosen the gate.

### Task 4: The Leak Gate, and the Report's Wording

**Files:**
- Modify: `src/test/kotlin/io/prometheus/load/support/FarmProcess.kt`, `LoadRun.kt`, `LoadProfile.kt`, `Slo.kt`,
  `Scenarios.kt`
- Test: `FarmProcessTest.kt`, `SloTest.kt`

**Interfaces:**
- Consumes: `FarmCommand.Held` (Task 2), `LoadProfile.agent` (Task 3).
- Produces:
  - `data class Held(val goroutines: Int, val heapBytes: Long)`, and `FarmProcess.held(): Held`, which throws on an
    `err`, a malformed reply, or none in 30 seconds.
  - `LoadRun.farmsHeld(): Held?`: every farm's together, or null for a JVM run.
  - `Slo.farmLeak(heldByRound: List<Held>): List<String>`, and `LoadProfile.LEAK_GOROUTINE_GROWTH = 10`.

- [ ] **Step 1: Write the failing tests**

  - `FarmProcessTest`: `ok held 12 3456` reads as `Held(12, 3456)`. An `err held`, `ok held`, and `ok held 12` each
    throw.
  - `SloTest`:
    - Growth of 10 goroutines and 4 MiB passes; 11 goroutines fails with `goroutines grew by 11`, and 4 MiB and a byte
      with `heap`.
    - Less at the end than at the start passes. A single round fails with `fewer than two rounds`.
    - The concurrency gate's messages say `4 at once` in place of `maxConcurrentClients 4`.

- [ ] **Step 2: Run them and see them fail**

  Run: `./gradlew unitTest --tests '*FarmProcessTest' --tests '*SloTest'`
  Expected: a compile error, `Unresolved reference 'Held'`.

- [ ] **Step 3: Implement it**

  `noLeaks` reads `farmsHeld()` after each round's agents have gone, beside the proxy's heap, adds `farmLeak`'s
  violations when it isn't null, and gives each round's goroutines and heap as a fact. "Scrapes at once" replaces
  `maxConcurrentClients` in the concurrency scenario's claim, labels, facts, and chart, the overload's Demand fact, and
  the dense agents' fact.

- [ ] **Step 4: Run them and see them pass**, with the same command.

- [ ] **Step 5: See the gate catch a leak**

  Temporarily have the farm start `go func() { select {} }()` each time it stops an agent, and run
  `make load-tests LOAD_PROFILE=smoke LOAD_AGENT=go kotest_filter_tests='*nothing is left behind*'`.
  Expected: No Leaks fails with `goroutines grew by 30`. Take the change out, run it again, and see it pass.

### Task 5: Measure, Document, and Check

**Files:**
- Modify: `docs/TESTING.md` (Load Tests, its scenarios table, Load Harness Support and Specs, Go Agent Tests, the test
  inputs, the `make` list), `AGENTS.md` (The Go agent, and the load harness)

- [ ] **Step 1: Run the profiles**, one at a time, having asked the user and any other session that the machine is free:

  ```bash
  make load-tests LOAD_PROFILE=smoke LOAD_AGENT=go
  make load-tests LOAD_PROFILE=small LOAD_AGENT=go
  make load-tests LOAD_PROFILE=medium LOAD_AGENT=go
  make load-tests LOAD_PROFILE=medium
  make load-tests LOAD_PROFILE=large LOAD_AGENT=go
  ```

  Expected: each reports `9 of 9 scenarios passed`. A failure is reported to the user with its cause. If the cause is
  the agent, its fix gets a test in `go/agent` first, and the profiles run again.

- [ ] **Step 2: Write the docs**

  - `docs/TESTING.md` gets `LOAD_AGENT`, the settings it refuses, the leak gate in the No Leaks row, the Go farm and its
    tests, and a Measured with the Go Agent section: a table of the four Go runs with the rows the macOS one has, then
    medium's Go and JVM runs side by side, p99, ceiling, and the farms' cores included. It says the Go farm's paths are
    handlers where the JVM's payload and concurrency ones are HTTP targets, so those rows don't compare.
  - `AGENTS.md` gets the farm in the Go agent's section, that its `testdata` pins it to `FarmCommand` and `FarmTargets`,
    and `LOAD_AGENT` in the load harness's paragraph.

- [ ] **Step 3: Run every check**

  ```bash
  make go-check go-conformance
  ./gradlew detekt lintKotlinMain lintKotlinTest
  ./gradlew build -x test
  ./gradlew unitTest --rerun
  make codescene
  ```

  Expected: all pass.

- [ ] **Step 4: Hand it over**

  Give the user the results and the diff, and ask before committing or opening the pull request to `develop`. Its title
  is "Run the load harness with the Go agent". `go/v0.1.0` waits for it to merge.
