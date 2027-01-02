# Testing Guide

This document describes the test suite structure and how to run tests for the prometheus-proxy project.

## Running Tests

```bash
# Run all checks (lint + tests), rerunning the tests even when nothing they read changed
./gradlew check unitTest --rerun harnessTest --rerun

# Run all tests only: the harness specs and the rest, in two JVMs at once (see below)
./gradlew test

# Run specific test class
./gradlew test --tests "ProxyServiceImplTest"

# Run one spec outside the harness, or the harness specs alone, in their partition's JVM
./gradlew unitTest --tests "io.prometheus.misc.TestingGuideTest"
./gradlew harnessTest

# Run a single test method
./gradlew test --tests "io.prometheus.proxy.ProxyServiceImplTest.someTestMethod"

# Run tests matching a pattern
./gradlew test --tests "*PathManager*"

# Run tests with coverage report
./gradlew koverHtmlReport
```

A run of every spec splits them between two Test tasks that Gradle runs at the same time, each in a JVM of its own:
`harnessTest`, the specs in `harness/`, which bind fixed ports (`TestPorts`' `HARNESS_*` ports and their own) and so
run one at a time, and `unitTest`, all the others. `test` runs only those two, so `./gradlew test`, `check`, `build`,
and the Kover tasks still run every spec; each task's reports are under `build/reports/tests/<task>` and
`build/test-results/<task>`. A spec that starts a proxy and an agent through `HarnessSetup` or `TestUtils`, or binds a
`HARNESS_*` port, belongs in `harness/`, which `TestPortsTest` checks, or it could collide with a harness spec running
alongside it. A run that names specs with `--tests`, IntelliJ's among them, or excludes `test` with `-x test`, isn't
split: `test` runs the specs it names in one JVM, as before, whether the command line gives `--tests X` or
`--tests=X`. Either partition can still be named, filtered or not: `./gradlew unitTest --tests …` runs only the specs
it names outside the harness. Only the harness JVM takes a harness profile's heap (`-PharnessConfig`); `unitTest` keeps
1g, since only the harness specs read the profile. To recompute coverage from the last run without rerunning it,
exclude both partitions: `./gradlew koverVerify koverVerifyPerClass -x unitTest -x harnessTest`.

### Runs in Two Checkouts

Two checkouts on one machine, such as the main one and a worktree, take turns: at once, their runs would bind the same
fixed ports and fail each other's specs with `Address already in use`. Each `Test` task holds a lock the checkouts share
while it runs (`TestRunLocks` in `build.gradle.kts`), and one that has to wait names the run it waits for:

```
:harnessTest is waiting for :harnessTest in /Users/me/prometheus-proxy (Gradle pid 34888, started 22:01), which uses the same ports
```

`harnessTest`, `unitTest`, each subproject's tests, the Lincheck specs, and the load harness each have a lock of their
own. A `test` run that names specs takes the lock of the partition they're in, or both when a pattern such as
`*PathManager*` could match either. The container specs take none, and neither does a task that's up to date. A run
gives up after 20 minutes; stop the one it names if that hangs.

The locks are the operating system's, on files in `~/.gradle/prometheus-proxy-tests`, held by the Gradle process, so
they're free once it's gone, even killed: there's never one to clear. Don't delete the files, which would let two runs
each lock a copy. A checkout from before the locks takes none, so its runs can still collide with another's.

### Test Inputs

Gradle reruns a `Test` task when its classpath changes, not when a file its specs open does, so the files the specs
read are inputs of the tasks that run them (`testConfigFiles()` and `checkedFiles()` in `build.gradle.kts`). Without
them, a change that edited only a workflow, the `Makefile`, or this document passed on the result of the run before
it, up to date, or from the build cache after a clean. Every `Test` task takes the configs in `config/test-configs`
and the certificates in `testing`. `unitTest` (and `test`) also takes what the specs that check the docs, CI, and demos
read: the top-level `Makefile`, `README.md`, `AGENTS.md`, changelogs, `llms.txt`, `gradle.properties`,
`settings.gradle.kts`, the build scripts (`build.gradle.kts` and both subprojects'), the version catalog
(`gradle/libs.versions.toml`), and the Gradle wrapper's properties; `config/config.conf`; the publishing-release skill
(`.claude/skills/publishing-release/SKILL.md`); `.github`; `docs` (not the code and test reviews); the docs site's
pages and `zensical.toml`; `demos` (not what a demo's build, its Python, or `demo.sh` writes); `plugins` (not the
evals' results, which `make llm-evals` writes); `charts`; `examples`, `nginx`, `etc`, `grafana`, `bin`, `logback`,
and `src/shadow/resources`; the Lean models in `specs/lean` (not Lake's build files); and the text of the sources, main
and test, both subprojects', the Go agent's (`go`, with its `README.md`, `go.mod`, and `testdata`), and the Rust agent's
(`rust`'s `src` and `examples`, with its `README.md` and `Cargo.toml`) included, and of the docs site's snippet files
beside the test sources. An edit to any of them reruns `unitTest`, but not the harness specs. A run with `-PconformanceAgent` always
runs the harness specs it names, since Gradle can't see what that program is built from. A spec that reads a file
outside those needs it added there; `ReleaseCheckTest` fails on a file `make release-check` reads that isn't.

### Test Environment

Every `Test` task, the subprojects' too, runs without the variables an agent or a proxy reads: those of `EnvVars`, the
ones `fromEnvironment()` reads (`EnvironmentSetting`), and `HTTPS_PROXY` and `NO_PROXY` (`HttpProxyVariable`). The
options read `EnvVars` ahead of a config, so one set by a developer's shell or `.env` failed the specs that check what a
config gives. They run without the variables the `Makefile` sets with `?=` too, and without make's `MAKEFLAGS`: make
passes a variable given on its command line on to all it runs, in both, so `make release RELEASE_BRANCH=master` failed
the specs that run `make` themselves. The build takes the names from the enums' sources and the `Makefile`, and removes
them as each task starts (`configureTestEnvironment` in `build.gradle.kts`); `EnvVarsTest` checks it removed them all.
Any other variable a `.env` sets still reaches the tests, and the `JavaExec` tasks get every one. A test that needs one
of these variables gives the options a lookup, or runs a JVM of its own.

### Make Targets

```bash
make tests            # All checks (lint + tests), rerunning the tests; the container tests are SKIPPED
make medium-tests     # `make tests` with the MEDIUM harness profile (a load run; the default is MINI, as in CI)
make xxl-tests        # `make tests` with the XXLARGE harness profile (heaviest; 16g for the harness JVM)
make nh-tests         # Every spec outside the harness (`./gradlew unitTest`)
make ip-tests         # In-process integration tests only
make netty-tests      # Netty integration tests only
make tls-tests        # TLS integration tests only
make lincheck-tests   # Lincheck concurrency tests only (left out of every other target but all-tests)
make llm-evals        # The skill's coding-agent evals, with and without it (runs Claude Code at a cost; not run by CI
                      #   or `make all-tests`)
make llm-evals-check  # Compile and check what the newest eval pass wrote (needs mvn and Docker; not run by CI
                      #   or `make all-tests`)
make js-check         # Check the syntax of the dashboards' scripts with node (CI's build job runs it too)
make js-tests         # Run the dashboards' scripts in jsdom with node's test runner (src/test/js; CI's build job
                      #   runs it too; needs npm)
make tla-checks       # Model-check the TLA+ specs in specs/tla with their quick configs, as CI does
make tla-checks-full  # The quick TLA+ checks plus the slower reconnect config
make lean-checks      # Check the Lean proofs in specs/lean (needs elan; not run by CI)
make container-tests  # Full Testcontainers end-to-end suite (needs Docker)
make scaling-tests    # Parameter-driven scaling container test only (needs Docker)
make load-tests       # The load harness, which proves the proxy and agents scale (LOAD_PROFILE=smoke|small|medium|
                      #   large; LOAD_AGENT=go or rust for the Go or Rust agent, which needs Go or Rust; see Load
                      #   Tests below; not run by CI or `make all-tests`)
make all-tests        # Full suite: `make tests` + `make lincheck-tests` + `make container-tests` +
                      #   `make tla-checks-full` + `make lean-checks` (container-tests already includes
                      #   ContainersScalingTest's default table)
make consumer-check   # Publish to the local Maven repository at a throwaway -consumer-check-SNAPSHOT
                      #   version, then build etc/consumer-check, a Maven project that embeds the agent
                      #   (see below); needs mvn
make spring-boot-demo-check     # Build and test the Spring Boot demo's roastery against the same artifact,
                                #   at Spring Boot's versions (CI's consumer-check job); needs mvn
make ktor-demo-check  # Build the Ktor demo's coffee shop against this checkout (CI's consumer-check job)
make plain-kotlin-demo-check    # Build the plain Kotlin demo's oven against this checkout (CI's consumer-check job)
make go-check         # The Go agent (go/): gofmt, vet, its tests with the race detector, and that its protobuf
                      #   messages are those of the proxy's proto, which `make go-proto` regenerates; needs Go
make go-demo-check    # The Go demo's truck (demos/go/app), against this checkout's agent: gofmt, vet, and its
                      #   tests with the race detector (CI's go job); needs Go
make go-conformance   # AgentConformanceTest with the Go agent in place of the JVM's; needs Go
make rust-check       # The Rust agent (rust/), with its default features and with all: rustfmt, clippy (with its
                      #   ring feature alone too), its tests and docs, the examples the docs show, its package, and
                      #   that its protobuf messages are those of the proxy's proto, which `make rust-proto`
                      #   regenerates; needs Rust, through rustup
make rust-demo-check  # The Rust demo's vending machine (demos/rust/app), against this checkout's agent: rustfmt,
                      #   clippy, and its tests (CI's rust job); needs Rust
make rust-conformance # AgentConformanceTest with the Rust agent in place of the JVM's; needs Rust
make ci               # The CI workflow's jobs, run in turn: the Go agent (`make go-check` and
                      #   `make go-conformance`) and the Go demo's truck (`make go-demo-check`), the Rust agent
                      #   (`make rust-check` and `make rust-conformance`) and the Rust demo's vending machine
                      #   (`make rust-demo-check`), TLA+, alerting
                      #   rules (`make check-rules`), Helm charts (`make helm-lint`), the docs site
                      #   (`make build-site`), the consumer check and the demos built against it, and the build job
                      #   (`make ci-build`: the scripts' syntax check and tests, MINI tests + coverage floors);
                      #   needs Docker, Go, and Rust
make helm-smoke       # Install the Helm charts into a kind cluster of its own with this checkout's images, and
                      #   scrape through them, as CI's helm-smoke job does; needs Docker, kind, kubectl, and Helm
make pre-merge        # `make ci` + `make container-tests` + `make helm-smoke`, every job the repository owner's own
                      #   pull requests into develop skip but the image scan, for a change that needs them before its
                      #   merge; needs what those three need
```

The suite builds its proxy and agent images under stable tags, so runs reuse them and a clean run now
leaves nothing behind. They were previously built under a random tag that Testcontainers' shutdown hook
deleted on exit — which is what stranded the bytes, since dropping the tag orphans the image content as a
dangling ~591MB layer set that nothing prunes. A killed or timed-out run still leaks its containers,
networks and any random tags, because that hook never fires. Two targets reclaim that disk:

```bash
make docker-clean-dry  # Preview what would be reclaimed; removes nothing
make docker-clean      # Reclaim it (ARGS="--all" also prunes the build cache, base and built images)
```

`docker-clean` keeps the suite's own images by default so runs stay warm; pass `ARGS="--built"` to remove
them and force a cold rebuild. It refuses to run while a test run is in flight, since removing those
images would break it. It matches only Testcontainers' own images, labels and dangling images, so
unrelated images on the host are unreachable from its selectors — see the comment block in
`bin/docker-clean-tests.sh`.

#### Scaling Presets

For dev/stress work there are curated presets that each delegate to `scaling-tests` with a `SCALE_*` combo that
hammers a different part of the system. They are **not** run by `all-tests` or CI:

```bash
make scaling-paths         # 2000 paths across 4 agents (routing-table stress)
make scaling-agents        # 40 agents x 2 endpoints (gRPC connection stress)
make scaling-payload       # 16 paths x 50k series (chunking/gzip stress)
make scaling-consolidated  # 25-agent consolidated fan-out (response-merge stress)
make scaling-concurrency   # 1800 paths, 150 concurrent (scrape-correlation stress)
make scaling-soak          # every dimension at once (broad mixed-load soak)
make all-scaling           # run all of the presets above in sequence
```

Container count is roughly `2*agents + 2*consolidated + 1`, so many-agents presets stress Docker/the host
while many-endpoints presets stress the proxy cheaply.

The container tests (`io.prometheus.containers.*`) are gated on `RUN_CONTAINER_TESTS=true` and
need Docker, so a plain `make tests` / `./gradlew check` registers each spec as a SKIPPED placeholder. Use
`make container-tests` to run the whole suite on its own, `make scaling-tests` for just the scaling spec, or
`make all-tests` to run everything in one shot.

The Lincheck specs (`*LincheckTest`) explore thread interleavings and together take several minutes, so they carry the
Kotest `Lincheck` tag (`common/Lincheck.kt`), and the `Test` task's default tag expression, `!Lincheck & !Load`, leaves
them out of `./gradlew test`, `make tests`, and the CI build, as it leaves out the load harness (`Load`, in
`common/Load.kt`; see Load Tests below). `make lincheck-tests` runs them (`-PkotestTags=Lincheck`), and so do `make
all-tests` and the manual **Lincheck** workflow in GitHub Actions; tag any new Lincheck spec the same way. The TLA+
specs are not tests but models of the design, checked by `make tla-checks`, which CI runs on each push to `develop`;
`specs/tla/README.md` describes them. The Lean proofs in `specs/lean`, that these functions (the auth path glob matcher,
the dashboards' client address, the relay's message packing, its activity feed, and its path rows, the path map's index
and charges, the login's return page and its limit on wrong logins, a consolidated path's merge, the startup check of
the auth path patterns and the check that uses them, the warnings throttle, the metric filter, and the proxy's path
counts and budgets) do what their KDocs say for every input, are checked by `make lean-checks`, which needs elan and
which `make all-tests` runs but CI doesn't; `LeanModelTest` keeps each model's copies of the Kotlin in step with the
source. `specs/lean/README.md` describes them.

Keep MockK out of the Lincheck specs. To mock a final class, MockK rewrites the bytecode of that class and its
superclasses, `Object`'s methods included, for the rest of the JVM, and routes every `equals()` and exception
constructor through a lookup keyed by identity hash code. Every spec that runs after it in the same JVM then behaves
differently when Lincheck replays an interleaving to record its trace, and Lincheck fails with
`IllegalStateException: Non-determinism found` instead of a result. That is how `AgentContextLincheckTest` failed
now and then under `make lincheck-tests` while passing on its own, until `HttpClientCacheLincheckTest`, which ran
before it, swapped its MockK clients for real ones on a recording engine. If "Non-determinism found" comes back,
look in the trace for something the replay can't reproduce -- MockK's `JvmMockKProxyAdvice` was the tell -- rather
than rerunning. Treat any other Lincheck failure -- `Validation function ... has failed`, `Invalid execution
results`, or `The execution has hung` on its own -- as a finding: read the reported interleaving before rerunning
anything. Two were real bugs, the `agent_backlog_full` mislabel and the HTTP client leak fixed in 4.1.0; others were
the harness itself, such as a log statement or a suspending `Mutex` wait that Lincheck mistook for a hang, and the
comments in the specs record each of those. Don't make the specs retry on failure, which could one day hide a real
one.

The `make scaling-tests` target forwards any `SCALE_*` environment variables to the test, so the scaling
inputs can be tuned without recompiling — for example:

```bash
make scaling-tests SCALE_AGENTS=10 SCALE_ENDPOINTS_PER_AGENT=20 SCALE_CONSOLIDATED_AGENTS=3 \
                   SCALE_SERIES_PER_ENDPOINT=2000 SCALE_CONCURRENT=true
```

Large runs hold many scrape bodies in memory at once. The forked test JVM defaults to a 1g heap; raise it with
`TEST_MAX_HEAP_SIZE` (or `-PtestMaxHeapSize`), and cap the number of in-flight verification coroutines with
`SCALE_CONCURRENCY_LIMIT` so memory stays bounded even at high path counts:

```bash
make scaling-tests SCALE_AGENTS=100 SCALE_ENDPOINTS_PER_AGENT=200 SCALE_SERIES_PER_ENDPOINT=5000 \
                   SCALE_CONCURRENT=true SCALE_CONCURRENCY_LIMIT=64 TEST_MAX_HEAP_SIZE=8g
```

## Frameworks and Libraries

- **Kotest** (StringSpec style) — primary test framework with JUnit 5 runner
- **Kotest matchers** — assertions (`shouldBe`, `shouldNotBeNull`, `shouldContain`, etc.)
- **MockK** — mocking library (`mockk`, `every`, `verify`)
- **Lincheck** — concurrency testing by model checking and stress (`*LincheckTest`, run by `make lincheck-tests`)
- **Kotlin Coroutines** — async and concurrency testing (suspending test bodies)
- **Ktor** (client & server) — HTTP testing utilities
- **gRPC in-process transport** — integration tests without network I/O
- **Kover** — code coverage
- **jsdom** and **Node's test runner** — the dashboards' scripts run in a browser's document under Node
  (`src/test/js`, `make js-tests`; see Dashboard Script Tests below)

## Test Structure

Tests are located in `src/test/kotlin/io/prometheus/` and organized by component:

```
src/test/kotlin/io/prometheus/
├── agent/          # Agent component tests
│   ├── dashboard/  # Agent dashboard tests
│   ├── discovery/  # Path-discovery tests
│   └── filter/     # Metric-filter tests
├── common/         # Shared utility and metrics tests, plus the test-only support most specs share
│   └── dashboard/  # What both dashboards share: server, login, sessions, theme, Settings
├── proxy/          # Proxy component tests
│   └── dashboard/  # Dashboard renderer tests and fixtures
├── misc/           # Cross-cutting tests (config classes, options, packaging, CI, the docs' names)
├── harness/        # Integration tests: real proxy + agent, in-process or over Netty; scale configs
│   └── support/    # Harness infrastructure (setup, the standard suite)
└── containers/     # Testcontainers end-to-end tests, gated on RUN_CONTAINER_TESTS
    └── support/    # Container factories and the loopback port-binding hook
```

Directories rather than filenames on purpose: a file-by-file listing here duplicates the Test Categories
section below and rots on the next added spec, which is how this document came to be missing eighteen of
them at once. The categories below name every spec and say what it pins, which is upkeep that buys
something, and `misc/TestingGuideTest` fails the build when a spec isn't named in its package's section or a
support file isn't named at all.

Outside `io/prometheus/`, `src/test/kotlin/website/` and `src/test/java/website/` hold the docs site's code
snippets, which `website/prometheus-proxy/zensical.toml` resolves by file name. Most are `.txt` files of marked
regions; **EmbeddedAgentKotlinExample** and **EmbeddedAgentJavaExample** are the embedded-agent examples on the
Embedded Agent page, and **EmbeddedAgentConfigKotlinExample** and **EmbeddedAgentConfigJavaExample** the ones that
start an agent from an in-memory config, on that page and the Cloud Platforms page, compiled with the tests so that a
change to `Agent.startAsyncAgent()` that breaks them fails the build. **EmbeddedAgentSourceKotlinExample** and
**EmbeddedAgentSourceJavaExample** are a worker that has the agent serve a registry and the agent's own metrics
in-process, on the Embedded Agent page; `MetricsSourceTest` runs both. **PlainKotlinDemoJavaExample** is the plain
Kotlin demo's oven's `main` in Java, the Plain Kotlin Demo page's Java tab, which is compiled, not run: its oven and
queue are stand-ins. **EmbeddedAgentShutdownKotlinExample** and **EmbeddedAgentShutdownJavaExample** are a program that
runs until it's stopped, with the shutdown hook that ends its work before `use` stops the agent, on the Embedded Agent
page; they're compiled, not run, since a test can't send its JVM a SIGTERM, and their worker is a stand-in.
**KtorHostExample**, in `src/test/kotlin/hosts/`, is the Cloud Platforms page's Ktor module that starts and stops the
agent; it lives outside `website/` because it needs a Ktor server, which the build below doesn't give a host.

The tests compile those examples against the project's own classpath, which a build that embeds the agent doesn't
get: it gets what the published POM gives it, resolved by its own build tool. `make consumer-check`, which CI's
`consumer-check` job runs, covers that. It publishes this checkout to the local Maven repository and has
`etc/consumer-check/check.sh` build `etc/consumer-check`, a Maven project that depends on that artifact alone, so the
resolution checks and the examples' compile see what an application that depends only on the agent gets. The check
fails unless the examples compile there (a public type's supertype at runtime scope broke the Java one, and the
`PrometheusRegistry` the builder's `source()` takes has to be at compile scope), Maven resolves Jackson, every
netty-tcnative native, Netty, gRPC, protobuf, kotlin-reflect, and every module of the Prometheus Java client at the
versions `gradle/libs.versions.toml` pins, the registry model and the text formats among them, the POM names every
module of gRPC and Netty, no WebJar is resolved, which would take the place of the app's own, Logback isn't resolved,
for the agent alone, a Ktor app with the Ktor plugin, or a Spring Boot app with the starter (each would displace the host
application's own SLF4J provider), and no jar on the classpath carries a `logback.xml`, which would replace the host
application's logging config. For the Ktor app, it also fails unless every Ktor module resolves at the catalog's
version (the agent runs Ktor itself) and the Ktor Plugin page's examples compile.

Two more projects there have versions of their own of what the agent brings, as an app that had its libraries before
the agent does. `older-libraries` is a Maven app that lists Micrometer 1.16, OkHttp 5, and the oldest protobuf-java the
agent runs on before the agent, so Maven takes theirs. The check builds and runs it: Micrometer's registry and OkHttp
have to go on working, and the agent has to start. `older-ktor` is a Gradle app on Ktor 3.3 with the agent, or with the
Ktor plugin, each of which has to raise every Ktor module to the agent's version.

## Test Categories

### Unit Tests — Agent (`agent/`)

- **AgentTest** — Agent main class lifecycle, heartbeats, reconnection, scrape request processing; when one connection
  task ends, the others are cancelled, so an idle read stream cannot hold a dead connection open, and so is one launched
  once the connection has ended; and a gRPC shutdown
  that throws (a MockK constructor mock) still stops the admin and metrics servers and closes the client cache; and a
  scrape result is counted under its type, in the agent's own series, unless the proxy's dashboard asked for its
  scrape, which `agent_dashboard_scrapes_total` counts instead; a scrape counted under its type, none for a blank type,
  and nothing for an agent that doesn't collect its metrics; `metrics { }` running its block for an agent that serves
  its metrics at a proxy path with no metrics port; `startTimer` timing a scrape only for an agent that collects its
  metrics, building none for one that doesn't; an unexpected failure the run loop catches logged escaped, a stack
  trace's messages too, and one with no message, a JVM `Error` or another, named by its class alone; a connection task's
  JVM `Error` failing the connection's scope, which stops the agent, rather than ending the connection quietly; a
  connection's results it can't send counted as dropped, and its room for as many scrape requests as a proxy has in
  flight by default, and for the most an `Int` holds when twice the unhealthy backlog is past that; `stop()` keeping an
  interrupted caller's flag, with no WARN that the channel failed to shut down; a connect or registration the
  agent's stop cuts short, its stub's call failing once the agent stops, logged at no WARN and counted in no
  `agent_connect_count_total` (a MockK constructor mock of `AgentMetrics`); and `processScrapeRequests` itself, fed
  through a connection's channel, running at most `maxConcurrentHttpClients` scrapes and taking no more requests
  meanwhile, keeping in the backlog only the requests that wait, the one it holds among them, and none once the
  connection ends, and throwing a failed scrape's failure once each scrape has given back its permit; and the
  client cache's size, which `agent_client_cache_size` reads, read without waiting for the cache's mutex
- **AgentStartupTest** — a start that fails or takes too long releases what the agent opened: a dashboard that fails
  to start, on a port the spec holds, stops the admin, metrics, and Zipkin services and removes the JVM shutdown hook,
  through `startSync()` and through `startAsyncAgent(Config)`, and a release step that throws (a MockK constructor
  mock) is attached to the failure while the rest still run; and a start that times out, its dashboard's start held
  by a MockK constructor mock, throws at once, then stops without connecting as soon as its startup ends; and an
  embedded agent's service thread a daemon, which can't keep its host's JVM up, even in a start that never ends, and a
  directly started agent's not
- **AgentLauncherTest** — the agent JAR's `Main-Class`, run up to `Agent.startStandalone` (a MockK object mock): it
  turns on gRPC's Happy Eyeballs, and leaves it as the user has set it; and, in JVMs of their own, as Java reads the
  time once, the JVM and gRPC forget an address after 2 seconds on a Docker network, keep their 30 with any other DNS
  server, and keep a time the user has set in any of the three places; and the agent is told when they forget one soon
- **AgentGrpcServiceTest** — gRPC service: scrape request/response streaming, heartbeats, registration, error handling;
  the proxy endpoint each spec gives (one table); the channel's keepalive settings applied to its builder (the block
  `GrpcDsl.channel` is given, caught with a MockK object mock), and none left at -1; the agent's token sent to an
  in-process proxy, whose interceptor records it, with the transport filter disabled or not, and no token header
  without one; the registration's agent name, consolidation, endpoint list, and the endpoint in use after a failover;
  a connect counted once the proxy registered the agent, a refused registration as rejected; a failed connect named by
  its last cause in the log, the dashboard, and the activity feed; a proxy whose name has an underscore connected to,
  and logged by that name; an address that never answers given up on within a
  third of the connect call's deadline, and, with gRPC's Happy Eyeballs on, one that takes the connection and says
  nothing not holding up the name's other address, where a proxy answers, nor a second address that comes up once the
  agent has its ID ending its connection, though one that takes no more calls is still given up; with one endpoint, a
  proxy that said nothing dialed again once two connects have timed out, or once connects have failed for a minute with
  every address down, whether or not another address keeps refusing, with one WARN and one line in the feed for an
  outage of several minutes, and an attempt going on from the address the last one got to; each endpoint advance and
  each heartbeat sent counted, by outcome; a scrape request's wait for its scrape recorded, not a dashboard's; each
  message of a result noted as sent as gRPC takes it, but no keepalive; and a
  result counted as sent once a writer takes it, and as dropped when the stream fails first, the results the producer
  hadn't forwarded included, and those queued for a stream that failed before reading any, with no ERROR logged when the
  other writer is the one that failed; a result of a scrape the proxy's dashboard asked for, sent whole, gzipped, or in
  chunks, or dropped, counted under no type; a response stream's failure noted as what ended the connection, and a
  stream the proxy ends with an answer ending it too; a JVM `Error` in a heartbeat or a response stream propagated, not
  taken for a transient failure; each stream the proxy sends on, for requests, path notices, and the relay, failed once
  it has been quiet a minute longer than the proxy's keepalive interval, in virtual time, and never without one; a
  failed heartbeat logged with its exception's message escaped, or its class alone without one; a connect, registration,
  heartbeat, or response stream the agent's stop cuts short logged at DEBUG, with no WARN, kept as no failed connect,
  counted as no heartbeat, and not noted as what ended the connection; a connect after failed ones dialing an in-process
  proxy started meanwhile at once, rather than waiting out gRPC's backoff, and the channel's backoff reset only after a
  failed connect; a call its connection no longer takes (an in-process server's
  `shutdown()`, which lets its open streams go on) going out on no other, with the connection ended, for that reason,
  one INFO line, and no heartbeat counted, but on another with the transport filter disabled, or for a connect after a
  failed one; a connection retired so as the agent registers a failed connect, for that reason in the log, the
  dashboard, and the feed; channel shutdown, which waits for the channel through an interrupt and keeps it, and logs a
  WARN when the channel (a MockK mock) doesn't terminate in time; a reconnect after one whose channel couldn't be built
  (`GrpcDsl.channel` throwing once) building one that reaches an in-process proxy;
  with Zipkin on, the channel is built before `zipkinReporterService` is assigned, and every channel a reconnect builds
  traces through one `Tracing`; a repeated connect failure logs one WARN, compared by gRPC status code (or class),
  including against a port that accepts TCP but never answers HTTP/2, and one more when the cause under it changes, each
  cause once and five at most every 10 minutes, though it goes back and forth, between a timeout and a refused
  connection too, or differs every time, and the cause in the activity feed with no URL's password; a connect the proxy
  refuses with
  `RESOURCE_EXHAUSTED` is a failed connect, which the agent retries; each result is counted under its type (non-gzipped,
  gzipped, chunked, or dropped) through `Agent.updateScrapeResultCounter`; and for the activity feed, a connect
  recorded, and a failure only when it is new or changes, and failing over from the primary and back recorded, but
  cycling on through the backups not; a failure recorded again after a connect elsewhere, as after a failback to a
  primary still down; and a failure whose status runs on, as nginx's 504 page does, shown as its first line; a connect
  the proxy refuses with `UNAUTHENTICATED` logged at ERROR, without a stack trace, saying the proxy refused the agent's
  token, or that it sends none, and naming where the token is set, its repeats at DEBUG, again at ERROR every 10 minutes,
  and after a connect since or once the proxy was down in between, when the activity feed records it once more; and a
  connect whose registration the proxy
  refuses kept as the endpoint's failure until a registration succeeds, which counts as the connect, in the activity
  feed with its attempt's held lines when it's news and without them when it repeats, by step, though each refusal names
  a new agent ID, and logged at WARN once, without a stack trace, its repeats at DEBUG; and for the dashboard relay,
  registration offering it while the agent shows on the proxy, the proxy's grant noted afresh at each registration, none
  after a refused one, and turning the scrape history's recording on, the relay's streams on the connection's stub, and
  its write keepalive the proxy's interval
- **AgentRefusedConnectTest** — an agent whose proxy, a stand-in served in-process, takes its connects and refuses
  its registration, then every static path, then neither: its activity feed shows the connect and the failure once per
  reason, not on every retry, and the connect and the registered path once it recovers
- **AgentGrpcStreamRetentionTest** — a chunk the proxy has read is no longer reachable while the agent's chunked
  stream stays open, checked with weak references after 2 MiB of 1 KiB chunks. Over Netty, gRPC's retry buffer
  commits past its 1 MiB per-RPC limit and lets go; over the in-process transport, which reports no message sizes,
  it never committed, so the agent kept every chunk until it builds an in-process channel without retry (November
  #43, found while fixing #41)
- **AgentHttpServiceTest** — HTTP service: scraping endpoints, compression support, response handling, timeout behavior;
  a scrape's wait for its turn counted against its client's timeout, though not against the agent's alone, and one whose
  wait used it up answered 408 without asking the target;
  protobuf asked of a target only for a proxy that can carry it, and a filtered path's target offered only the formats
  a filter reads, in UTF-8, with metric names as they are or with underscores, and no denied family given by one that
  answers in the charset it's asked for; such a body sent gzipped, byte for byte, however small, filtered whether or not
  it was asked for, with its bytes counted and no lines, and failing the scrape when its filter can't read it; a
  scrape's `debug` query parameter left out of what a filtered path's target is sent and
  the agent logs, with the rest of the query, an unfiltered path's, and a `debug` in the configured URL as they came, a
  malformed escape treated as on an unfiltered path, and no denied family given by a target that serves the Prometheus
  Java client's scrape handler, whatever its `debug` asks for; such a target sent only the query parameters its filter
  lets through, and one whose entry has only a list those it names, where an unfiltered path's gets them all;
  a retry of Prometheus's scrape counted and a dashboard's not; a scrape a filter lets through unfiltered counted by
  why, and a filtered path's body that isn't UTF-8 sent filtered, as the proxy decodes it; a target's gzipped body, in
  text or protobuf, unzipped before the filter and the sizes see it, refused past `maxContentLengthMBytes` unzipped, a
  plain one marked with an encoding served as it is, and one the agent can't undo failing the scrape with its encoding
  named; error cases, an exception with no message named by its class alone, with debug on or off, and a failed scrape of
  a URL whose login isn't percent-encoded showing none of it, whatever Ktor made of it, and saying to encode it; no
  login of a target's URL, or of one it redirects to, in Ktor's log lines at TRACE, or in the request line an HTTP proxy
  of the JVM's gets, which has the login as a header; a path it doesn't serve logged cut and escaped; a scrape the
  proxy's dashboard asked for is counted only in `agent_dashboard_scrapes_total`, however it ends, isn't timed, and has
  its results marked, while the same scrape from Prometheus is counted and timed; a path asked for with leading slashes,
  as a proxy older than #416 asks, served and filtered as its key is, with its filter's series under the key; the CIO
  client's requests: in HTTP/1.1 with no upgrade, and to an HTTPS target whose certificate names another host refused
  for its host name, when trusting all as when a trust store vouches for its CA, and for its chain by default; a URL's
  user name alone sent with an empty password, and no login for an empty one; a scrape counted and recorded once,
  however many addresses of its target's name it tried; and a body a target cut short, shorter than
  its Content-Length or a chunked body with no last chunk, from a raw socket, failing the scrape, never counted as a
  success; a target's non-2xx answer, a 413 included, counted as `unsuccessful`, with its code as the reason; retries
  run and cut short at the scrape timeout, and made after a connection dropped before its answer; a redirect followed
  only to its own scheme, host, and port, never another host or scheme on its port, and a same-origin loop five hops
  at most; a URL's credentials sent as Basic auth, percent-encoded ones decoded and others as they are; a path it
  doesn't serve warned about once a minute for each path, and logged at DEBUG in between; a traced fetch's size, gzip,
  and chunk tags, and no span for a scrape the proxy's dashboard asked for; and a scrape that fails, times out, or is
  refused for its size giving back its cached client, which `close()` then closes. Each test's services close after it
  (`opened`), and an unreachable target is `AGENT_HTTP_REFUSED_PORT`
- **AgentHttpServiceDashboardTest** — what the HTTP service keeps for the agent's dashboard: a scrape of a path the agent
  serves recorded in its history with the body's size before and after the filter, a scrape the proxy's dashboard
  asked for marked as one and left out of the filter's counts and metrics, which Prometheus's adds to (MockK), one of a
  path it doesn't serve not recorded, a failure recorded with its reason, and no record built while the history isn't
  recording (MockK); and
  the dashboard's own fetch (`fetchForDashboard`), which returns the filtered body and its size before the filter and
  counts nothing, in the scrape metrics, the filter's counts, or the history (MockK), and says why it failed
- **AgentActivityLogTest** — the agent dashboard's activity feed: newest first and bounded, a burst of like events one
  line, counted and naming its first paths, like events further apart lines of their own, the same event repeated one
  line however long since but never past another, a path repeated counted once, a connect or a disconnect starting a run
  no later event folds back past, a reason from outside cut and escaped, and a change count that every line and fold
  moves, which its changes flow carries; a burst's paths each counted once, those past the sample's too; and a connect
  attempt's held lines reaching the feed only when released, in order, moving the change count once, never when
  discarded, other kinds reaching it meanwhile, and a hold left open released by the next; and a burst's window
  measured on the monotonic clock (`TestTimeSource`), whichever way the wall clock the lines' times read is set
- **ShownFailureTest** — a failure as the agent's dashboard shows it: an exception as its class and the first line of
  its message with text, cut at 200 characters and marked `...`, redacted and escaped, its whole message put through the
  redaction it's given first, and one with no message, or only blank lines, as its class alone; and a reason in the
  proxy's words kept to the longer limit, every line escaped
- **AgentStoppingTest** — `isStopping` and `cutShort`, which every site handling a call's failure asks whether the agent
  itself failed it: a stopping agent's failure logged once at DEBUG with the caller's logger, as what became of the call,
  on one line, its message escaped, and a running agent's (a MockK mock's) left to the caller, logged nowhere; and
  `streamFailed`, a connection task's or stream's failure logged and noted in its connection context (a MockK mock)
  while the agent runs, and only logged at DEBUG as it stops, or gives up a connection that takes no more calls
- **AgentConnectionEndingTest** — how a started agent's connection ends, through a MockK stub, with the run loop's
  reconnect pause held: a JVM `Error` from connecting, or from registering the agent or its paths, stopping the agent
  with it as the failure, without waiting out the reconnect pause; a connection task's failure while the agent runs
  ending the connection, logged under the task's name, and noted as what ended it, which the activity feed's disconnect
  names after the proxy; no scrape request left counted as waiting once a connection has ended; a static path's retry
  that finds its refusal can't clear, with no discovery, ending a connection that serves nothing; and a connection the
  agent has given up live no more before anything closes it
- **AgentScrapeHistoryTest** — each path's last scrapes as the agent saw them: newest first and bounded per path, keyed
  without leading slashes, and past the paths the agent knows and a few gone ones, the path scraped least recently
  dropped; and a record built from the agent's results, with the body's sizes, whether it was gzipped and chunked as
  the gRPC service decides, a failure's reason cut and escaped, and a scrape the proxy's dashboard asked for marked;
  and nothing recorded while recording is off, until it's turned on
- **AgentHttpServiceHeaderTest** — each scrape through one cached client sends its own `Accept` and `Authorization`
  headers, and none it didn't ask for, so a bearer token forwarded for one scrape goes with no other (Bug #11)
- **AgentHttpServiceThreadsTest** — a scrape doesn't wait for the threads that 128 idle HTTP clients of other agents
  hold, with only four of `Dispatchers.IO`'s left free, since each client waits on threads of its own
- **AgentConnectionContextTest** — Connection state, close/drain behavior, concurrent scrape request handling, scrapes
  that finish after the close each finishing with its result dropped; its backlog, each scrape request until its scrape
  starts, and zero once it has closed; the first of its tasks' failures kept as what
  ended it; and what it can't send handed to `onUndeliveredResult`, which the agent counts as dropped, once: each result
  still queued when the producer drops them after a close, one offered after the close, one waiting for room as the
  results are dropped or as its scrape is cancelled, and one the producer takes just as it's cancelled
- **AgentConnectionContextLincheckTest** — Lincheck (tagged `Lincheck`, run by `make lincheck-tests`): the
  connection's scrape-request backlog never goes negative, is the requests queued less those whose scrape started, and
  is zero once the connection closes -- including a queued request `close()` drains and a sender blocked on a full
  channel as it closes -- and no accepted scrape result is lost by the close; and with the unsent results dropped as
  the producer stops, raced against scrapes offering theirs and the producer reading one, every result offered is read
  or handed to `onUndeliveredResult`, once
- **AgentPathManagerTest** — Path registration/unregistration, path lookup, concurrent access; static and discovered
  paths asked for, stale ones unregistered, and taken-over ones reclaimed 16 at once, in virtual time, and a connect's
  first failure thrown alone, at once, with no more paths asked for; a reconcile's edits finished before it asks for new
  paths, which could take their place under a path limit; a reclaim's failure leaving the others in its pass to finish;
  every refusal of a path counted by its cause; a discovered path's repeating registration failure logs one WARN,
  compared by gRPC status code, so timeouts whose descriptions differ only in the elapsed time log one, while a
  rejection for another reason is warned about again; so do a static path's repeating failed retry, until the proxy
  answers in between, and a stale discovered path's repeating failed unregister, until the path returns to the file; a
  static path's retry, a discovered path's registration, or a stale one's unregister that the agent's stop cuts short
  logged at DEBUG alone, with no WARN and no failure kept for the path; a static path whose retries fail in transport
  backs off as a rejected one does, and still registers once the proxy accepts it; a reclaim that fails in transport
  keeps the path taken over, logged at DEBUG alone, its next try twice as far off, and after a reconnect `registerPaths`
  still leaves it to the reclaim; one that fails once the path is free, or after a reconnect, tried again after the
  first wait; a lookup strips a requested path's leading slashes, and only them; and for the activity feed, a path
  registered, refused once with the proxy's reason, and unregistered, static or discovered, paths refused for one cause
  one line, and filters failing open for different reasons apart; and a JVM `Error` in a static path's retry, a
  discovered path's registration or unregister, or a reclaim propagated, not isolated as the path's failure; the reclaim
  loop, parked with nothing taken over, then sleeping until a taken-over path's try is due, woken from each by a notice,
  and taking a freed path back at once; a refused path the proxy says is free, static or discovered, asked for at once
  and only as a reclaim, across a reconnect too, again after the first wait if that fails, and left to an agent that got
  it first, also when the notice comes before the refusal, or before a try that fails in transport, logged as registered
  rather than taken back, forgotten when it leaves the discovery file, also when the notice comes while the reconcile
  unregisters others, and not registered again by a retry pass that began before it was freed, while a notice about a
  path the agent doesn't wait for is ignored; and the reclaim loop returning, which ends the connection, once a reclaim
  refused for a cause that can't clear leaves no static path registered, taken over, or waiting to be retried, with
  discovery off, and running on while one is, or with discovery on, as `registerPaths` keeps a connect at which the
  proxy refuses every static path for good, with discovery on; a lost path asked for only as a reclaim after the proxy
  refused it for good, by the next connection or a discovery edit, and at the proxy it was lost at, or that refused it
  as another agent's with no notice, after another gave it back, but registered as before once that proxy has given it
  back, or once it left the discovery file and returned; such a path still held as the agent returns from another proxy
  logged as refused, not as taken over again, and once it's free, as one the proxy had rejected, not as taken back,
  while one lost to an edit's refusal is logged as a takeover by its notice alone, then as taken back; a path the proxy
  frees while the agent checks whether it serves any, counted as served; a discovery edit the proxy refused leaving no
  failure once it's undone, and tried again when it's made again; a reclaim refused as `INVALID_AGENT` logged once at
  INFO, then at DEBUG, never as given up, and counted; a takeover counted once however often the proxy names its holder,
  at a second proxy too, and again when another agent takes the path once it's free; and the paths waiting, a taken-over
  one as taken over, and a static path the retry task tries again, after a refusal that can clear or a call that failed,
  or a discovered one the reconcile does, as retrying, but not a refusal that can't clear; an `agent.filters` entry's
  `allowedQueryParams` limiting its path's query, with metric name rules or without, an entry with neither changing
  nothing, and the registration's log line naming what an entry gave its path; the debug page's discovered paths, a URL
  with a line break shown escaped on its entry's one line; and the warning of an agent with nothing to serve, its
  settings outside `agent { }` or its embedding app's code adding none, which one with a path, a source, its metrics'
  path, or discovery doesn't get
- **LostPathsTest** — the paths the agent lost to another agent, each until every proxy it was lost at has accepted it,
  or until it's forgotten; and who has each at each proxy, whom a refusal that names no agent leaves as it was
- **PathNoticeGateTest** — a proxy's notice about a path applied at once, but for a path being registered, whose latest
  waits until that's over, even when it throws, and holds up no other path's; which path is being registered, and one
  that is never registered twice at once
- **RetryPacingTest** — the waits between the tries for a refused path: none before the first, then doubling up to the
  longest, each up once its time has passed, and no backoff with a longest wait at or below the retrying loop's interval
- **AgentPathManagerLincheckTest** — Lincheck, stress only (tagged `Lincheck`): static registration, unregistration,
  discovery reconciles, the proxy's notice that a path is free, and the reclaim it makes due race over a real
  in-process gRPC connection; once they finish, the agent's local path map and the proxy's registrations for it agree
  exactly
- **QuietStreamsTest** — a stream from the proxy that goes quiet (`failingOnceQuiet`), in virtual time: the time its
  collector takes over a message not counted, a stream's end or failure passed on, and the messages before a failure
  handed over first
- **AgentOptionsTest** — CLI parsing, defaults at the values `config/config.conf` documents, validation, SSL settings,
  gRPC options; embedded, a setting the options reject, a wrong-typed or unparseable `-D` override included, throws
  `ConfigLoadException`; `PROXY_HOSTNAME` overrides a malformed or blank config endpoint without parsing it, and a blank
  `PROXY_HOSTNAME`, read with `EnvVars.valueIn`, leaves the configured endpoints in place; a trust store set beside
  trusting all warned about as ignored, and not otherwise; and options built from an in-memory config take its settings,
  fall back to the built-in defaults, resolve its substitutions, and take a trusted certificate as PEM text; a client
  cache setting of 0 refused by its config key; the channel's TLS (`usesTls`) from `tls.enabled`, a certificate, or a
  trust collection, and only without it the cleartext token warning, and one that names each endpoint given with
  `https://`, from the config or `--proxy`; the deprecated client timeouts still read, any value, with a warning only
  when the command line, a `-D` property, or the config file sets one; a token's line break at its end dropped, one of
  line breaks alone sending none, and one a gRPC header can't carry refused by its setting, without the token; an empty
  Zipkin service name refused while tracing is on, and taken while it's off, as a blank one is either way; and a proxy's
  address refused with more than a host and a port, its login left out of the endpoints and the log, and its name, or
  the one that overrides it, warned of with TLS when no certificate can be checked for it
- **AgentMetricsProxyPathOptionsTest** — `metricsProxyPath` is none by default, comes from `agent.metrics.proxyPath`
  without a leading slash, with its labels, and `--metrics_proxy_path` takes precedence over it; a path of only a
  slash is rejected, and labels without a path are warned of
- **AgentDashboardWiringTest** — what an agent keeps for its dashboard and a proxy's view of it: the activity feed and
  scrape history while the dashboard is on or `agent.dashboard.showOnProxy` is (the default), neither with both off, the
  history recording from the start only with the dashboard on, the relay only while the agent shows on the proxy, and
  one Scrape now, null with `scrapeNowEnabled` off, the very instance the dashboard and the relay each hold
- **AgentDashboardOptionsTest** — the agent dashboard's options, `agent.dashboard` and the `--dashboard*` flags, which
  the agent resolves as the proxy resolves its own: off by default, on port 8095 apart from the admin port and the
  proxy's, path and host defaults, settable from the command line and read from the agent's config, not the proxy's; an
  out-of-range port, an empty path, a blank host, or a non-positive `maxSessions` or `refreshIntervalSecs` refused while
  it is on, with a `ConfigLoadException`; the login off with the username `admin` until a password is set, then logged
  masked; without one, a warning on every interface that names the agent's settings, and the default host names'
  startup line naming `agent.dashboard.allowedHosts`; a non-positive
  `pathHistorySize` refused while it is on, and logged (`pathHistorySize`, `activityLogSize`); a non-positive
  `refreshIntervalSecs`, `pathHistorySize`, or `activityLogSize` refused with it off while the agent shows on the proxy,
  and unchecked with `showOnProxy` off; and
  `agent.dashboard.trustedProxies` read from the agent's config and logged, an entry that isn't an address or a range
  refused while the dashboard is on, naming the agent's setting, and unchecked while it's off
- **AgentClientInterceptorTest** — gRPC client interceptor that takes the agent's ID from the proxy's headers: its call
  made on the next channel, the ID assigned from the first call's headers, and kept, without cancelling, whatever a
  later call's headers say; a missing, empty, or unusable ID cancelling the call with `INTERNAL`, never assigned
- **AgentTokenClientInterceptorTest** — gRPC client interceptor that attaches the agent token header to outbound calls
- **HttpConnectProxyTest** — the HTTP proxy each endpoint is reached through: `agent.proxy.httpProxy` for every
  endpoint, before `HTTPS_PROXY`, read in either case, which skips this machine, what `NO_PROXY` covers, and what the
  JVM's own settings route; the addresses and login gRPC is told to dial, every address of its name tried in turn, and
  the name looked up again at the next attempt; its URL's forms, and one it can't use refused without quoting it, or for
  `HTTPS_PROXY`, ignored with a warning; the login in no log line or `toString()`, nor the password of one with no
  host, which an embedded agent's settings show only as set; and the one the JVM's settings name for a proxy whose name
  gRPC refuses, with the login of the app's `Authenticator`
- **ProxyChannelTest** — the channel to a proxy whose name gRPC refuses, such as `prom_proxy`: each address of the name
  tried until one answers, and the server told the name; TLS with the certificate checked for
  `agent.tls.overrideAuthority`'s name, and refused for another or for none; the HTTP proxy the JVM's settings name; and
  a name that doesn't resolve failing with why, and looked up again at the next call; and, with class loaders that hide
  the files gRPC finds its providers in, as an app packed into one JAR can lose them, a proxy still reached, and the
  resolver and load balancers the app's gRPC has left as they were
- **NoProxyTest** — what `NO_PROXY` covers, by the table the Go and Rust agents' tests read too
  (`go/agent/testdata/no_proxy.txt`)
- **EndpointFailoverTest** — Proxy endpoint rotation: a failed connect or a rejected registration moves to the next
  endpoint, a dropped registered connection returns to the primary, and whether each case reuses or rebuilds the
  channel; and through a real `AgentGrpcService` with three endpoints, each attempt's channel bound to the endpoint the
  attempt uses
- **AgentMetricsTest** — Prometheus metrics registration and gauge/counter updates; `agent_dashboard_scrapes_total`
  counts under `launch_id` alone, and an agent's series goes when its metrics close while another agent's stays; the
  connection, path, discovery, and dashboard series registered; `agent_build_info`'s launch ID, name, and version; an
  agent's counters with a known set of labels at zero from the start, each scrape type of
  `agent_scrape_request_count_total` and `agent_dashboard_scrapes_total` among them, discovery's and the dashboard's
  only when it has them, `agent_dashboard_refusals_total`'s `origin` and `host` among the dashboard's; the sampled
  gauges reporting the connection, the endpoint, the paths by source, and the dashboard's pages;
  `agent_tls_cert_expiry_timestamp_seconds` with no series without TLS, `trust` for a one-way agent and `cert` too for
  a mutual one, from real agents never started, and a closing agent's series gone while another's stay; and
  AGENTS.md's `PER_LAUNCH` rule for every agent metric, read from the private `COLLECTORS`: each takes `launch_id` as
  its first label, and closing one agent's metrics takes its series from every family while another agent's stay;
  `agent_paths_waiting` with both reasons for every agent, 0 when none waits; the takeover counter at zero for every
  agent and the relay failures' only for one shown on the proxy, both gone at close; `agent_discovery_skipped_entries`
  from a discovery file with an unusable entry, and none without discovery; `agent_dashboard_relay_up` 1 or 0 while
  connected to a proxy that granted the relay, and absent otherwise; `agent_stuck_sources` for an agent with an
  in-process source, and none without one; `agent_scrape_backlog_size` and `agent_client_cache_size` each agent's own;
  and `agent_scrape_request_latency_seconds`'s count and sum for its launch
- **AgentBacklogDriftTest** — the connection's backlog as `readRequestsFromProxy` forwards scrape requests: each
  counted, but not the proxy's keepalive, and none left waiting by one that comes once the connection has closed
- **EachAddressEngineTest** — a target's name with several addresses, which the spec gives it, scraped through the HTTP
  service: the next address dialed once one takes no connection, refused or never answering; each scrape starting with
  the first address, and so back there once it takes connections again, but after one that never answered, with the
  address that did, until that fails or answers with an error, with no login from the URL in the log line of a failed
  connect; a name whose addresses all refuse it, or never answer, failing as one address does, the latter in the 5
  seconds of one; no other address dialed once one has taken the connection, whether it's then reset or its TLS fails;
  two ports of a name, each at another address, scraped at once; each address's connect timeout; and which exceptions
  are a failed connect's. The cases that need `::1` are skipped on a machine without IPv6
- **TargetAddressesTest** — the address of a target's name with a dot, kept for 30 seconds where the JVM has been asked to
  forget one soon, and no name's kept anywhere else: counted from the lookup, nothing kept of one that fails, and an
  answer too late for its scrape kept for a later one
- **TargetCertificatesTest** — what an HTTPS target's certificate must name, scraped over TLS with certificates the
  JDK's `keytool` makes: the URL's host name, its IPv4 address, whatever the address's reverse DNS name, or its IPv6
  address; one with only names of the other kind, or only a common name, refused with a reason that gives what the URL
  needs and what the certificate names, with no login from the URL, and taken by an agent that trusts all; each form of
  name, from mock certificates; the message whole; a certificate the trust store refuses refused for that, and the JVM's
  trust store used when none is given; what each URL asks for, with an HTTP proxy in the JVM's settings or none; and a
  target at an IPv4 address scraped through such an HTTP proxy, its certificate refused unless it names the address
- **TargetEncodingTest** — a target's `Content-Encoding` undone: every member of a gzipped body unzipped
  (`GzipMembers`), whatever its content type and its header's fields, and 200,000 members that hold nothing read without
  a call for each on the stack; a body that isn't encoded, whatever it's marked with, and protobuf marked with an
  encoding other than gzip, back as it is; one in an encoding the agent can't undo, or with any of its gzip members
  damaged or cut short, refused, the encoding named cut and escaped; and the unzipping stopped just past the limit, or
  once the scrape is
- **HttpClientCacheTest** — HTTP client caching with TTL/idle eviction, keyed by auth credentials, whose string masks
  the password, and by what an HTTPS target's certificate has to name; a client evicted while in use left open until
  released, then closed
- **HttpClientCacheCancellationTest** — a scrape cancelled while the client cache is busy still releases its client,
  so eviction or shutdown closes it: its release, on a test dispatcher, waits at the held lock, then finishes
- **HttpClientCacheSweeperTest** — the cache's cleanup sweeper, on a test dispatcher (an injected `sweeperDispatcher`)
  and a test clock: a `close()` that cancels a sweep waiting for the cache's lock logs no ERROR; a sweep that throws is
  logged, and the next still evicts; a client whose close throws doesn't end the sweeper, which evicts the next; and
  an `Error` closing an evicted client ends the sweeper with an ERROR saying expired clients will no longer be evicted
- **HttpClientCacheLincheckTest** — Lincheck, stress only (tagged `Lincheck`): scrapes under three credentials race LRU
  eviction, expiry, and `close()` in a two-client cache, each taking its client in one operation and giving it back in
  a later one, so other threads evict or replace a client in use; no scrape is handed a closed client, no client is
  closed while a scrape uses it, checked as the client closes, and the only open clients are the cached ones, or none
  after `close()`
- **EmbeddedAgentConfigTest** — the builder for an embedded agent's settings, and its `embeddedAgent { }` DSL: each
  method's setting reaches `AgentOptions` as a config file's would, each Kotlin property sets what its method does and
  reads it back, a property set to `null` takes its setting out, and nothing set gives the defaults; `scrapeSelf` and
  `path` percent-encode a username and password into the URL so a password with any character decodes back intact, an
  empty pair means none, and `path` refuses credentials for a URL that has its own, as the agent's parser reads it;
  labels become JSON; `setting()` takes precedence over a method, and takes an empty string as an empty list where the
  schema has a list, at the top or in a list's entry, and as it is elsewhere; `toString()` shows what `setting()` sets
  but not the token, a password, a PEM, or the login in a URL or in a proxy's address, whatever their keys' case, as
  Spring Boot lowercases a key from an environment variable, or hyphens, and shows the value of a key that isn't a
  setting only as set or not, and a setting that holds no secret however it's given; and a blank path, `/` alone, an
  out-of-range port, a blank URL, or a URL with no scheme throws `ConfigLoadException`; `source()` adds an in-process
  path, with or without labels, that reaches the agent's options but not the config tree, shows in `toString()` as
  `in-process`, and fails `start()` when another path or the proxy's rules forbid its path, with a message that names it
  as `source()`'s, not a `pathConfigs` entry; `source()` with a `PrometheusRegistry` serves it through
  `MetricsSource.of`, with or without labels; `fromEnvironment()` sets the proxy, the token, and the certificate from
  the `PROMETHEUS_` variables, read through a lookup a spec gives, trimmed, the authority `prometheus-proxy` without
  `PROMETHEUS_PROXY_AUTHORITY`, a blank or unset variable leaving its setting alone, and a builder method called after
  it taking precedence, and without a lookup reads the process's environment, which a JVM of its own, given all four
  variables, shows; and `agentMetricsAt()` gives an agent built from it, never started, an in-process path served by the
  agent's own metrics source, named as `agent.metrics.proxyPath`'s in a startup message, and its metrics collected with
  their port off; it sets `agent.metrics.proxyPath` and its labels, so it shows in `toString()` and `toConfig()`, an
  agent started from that tree serves it, and it moves when called again; an agent started embedded with it registers
  none of the JVM metric groups in the default registry, even with their `agent.metrics` settings on, where one built
  from the same settings directly does
- **MetricsSourceTest** — a path served by a `MetricsSource`: a registry's read in protobuf when the proxy can carry it,
  without the families the path's filter drops, and in text otherwise; none of those families given in any format,
  however the scrape's `Accept` header asks for names to be escaped, and a filtered path's source asked for them only as
  they are or with underscores, whatever a crafted header holds, where another path's gets the header as it came; a
  filter's `allowedQueryParams` holding for `name[]`;
  scraped in-process in the content type the source names (the text format when it names none, or a source in Java
  returns null), asked in a text format the scrape accepts for the families named with `name[]`, filtered, refused past
  `maxContentLengthMBytes` whether written in arrays or a byte at a time, and when the source swallows the cap's
  exception or wraps it in its own, interrupted at the scrape timeout, failed when the source throws, an `Error` or its
  own cancellation or interrupt included, one with no message, or a blank one, named by its class alone, and logged as a
  failed scrape of `in-process`, not an HTTP request, but a `VirtualMachineError` propagating; every byte kept when it
  writes from several threads at once; read by
  the dashboard's fetch, which counts nothing; a call that ends at the interrupt doesn't count as stuck, so a scrape
  right after it is answered; one that ignores the interrupt times out on time, holds neither another path's source nor
  the service's `close()`, and the source isn't called again until it returns, nor, when overlapping scrapes gave up on
  two calls, which stick by the family each names, until both have; the service's
  `stuckSourceCount` counting such a source while its call is stuck, and not once it returns; and the docs site's
  worker, in Kotlin and in Java, doing its work
- **RegistryMetricsSourceTest** — a `PrometheusRegistry` served in-process (`MetricsSource.of`, from Kotlin and from
  Java): written in the text format, OpenMetrics, or protobuf, as the scrape accepts, and in text for one that prefers
  protobuf when the client's protobuf writer isn't on the classpath, a name outside the legacy character set kept when
  the scrape allows UTF-8 names and written with underscores when it doesn't, and only the families it names; a source
  of the default registry leaving out the agent metrics while an agent collects them, named or not, and serving it all
  while none does (`AgentMetrics.isCollected` false), an app's family with an agent metric's name included, and a source
  of another registry keeping a family with an agent metric's name; and the agent's own metrics, as
  `agent.metrics.proxyPath` (`agentMetricsAt`) serves them: the agent families alone, a counter's, a gauge's, and a
  histogram's series of its launch only, not another agent's in the JVM, only those named, and nothing once its metrics
  are closed; for a standalone agent, the rest of the default registry too, its JVM metrics, named or not, with only its
  own agent series; and a registry's source serving the families the Prometheus client's scrape handler does, for each
  of the app's `io.prometheus.exporter.filter` settings and each name a scrape can ask for, a series' name included,
  with the settings read as the client reads them, which the agent's own source doesn't obey
- **StartIfConfiguredTest** — `EmbeddedAgentConfig.startIfConfigured()`: off, with one INFO line, without a proxy; on
  with the builder's proxy, a `setting()` of the endpoints or the host name, or `PROXY_HOSTNAME`, and off with a blank
  one, the rule the public `namesProxy()` gives too; a start that fails, a checked exception included, returning null,
  logged at ERROR with its cause's message,
  and given to `onFailure` with why and what was thrown, as is one that fails with a `LinkageError`, for a library too
  old for the agent; why read along the cause chain, each message once, with a
  URL's credentials masked; and real failed starts, a key, a certificate, a setting, a wrong-typed token, a duplicate
  path, a dashboard password, and an admin port in use, saying why without the token, a password, or a PEM; a started
  agent's handle stopping it within the builder's stop timeout; and `start()` throwing a failed start's exception and
  telling no `onFailure` handler
- **EnvironmentSettingTest** — a value `fromEnvironment()` read that the agent refuses as it starts: an endpoint it
  can't parse names `PROMETHEUS_PROXY` and `agent.proxy.endpoints`, without a login in it, and a certificate that isn't
  PEM, or PEM with no certificate in it, names `PROMETHEUS_PROXY_CERT` and `agent.tls.trustCertCollectionPem`, with the
  agent's reason and never the certificate, as `start()` throws it and `startIfConfigured()` logs it; a token a gRPC
  header can't carry names `PROMETHEUS_AGENT_TOKEN`, never the token; no other token, and no authority, refused as the
  agent starts; a setting the agent's own variable sets not checked; one set from code after `fromEnvironment()`, by a
  builder method or `setting()`, keeping the agent's own message; a `setting()` before it, of the variable's key or its
  section, shadowing the variable, which then isn't checked; a blank `PROXY_HOSTNAME`, which the agent reads as unset,
  leaving `PROMETHEUS_PROXY` checked; and a JVM `Error` from a check propagating, not taken as the variable's refusal
- **EmbeddedAgentInfoTest** — EmbeddedAgentInfo data class (launchId, agentName storage), and its connection,
  `isConnected` and `proxyEndpoint`, read live from the agent; `isRunning` and `failure`, which tell a running agent
  from one that stopped, and give a failed one's cause only; `shutdown()` with a stop timeout, returning once it's up,
  bounded so one that ignored it fails rather than hangs, and without one, whose stop past the agent's 30 seconds throws
  an unchecked `IllegalStateException`, not Guava's checked `TimeoutException`; `use` stopping the agent after its
  block, and running the block on a null handle; a stop that fails once its timeout is up logged, from the handle's
  daemon `prometheus-agent-shutdown` thread, naming its exception's class and message; and no public fields
- **RequestFailureExceptionTest** — a failure of the agent's own, its message its reason, with no rejection cause;
  and a proxy's refusal (`fromProxy`), its message naming the call and showing the proxy's reason escaped, the reason
  kept whole, with its rejection cause
- **RuntimeLibrariesTest** — the libraries an embedded agent checks before it starts: the versions this JVM has are
  read, and pass; Spring Boot 4.2's pass, and 4.1.1's kotlinx-coroutines, 4.1.0's Prometheus client, and both of 4.0's
  are refused, in one message naming each Spring Boot property to set; every embedded start, `start()`,
  `startAsyncAgent(Config)`, and `startIfConfigured()`, refusing an older kotlinx-coroutines (a MockK object mock of
  what's installed), the last telling its `onFailure` handlers; protobuf-java refused below the protoc the messages are
  generated with, and 3.x, which has no version to read; Spring Boot 4.0.7's Netty refused, and a class path whose
  netty-common is older than its netty-codec-base, or the other way around, as a library listed before the agent leaves
  them, naming the older version; the missing class named where no Netty version is too old, and an older Netty passing
  where gRPC and Netty's own modules load on it, or where a class the check loads no longer exists by its name (each on
  this JVM's class path, less the missing class); a version that can't be read passes; and versions compare by their
  leading dotted numbers, a release candidate as its release
- **SslSettingsTest** — SSL keystore/truststore loading for TLS configuration: a missing file refused, a password
  zeroed after a load that works or fails, and a trust manager factory and an X509 trust manager built from a store
- **TrustAllX509TrustManagerTest** — TrustAllX509TrustManager (dev/test only): any chain trusted, a client's or a
  server's, empty or missing, whatever its auth type, and no CA named as accepted
- **AgentSnapshotTest** (`dashboard/`) — `AgentSnapshot.collect`, from an agent built but never started: connecting to
  the first of its endpoints, with no id, no failure, and no connect yet; a connected agent's connection carrying its
  start and the start's monotonic mark, read from one connection; every configured path pending, sorted, with its URL's
  credentials and query redacted, its name and labels; a path's filter with its rules and nothing dropped; the settings
  it's given, and only whether a token is set; no discovery while it is off; with the dashboard on, each path's recorded
  scrapes, newest first, its strip's runs, and the history's size; with it off, no history, and Scrape now as its
  setting says; and no part of a target's password, whatever ends its URL early, anywhere in what the agent sends the
  proxy, or logs, of a discovery file that doesn't parse
- **AgentDashboardServiceTest** (`dashboard/`) — the agent dashboard's site as the push loop reads it, from an agent
  built but never started: a write to the activity feed one of its changes, which wake the loop, and the feed's count
  at the start not one; and a page's views compared without their message count (`unstamped`), a change of layout,
  path, or search still a change
- **AgentDashboardHtmlTest** (`dashboard/`) — the agent dashboard's markup: a path, a reason, and a URL escaped; a
  refused path's reason and "not until the agent reconnects"; a retry's wait as a countdown, and one already due as the
  next retry; an en dash for missing labels; the empty and gone detail panes; a failing connection's endpoints, each
  with its last error, the one being tried, and "failed over"; the connection's age on the agent's own page from its
  monotonic mark, whichever way the wall clock is set, and on a relayed page from the agent's start, never below zero;
  the title's count of refused and retrying paths and a failing connection; a push's status bar first and stamped, with
  the regions of the page's view alone, each with something to click changed in place; a row's encoded selection URL and
  the script's agent views; a row's last result and history strip, a registered path not scraped yet saying so; the
  detail pane's Recent scrapes, with the body's sizes, gzip, chunking, a failure's reason escaped, and a scrape from the
  proxy's dashboard marked; and the Scrape now button in the pushed detail pane, its result panel outside every push on
  the Paths view alone, and neither with Scrape now off; and the Activity view: newest first, a problem a crit tag and
  news a warn one, a run counted and its paths named, escaped, its search and column guide, filtered with a count, a
  path matched with its slash, its empty state, and its push carrying the table out of band, or not when told; its
  column guide explaining each header in the header's order, after the search and ahead of the table, and in no view's
  push; the Settings view's groups, escaped, none of them on the Connection view, and its push carrying them out of
  band, or not when told; the polite live region on every view's page and in no push; each tab carrying its view's icon,
  a different one for each view; the stored theme applied in the page's head, with the theme button in the bar and in no
  push; and each view's scripts, `bar.js` then `dashboard.js` with a `data-config` that parses to the agent's values
  (`agent`, its base, its views, Paths by default, `paths`),
  at the current version, both deferred in the head, no script in the body, and no inline script but the head's theme
  one, and a page drawn for the proxy loading both at the proxy's base, its config naming the proxy
- **AgentPathListHtmlTest** (`dashboard/`) — the agent dashboard's Paths view list (`AgentPathListHtml`): a row's
  selection link carrying no character reference, whatever the path holds, and, for a filtered list, the list's filter
  as its query, on the agent's own page and a relayed one; at most 500 rows drawn, with how many matched, and the search
  by path, target, or name; the search outside the pushed list; the column guide giving the strip's order as it's drawn;
  a selected path's detail drawn past the last row; and the pushes carrying the list (`agentFrame`): left out while
  unchanged, and sent again once it changes, once the page has sent a message since (`PathTableShown`), or once the page
  comes back to the view
- **AgentSettingsTest** (`dashboard/`) — the agent's Settings view (`AgentSettings`), from an agent built but never
  started: its groups in order; what it resolved, its endpoints, its trust store and TLS files, and its login's
  username; the defaults with nothing configured; with `tls.enabled` and no trust collection, the JVM's trust store as
  the trusted certificates; discovery's file and interval; an embedded agent's own metrics served in-process
  (`agentMetricsAt`) shown as on, at their path, with their port when it's on too, and a standalone agent's, from
  `agent.metrics.proxyPath`, the same way; and no token, password, PEM, or `-D` value anywhere in it
- **AgentScrapeNowTest** (`dashboard/`) — the agent dashboard's Scrape now, its fetch stood in for: a configured path
  scraped at its own URL through its own filter, though not registered, summarized with its sizes before and after
  the filter; a gzipped body unzipped and a path asked for with a leading slash found, but one asked for with two
  refused, registered or not, never scraped as the path without them; a failure's reason; a path the
  agent doesn't know refused without a fetch, shown escaped; a registration's URL beating the config's, and a discovered
  entry's URL serving a path neither holds (a MockK agent); a path at most once a cooldown; at most a few at once; and a
  path served in-process read through its source
- **FileDiscoverySourceTest** (`discovery/`) — Discovery-file parsing: HOCON and JSON, an empty or null `paths`,
  rejection of missing files, malformed files, files with no `paths` key, files nested too deeply for the parser or the
  resolver, and incomplete entries, and HOCON substitution resolution against the file's own values, never an
  environment variable; every kind of `include` failing the read without naming its target; and the entries a read skips
  told to the activity feed once per change
- **PathDiscoveryServiceTest** (`discovery/`) — A failed read reconciles the last good read, so a reconnect registers
  its paths again, and reconciles nothing before the first; a successful read, including an empty one, reconciles the
  desired set; a repeating failure logs one WARN, compared by gRPC status code, or by class and message without one, so
  timeouts whose descriptions differ only in the elapsed time log one, while a different read error is news, and reads
  that each outlast their limit and then fail log one for each of the two; a read's failure told to the activity feed
  when it is new or changes, not while it repeats, and the read that works after it once, the next connection's first
  included; the skipped entries as `/debug` lists them, escaped, with why they were skipped; every reconcile reported
  for the agent's metrics by whether it succeeded; an ordinary exception from the reconcile failing only its tick, which
  is warned about and kept, and the next tick's reconcile going ahead; a JVM `Error` from the read or the reconcile
  propagated, not logged as a failed tick, that of a read which outlasted its limit or its connection too; a read that
  never returns holding up neither the connection's end nor the next one's paths, with no other started beside it; one
  that outlasts its limit used as soon as it ends, and the next given longer; one that ends between two connections read
  again; and the debug page's skipped entries, each path and url escaped on its entry's one line, the url redacted
- **MetricFilterTest** (`filter/`) — Allow/deny filtering: fully anchored regexes, deny winning over allow, whole
  families dropped or kept (HELP/TYPE/UNIT lines, histogram, summary and OpenMetrics series), line endings preserved; a
  counter matched by either of its names, with and without `_total`, in the text format and in OpenMetrics, HELP line
  first or TYPE line first, and an info metric by its `_info` name in both; a family's HELP line with no TYPE line
  judged by its name; a quoted name judged by its name, blanks before it in the braces or not; a body that isn't valid
  UTF-8 filtered as the proxy decodes it, logged once, never told to the activity feed, and saving no bytes when it
  grows; a gzipped body that came as text refused; and why a filter lets a scrape through unfiltered, told once, its
  warning showing the target's content type cut and escaped, and a dashboard's preview that it lets through leaving no
  trace
- **ProtobufFilterTest** (`filter/`) — the same filter on protobuf: a registry of every kind of metric keeps the same
  families in protobuf as in the text format; a kept family's bytes are the target's, unknown fields included; a family
  with no type is a counter, and its fields come in any order; a name past the length limit dropped, and a family with
  neither a name nor metrics, which Prometheus skips; a body that's cut short, malformed, has metrics with no name, or
  is in another encoding throws rather than passing through; a gauge histogram's `_gcount` and `_gsum` go with it, where
  in text a rule drops them alone; and the filter stops when its scrape is cancelled
- **QueryFilterTest** (`filter/`) — which of a scrape's query parameters a filtered path's target is sent: any but
  `debug` and those its URL sets, however either writes a name (encoded, padded, in capitals, or after a `;`), and with
  `allowedQueryParams`, only the names it lists, each whole and in its own case, or none for an empty list, and `debug`
  and the URL's not even then; and neither one hidden behind an encoded `&` in another parameter, as Netdata reads it,
  nor one spelled as PHP reads the URL's; and on a path with a list and no metric filter, a `debug` the list names
- **RelayCodecTest** (`relay/`) — the encoder of the agent's dashboard relay: the header's agent-level parts and its
  absent discovery, a path's registration failure with its remaining retry (-1 for none), filter, and history, enums as
  their names, an unset time as 0, strings cut to 4,096 characters (never mid-surrogate), a path's history cut to its
  newest 100, header and filter lists cut to their first 1,000, the header's send time, and a scrape summary's absent filtered size
- **RelayDifferTest** (`relay/`) — the differ of the agent's dashboard relay: a full state as `start`, path batches under the
  size limit (20,000 paths too), and `end`; a change's header, changed and removed paths, and overflow batches; and the
  activity feed sent as new head lines over a kept tail, its length sent too for a full feed that dropped its oldest
  line, a refolded head line, or whole, and cut to fit a message, and left to the next change, never cut for good, when
  removed paths crowd it out; a retry's countdown not counting as a change, a mass removal sent as a full state, a row,
  header, and start's settings shrunk to fit: a header past the limit losing its discovery's lists, then its endpoints
  but the current one, or only the skipped entries that hold the excess, and a row with no history or patterns left
  having its URL, labels, and name cut; reset needing a new full state
- **AgentRelayTest** (`relay/`) — the agent's side of the dashboard relay, over a fake transport: `watch` sending a full
  state, then changes on each write to the activity feed and every tick, those that come while a change waits on a
  held-up stream sending one more change, not one each, counted in virtual time; `unwatch` stopping them; a second
  `watch` starting its full state only once the first sender has stopped; a `scrape_now` answered with the agent's
  result, its refusal, a 404 with Scrape now off, or a 500 for a scrape that throws, which leaves the relay up; a failed
  or ended request stream, or an update stream the proxy ends, opened again after the pause, the run never ending, a run
  of failures logged at WARN once, again after the proxy was heard from, and a failure as the connection ends, or just
  before it's known to have ended, in virtual time, neither logged nor retried; every failure counted, repeats included,
  but not an ended stream or one as the connection ends;
  the relay up while its streams are open and down while it waits to retry; the update stream opening with a keepalive
  that names the agent, and sending one at the proxy's interval; and nothing opened while the connection isn't live

Five support helpers also live here (not test classes themselves):

- **AgentDashboardFixtures** (`dashboard/`) — `snapshot`, an agent's dashboard snapshot with every field defaulted, and
  `page`, the agent's own page of one, for `AgentDashboardHtmlTest`, `AgentPathListHtmlTest`, and the proxy's
  `DashboardScriptTest`
- **KeyStoreTestSupport** — `createTempKeyStore()`, a keystore in an auto-deleted temp file, empty or holding a
  certificate, with its password, for the `SslSettings` and `AgentHttpService` trust-store tests and
  `AgentSettingsTest`, whose agent loads one as it's built
- **RegistrySourceFromJava** (`src/test/java/io/prometheus/agent/`) — `MetricsSource.of` called from Java, as the
  static method of the interface it is there, which Kotlin reaches through its `Companion` instead; for
  `RegistryMetricsSourceTest`
- **NullContentTypeSource** (`src/test/java/io/prometheus/agent/`) — a `MetricsSource` in Java that returns null for
  its content type, which Kotlin can't write, for `MetricsSourceTest`
- **DiscoveryTestSupport** (`discovery/`) — `discoveryPathsHocon()`, which builds a discovery file's
  `paths = [...]` body for the harness and container discovery specs, so the format they write is defined in one
  place

### Unit Tests — Proxy (`proxy/`)

- **ProxyTest** — Proxy main class lifecycle, agent info retrieval, JSON serialization, stale agent cleanup;
  `removeAgentContext` counts each chunked transfer it reclaims as abandoned, and never one the stream's sweep counted,
  and puts the agent's departure in the activity feed, an eviction as a problem, with the paths it served; emits one
  `AgentDisconnected` for an announced agent; and counts an announced agent's removal in `proxy_agent_disconnects_total`
  by its reason, and not an unannounced connection's, and records how long it was connected, by its context's monotonic
  clock (a `TestTimeSource`), in `proxy_agent_connection_duration_seconds` by the same reason; a context orphaned by a
  registration of its own launch is removed at once, its scrape failed as agent_disconnected, and its departure in the
  activity feed as replaced; a failed startup stops what started, invalidates the agent contexts, closes the tracing,
  and throws its own failure, the sub-service that failed to start left alone; a stop fails a scrape queued for an
  agent, and one the agent took, as `proxy_stopped`, "Proxy is shutting down"; `metrics { }` runs against the proxy's
  own metrics only with them on; and a gRPC shutdown that throws (MockK) still lets the scrape and metrics servers stop,
  the Zipkin reporter stop, the tracing close, and the proxy leave the shared metrics; service discovery's response
  built again only once the path map or an agent on it changes, a consolidated path given one entry naming its agents
  and hosts joined by `, `, by name and then host however they registered, with a URL target prefix's path advertised
  decoded and each path as registered; an `initBlock` able to log activity and build that response; and `/debug` serving
  `logActivity`'s entries, newest first, each with its time, as many as `recentRequestsQueueSize` keeps, read from the
  servlet the proxy adds (a MockK constructor mock of `ServletGroup`), with `logActivity` and `/debug` each waiting for
  the queue's lock while the spec holds it
- **ProxyServiceImplTest** — gRPC implementation: registerAgent (recording the identity the call authenticated as for
  the dashboard, without binding the context to it, and the connect in the activity feed, and for an agent serving
  paths, having service discovery rebuilt and announcing it as registered), registerPath (a path the identity may not
  register noted as a rejection, and a scrape of a path registered without registerAgent counted against the path's
  identity), unregisterPath (a blank path refused with a reason, not thrown on), heartbeat, scrape responses (a result
  the proxy can't process failing its scrape with a reason naming the exception, escaped, by its class alone without a
  message), chunked responses (a whole transfer completing its tracked scrape with its chunks, in order, through real
  managers); a scrape request stream cancelled mid-send failing the scrape it was sending as `agent_disconnected`, and
  no other; calls naming an unknown agent warned of once for each RPC, the repeats at DEBUG, and an unknown or
  mismatched agentId cut to 64 characters and escaped, with CR and LF, in the log and the reason; a result or a chunked
  transfer for a scrape sent to another agent neither completes nor fails it, even when its `agentId` or `headerAgentId`
  names that agent, and counts as a binding mismatch; a transfer ends with its scrape, even one whose scrape ended just
  before it was stored, one stream has at most the agent's backlog cap of transfers under way, a transfer past the
  configured `maxZippedContentSizeMBytes` fails its scrape, a header's strings are cut, the logins in a result's URL and
  failure reason, and in a header's, are masked, and a late result or transfer logs nothing above DEBUG; each
  response stream logs a failure at ERROR while the proxy runs or is still starting, but not one its agent cancelled or
  one while the proxy stops; every result and chunked message, its scrape tracked or not, marks the agent that sent it
  active (with the transport filter disabled, only when sent as the identity the agent connected as), and a late result
  doesn't count as a completed request; with the transport filter disabled, a scrape-request stream that names an
  agentId before it is assigned neither streams nor removes the context another identity then connects with under it,
  and 10,000 connects by one identity leave at most `maxAgentsPerIdentity` agents; a forward span is tagged with its
  request's queue wait before the send, so a scrape that ends while the send waits keeps it, and is annotated as sent
  only while its scrape still awaits the result; a dashboard update stream paced by its agent's pacer
  (`AgentContext.relayPacer`), its opening and keepalives counted, and a stream opened again starting no new burst; with
  agent auth off, an agent registering a launch its earlier connection still holds granted the relay, its streams ending
  at once, normally, until that connection goes, and then taking the launch; and the lines a caller can repeat at will
  logged at WARN, or INFO, once a minute, the repeats at DEBUG: a connect in the other `transportFilterDisabled` mode,
  for each identity, one service's second connect as an identity at DEBUG and another identity's at WARN, a
  registration's cut fields and its "Connected to" for each agent, a fleet of 25 agents connecting at once each logging
  its connect at INFO, an agentId that isn't the connection's, a call naming an agent of another identity, a path the
  identity may not register, a result for another agent's scrape, and on a chunked stream, a message with no part set, a
  second header, data for transfers another stream opened, a header past the transfers one stream may have, a chunk or
  summary that fails its checks, never at ERROR, and a transfer left unfinished, for each connection. Its connection and
  identity helpers carry the gRPC `Context` with `GrpcContextElement`, so a test that resumes on another thread keeps it
- **ProxyServiceImplMetricsTest** — what each RPC counts, read from real collectors (`CountingProxyMetrics`): a connect
  only once accepted, and a refused one as a refusal by reason (a `transportFilterDisabled` mismatch, the
  `maxAgentsPerIdentity` limit, a connection another agent has, warned of once); a heartbeat only once accepted; every
  path rejection by its cause, not only a path's first; a call naming another connection's agentId, a result for a
  scrape sent to another agent, or a dashboard update stream naming a second agent, as a binding mismatch for its RPC; a
  relayed launch the registry refuses, an update past the relay's limit (`too_large`), an update stream the proxy
  granted no relay, with agent screens off or to an agent it never registered (`not_granted`), one whose first update
  names no agent (`no_agent`), and an update the registry refuses, each a relay refusal by its reason, and an agent
  waiting for its launch counted once as `connected` and its update streams meanwhile as `not_registered`, never
  `not_granted`, each ending normally, unread past its first update; a result, or a chunked transfer's header, for a
  scrape no longer tracked as late; a transfer whose scrape ends before its chunk or its summary as abandoned, once; and
  the queue wait of Prometheus's scrapes, not a dashboard's
- **ProxyGrpcServiceTest** — gRPC server configuration: each handshake, keepalive, and connection-age option reaches the
  server builder (a MockK builder) and an unset one leaves gRPC's default, and the transport filter; the message limit
  on every server, and with the transport filter on, a Netty server's limits on open calls and stream resets, applied
  for the server's own transport filter setting (its companion a MockK object); a refused agent token counted by its
  reason, and a client that doesn't speak TLS to a TLS agent port (on a port of its own) counted as `not_tls`, through
  real counters (`CountingProxyMetrics`); a dashboard update past the relay's limit ending its stream with
  `RESOURCE_EXHAUSTED`, and one within it reaching the stream, which refuses a first message naming no agent; reflection
  is not served when disabled, and when enabled it requires a valid agent token if agent auth is configured; with Zipkin
  on, the server is built before `zipkinReporterService` is assigned and traces once it is. Every server it starts is
  stopped in a `finally`
- **ProxyHttpServiceTest** — ProxyHttpService string representation, lifecycle, and idle timeout: 45s when
  `http.idleTimeoutSecs` is -1, otherwise the configured value; started on port 0, the server bound to `proxy.http.host`
  and closing a connection idle past `idleTimeoutSecs`
- **ProxyHttpConfigTest** — HTTP server config: Ktor compression, status pages, CORS; the call log installed only with
  `requestLoggingEnabled` on, outside test mode, and logging a scrape and another request at DEBUG as `getFormattedLog`
  formats them, to a logger the proxy's log level sets; a `Date` header and no `Server` or `X-Engine` on every response,
  a 404 and a 500 included; the status line given as the body of a 404 without one, an unknown route's or an empty one,
  and a 404 with a body of its own keeping it, but no body for a `HEAD`'s; a call cancelled by a client disconnect, or a
  write to one that has gone, is logged at DEBUG, while an unexpected exception still logs at WARN; a client that hangs
  up mid-call on a real server leaves one DEBUG line and none of Ktor's, with the call log on or off, what the route
  throws as it does is logged, a JVM Error at ERROR, and a call cancelled while its client waits gets a 500; a
  compressed write to a client that has gone is logged at DEBUG, and one its response's own failure ended at WARN; the
  call log and the disconnect's line show the request's method and path escaped, a long path cut, the disconnect's line
  naming an exception with no message by its class alone, and the call log names the client by its address, escaped,
  never looking its host name up; a request Ktor can't read, a malformed percent-escape sent on a raw socket, gets a 400
  logged only at DEBUG and escaped, an uncaught exception a 500 whose logged message is escaped, and a JVM Error is
  rethrown, neither logged nor answered (a MockK call)
- **ProxyHttpRoutesTest** — HTTP routing: path resolution, query params, error responses, compression, and the service
  discovery route on and off, serving each path's target and labels as `application/json` at an `sdPath` given with its
  leading slash or without; the scrape port's `nosniff` and sandbox headers; `recordScrapeOutcome`'s `/debug` line,
  scrape record, and event, each only while its consumer is on, with a huge failure reason and URL cut to one line, and
  a scrape record carries the agent's id and name, and the identity its path was registered under, not the agent's; a
  scrape of `//path` or `///path`, which Ktor routes as `/path`, is sent to the agent as Prometheus's scrape, labeled in
  the per-path metrics, and shown on `/debug` and the dashboard under the path's registered key, with its query
  unchanged, and the blitz, favicon, and unknown-path answers see it with one slash; a blitz path configured with a
  leading slash is answered at `/path` and `//path` and can't be registered; the route logs a client's path and query
  cut and escaped; a scrape that throws counts as `internal_error`; a scrape whose client hangs up before its agent
  answers counted, timed, and recorded as `client_cancelled`; one whose client's hanging up Ktor doesn't see, a
  `Connection: close` request's, ended a second after that client's timeout; a consolidated path answered in time with
  its other agents' metrics when one never answers, its agents told less than the client's timeout; a scrape's span
  begins a trace of its own at the proxy's
  sample rate, whatever B3 or `traceparent` headers the request carries; a scrape's bodies held against the in-flight
  result budgets while the route answers, read by a probe as it responds, and given back once it has; a body that unzips
  past the budget answered 503 and counted as `proxy_result_bytes_limit`; a scrape of a path Prometheus percent-encodes,
  such as `métriques` asked for as `/m%C3%A9triques`, and of a path registered encoded, asked for as sent or encoded
  again, reaches the registered key, under which it's sent, recorded, and labeled, while one that decodes to a `/`
  (`/%2Fmetrics`) is a 404 and a malformed escape Ktor's 400; a `HEAD`, read from a raw socket, answered 405 with
  `Allow: GET` for a path an agent serves and for the service discovery path, and 404 for any other, with no body, no
  scrape, and nothing counted; a `GET` no route takes, read from a raw socket, answered Ktor's 404 and counted, as
  `invalid_path`, and shown on `/debug`, for a path with a slash in it or at its end, or a whole URL, shown without its
  login, and as `missing_path` for `/`, with no agent asked, and another method, a malformed escape, and the service
  discovery and blitz paths not counted
- **RegisteredPathTest** — the one resolver of a scrape's path to its registered key (`RegisteredPath`, through
  `ProxyPathManager.registeredPath`), which the scrape route calls: a path found as
  given, with what the path map holds for it; one Prometheus percent-encodes found decoded once, under the key it
  registered; a key the path is as given winning over the key it decodes to; a double-encoded path decoded only once; a
  path that doesn't decode finding only a key it is as given; `/`, the empty path, and a path with a slash, as given
  (`/metrics`, `//metrics`) or decoded (`%2Fmetrics`), finding no key, since the resolver drops no slash; the lookups'
  order, as given first and decoded only when that finds no key (a MockK lookup); and `decodedOnce`'s decoding
- **ScrapeDispatchTest** — sending a scrape to a path's agents and merging their answers, which the scrape route and the
  dashboard's scrape-now share: protobuf offered to an exclusive path's agent and never a consolidated one's, a protobuf
  body kept as its bytes, and two joined end to end; each outcome `submitScrapeRequest` labels (the agent disconnecting
  before or during the scrape, the proxy's timeout or one it is given, the in-flight limit, the agent's backlog cap, the
  proxy stopping, an invalid response, a target's 404 or 500, invalid gzip, a zip bomb, a completed request with no
  results as `missing_results`, and a success, plain or gzipped), a gzipped body of exactly
  `maxUnzippedContentSizeMBytes` served and one a byte longer a 413, the labels a target's status maps to, and a
  non-exposition content type served as text/plain, and an exposition type's parameter value of 64 characters kept and
  one of 65 dropped, and its `charset` served as `utf-8` whatever the target named; a huge agent content type is logged
  cut and escaped; a handler that times out or is cancelled drops its scrape's unfinished chunked transfer, counted
  as abandoned once; a scrape counted against its path's identity's share of the in-flight slots; a gzipped body
  that unzips past the in-flight result budget failing its scrape as
  `proxy_result_bytes_limit`, and a consolidated scrape's bodies held to `maxUnzippedContentSizeMBytes` together, the
  agent past it answering 413; the agent's backlog cap twice the configured size, or the most an `Int` holds; one
  agent's web page or JSON, or its OpenMetrics without the last `# EOF` line, left out of a consolidated path's answer
  as an `invalid_response`, with a warning that names the agent, once a minute for each, the scrape a 502 with no other
  answer to serve, while metrics sent as `text/html` are merged, blank space after `# EOF` is allowed, and a path's only
  agent has either passed on as it is; `submitScrapeRequests` answers in the agents' order and records nothing the proxy
  reports, and warns once a minute of the bodies a merge leaves out, naming each one's agent and format, but for a body
  that holds nothing; a scrape request carries its `ScrapeSpec`'s query, headers, and origin (Prometheus or the
  dashboard) to the agent; an Authorization header sent without TLS is warned about once; `ScrapeHeaders` reads
  Prometheus's scrape timeout; `ScrapeSpec.forClient` sets by it how long the agent is told and the proxy waits, for
  each kind of path and at most the proxy's limit, and keeps what else the client asked for; `holdsAnything` says,
  reading a body in place, what trimming a copy of it and taking off a last `# EOF` line would; and
  `mergeResponseResults` and `mergeContentTexts` pick the merged status and content type, the format served the first OK
  body's that holds anything, merge only the bodies in the format served, keep one `# EOF` at the end, and add no blank
  line for a failed agent; each agent of a consolidated path gets a forward span under the scrape's, carried in its own
  request, a forward that timed out or found its agent gone ends as an error tagged with how, a scrape without a trace
  gets none and sends none, and a forward span shows the agent's name cut and escaped; and a result the proxy can't
  serve as sent, a status, a content type that doesn't parse, or a body past `maxUnzippedContentSizeMBytes`, is warned
  of once a minute for each kind and path, the repeats at DEBUG, and never at ERROR
- **ProxyPathManagerTest** — Path registration/unregistration, consolidated mode, agent selection, concurrent access; a
  live agent's path is taken over only by the same auth identity; the activity feed gets a new registration but not a
  repeat, a take-over as one naming the agent it displaced, a rejection the first time the agent is told it, a path with
  more than one segment among them, and an unregistration; removing an agent returns how many paths it served; a path
  whose last agent unregisters it or disconnects is recorded as departed, with the agent, identity, target, and source
  its entry showed, a consolidated path only once its last agent goes, and a registration forgets it; a path the scrape
  port serves itself is refused, the blitz path also when it was configured with leading slashes; a path with more than
  `maxLabelsPerPath` labels is refused, and an accepted one keeps a single, parsed copy of its labels; the agents of one
  identity are refused past `maxPathsPerIdentity` together, agents with no identity sharing one limit, the count follows
  each way a path leaves, and a redeploy at the limit still takes over its own paths; and the 80% warnings of
  `maxPathsPerAgent` and `maxPathsPerIdentity` come once until the count falls below 70%, an agent that leaves starting
  over; a consolidated registration takes the path's gone agents off it first, starting the path afresh with its own
  labels when none is left, and its agent's stale connections, of its launch, which it orphans, within
  `maxAgentsPerPath`, `maxPathsPerIdentity`, and the path budgets, though agents with no launch ID stay side by side; a
  registration from an agent's old connection, handled after its new one registered the path, is refused as
  `INVALID_AGENT`, exclusive or consolidated, and so is its reclaim, so the new one keeps the path and isn't orphaned;
  one of another identity is refused while the path's agent is live as it registers, though the agent goes as it's
  checked; a registration that orphans a context of its own launch removes it, and only it, once it lets go of the path
  map; removing an agent that serves and waits on no path reads no entry of the map; the index of the paths each agent
  waits on agrees with the waiting lists, and the path counts and bytes with the map, through random takeovers,
  reclaims, unregisters, and disconnects; a consolidated reclaim joins a path live agents of other launches serve; and
  the snapshots the gauges read give each identity's paths, the busiest agent's, and each consolidated path's agents as
  they leave, and stay whole, only growing, while agents register on many threads; an identity's paths refused past
  `maxPathMBytesPerIdentity`, and every path past `maxPathMBytes`, as `PATH_BUDGET_FULL`, a re-registration holding more
  than before refused past them and one holding as much accepted, a redeploy at its budget still taking over its own
  paths, a consolidated joiner charged for the labels the path keeps, and refused past the budgets for them, even when
  the path's last agent goes as it joins, a join giving back the bytes of the agents that are gone with their counts, an
  agent's bytes following the identity its first path counted against, what a path held given back by unregister,
  displacement, and disconnect, and its ring of recent scrapes charged with the dashboard on; a path's waiting list
  charged to its identity and given back as agents leave it, an agent the budgets have no room for left off it, the last
  to ask of each other identity on it, told once the path is free though the one it replaced has left, and none in place
  of its own identity's, a takeover's list checked against the budgets as the takeover leaves them; an agent refused a
  path for the identity, whether it ever had the path or not, or for consolidation, told once the path is free, and
  never who holds it, and one refused it for a limit not; one of another
  identity or mode than the agent that left told only once the path has been free for `freedPathNoticeDelaySecs`, on a
  test's clock, and one of its identity and mode at once; the agents waiting on a freed path put back on its list, told
  who holds it if they may be, when an agent registers it within the delay, the delay starting over when that one
  leaves, one that gives the path up meanwhile told nothing, and a consolidated one told to join a consolidated one of
  its identity that registers it, as when that one starts a gone agent's path afresh; what a freed path keeps charged to
  its identity until they're told, however full its budget, with no warning that it nears it, and given back as the path
  is registered, which then fits a budget it filled before, but makes no room in another identity's; a consolidated path
  keeping its waiting agents as its only agent reconnects;
  and, through random registrations, takeovers, reconnects, late registrations from connections agents have left,
  unregisters, and disconnects by agents of two identities, each agent's and identity's path count, and what each
  identity's paths hold, always what the path map says, everything given back once every agent is swept, and each
  agent's newest connection keeping its consolidated paths and never orphaned; its mock agents live to every validity
  check, each of a launch of its own; an agent's registration moving the path map's version, for service discovery, only
  while it serves a path; and a path registered again warned of at WARN once a minute for its agent and path, each kind
  of warning on its own, the repeats at DEBUG, and its `Added path` logged at DEBUG; the first 20 changes of a path one
  agent adds and removes, or joins and leaves, in a loop logged at INFO, the last saying so, and the rest at DEBUG,
  while 200 paths added at once each log at INFO; a refused unregistration logged at INFO once a minute for its agent;
  and `/debug`'s entry for a path one line, its target URL, source, and labels whole and escaped
- **NearLimitWarningsTest** — when the proxy warns that a count nears its limit: as it reaches 80%, and again only
  once it has fallen below 70%, for each key on its own; the first whole count past 80% of a small limit, never for a
  limit of 0, without overflow near `Long.MAX_VALUE`, and each threshold rounding as 80% and 70% of every small limit
  do
- **PathBytesTest** — the path budgets: a setting above 0 taken in MiB, and 0 giving half the max heap for every path
  and, with two identities or more, half that for one; what each identity's paths hold added up, an identity holding
  none dropped; a registration past an identity's budget or the total refused, naming its setting, what a takeover or
  re-registration gives back counted first, and the total the only budget with a per-identity one no smaller; a metric
  series refused past a budget without being added, warned of once a minute for each identity; the 80% warning coming
  once until the paths fall below 70%; and sizes shown as the dashboards show them
- **ScrapeBodiesTest** — what a scrape's bodies hold once decoded: a gzipped body charged to its path's identity as
  it's unzipped and until the scrape is answered, for what its text holds, two bytes a character past Latin-1, while
  `maxUnzippedContentSizeMBytes` counts its bytes; a plain one moving its result's charge to the body rather than
  counting it twice, in one change no other scrape can take a part of (a MockK spy of the budgets), and a chunk that
  comes after still charged and given back as the scrape ends; a protobuf body decoded to its bytes, and limited and
  charged for them; a body the in-flight result budgets refuse holding
  nothing, a scrape's bodies held to `maxUnzippedContentSizeMBytes` together, and decoded one at a time, so one that's
  refused takes no room from one that fits, and one cancelled as it waits for its turn holds up no other; a corrupt
  gzipped body giving back what it took, and the close giving everything back once and charging nothing after
- **ResultBytesTest** — the in-flight result budgets: what each identity's in-flight results hold added up, an
  identity holding none dropped; bytes past an identity's budget or the total refused, naming its setting, without
  being added, and the total the only budget with a per-identity one no smaller; and a setting above 0 taken in MiB,
  and 0 giving a quarter of the max heap and, with two identities or more, half that for one
- **PathFootprintTest** — the memory estimate the path budgets count: a path's entry, key, target, source, and each
  label, service discovery's copy only when it isn't the labels, the ring of recent scrapes with the dashboard on, two
  bytes a character for text past Latin-1, a metric series by its buckets, a waiting list by its agents, nothing with
  none, and a freed path by the agents it keeps waiting, always less than the path held while an agent served it
- **ProxyPathManagerLincheckTest** — Lincheck, stress only (tagged `Lincheck`): path registration, reclaims,
  unregistration, agent removal, and the late notices of freed paths race on the real code the TLA+ `ProxyRegistry` spec
  models, among agents of several launches, one of them reconnected and one predating path notices, and three
  consolidated agents of one identity, each registering labels of its own, which join one another's paths up to
  `maxAgentsPerPath`, twice: once with every path-map change under a lock of the spec's own, so no reclaim takes a path
  from a live agent of another launch (`ReclaimNeverDisplaces`), or is refused as held without one, and once without it,
  so the path manager's calls race one another on its own lock; in both, no path is left on a removed agent,
  `pathCountFor` and `identityPathCountFor` match the path map and the limits (`maxPathsPerAgent`,
  `maxPathsPerIdentity`, `maxAgentsPerPath`), what each identity's paths hold matches what their entries were charged,
  each registration for the labels its path keeps, exclusive paths have one agent, modes never mix, a consolidated path
  never takes an agent of another identity, and an invalidated agent holds no unread notices
  (`InvalidatedHasNoNotices`); each agent waiting on a path reads notices, waits once, is of another launch than the
  path's agent, is still connected, and, while valid and of its identity and mode, has a notice about the path, and no
  agent has a notice about a path it serves
- **AgentContextTest** — Proxy's AgentContext: unique ID generation, each agentId a number larger than the last (as
  `ConsolidatedJoin` reads it), from a start far from 0, and below JSON's largest whole number, validity, path
  registration, ScrapeRequestWrapper queue, read in the order written; a scrape request, or a path notice, queued just
  as its wait times out returned by that wait, not lost (`lateArrival`); a context invalidated before it was announced
  is never announced, and one announced before stays so; and how long the agent has been connected (`connectedFor`),
  measured by the context's own time source
- **AgentContextLincheckTest** — Lincheck (tagged `Lincheck`, run by `make lincheck-tests`): the scrape-request
  hand-off -- write, read, invalidate -- from three threads under model checking and stress; each write's outcome
  must fit a sequential order, and no accepted request may be stranded after invalidate
- **AgentContextManagerTest** — Proxy's AgentContextManager: add/remove contexts, chunked context management, concurrent
  access; a conditional removal takes only the context it is given; a context is stale only past the inactivity limit,
  not at it or after a heartbeat; a second removal of a context logged only at DEBUG; concurrent adds never pass an
  identity's agent limit, concurrent adds and removes keep its count of its contexts, a removal frees a slot, and a
  refused add logs a WARN, and goes in the activity feed, at most once a minute for each identity; and an identity's 80%
  warning comes once until its count falls below 70%
- **AgentContextCleanupServiceTest** — Stale agent eviction (removes agents inactive beyond maxAgentInactivitySecs);
  an agent active again since the sweep found it stale is skipped, and the skip logged at DEBUG; an eviction that
  finds the context already removed isn't counted, and one is counted as the removal released the context, announced
  or not, though it was announced just as the sweep removed it; each run's service stopped however its test ends
- **RemovalReasonTest** — why the proxy removed an agent's context: each reason logs as its string always did, only an
  eviction is a problem in the activity feed, and each gives the feed its cause, an eviction naming
  `proxy.internal.maxAgentInactivitySecs`
- **ChunkedContextTest** — Chunk accumulation, CRC32 checksum validation, header/chunk/trailer sequencing
- **ProxyOptionsTest** — CLI parsing, defaults, validation, TLS settings, gRPC options (each Long setting and
  `permitKeepAliveWithoutCalls` read from its `proxy.grpc` key, and its flag winning over that key), a flag winning over
  the config for an int and a string option, service discovery turned on and set by `proxy.service.discovery`, the
  `proxy.internal` limits, and the agent-port authentication warnings, and the one for agents that share an identity
  with the transport filter off; an `http.idleTimeoutSecs` of 0 or a negative other than -1, and a configured
  `sdTargetPrefix` with a query or fragment, fail startup with an `Invalid configuration:` message naming the setting;
  the blitz path kept without its leading slashes, and one of slashes alone, blank, or of more than one segment failing
  startup while blitz is on; a `sdPath` that names no path, or has more than one leading slash, failing startup while
  service discovery is on, and one of several segments accepted; a `sdTargetPrefix` naming a host with an underscore
  starting service discovery; the path budgets 0 by default and a negative one refused; and `freedPathNoticeDelaySecs`
  30 by default, 0 accepted, and a negative one refused; a shared token's line break at its end dropped, while one of
  line breaks alone, or one a gRPC header can't carry, fails startup by its setting's name; and an empty Zipkin service
  name refused while tracing is on, and taken while it's off. The dashboard's options are ProxyDashboardOptionsTest's
- **ProxyDashboardOptionsTest** — the dashboard's options, split from ProxyOptionsTest: off by default, on a port
  apart from the admin port, set by its flags; its port refused out of range, and its path, host, session cap,
  refresh interval, path history, and activity log size refused when unusable while the dashboard is on, and logged
  at startup; `agentScreensMaxMBytes` 96 unless set, read from `-D` or a config file, logged, and refused at 0 or less
  while the dashboard is on; only a wildcard address counted as listening on all interfaces; `proxy.dashboard.links` parsed from a
  config file in order and logged by name, with a link's `icon` read and logged too, and a link the dashboard can't
  render, or one with an icon it doesn't have, failing startup with an `Invalid configuration:` message, naming the
  link, while the dashboard is on; `proxy.dashboard.screens` parsed in order and logged with where each opens, a
  screen the page can't use (an unset variable's url included) failing startup by name, and, with screens listed, a
  dashboard path of `/screens`, and the startup line framing off with screens listed logs;
  `proxy.dashboard.trustedProxies` parsed from a config file and logged, `(none)` when empty, and an entry that isn't
  an IP address or a CIDR range failing startup by name while the dashboard is on; the host names it answers to
  (`allowedHostsOf`): those listed, any with a login, and otherwise `localhost`, the machine's name, and a listen name,
  never an address or a failed lookup, logged at startup; and the login, its
  username `admin` until set and off until a password turns it
  on, logged with the password masked, its startup failures (an empty username, a colon in it, a control character in
  either) naming no value, the username left unchecked without a password, and the all-interfaces warning only without
  a login
- **SdTargetTest** — `sdTargetPrefix` parsing: host:port as is, a host name with an underscore included; an http(s)
  URL split into the target, `__scheme__`, and a path prefix, decoded; anything else, including a host:port with a
  query or fragment, user info, a port outside 1-65535, a host name with an empty label or one starting or ending
  with `-`, or a path prefix with an encoded `/`, refused, naming the setting
- **ProxyServerInterceptorTest** — gRPC server interceptor: agent-id metadata extraction from incoming calls, and an
  answer's `agent-id` header read as it's sent, so a connect that gave the connection a new agent gives that one's
- **ProxyServerTransportFilterTest** — gRPC transport filter: agent context creation on connection, removal of the
  context, announced or not, on disconnect, and a transport that ends after its eviction logging at INFO only for an
  announced agent
- **AgentConnectionTest** — one connection to the agent port with the transport filter on (`AgentConnection`): a connect
  keeps the connection's agent while it's there, and gets a new one, announced, the old one removed as a termination,
  once that has left, gone quiet, or been evicted, but never once the connection has closed
- **ConnectionHoldTest** — which agent holds a connection (`ConnectionHold`): the identity of the first call that names
  it, and the first launch that registers, not one refused for its identity; that it has left once its request stream
  ends, but not when a newer one, or its registering again, came first; and that its older request and path notices
  streams are cancelled by newer ones, or as it registers again, but not by a registration that's refused
- **SharedConnectionTest** — several agents' calls over one channel to a real gRPC server, as a reverse proxy or a
  service mesh carries them, with the transport filter on: a second agent refused, told which setting to change and no
  other agent's name; another identity reading, answering, and changing nothing; an agent served with an ID of its own
  once the last has left or been evicted, or at its next try when that comes just as it registers; and one that
  registers again getting every scrape request and path notice since on its newer streams, its older ones ended
- **UnreadableMessagesTest** — a message gRPC can't read (`UnreadableMessages`), over Netty, sent to every method on the
  agent port, reflection's included, with the transport filter on and off: its call refused with `INTERNAL`, nothing
  logged by gRPC's executor, no sign of the agent's activity, and the agent's own calls going on; a compressed one that
  can't be decompressed refused the same way; and one past the port's limit ending its call alone, a request stream on
  the same connection staying open. With the interceptor alone (a MockK call), a call ended once, its handler told and
  its later close dropped, and the WARN once a minute for each host and identity
- **TlsHandshakesTest** — the agent port's TLS handshake watch (`TlsHandshakes`), over the negotiator gRPC's Netty
  server runs, its records shuttled between a server and a client `EmbeddedChannel`: a failure's reason from its cause
  chain; a plaintext client counted as `not_tls` and logged at WARN with its address and no bytes of what it sent; a
  connection closed mid-handshake counted as `closed`, at DEBUG; a mutual-TLS client with no certificate counted as
  `refused` (a MockK handler), and one whose certificate another CA signed refused, while one the trusted CA signed
  completes its handshake; a handshake that succeeds counting nothing, the watch gone from the pipeline; and the WARN
  once a minute for each address and reason, each reason with a cap of its own, so a flood of plaintext clients past
  twenty a minute leaves a refused agent's WARN
- **ProxyUtilsTest** — Helper functions: invalidAgentContextResponse, respondWith, a protobuf body's bytes included; the
  unknown-path WARNs throttled by their line and in all, the repeats at DEBUG, and every one in the activity feed; a
  request for `/` counted each time, and logged and shown in that feed once a minute; unzip
  reading every gzip member of a body, keeping a body of exactly its limit, refusing one a byte longer or damaged past
  its start, and giving its caller each part of a body, in steps, before keeping it, and stopping when the caller
  throws; `incrementScrapeRequestCount` counting under the type's label
- **ProxyMetricsTest** — Prometheus metrics registration and gauge updates; `observeLatency` and `observeResponseBytes`
  recording a registered path's scrape under its labels and nothing for a path never registered; the agent, rejection,
  queue-wait, and dashboard series registered with the rest; `proxy_build_info`'s version and launch ID, a closed
  proxy's series removed while another proxy keeps the gauge; `proxy_dashboard_sessions` reporting the open pages;
  `proxy_agent_screens_bytes` reporting what the relay registry holds, `proxy_agent_screens_max_bytes`
  `agentScreensMaxMBytes` in bytes with agent screens on, and both 0 with them off, or on with the dashboard off;
  `proxy_tls_cert_expiry_timestamp_seconds` with no series without TLS, or with only a trust collection, which leaves
  TLS off, `cert` for a proxy with TLS and `trust` too with mutual TLS, from real proxies never started, and each
  material's soonest across two proxies; `proxy_identity_paths`, `proxy_identity_agents`, and `proxy_agent_paths_max`
  from a real proxy with agents of two identities and of none, a pending connection left out, a connection not yet
  registered counted under the identity it connected as, none with no agents, and added up, or the most, across two
  proxies; `proxy_limit` at its defaults, as set, and the largest across two proxies, its `maxAgentsPerIdentity` 0 with
  the transport filter on, whatever is set, and the setting's value with the filter disabled;
  `proxy_identity_path_bytes` from a real proxy's paths, and `proxy_path_max_bytes` and `proxy_identity_path_max_bytes`
  as set, or half the heap at 0; a path's metric series counted against its identity's budget once each and given back
  with the path, a series past the budget not recorded, and a path registered again as another identity moving its
  series' bytes to it (a MockK spy's); `proxy_consolidated_path_agents` going from 2 to 1 to none as the agents leave,
  with no exclusive path; an agent with no identity added to those of one named `none`; the connection duration
  histogram's buckets, and its series at zero for each reason before any agent leaves, and again once every proxy has
  closed; `proxy_agent_screens_partial` by `reason` from
  registries holding a copy in part for each, and 0 for each with agent screens off; and the labeled counters' known
  labels exposed at zero before anything is counted, those of the dashboard's refusals, the TLS handshake failures, and
  the relay's refusals included, and every type a scrape can end as in `proxy_scrape_requests_total`
- **ActivityLogTest** — the dashboard's activity feed: lines newest first with each event's agent, its launch, and its
  time, the oldest dropped once full, a burst from one agent folded into one line that counts it and names its first
  paths, bursts from agents registering at once each one line, a burst ending at its window or at another agent, kind,
  or group, a source's events within its window counted on one line, past its most sources a window the rest counted on
  one, every value cut, a log with no room refused, and which kinds are problems; a burst naming and counting each of
  its paths once, until its window has passed; every write, a burst's join and a source's repeat included, adding one to
  the change count a snapshot reads with the lines, and a read leaving it as it was; and a burst's window, and a source
  window, measured on the monotonic clock (`TestTimeSource`), whichever way the wall clock the lines' times read is set
- **PathHistoryTest** — the dashboard's per-path scrape history and departures: each path keeps only its newest
  records, newest first, and a busy path can't push another's out; recording alone holds the history to the live paths
  plus the gone-path cap, evicting the path scraped least recently, with no snapshot to prune it; a registered path
  keeps its history however old, a gone one only until its retention has passed since its last scrape, or since it
  departed if that was later, and gone paths past the cap go oldest first, a path with scrapes and a departure counted
  once; a path that comes back keeps its history, a `//path` scrape keys under the path map's key, and a snapshot is a
  copy; a departure keeps what the path's entry showed, though the path was never scraped, recording alone holds
  departures to the cap, earliest dropped first, a path that departs again counts as the latest, a registration forgets
  its departure, and a path the snapshot reads as registered keeps it; and a path's records share one path string
- **ProxyMetricsLincheckTest** — Lincheck, stress only (tagged `Lincheck`): a path registering, scrapes recording its
  latency and response size, and its removal race; no per-path histogram series outlives the path's removal, and the
  path budget their series counted against holds nothing once every path is removed; the spec closes the shared metrics
  it opened, rather than clearing the default registry
- **ScrapeRequestManagerTest** — Add/remove scrape requests (a replaced scrapeId gives back its in-flight slot),
  timeout handling, concurrent access; a request past its identity's share of the in-flight slots refused, giving back
  the slot it claimed, and an ended or replaced one giving back its identity's; the share from its setting, else half
  the limit with two identities or more; a chunk or whole result past the in-flight result budgets failing its scrape
  with `RESULT_BYTES_LIMIT`, warned of once a minute for each identity, nothing charged for an ended scrape, a result
  charged only for what its chunks didn't cover, and nothing given back for one smaller than its chunks, and what a
  scrape's result held given back as it ends or is replaced, to its path's identity though its agent registered again as
  another
- **ScrapeRequestManagerLincheckTest** — Lincheck (tagged `Lincheck`): handlers admitting and untracking requests under
  the in-flight limit race an agent's answer and a chunk of its result, each charged against the in-flight result
  budgets, a single failure, and `failAllScrapeRequests`; the budgets hold, and hold nothing once every request is
  untracked; the limit holds and its counter matches the map, each request keeps one completer's result and matching
  `proxyFailure`, and a disconnect fails only its own agent's requests
- **ScrapeResultOwnershipLincheckTest** — Lincheck (tagged `Lincheck`): a handler tracking and untracking a scrape races
  answers for its scrapeId from its owner and from another agent, which can name it before it is tracked and claims to
  be the owner; only the owner's answer ever completes it
- **ChunkedTransferLifetimeLincheckTest** — Lincheck (tagged `Lincheck`): a handler untracking a scrape and removing its
  chunked transfer races a header opening one and a chunk extending or dropping it, each through the reader's own steps
  (`openTransfer`, `keepChunk` in `ChunkedTransferSteps.kt`); once the handler has returned, no transfer is left for its
  scrape. Every operation runs in the parallel part, since a `finish()` before it or after it would hide the race
- **ScrapeRequestWrapperTest** — Scrape request lifecycle, timeout behavior, response delivery (a wait ending as the
  request completes, and one of no time saying whether it has), the request's age measured without a sleep, and whether
  the request tells the agent the dashboard asked for the scrape; its result's charge against the in-flight result
  budgets, a whole result's only for what its chunks didn't cover, refused past them, and given back once, after which
  nothing more is charged
- **AgentAuthManagerTest** — Per-agent auth: path-glob matching, token resolution (including the legacy allow-all
  token), `isEnabled`, and fail-fast rejection of empty, duplicate or colliding identities and of the reserved name
  `legacy-agent-token`, with or without the legacy token set (a name that only resembles it is accepted), a shared
  token's refusal naming the identities and never the token; read from a config file through a MockK `Proxy`, the
  reserved name fails startup as `Invalid configuration:`; a pattern written with a leading slash matches as a path
  does, and one with a slash after it, a blank one, or one with a character no path may hold fails startup, naming the
  identity and the pattern escaped, while one with `?` loads; an entry's string masks its token; and an entry's token
  read without the line break at its end, so one of line breaks alone counts as empty and two that differ only there
  as duplicates, and one a gRPC header can't carry refused, naming the identity and never the token
- **AgentAuthServerInterceptorTest** — gRPC auth interceptor: a valid token exposes the resolved identity in the
  context; a missing, unknown or same-length wrong token closes the call with UNAUTHENTICATED, and goes in the
  activity feed, naming its host, a host's repeats counted on its line; and every refused call is reported for
  `proxy_agent_auth_failures_total`, saying whether it sent a token
- **ProxyEventBusTest** — Dashboard event bus: ordered delivery, non-blocking emit with no subscriber, no replay to a
  late subscriber, fan-out to multiple subscribers, and AgentContextManager emitting on connect only, an added and
  removed context giving one `AgentConnected`
- **ProxyDashboardHtmlTest** (`dashboard/`) — Dashboard renderer: the Log out button only with a login and in no push,
  the Agents view (an agent row's htmx attributes, its link naming the agent by its launch ID, and its one id across the
  page and the pushes, never a region's; the selected agent marked current, by either of its IDs; at most 500 of its
  paths drawn, with how many it has and where the rest are; an explicit gone state, its exact notice, for a selected
  agent that disconnected, naming it through `agentLabel` from a scrape or activity line and never by its id, a prompt
  when none is selected, and a placeholder for one not yet registered; failover markers; an agent's uptime; the eviction
  countdown only while the stale-agent check runs; an empty proxy said to be empty), the detail's Recent scrapes (the
  selected agent's alone from a shared path's history, its latest across its paths, newest first, at most the cap, which
  the header counts), the pushes (top-level out-of-band regions, exactly those of the session's layout, the status bar
  alone for a session with no known layout, the view stamp on the frame's first tag, which an agent-supplied value can't
  stand in for, and each region with something to click, whose buttons all have ids, changed in place, never replaced),
  tolerant selection, layout, and view count parsing, the status bar's departed count, an agent's identity in its row
  and detail, the data the demos' screenshot scripts read through `bin/screenshots-lib.sh` (an agent row's id, name, and
  path count, the name escaped and through `agentLabel`, and the detail's scrape count) and the one width of a scrape
  time the basics demo's orders as text, links at a root mount, the nav (every layout linked, the current one marked,
  each tab with its layout's icon, a different one for each, and the tabs borderless, a rounded ground on hover, and the
  current one over the accent line; under forced colours, a hovered tab in `LinkText`, never a token), the Settings view
  (its groups, escaped, on no other layout, and its push carrying them out of band, or the status bar alone when told),
  accessibility (the connection live region, outside every push, and the page's language and main region), the link
  icons' stylesheet (in the head only while a link shows an icon, with each mark's URL under the route base, at a root
  mount too, and each colour per theme, and in no push), and each view's scripts, `bar.js` then `dashboard.js` with a
  `data-config` that parses to the proxy's values (`proxy`, its base, its layouts by route, Agents by default,
  `agents`), at the current version, under a base path and at the root, both deferred in the head, no script in the
  body, and no inline script but the head's theme one
- **DashboardScriptTest** (`dashboard/`) — the dashboards' script, `dashboard.js`, read through `DashboardAssets`, and
  the htmx it runs on: the frame stamp read from the attribute the server writes (the frames dropped are
  `dashboard.test.js`'s, which runs it), the arrow keys switching views from anywhere but a text field, and left to a
  focused region that scrolls sideways (`scrollsSideways`, the stylesheet's scroller and Scrape now excerpt among them),
  a row of the list the search filters (the agent's Paths list, not the proxy's agent list) selected with the page's
  filter in place of the one it was drawn with, before htmx builds the URL it fetches and pushes (read from the served
  htmx's source), the column guide opened and closed from its button, its close button, and Escape from anywhere but a
  text field (`bar.js`'s `typingIn`), the scrape-now request through `bar.js`'s `request`, each layout named by its
  route, an ended session sent to the login page (a session check on the socket's close, and a reload on a refused
  scrape, after a stale one's answer is dropped, both through `bar.js`'s `sessionEnded`), the WebSocket connection
  indicator (both labels in the status region, the lifecycle events it flips on and the ones it must not, a close while
  the tab is hidden ignored, a lost connection announced once per outage, the capped reconnect backoff, and the
  stylesheet's disconnected treatment), when the WebSocket extension says it's about to connect and that it drops a
  page's connection, which the check on a page that hears nothing goes by (read from the served extension's source), the
  socket closed while the screens page hides the page's pane, told only by a message from the page's own origin, through
  htmx's own teardown, its connects cancelled meanwhile, never marked down, and connected again when shown, a page shown
  again from the back/forward cache connected again at once while its socket is closing or closed, never one the screens
  page has paused, nothing said of the close of the socket hidden with the page, and the WebSocket extension's closing
  and reopening that needs it (read from the served extension's source), no htmx 2 WebSocket names, history pushes heard
  on the document, copy clicks from one listener on the body (the clipboard fallback outside a secure context, a proxy
  URL from the page's own host and the scrape port, and the result announced and put back after each push), scrape times
  in the viewer's zone before each swap, its tags deferred in every view's head with no script in the body and no re-run
  guard, htmx's history swap cutting a page's head before it runs the scripts it swaps in (read from the served htmx's
  source), error responses kept from being swapped in, the swap that changes a region in place, by its elements' ids
  (read from the served htmx's source), and the htmx config ahead of the versioned htmx script; the five values it reads
  from its tag's config (`DashboardScript.config()`: `subject`, `home`, `layouts`, `defaultLayout`, `selectionSegment`),
  a selected row's id matched by prefix and never by a `RegExp`, and htmx and the bar's script named through `window`;
  and the stored theme applied in the head and each press of the theme button setting the next (light, dark, auto), its
  name and tooltip naming the theme in force and the next, outside every push, all `bar.js`'s, the page's own script
  naming neither the button nor the live region
- **PathColumnsHtmlTest** (`dashboard/`) — the Paths view's long-standing columns: a row per path with its target,
  source, and last scrape, and dashes for what a path lacks (no time for one never scraped); its agent named as the
  agent list names it, never by internal id, with the same placeholder before it registers and a consolidated path's
  other agents as a count; a shared path's row naming the agent that failed, with its target, source, and last scrape; a
  departed path kept, marked gone, and attributed to its last agent; the buttons that copy a path's proxy URL (none for
  a departed path, and the scrape port on the page, not in the pushes) and its target (none without one, the URL
  escaped), each with one id per path across the page and the pushes; a scrape time's instant, to the second, in both
  layouts; and no button sharing a class with a row of the detail's Recent scrapes
- **PathTableHtmlTest** (`dashboard/`) — the Paths view's table and search: the history strip (one element per run, a
  floored percentage, no status pill, visible under forced colours), the Identity column (shown while agent auth is
  on, the legacy token as a shared token), the search (matching rows, the match count, the empty states, the form
  outside the pushed table, an escaped query, the script sending the URL's query, and tolerant parsing of it from the
  socket), the Scrape button on a live path and the result panel outside the pushed table, the Links column (last,
  present while links are configured, each link opening its path in a new tab with an `aria-label` naming the path
  and the tool, a dash for a row with none, a departed row keeping the links that use no label, no extra status pill,
  and the links' quiet style and focus ring; an icon link's mark alone, named in its `title` and `aria-label`, its 24px
  target and forced-colours paint, a separator only between two names, and a departed row dropping an icon link that
  needs a label), at most 500 rows drawn, the table saying how many it left out, with a filter or without, the failing
  count and the tab's title, a departed row's identity
  and target, with en dashes for the scrape cells of one never scraped, and the column guide both tables share (a
  name and an explanation for every header, in its order, Identity and Links exactly when the table has them, the
  button at the search's end, the panel hidden after the form and outside every push, and none on the Agents page)
- **PathLinkTest** (`dashboard/`) — a dashboard link's URL template (`proxy.dashboard.links`): `{path}`, `{agent}`,
  `{identity}`, and `{label.<name>}` filled from the path, each value percent-encoded as a URL component and the
  template's own encoding kept; a path's labels read tolerantly (`PathView.labelValues`), keeping string, number, and
  boolean values; no link for a path lacking a value (a missing or empty label, no identity, the legacy
  shared token, no serving agent), and a departed path keeping the links that use no label; and the refusals, naming
  the link: a blank name, an unknown placeholder, a URL that isn't absolute http or https or doesn't parse, and a
  placeholder in the URL's scheme or host. Also a link's brand icon (`LinkIcon`): read ignoring case, a blank one
  showing the name, an unknown one refused, the startup log naming it, each mark on the classpath (which catches a
  Simple Icons bump that drops a brand), and each colour clearing 3:1 on `--surface-2` in both themes
- **ScreenTest** (`dashboard/`) — a screen of the proxy's screens page (`proxy.dashboard.screens`, `Screen`): its id,
  the name in lowercase with each run of other characters a dash; `start` empty by default and the config's order kept;
  where it's checked, its url or its `probe` joined to it with one slash; and each refusal at startup, naming the entry: a blank name (by position), one with no letter or digit, one over 64
  characters, two names with one id, the ids `proxy` and `all`, an empty url (an unset variable), one that isn't an
  absolute http or https URL or names a port with no host, one with a username or password, a host the URI class can't parse as a server included, a
  start or a probe that doesn't begin with `/` or `?`, and more than 32 screens
- **ScreensHtmlTest** (`dashboard/`) — the screens page's markup (`ScreensHtml`): a tab and a pane per screen in the
  config's order after the proxy's, which is named for the proxy and current; each tab's state in words; the layout
  buttons and the stage; each frame with no `src`, its url and start in data attributes, and its down notice; each
  pane checked at its screen's `probe` when it has one; each
  pane's picker, holding its own screen alone, and Open in a tab; the handoff's notice, hidden; a name with HTML or quotes escaped in its tab, pane,
  frame title, and id; the proxy's pane at `/` at a root mount; the theme button, and Log out only with a login; the
  dashboards' head, with the page's styles after it and no socket or htmx; its touch-size buttons as tall as the
  theme button; no bare dark rule; the tab's 7px dot coloured by its
  state; the down notice styled only inside its view, apart from a tab's `down` class; its scripts, `bar.js` then
  `screens.js` with a `data-config` that parses to `ScreensScript.config()`, at the current version, under a base path
  and at the root, both deferred in the head, no script in the body, and no inline script but the head's theme one;
  and with agent screens on, the
  connected agents' screens after the listed ones, `agent.<launch>` ids, panes with `data-agent` and no probe or down
  notice, the stage naming the agent list, and the agent list's JSON; and each agent's screen marked as shown through
  the proxy: the relay glyph on its tab, entry, and pane bar, the words after its name, outside the name, and in its
  tooltip and frame title, a hostile agent name escaped with them, its picker's option in the "Through the proxy"
  group, none of it on a listed screen, the agent list's `connected` beside `up`, a kept launch's `false`, and the
  demos' screenshot scripts taking only a connected launch's address from it; each agent's identity, as the proxy's
  dashboard names it, and its namesake, its name and its identity's own name as they are, so an identity named as the
  shared token's label is never the shared token's, nor an agent another's whose name gives the same alias, as `web.1`
  and `web_1` or `東京-1` and `名古屋-1` do, last in the agent list and on its pane, and its identity in its tooltip
  and frame title; and the glyph's mask,
  its hover, and its forced-colours paint; the More button, inside the nav, hidden, named by its text alone until the script names it;
  the More menu after the nav, a popover and a dialog named "All screens", with its labelled search, an entry per
  screen in order, and its no-match line after the entries, hidden, with no live region inside the menu; the menu a
  clipped column whose list alone scrolls, the no-match line's quiet style, and, under forced colours, the entries'
  system colours hovered and focused, the checking dot's `GrayText`, and the entries' `Highlight` ring after the
  ring's own rule
- **ScreensScriptTest** (`dashboard/`) — the screens page's script, `screens.js`, read through `DashboardAssets`,
  checked as DashboardScriptTest checks the dashboards': links parsed as `all`, `<id>`, `<id>/<path>`, and
  `<a>+<b>`, an unknown id falling back to the proxy's tab; the hash read and kept in step with
  `history.replaceState`; a path loading and a bare id never reloading; every `src` set in one place, no frame
  moved, and nothing taken out of the page but a departed agent's screen, by `removeScreen` (where a path loads is
  `screens.test.js`'s, which runs the script); the handoff over a
  `BroadcastChannel`, closing the new tab or showing its notice; the dots' `no-cors` probe, paused while hidden, in
  words, reloading a tool that answers again, its timeout under its interval, both read off the file's literals
  (which answers count is `screens.test.js`'s);
  Left and Right and shift-click; the All grid's scale, at the `frameWidth` it reads from its tag's config
  (`ScreensScript.config()`, the only key it reads); the agent list polled with the probes, reloading on a 401, and
  an agent's screen added at the end (`addScreen`), moving no frame; probes skipping agents' panes, which get no down
  cover, and no reload but of a frame that may hold an error page (`proven`, `screens.test.js`'s too); `tellShown`
  posting to the page's own origin from `render`, the loader, and each frame's load, to every frame of it, its `src` set
  or not, so a page the browser restores from its history into a hidden pane hears it, and to no frame of another
  origin, whose dropped message the browser logs as an error; the row's fit and the More button, whose name holds the
  words it shows, in order, and whose open menu follows its right edge as its label changes; the More menu's entries,
  search, keys, and placement, a search that leaves no screen showing the no-match line in the list's place and saying
  it once through `bar.js`'s live region; and the theme button left to `bar.js`, the script naming neither `cycleTheme`
  nor the button
- **AgentScreensScriptTest** (`dashboard/`) — the agents' part of the screens page's script, in `screens.js` after the
  probes: the agent list asked for at the stage's `data-agent-list`, through `bar.js`'s `request`, which adds the
  `HX-Request` header, with the session cookie, `no-store`, and a timeout; a 401 reloading the page (`bar.js`'s
  `sessionEnded`) and any other refusal marking the agents down (`agentListLost`, `screens.test.js`'s);
  an `agent.` id given only to an agent's screen, a listed screen's new name taken wherever the page shows it
  (`nameScreen`), and the tabs measured only when a screen was added, taken over, renamed, or removed
  (`screensChanged`); a new launch taking over the screen of its namesake, its name and identity, whose agent isn't
  connected, a kept one's included, and never a connected namesake's or one of another identity; a departed screen
  (which departs is `screens.test.js`'s, which runs the script) removed (`removeScreen`) out of every place `rekey`
  moves it, with focus
  moved off it and nothing else taken out; each pane's picker filled with every screen as it's about to open
  (`fillPicker`, on `pointerdown`, `focusin`, and `keydown`), only after the screens changed, and no add, takeover, or
  removal walking the pickers; a new agent's screen built from text, never markup, matching the page's own markup, with
  the relay glyph (`relayGlyph`), the words, its identity in its titles (`relayedTitle`) and on its pane, its namesake
  on its pane, and its own
  option in its picker's group, made only where the picker has none (`addOption`), and put after every other screen
- **ScriptFixturesTest** (`dashboard/`) — the fixtures the dashboard script tests run the scripts on
  (`src/test/js/fixtures`), each what the proxy renders: the screens page's body at a root mount and under
  `/dashboard`, and with an agent connected; the agent list's JSON; and the `data-config` of `screens.js` and of the
  proxy's `dashboard.js`; `UPDATE_JS_FIXTURES=true` has it write them
- **ActivityHtmlTest** (`dashboard/`) — the Activity view: each line's time, event, agent, path, and detail, newest
  first; problems as crit tags and take-overs as warn tags; a burst's count and first paths, its "and N more" counting
  paths rather than events; dashes for a line with no agent, and an agent not yet registered named by `agentLabel`; the
  Identity column while agent auth is on; escaped values; the search, its match count, and its empty states, a path
  matched with its slash and an agent by its label; the form at the view's own route; the column guide (every header
  explained in its order, Identity only while agent auth is on, every problem kind named in Event's explanation, and the
  panel outside every push); and the push carrying the status bar and the table, out of band, or the status bar alone,
  still the frame's first tag, when the page already shows the table, as the Paths view's push does, while the Agents
  view's carries its regions whatever it is told
- **ScrapeSummaryTest** (`dashboard/`) — a scrape-now's summary: status, outcome, time, size, content type, families,
  samples, and `# EOF`, a last line that only ends in it, or is indented, not counted; families and samples counted as
  the agent's metric filter reads them: a quoted name whole, a tab after the keyword, a HELP or UNIT line with no TYPE,
  an indented comment, and lines split at line feeds alone; an OpenMetrics body counted and a protobuf one not, and said
  not to be text (`isText`); a consolidated path's agents merged as Prometheus sees them; a failure's reason cut and
  escaped; a long body cut at its last line break, or short of a surrogate pair with none; and control characters
  escaped but for line breaks, tabs, and carriage returns
- **ScrapeNowTest** (`dashboard/`) — scrape-now with its scrape stood in for: the summary, and the activity feed's and
  the log's lines naming the browser; a path not registered, without an agent, or on a proxy not running refused, and
  one with a slash left after its leading one refused as not registered, never scraped; a path at most once a cooldown;
  at most a few at once; a failed scrape-now kept apart from a successful one in the feed; a scrape-now's bodies charged
  to the in-flight result budgets until their merge has been summarized (`ScrapeNow.summarized`); and a scrape-now
  asking for text and marked as the dashboard's, so the agent leaves it out of its scrape metrics
- **RelayPagesTest** (`dashboard/`) — a relayed agent's pages on the proxy (`RelayPages`, `RelayPageHtml`), drawn from a
  relay registry fed the full state an agent's differ sends: the agent's renderers under the proxy, with the tab's
  title, the links and socket at the agent's relay base and the assets, the scripts (`bar.js` and `dashboard.js`, naming
  the proxy as its socket's end), and Log out at the proxy's; the notice for an agent disconnected or whose relay is
  down, with the time of the state it shows, or whose state the proxy let go of for another's room, and, below those,
  for a state shown in part, saying why: larger than the proxy keeps or naming a path it refuses, the proxy's total
  full, or the agent sending it again, said only until it ends; no frame for an unchanged state and view, and one for a
  new message or state; before the first state, a page that waits, with the same scripts, in its head, none in its body,
  holding every region each view's frames fill and the search, its live region empty and outside them, filled by the
  first frame; a socket for a launch the registry doesn't hold told so once, keeping the page's title; the Scrape now
  button only while both the agent and the proxy allow it; Scrape now through the registry, a launch ID that can't be
  one refused as unknown and an agent that can't be asked refused without spending a cooldown, a path with a slash left
  after its leading one refused as the agent refuses it, never sent, within limits of its own by launch and path, each
  agent's scrapes at once counted on their own, so one agent's never refuse another's, and its cooldown its launch's
  own, spent by no scrape a relay down refused; each Scrape now logged with the agent's words escaped; a hostile agent
  name escaped in the page and its frames, forging no frame's number; a Scrape now as the relay comes
  up refused, never sent past the limits, and one the registry refused unsent as the relay went down spending no
  cooldown, a retry reaching the agent (a MockK spy of the registry); an agent's change pushing to its own pages alone;
  the open pages of an agent counted as its viewers, and none of the proxy's own; and a socket's agent named by its
  route, an invalid launch ID by none the registry holds
- **RowFilterTest** (`dashboard/`) — the Paths and Activity views' search: a query matching the path, any agent's
  name, the target URL, or the identity (the legacy token by its label, not its internal name), ignoring case, and a
  departed path's agent and identity, from its departure or its last scrape; a path matched with its slash, as its row
  shows it, and an agent not yet registered by its label, not its placeholder; "problems only" keeping failing and
  departed paths; both having to match; browser input
  trimmed and cut, never inside a surrogate pair; a filter read from a URL's query, and written as one
  (`urlQuery`), as the page's search writes it, a space as `%20`, and read back by the route and the socket; an
  activity line matched by its
  event, agent, identity, paths, or detail, its paths with their slashes and its agent by its label, and its problems
  kept; and identity labels
- **ProxyDashboardServiceTest** (`dashboard/`) — how the proxy's site compares a page's views: without their message
  count (`unstamped`), a relayed page's agent view's included, a change of layout or launch still a change; the value a push compares to leave out a table the page already shows: the Paths
  view's frame (`proxyFrame`) carrying its table for the first push, not for the same table and
  message, and again for a new message or a changed table (`PathTableShown`, a digest of the table); the Activity table (`ActivityTable`),
  equal for an unchanged feed and the same message, different on a change of the feed, the search, "Problems only", or
  the message, and none for another layout; and the settings, sent once a message (`SettingsShown`), whatever the feed,
  and never mistaken for that message's Activity table; and an Activity or Settings frame keeping its region in the
  frame's memo (`ProxyFrameSent.Region`), leaving the region out of the next push while it's the same, and a layout
  with neither keeping nothing
- **ProxySettingsTest** (`dashboard/`) — the proxy's Settings view (`ProxySettings`), from a proxy built but never
  started: its groups in order; what it resolved, each identity and its globs, its TLS files, a stale-agent check the
  disabled transport filter forces on, and its links; the defaults, warning of an open agent port; the path budgets, all
  identities' and one's; the authentication mode's wording and warnings; and no token, password, PEM, or `-D` value
  anywhere in it
- **ProxySnapshotTest** (`dashboard/`) — Dashboard view models: eviction countdown, health thresholds, failover
  position, a path's history as runs of like results, oldest first, and `buildPathViews` joining registered paths to
  their history and latest scrape and surfacing departed ones with theirs: a path that departed before its first scrape,
  with its departure's agent, identity, target, and source; a departure's attribution over the last scrape's, which
  names the agent and identity when there is no departure; and no gone row for a path the path map still holds; an
  agent's scrapes (`scrapesOf`), its latest across every path's history, live or gone, newest first and at most the
  cap, none for an agent with none or no longer connected, and worked out once per snapshot; a gone agent's name
  (`goneAgentName`), its newest activity line's or scrape's, and none for a connected agent; and `collect`, from a proxy
  built but never started, reading them from the path history and the activity log's lines with their change count,
  the eviction delay only while the stale-agent check runs, and each agent's launch once, so the launch its view names
  is the one it found relayed though the agent registers again in between (a MockK spy of its context), and how long
  each agent has been connected, by its context's clock; the one agent a shared path's row is about, the first whose
  last scrape failed or else the first, with its target and source, and no say for an agent that has left the path or
  joined it since its last scrape; and the agent a link names, by its launch ID across its connections or by its agent
  ID, which another agent's launch ID can't take
- **RelayDecoderTest** (`relay/`) — the proxy's decoding of an agent's relayed state: a snapshot coming back as sent
  but for its retry marks, a path row with an empty, long, or refused character dropped, unknown states and kinds given
  neutral values, URLs redacted again, one in a scrape's failure included, history, feed, settings, and lists capped, a
  scrape summary's optional filtered size, an agent's times shifted without wrapping, a hostile feed entry's 1 MiB
  paths, group, and detail cut to 4,096 characters with the proxy's limits at 0, and each string of a path row, header,
  feed entry, setting, and scrape summary cut to its kind's limit, free text to 4,096 characters, and a login in a
  proxy's address masked in the endpoints, a failed connect's reason, the settings, and the feed
- **RelayCutTest** (`relay/`) — the limits and cuts of the strings an agent relays (`RelayFieldLimits`, `RelayCut`):
  each kind (field, path, URL, labels) kept to a setting below 4,096 characters, and to 4,096, the agent's own cut, for
  a setting of 0, a negative one, or one past it; each kind reading its own setting, and the proxy's settings at their
  defaults, at 0, and past 4,096; free text kept to 4,096 whatever the settings; a path row kept only within the limit;
  an agent's longest string kept whole; and a URL redacted before it's cut, so no cut leaves its credentials showing
- **RelayUpdateLimitTest** (`relay/`) — the limit on a dashboard update's size, checked before it's parsed
  (`RelayUpdateLimit`): an update of `RelayCodec.MAX_MESSAGE_BYTES` parsed as sent and one a byte larger parsed to the
  `OVERSIZED` mark, from a stream that knows its length, as an uncompressed message's does, and from one that doesn't,
  as a compressed one's, and every other method of the service, its handlers, and its schema kept as they were
- **RelayCopyTest** (`relay/`) — the proxy's copy of an agent's state: nothing shown until a full state ends, changes
  replacing, adding, and removing paths and the feed's head, updates refused out of order, past the size limit (one at
  it taken), or with a feed tail past the agent's feed, paths past `maxPaths` dropped, a changed row of a copy at the
  cap replacing the one held, strings cut, every row and an agent's longest
  strings kept with limits of 0, which cut a hostile agent's strings to 4,096 characters, its feed's grown a change at a
  time included, and drop a longer path's row, and times shifted by the clock skew; a row whose path is past
  `maxPathLength` dropped, and the copy marked truncated, in a full state or a change; the feed the agent's after each
  new line of a full feed, and a feed change without a tail count keeping the rest; a state past the copy's budget, as
  `RelayFootprint` estimates it, keeping the rows that fit, its header, feed, and settings counted beside them, with
  every update taken and the copy marked truncated, as it is past `maxPaths`, and one within it not, each naming the
  copy's own limits as why, before the proxy's total when both cut it, and a feed cut by the total alone naming the
  total; an honest agent at the defaults (20,000 paths of 20 scrapes and a full feed) held whole, within four fifths of
  the budget; a hostile agent's rows of bare paths, of 100 tiny scrapes, and of 200 tiny filter patterns, within the
  budget on the wire, ending truncated within it with limits at 0; a full state's feed past what's left keeping its
  newest entries; a feed that grows after the rows are held losing its oldest entries, never a row, within the budget, a
  change keeping entries of the agent's feed the copy dropped still taken, and the copy whole again once the feed fits;
  a header that grows past what's left taking the feed's oldest entries, then the last rows; a row's history capped
  at the header's history size, itself at most 100, and each filter list at 100 patterns; and a change that changes
  nothing showing nothing new, its snapshot built once for each change shown, when it's read
- **RelayPacerTest** (`relay/`) — the pace of an agent's dashboard update streams (`RelayPacer`): messages up to the
  burst passing at once, each past it waiting its share of a second, a stream under its rate never waiting, a quiet one
  earning back its burst and no more, streams sharing a pacer taking turns, a rate or burst that isn't positive
  refused, and an honest agent's full state at the defaults passing within half the burst
- **RelayFootprintTest** (`relay/`) — the estimate of what a relay copy holds (`RelayFootprint`): a row's strings at
  their characters and an allowance for each object it holds, its failure, filter, patterns, and scrapes; an empty
  string counting nothing, and a string with a character past Latin-1 two bytes a character; a row counted as held,
  its history only as kept and a URL a redaction lengthened at its held length; a feed entry's strings and its paths'
  slots; settings' groups and rows; a header's strings and its lists' elements, a string with a character past
  Latin-1 at two bytes a character; and each class a copy holds with the fields its allowance was measured with, so a
  field added to one fails until its allowance is measured again
- **AgentRelayRegistryTest** (`relay/`) — the proxy's registry of relaying agents: tabs for connected agents and titles
  told apart, each carrying its agent's identity, a launch ID at its longest taken, launch IDs outside the pattern and
  launches of another identity
  refused, each saying why (a disconnected entry's included), and with agent auth off a launch refused to another
  agent while its agent is connected,
  `watch` and `unwatch` following the open sockets, two pages going to one keeping the agent watched, and again on a
  reopened stream, and an agent that registers while its
  page is open told to watch, as after a proxy restart, a connected agent's copy dropped on unwatch, disconnected
  launches kept 10 minutes and at most 100, updates of a superseded stream refused, `changes` emitted, a superseded
  stream's end leaving its successor up, a pinned launch's tombstone outliving its eviction and another identity's
  churn, the relay up only with both streams, stale updates after a re-watch ignored, and Scrape now answered, refused,
  an agent's refusal as a 502 whatever status it sent, timed out, cancelled, or failed, each saying why, when its agent
  goes, its relay ends, or another agent replies; and a registry of the proxy's
  `proxy.internal` settings (`AgentRelayRegistry.of`) keeping names, paths, URLs, and every row with each at 0, which
  cuts a hostile agent's feed entry to 4,096 characters a string, an agent's longest strings whole with each past
  4,096, and no more, and at the defaults each kind of field to its own limit, and a Scrape now's excerpt whole within
  the panel's limit, one it cuts no longer called whole
- **AgentRelayRegistryTabsTest** (`relay/`) — the tabs the registry gives the screens page with `withKept`, as its agent
  list asks: a gone agent's launch listed as kept, not connected, until it's dropped 10 minutes after the agent left,
  or after its last page closed, and never among the connected tabs a page renders as it loads; and a kept launch
  titled apart from a connected namesake, with the start of its launch ID
- **AgentRelayRegistryClockTest** (`relay/`) — how long the registry keeps what it holds, by its monotonic clock
  (`TestClock`'s `ticks`), whichever way the wall clock is set: a disconnected launch dropped 10 minutes after its last
  socket, a dropped launch's tombstone holding it from another identity for 10 minutes, and the longest idle launches
  the first to go past the cap of 100
- **AgentRelayRegistryRetryTest** (`relay/`) — what the registry refuses for now, to be tried again: with agent auth
  off, an agent registering a launch whose agent is still connected granted the relay (`isGranted`) but given nothing by
  its streams, as often as they open, until that agent goes, then taking the launch, its relay up; a waiting agent that
  goes, or registers again, waiting no more, so a wait left behind takes no launch later; and a Scrape now of a launch
  not connected or not relayed refused without anything sent (`scrapeNowRefusal`), only a refusal unsent told to the
  caller, never a request sent and then failed
- **AgentRelayRegistryScrapeNowTest** (`relay/`) — a relayed Scrape now's wait as its reply and its timeout meet, in
  virtual time (`runTest`): a reply that comes at the moment the timeout fires is what the scrape gets, never a timeout
- **RelayCopyResendTest** (`relay/`) — a full state sent while the copy shows another, the two sharing the copy's budget
  and what the proxy's total leaves it: a full state never ended, and restarted again and again, holding with the state
  shown at most the copy's budget, the newest shown in part, as being sent again; an honest agent's state sent again
  showing the old state while the new one fits beside it, then the new one in part, as being sent again, a change
  refused meanwhile, and the whole once it ends, at the defaults' 20,000 paths of 20 scrapes too; one built within what
  the shown one leaves never shown in part; an unfinished state let go of when its stream can't end it, but one the copy
  shows kept; a copy held to what the total leaves, asking for room only for a row its own budget holds; and the new
  state taking the shown one's room when the total, not the copy's budget, is full
- **AgentRelayRegistryTotalTest** (`relay/`) — the total every copy shares, `proxy.dashboard.agentScreensMaxMBytes`:
  thirty agents coming and going held within it, the newest three whole and the rest let go of, the oldest first; a
  connected agent's copy past it held in part, the total named as why, its next full state too, and no shown copy let go
  of for it; disconnected launches' copies let go of for room in order, those nobody watches first, then the watched,
  each the longest idle first, whatever order their agents registered in, by the monotonic clock though the wall clock
  was set back, their pages saying so until
  the agent returns, and with none left, the growing copy held in part; what a copy held leaving the total on every path
  it goes by (the last page closing, the sweep, the cap of 100, a reconnect with no page open, a full state unfinished
  as its agent goes or registers under a new launch) and counted after an update the copy refuses; a header held past a
  full total, and none of its rows; and a registry of the proxy's settings (`AgentRelayRegistry.of`) sharing the
  setting's total among its copies

Three support helpers also live here (not test classes themselves):

- **ProxyServiceMessages** — what an agent sends `ProxyServiceImpl`, for the specs that call its RPCs directly:
  `resultFrom`, `chunkedHeaderFrom`, `chunkFor`, `transferFrom` (a header, one chunk, and a summary), and
  `onConnection`, which runs a call on the connection the transport filter assigned an agentId to
- **DashboardFixtures** (`dashboard/`) — builders for the dashboard view models (`pathView`, `departedPathView`,
  `departure`, `agentView`, `scrapeRecord`, `activityEntry`, `snapshot`) with every field defaulted, `labelsOf` (a
  path's labels as the proxy keeps them once it registers), `scrapeResponse` (an agent's successful answer),
  `iconLinks` (a Prometheus and a Grafana link shown as icons), `pushedIds` (the regions a frame brings out of band),
  `shouldKeepClicks` (a frame's regions with something to click, each changed in place), and `renderFullPage` for the
  page a GET serves, shared by every spec in `dashboard/` but `ProxySettingsTest`, and by `PathHistoryTest` and
  `ProxyWebDashboardTest`, so a test names only the field it is about
- **RelayTestSupport** (`relay/`) — snapshot, path, discovery, settings, and activity builders for the relay specs,
  `honestSnapshot()` (an honest agent at the defaults), `relayBaseBytes()` (what a copy holds but its rows),
  `relayCopyBytes()` (what a copy with no budget holds of a state),
  `hostileCopy()` (rows a hostile agent sends in messages as full as the relay allows, with limits at 0),
  `fullStateUpdates()` (a full state's start, paths, and end), `messageOfSize()` (a message of a size on the wire),
  `answerScrapeNow()` (an agent answering the next Scrape now), `OpenPages` (the pages open in a registry, whose
  `connect` registers a watched agent, opens its streams, and feeds it a state, `AgentStreams`), the registry's `feed`,
  `withoutRetryMarks()`, `UpdateClock`, a clock that reads the next update's send time (plus a set skew), and
  `TestClock`, a wall clock a spec moves, with the monotonic clock beside it (`ticks`), which `advance` moves with it

### Unit Tests — Common (`common/`)

- **AgentTokenTest** — how the proxy and the agent read an agent token (`AgentToken`): the line breaks at its end
  dropped, and nothing else of a token a gRPC header can carry, a space at either end included; and a token with any
  other character, a line break before its end among them, refused by its setting's name, without the token
- **AgentValuesTest** — what the proxy does to a value an agent supplies before keeping or logging it: `truncate` never
  splits a surrogate pair; `shownValue` cuts and marks a long value and escapes every control character, line
  separator, and invisible formatting character, one outside the Basic Multilingual Plane included, so a value can't
  forge a log line or read as another, and `escaped` does the same but for the characters it is told to keep;
  `shownMessage` redacts a URL's credentials in an outside message, escapes it, and cuts it to a sentence or two;
  `pathCharacterProblem` names a control character, whitespace, `?`, `#`, or an invisible formatting character, and
  accepts every other character; `segmentProblem` names a `/` or `\` after the leading slash, encoded or not, and a
  dot segment, encoded or not, with or without `;` parameters; `pathProblem` names the first of either; and
  `labelsProblem` names a label service discovery can't serve, with the name escaped
- **BaseOptionsTest** — Shared CLI argument parsing, config loading, boolean resolution; the Int, Long, and String
  options' resolution, given an environment, taking the flag, then the environment, then the config, and parsing the
  environment only without a flag; in a forked JVM whose environment leaves out every `EnvVars` variable, a standalone
  agent given no config naming `--config` and `$AGENT_CONFIG` and exiting 1, a proxy or agent run in the directory of a
  config it's given by its bare name reading the config's includes, and theirs, a standalone agent or proxy whose config
  URL carries credentials exiting 1 on a setting it rejects, with one log line and no credentials or uncaught stack
  trace, a proxy given `--option=value` exiting 1 without the value, and its usage leaving out what `-D` sets; a config
  file that can't be read, or that requires one that can't, logged with the file and why; a standalone process's `debug`
  sets the `io.prometheus` loggers and leaves the root, and so gRPC's, at INFO, and its `warn` sets both
- **ChannelsTest** — `receiveCatchingWithin`, every wait that ends in a keepalive: an element that comes as the wait
  times out returned and the channel left empty (`lateArrival`), where a receive inside `withTimeoutOrNull` loses it;
  null once the timeout passes with nothing, the channel left to the next wait; an element already queued returned at
  once, even with no time to wait; the channel's closing returned with its cause; and an infinite timeout waiting with
  none
- **CommandLineErrorTest** — how the options report a command line the parser, JCommander, can't read
  (`CommandLineError`), through the parser itself, from an options file too: an option given with its value after an
  equals sign, or joined to it, named without the value; an argument that's no option, or that comes after a token, left
  out, and its place given; an option taken as another's value, and a `-D` value with no equals sign, shown without
  theirs; a value of the wrong type, and an options file that can't be read, named; the secret in no message, exception,
  or log line; and a value after a space read whole, one that begins as an option or ends in `==` included
- **ConfigLoadExceptionTest** — The public exception embedded hosts catch: message-only and with-cause constructors
- **ConfigUrlTest** — a config URL fetched through `ConfigUrlHandler`: its user info sent as Basic auth,
  percent-decoded, a user name alone with an empty password, a `+` and a second `:` kept in the password, and no header
  for a URL without user info; the credentials kept on a redirect within the URL's origin and dropped on one to another
  port; a redirect to another scheme, which the JDK doesn't follow, failing the load, naming where it went without
  credentials; a host with an underscore, as a Compose service's is, loading with its credentials sent; a user name with
  a `:` refused, naming why, without the password; a body past 16 MiB failing the load, and one at its cap loading where
  a byte more fails; a load that fails logging why, an HTTP 401 here, with no credentials in the line or the exception;
  a server that never answers failing at the read timeout; a body or headers still arriving, a body sent with a length
  or in chunks that stops partway, and a chunk extension dripped a byte at a time, which kept one JDK read going,
  failing at the fetch timeout, the timeout the chain's last cause, and the fetches left behind on daemon threads; a
  fetch still running at its deadline failing then as the timeout alone, and disconnected; one failing on its own
  failing with its own exception; an interrupted caller ending its wait, the interrupt kept; the default limits; a URL
  whose raw `@` leaves it no host refused, naming `%40`, and one with a space, a backslash, a `/`, a `?`, or a `#` in
  its password refused, naming why, each without the password; one whose password the URL class reads as a port and a
  path failing without the password in its log lines or the exception, though the JDK's message and Typesafe's name the
  URL, and so does an embedded agent's whose config from that URL fails validation, which Typesafe names by the URL,
  and a standalone process's options, which throw its entry point the failure shown, though a config file's failure
  keeps Typesafe's own exception;
  the URL as messages show it, masked from its `://` to its last `@`, its query's values redacted; and credentials,
  which the plain HTTP warning names, counted only for user info the handler reads
- **CommonSettingsTest** (`dashboard/`) — the Settings groups both dashboards share (`CommonSettings`): the About
  group with only the keys of the `-D` overrides; each TLS file named and a PEM only as set; the admin endpoints, the
  metrics endpoint and its JVM metrics, an embedded agent's metrics served in-process with or without the endpoint,
  the dashboard's address and login, never its password, the host names it answers to, by default or any with a
  login, its trusted proxies or none, Zipkin, and the log
  level, `info` when unset; and where the config came from (`configShown`): a file, a URL with its credentials redacted, in memory, or the
  built-in defaults
- **ConfigWrappersTest** — Factory methods for AdminConfig, MetricsConfig, ZipkinConfig; each JVM export flag,
  the proxy's and the agent's, turned on alone and read from its own setting, the others staying off
- **DashboardLoginTest** (`dashboard/`) — a dashboard's login read from a request's `Authorization` header: the right
  pair accepted; no header, a wrong username or password, a prefix of either, another scheme, a value that isn't
  base64, or one with no colon refused, never thrown on; the scheme matched in any case; a split at the first colon,
  so a password may contain one; non-ASCII values compared as UTF-8; the login page's form accepted only with both
  halves right; and neither value in its `toString`
- **DashboardServerTest** (`dashboard/`) — the request rules every dashboard shares (`DashboardServer`): where a login
  may send the browser (`safeNext`: a page under the base, never off-site, a protocol-relative or backslashed path, a
  tab, a newline, or a space, which a browser strips or trims, a path past the 2,048 characters the login page
  carries, a `.` or `..` segment, written out or with `%2e` in either case, before a query or a fragment, or the login
  page itself, at a root mount too), the session cookie named for the role and the port, so a proxy's and an agent's
  on one host differ, the WebSocket Origin check (own host, over http or https,
  `allowedOrigins`, an entry pinning the scheme of the host it names, foreign or malformed origins refused, and one of
  another scheme, or with a path, a query, a fragment, or user info), and the `allowedHosts` Host check against
  DNS rebinding, an `allowedOrigins` host with an underscore allowed as its Origin is, and an entry that isn't an
  origin still adding its host; changes waking the push loop at once, then at most once an interval, with the latest;
  and targeted changes gathered, the first at once, then every distinct one at most once an interval (`batched`, in
  virtual time)
- **DashboardPushTest** (`dashboard/`) — `DashboardServer`'s push loop over real sockets, serving a site the spec stands
  in for, with no proxy or agent, and ticking once an hour, so a frame comes only from the wake each case tests, within
  5 seconds: a change pushing a fresh snapshot to every page at once; a collect that throws logged once at ERROR, the
  loop pushing at its next wake, and costing a page's first push and its message's push alone, logged only at DEBUG, its
  socket kept open for the loop's next good collect; a render that throws logged at ERROR once a run and at DEBUG for
  the rest of it, a render between two runs ending the first; a page's last message, sent again, answered with a blank
  one and rendering nothing; a page's message that repeats what it shows rendering nothing, as does a run of messages
  that change only their count, the next frame carrying the latest count, and a burst of 50 messages rendering a few
  times at most, the latest last; a Log out naming no session, 100 of them, collecting and pushing nothing, and one
  naming a session closing its page (`VIOLATED_POLICY`) and no other; a script's socket let in by its Basic login kept
  open across the push loop's pushes, though it sent a stale session cookie too; a page whose socket never reads, after
  a frame larger than every buffer, holding up no other page's pushes when Log out or the push loop (its login past its
  age) closes it; on a 50 ms tick, such a page closed once its buffer is full, giving up its `maxSessions` slot; a page
  whose browser answers no ping, as a laptop that sleeps doesn't, closed by the server, its slot given up, with nothing
  logged above DEBUG; and a page whose socket write fails, sent to a channel closed or cancelled (a MockK constructor
  mock of `SessionOutbox`) while the page keeps its socket open, ended, its connection dropped and its slot given up
- **DashboardResponsesTest** (`dashboard/`) — what `DashboardServer` answers over real sockets, serving a site the spec
  stands in for, with no proxy or agent: with framing refused (`framingEnabled = false`), every response refusing it
  and carrying the script policy, `nosniff`, and `Referrer-Policy: same-origin`, each once (`SecurityHeaders`, with
  `frame-ancestors 'none'` and `X-Frame-Options: DENY`), a page, a fragment, an action, an asset, a brand mark beside
  its own `sandbox` policy, the root's redirect, `/session`, a foreign Origin's and a foreign Host's 403, a 404, and a
  500 included; without a login, no `Cache-Control` on a page, and the assets' year-long one, `immutable`; with a
  login, `no-store` once on every response but the assets, the login page, a 303 to it, a 401, a 404, and a 500
  included, and the assets' year, the scripts' served gzipped to the session too; the dashboards' htmx a copy in the
  library, the same as its WebJar's files; every versioned asset, htmx, its WebSocket extension, each script, and a brand
  mark, kept for good, its bytes to a client that takes no gzip, and
  gzipped, gunzipping to them exactly, to one that does, each with `Vary: Accept-Encoding`, and htmx's bytes, compressed
  by no one, to a client that takes deflate alone, refuses gzip, or asks for `identity`; each asset route serving the
  file its path names, whatever a query of the same name names; and
  an `Origin`, then a `Host`, of `ESC[2J` and 5,000 characters more, sent twice from one address over a raw socket,
  since the HTTP client refuses a control character, refused with 403, each told to the server's `onRefusal` by its
  header (a MockK handler for the Origin's), and logged at INFO and then DEBUG, the escape written out and the line
  under 400 characters; framed by its own origin only (`Framing.SAME_ORIGIN`, framing off with
  screens listed), every response saying so once (`frame-ancestors 'self'` and `X-Frame-Options: SAMEORIGIN`), a page
  outside the base path included; the session cookie set at the base path and at the page outside it on sign-in, and
  expired at both on sign-out, and only at the root at a root mount; a page outside the base path
  sending a browser to the login page and a login returning to it, and to nothing else outside the base; a HEAD of
  the base path or `/session` answering 204 before any login, while any other HEAD, and a GET of `/session`, still
  need one; the login page sending a browser with a session on to its `next`, or to the base for one a login may not
  return to; a browser's saved Basic login ignored without `Sec-Fetch-Mode`, as over plain http, a navigation, the
  page's fetch, its action, and its WebSocket handshake refused, while a script's is read, with `HX-Request` too; the
  root sending a browser to the site's home before any login, and at a root mount, where the root is the
  dashboard's page, to the login page; a sign-in and a Log out each logged at INFO with the client's address, and a Log
  out naming no session not logged; past the limit on wrong logins from every address, an address that logged in
  rightly let in again, through a trusted proxy's `X-Forwarded-For`, and any other refused; ten wrong logins, each
  naming a fresh client in a `Forwarded` header, counted and logged by the peer's address, with no trusted proxy
  and with the peer one, the next login refused with 429; and with framing enabled,
  the default, no response with either framing header, but every one with the script policy, `nosniff`, and the
  referrer policy, a login's `no-store` and a brand mark's `sandbox` policy kept
- **DashboardServerSecondPageTest** (`dashboard/`) — `DashboardServer` serving a second kind of page over real
  sockets, as the proxy's agent pages, for a site the spec stands in for, with no proxy or agent, ticking once an
  hour: a socket on one of the site's extra event paths shown the site's initial view of its route, and its messages
  read with the route's parameters, never a query's, while the base's shows nothing until it says; a targeted change
  pushing the recent snapshot at once to the pages whose view it matches and to no other, collecting nothing, and one
  whose collect or predicate throws costing only its own push, a run of throwing predicates logged at ERROR once and
  then at DEBUG; an empty frame sent to no page, the last frame's kept value staying; the site told every open page's
  view as sockets open, change what they show, and close, a call that throws costing only itself, and a session the
  server ends (a Log out of a socket that never answers its close) told gone at once, while its socket still holds its
  slot; a quiet path's login check, and a `HEAD` of `/session`, not counting as a request, so a login that makes only
  those every second ends at its idle limit while one checked by a request doesn't; an extra path's sockets closed
  (`VIOLATED_POLICY`) when the push loop finds their login ended, and counted, with the base's, against `maxSessions`, a
  second socket on either route refused; and a page past `maxSessions` refused with a 503 before its socket opens, once
  the login and the Origin check let it in, with a warning that names the setting, at DEBUG when it comes again
- **DashboardServiceTest** (`dashboard/`) — a dashboard's service lifecycle over a mocked `DashboardServer`: a
  server that fails to start stopped, so Ktor's shutdown hook and application don't outlive it, with a stop that
  fails attached to the start's failure; and a server that starts stopped only when the service stops
- **DashboardSessionsTest** (`dashboard/`) — a dashboard's login-page sessions: a new one valid and a token never
  issued, null, or empty not; 43 base64url characters, distinct each time; ended 24 hours after its last request,
  which a request restarts, and a check that isn't a request doesn't; 7 days after it began however recently used;
  ended by removal, which says whether there was one; the least recently used dropped past the cap, a check that isn't
  a request leaving a session's place in line; and an expired one forgotten
- **DashboardAssetsTest** (`dashboard/`) — the dashboards' scripts: each of `FILES` loads from the classpath, gzipped
  as it loads, smaller and gunzipping to its bytes, as `load` gzips any script, the version is a 12-character hash
  prefix that changes with any script's bytes, moved across a file boundary too, an unknown script has no bytes and no
  url, a missing one fails the load naming it, a url sits under the base or at the root; `bar.js` runs with no guard
  against a second run, names the theme button after each htmx swap, writing only a change, owns the button's click,
  and shares `typingIn` (editable text, a text area, a select, or an input but a checkbox), which the page scripts call
  and no longer define, `request`, which adds the `HX-Request` header to a caller's options, and `sessionEnded`, which
  reloads on a 401, the page scripts making no request of their own but the screens page's probes; and a page's tags
  (`pageScripts`) are `bar.js`'s, with no config, then its own, with its config as JSON that parses back exactly, both
  deferred
- **DashboardScriptContractTest** (`dashboard/`) — the Kotlin constants each dashboard script spells as a literal, a
  table per file of `DashboardAssets.FILES`, each constant as the snippet its file spells it in, built from the
  constant, so a constant renamed in Kotlin alone fails the build: for `bar.js`, the theme button's id, the live
  region's, the theme's storage key, and the `HX-Request` header; for `screens.js`, the page's element ids, the
  proxy's, the grid's, and the agents' screen ids, the message key that tells a frame whether its pane is shown, and the
  relay glyph's class, the words an agent's screen is shown through, and its picker group's label; for
  `dashboard.js`, the dashboards' element ids and attributes (the status bar, the tabs, the search, the column guide,
  the scrape-now panel and buttons, the copy buttons, Log out), the search's parameters, the screens page's message
  key, and the scrape-now result's close button's name
- **DashboardThemeTest** (`dashboard/`) — the dashboards' theme: a dark rule written for the system's dark preference
  unless the page is set to light and for a page set to dark, with a selector or at `:root`; the tokens' dark colours
  under both, and the browser's own widgets following the choice; every text colour (`--ink`, `--ink-2`, `--ink-3`,
  `--ok`, `--warn`, `--crit`) clearing 4.5:1 on `--surface-2` in each token block, and a hovered row's address line
  on `--surface-3`; the head's script applying only a stored light or
  dark; and the theme button, one button named Theme until the script names it, showing the theme in force's icon from
  the page's `data-theme` with the icon buttons' glyph, and sharing the bar's end with Log out in one box; and the
  bar's tail, the status and the buttons after it in one box, with the rules that keep it beside the tabs or move it,
  whole, to a row above them, and drop its floor below 720px
- **DeferredInterceptorsTest** — the client and server interceptors that build their delegate on the first call, once,
  and again on a later call if building it failed, which lets the Zipkin tracing interceptors be installed before the
  reporter they need exists
- **EnvVarsTest** — Every variable, by name; each typed `getEnv`, read through a lookup, giving the default for an unset
  variable, a set one's value read as the default's type, and refusing, naming the variable, a value its type can't
  read; every variable, `EnvironmentSetting`'s, `HttpProxyVariable`'s, and those the `Makefile` sets with `?=`, left out
  of the specs' environment by the build; the strict number
  and boolean parsers; and `valueIn`, which reads a blank `PROXY_HOSTNAME` or `DASHBOARD_USERNAME` as unset, so the
  config's value stays, and keeps every other variable's empty or blank value, and a port variable that holds a
  Kubernetes Service's address as unset too, with a line in the log that names it, where any other value that isn't a
  number is refused
- **ExitOnFailureTest** — the exit status the fat JARs' launchers give a service that fails while it runs
  (`exitOnFailure`): 1, once the listeners added before have logged why, and none for a failed start, a failed stop, or
  a clean one; and the launchers themselves, each in a JVM of its own, ending with 1 on a `StackOverflowError` (a MockK
  constructor mock) and 143 on SIGTERM, while an app that calls `Agent.main` or `Proxy.main` goes on after one
- **ExpositionTest** — how the agent's metric filter and the dashboard's scrape-now both read a text exposition body:
  `isTextContentType` takes a blank, `text/plain`, or OpenMetrics content type, whatever its parameters and case, and
  nothing else; `isProtobufContentType` takes the Prometheus protobuf type alone, as loosely; `firstNonBlank` finds a
  line's first token within its range; `endsWithEofLine` finds a last line of
  `# EOF` alone, before its end, and not one that only ends in it or is indented, and `hasEofLine` one with blank space
  after it; `isPage` takes HTML, XML, or JSON for a page by both its content type and its first character, past a byte
  order mark and blank space; `commentFamily` opens a family on a
  HELP, TYPE, or UNIT line, with a tab or several blanks between the tokens and a quoted name unquoted, spaces and all,
  and on nothing else: another comment, a keyword with no name, a quote left open, or a line that doesn't start with
  `#`; `familyComment` gives a TYPE line's type with its family, and a HELP or UNIT line's none; and `unquote` unescapes
  a backslash, a quote, and a line feed, and returns null for a quote its range doesn't close
- **JulToSlf4jTest** — the bridge the fat JARs' launchers install from java.util.logging, which gRPC logs through,
  to SLF4J (`routeJulToSlf4j`): a java.util.logging record reaches Logback at its level, in place of the console
  handler a JVM starts with, and a second call installs no second bridge
- **KeyedThrottleTest** — the at-most-once-an-interval throttle behind the refused-connect WARN: a key passes once and
  not again until its interval is over, a refused call neither restarts the interval nor takes a new mark (a MockK time
  source), each key has its own interval, past its cap the key asked about least recently is forgotten and passes as a
  new one, an interval or cap that isn't positive is refused, of concurrent calls for one key exactly one passes, and a
  forgotten key passes again at once (`forget`), the others keeping their intervals; past `maxPassesPerInterval` a new
  key is refused, and not remembered, until a new interval, the first such one told apart (`admit`'s `CAPPED`), and
  `forWarnings` passes twenty keys a minute; `warnThrottled` logs at WARN, or the level it's given, when its key passes,
  the first line the cap refuses in an interval saying the rest go to DEBUG, and at DEBUG otherwise (a MockK logger and
  throttle too)
- **KeyedThrottlesTest** — a throttle for each kind of an owner's enum (`KeyedThrottles`): each kind's its own, a key
  that passed for one kind passing for another, each kind keeping its own cap on the clock it was given, and a warnings
  throttle by default
- **LoggingIncluderTest** — a config's includes (`LoggingIncluder`), from a file or a URL: each read as Typesafe Config
  reads it, those in an included file and those named without an extension too, each file as its extension says; one
  left out logged with why, at WARN when it can't be read, for its permissions, a directory's, a directory in its place,
  a missing extension, or an answer that breaks off, and at INFO when it isn't there, a `file:` URL's as a file is; an
  included URL's login masked; and a load that failed before still failing: a required include, wherever it is, an error
  in an included file, or a URL whose server fails, or whose answer breaks off, asked for only once
- **LoginHtmlTest** (`dashboard/`) — a dashboard's login page: the heading it is given, escaped, a form posting to the
  login route with labeled, autocompleting, length-capped fields and one Log in button; after a failure the alert, the
  username kept, and the password focused, and without one neither; the alert for too many wrong logins; the next path
  and the username escaped; a root mount posting to `/login`; nothing loaded from anywhere; and the dashboard's color
  tokens, in both themes; and the dashboard's stored theme applied in its head, its one, inline, script
- **SessionOutboxTest** (`dashboard/`) — the frames a dashboard session has waiting (`SessionOutbox`): one always
  queued when none waits, whatever its size; one refused once the waiting frames' characters would pass the limit, or
  the most frames wait; frames written in order, each counted until its write returns; and a closed outbox refusing a
  frame and ending its drain once the queued ones are written
- **LoginLimiterTest** (`dashboard/`) — a dashboard's limit on wrong logins: an address under it let in, one at it
  refused and no other, let in again once its oldest wrong login is a minute old; every address refused at the overall
  limit, until its oldest is a minute old, but for one that logged in rightly within the week, which still meets its
  own limit, and is refused once its login is a week old; the addresses of one IPv6 /64 sharing a limit, and no other
  /64's; at most so many addresses remembered, the least recent going first; and only the wrong login that reaches
  the limit saying so (`recordFailure`'s answer, which the server's one WARN that it's refusing logins reads)
- **MetricBuildersTest** — the metric builders keep no exemplars and only classic histogram buckets; a `sampledGauge`
  value that throws is reported as NaN instead of failing the scrape, and a sampler that throws outside a value is left
  out of the scrape, with what it reported, while the registry's other metrics are still scraped; and `setToCurrentTime`
  sets Unix seconds, which the dashboards' `time() - *_start_time_seconds` panels assume
- **NonFatalTest** — `runCatchingNonFatal`, which the agent's connection tasks and per-path calls catch failures
  with: a result, or an exception as a failure, returned, but a JVM `Error` (`OutOfMemoryError`, `StackOverflowError`,
  `AssertionError`) and a `CancellationException` rethrown
- **OptionsInputTest** — how the options read what they're given: a flag given in an `@file`, or quoted, counts as
  given; a `-D` value keeps its backslashes; a config file of any other extension, or none, is read as HOCON, a
  `.props` file as properties, and a name that isn't a file as a basename; and an in-memory config gets the built-in
  defaults on a thread whose context class loader is none, or one that can't see them
- **ProxyEndpointTest** — what the agent takes for a proxy's address: one with more than a host and a port, or with a
  host that can't be one, refused with what to write; each form the agent can dial taken, a name with an underscore
  included; a login dropped, and in no message, an escaped one, nor in a setting's addresses as they're shown, even one
  split at a comma; and the login in a text that quotes an address masked, in time linear in the text
- **PlainHttpConfigTest** — a config read over plain `http://` still loading, with a startup warning naming its URL,
  credentials masked, which says, for a URL with user info alone, that its credentials go in the clear; and only a URL
  without TLS counting as plain HTTP
- **ScrapeNowHtmlTest** (`dashboard/`) — the scrape-now result panel, the proxy's and the agent's: the status, path,
  facts, and start of the body; a body's families and samples shown only when it is in a text format, its content type
  either way; a cut body and an EOF named; an agent's size after its filter, and a cut body as the filtered one's
  start; a failure's reason without a body; the body escaped; a refusal and why; and sizes in bytes, KB, or MB
- **ScrapeNowLimitsTest** (`dashboard/`) — the limits a dashboard's scrape-now runs within (`ScrapeNowLimits`): a
  group's scrapes past four at once refused while another group's, and the group no caller names, still run; the group
  no caller names holding four at once for every scrape in it; a group that's done leaving nothing behind, its places
  back, one whose scrape throws too; a path at most once a cooldown, keyed whatever its group; and a scrape that gives
  its path's cooldown back (`giveBack`) leaving the path free to scrape again at once
- **ScrapeResultsTest** — ScrapeResults data class, error code mapping, timeout handling, protobuf conversion, and
  `asDashboardScrape`, which marks results without changing any other field or what is sent to the proxy; `errorCode`
  logs a failure's message escaped and cut
- **ScrapeTracingTest** — a scrape's spans, the proxy's scrape and forward spans and the agent's fetch span, form one
  trace, the fetch joining it through the context the proxy sends; at a sample rate of 0 none is kept, the agent's
  included; a context that carries no trace begins one at the agent's rate; a rate keeps its share, one that isn't a
  whole percent included, and of each of several paths scraped in the same order each time; a heartbeat
  is never sampled and every other gRPC call is at the rate; a call served, over an in-process server, is sampled at the
  serving side's rate whatever its metadata's trace says (sampled, not sampled, or debug, a heartbeat included), and
  still joins the caller's trace; an extracted trace loses its decision and keeps its IDs and extra fields; a span's
  outcome, status, and error tags; `traced`
  finishing its span with what the block returned, a cancellation, or the error it threw, and running the block alone
  without a span; closing closes the process's tracing; and a call through the gRPC client interceptor reports its
  client span to the process's tracing
- **SecurityHeadersTest** (`dashboard/`) — the policy every dashboard response carries (`SecurityHeaders`): the hash of
  each inline script the pages render, the theme script and the login page's, named in its `script-src` beside
  `'self'`, computed apart; `object-src`, `base-uri`, and `form-action` refused but for `'self'`, and each `Framing`'s
  `frame-ancestors` added to it, or none; and no dashboard source or script using an htmx feature that needs eval
  (`hx-on`, a `js:` or `javascript:` value, or a trigger's filter), which the policy would refuse
- **ShownThrowableTest** — a throwable as a log shows it (`ShownThrowable.of`): one whose messages need nothing done
  given back as it is, and otherwise each message in its chain, a looping chain's to a bound, with its class, put
  through the redaction it's given first, its URL's credentials redacted, and its control characters escaped, keeping
  each stack, so a logged stack trace carries no control character from a message; `logStreamFailure` showing a
  status's description and an exception's message escaped, in its line and its stack trace; `shownRootCause` naming a
  chain's last cause as shown, its message put through the redaction it's given first, stopping on a chain that loops;
  it and `shownSummary` naming a throwable with no message, or a blank one, by its class alone; and `summary` joining
  the class and message with its separator, the message shown as it's told
- **SharedCollectorsTest** — the collectors every agent (or proxy) in a JVM shares register on the first acquire
  and unregister, with their series cleared, on the last release; register again after a registry clear; create a
  counter's series that start at zero again at each registration, after a release cleared them; and, when the registry
  rejects one, leave none of them registered
- **SettingsSchemaTest** — the settings schema the jar carries is `config/config.conf`, and `SettingsSchema` finds the
  keys of a config's `agent` or `proxy` section it doesn't declare, by their full paths: a nested key, a list entry's
  field with its index (`agent.pathConfigs[0].urll`), and an unknown section once, not each key in it, never another
  root, the other side's section, or a declared key of another shape, which `ConfigVals` rejects; the nearest setting it
  suggests, by the only declared key with the same last segment (`agent.maxConcurrentClients` →
  `agent.http.maxConcurrentClients`) or a small edit distance, ignoring case, a list entry's field matched only against
  that entry's fields, and the index put back, and none for a key near nothing or a name several sections share
  (`agent.port`); a list given as numbered keys (a `.properties` file's, or `-D`'s) checked as a list; a schema without
  the section checking nothing; the warning's text, a key a list's entries repeat told once with how many more entries
  have it; and that an agent or a proxy loading a config file, a `-D` setting, or an embedded agent's `setting()` warns
  once for each unknown key, while every example config, `simple.conf`'s two sections and root of its own included,
  warns about nothing; and with WARN off, the config not read at all (a MockK `Config`)
- **SettingsViewTest** (`dashboard/`) — the Settings view's region both dashboards render (`SettingsHtml`): a section
  header for each group and a row for each setting, escaped, a moment shown as a time, out of band in a push, and an
  empty state; and the wording both use (`SettingText`), a secret only as set and TLS material only by its source
- **SnapshotCacheTest** (`dashboard/`) — the snapshot cache a dashboard's pages and sessions render from: one collect
  per refresh interval however many reads, a fresh collect for the push loop's tick that the reads after it share,
  shared by concurrent reads, and none reused across a change, even one landing mid-collect
- **StaticAssetTest** (`dashboard/`) — a versioned asset (`StaticAsset`): its bytes kept, and their gzip made once, as
  it's made, smaller and gunzipping to them, an empty one's too; and which `Accept-Encoding` headers allow gzip, as
  Ktor's Compression plugin reads them: gzip's own quality, in any case, or else the wildcard's, above zero, none for
  no header, `identity`, deflate alone, or `x-gzip`, gzip named outright overriding the wildcard both ways, and a
  quality outside 0 to 1 read as 1
- **TeardownTest** — the steps the proxy and the agent release what they hold with, as they stop and when their
  startup fails (`Teardown.kt`): `runEachOrThrow` runs every step, even after one that throws, and throws the first
  failure with the rest suppressed; `startOrRelease` runs every release step only when the start fails, and throws the
  start's failure with theirs suppressed; and `stopUnlessFailed` stops a running service, terminates one that never
  started, leaves one that FAILED alone, since its wait to terminate would throw, and throws for one that fails to stop
- **StopAllTest** — the harness's teardown, `TestUtils.stopAll`, over plain Guava services, so no port is bound: every
  service stopped though another's stop fails, and that failure thrown; the first service's failure thrown, with the
  others' suppressed, whichever fails first; the services stopped even when the caller's coroutine was cancelled, and
  a stop's failure thrown to that caller, not its cancellation; and a service already stopped or failed skipped,
  rather than its failure thrown again. And `TestUtils.withTeardown`, which the harness specs stop their services
  with: the teardown run after the block, and the block's value returned; a teardown's failure thrown after a block
  that succeeded; the block's failure thrown, with the teardown's suppressed in it, not replaced by it, as a `finally`
  replaced it, and thrown alone when the teardown throws that same failure; and the teardown run when the block returns
  from the function around it
- **TestPortsTest** — every port in `TestPorts` is distinct, so no two specs can bind the same port, and below 32768,
  outside the ephemeral range the OS hands out to outgoing connections; and none a spec binds is a host port a demo
  publishes (its `docker/compose.yml` ports, its kind configs' `hostPort`s, and its `demo.sh` port defaults), so a
  spec run while a demo is up doesn't reach the demo's container. The constants that mirror the product defaults skip
  the 32768 and demo checks, by name, since no spec binds them on the host. Each port constant in the subprojects'
  tests (`*_PORT = <n>`, in Kotlin or Java), which can't use `TestPorts`, is a `TestPorts` port that no root test
  source uses, as `STARTER_PROXY_*` and `KTOR_PLUGIN_PROXY_*` are, so a subproject's spec never binds a harness port
- **TlsMaterialTest** — TLS material given as PEM text (`*Pem` settings, `*_PEM` env vars): a value is read as PEM,
  as base64 of PEM (wrapped in lines or not), or as PEM on one line with literal `\n` escapes, each from its first
  `-----BEGIN` line on, past text such as OpenSSL's `Bag Attributes`, and anything else is refused without the value
  in the message; a file and a PEM for the same material are refused; server and client
  contexts from PEM, from a mix of PEM and files, and, with no PEM, from common-utils' file builders (MockK); malformed
  PEM armor refused without its content; a file that exists but can't be read, and a context the TLS builder can't
  build (a MockK static mock of `GrpcSslContexts`), refused as an invalid setting, naming the settings; and the options
  resolve each `*Pem` setting, turn TLS on with it, log only whether it is set, and, embedded, throw
  `ConfigLoadException`, for a file the agent can't read too; a source's earliest certificate expiry from a file and
  from PEM, an intermediate's that expires before its leaf (`staggered-chain.pem`), its certificates' for a source that
  holds its private key too, in either order, none for a source not given, read without logging the read again, and
  none, with a WARN naming the setting and not the value, for a source with no certificate it can read; and the expiries
  by material, without a collection not given or not readable; RSA and EC keys in their older forms, from a file, PEM,
  and base64, finishing a mutual TLS handshake over an in-memory channel; a text's first key the one used; a key that
  can't be used refused on both sides with its setting, file, and reason, and never its content; and a server's key that
  isn't its certificate's refused, where a client's isn't, nor one that finishes a handshake, however its chain is
  written, nor any when a certificate can't be read
- **TrustedProxiesTest** (`dashboard/`) — the reverse proxies whose `X-Forwarded-For` names a dashboard client: with
  none listed, or from a peer not listed, the peer is the client and its header is ignored; from a listed peer, the
  rightmost entry that isn't a listed proxy, across one header line or several, the leftmost when every entry is one,
  and the peer for a header that's empty or holds something other than an IP address before the client; an entry's
  port or brackets dropped and its address shown canonical; a range's prefix boundaries, IPv4 against IPv6, and a
  mapped address; startup's refusals, naming the setting and the entry (not an address or a range, a prefix too long,
  bits set past it, a range that holds every address); a request's peer and header lines read, and with none
  listed, its header not read at all (MockK); and a client's key for a per-address limit (`clientKey`), an IPv6
  address's /64 and anything else, an IPv4-mapped address or text that is no address, as it is
- **UrlLoginTest** — how a login in a URL is masked before the URL is shown (`UrlLogin`), through `sanitizeUrl` and
  `sanitizeUrlsInText`: one with an unencoded slash, question mark, hash, or backslash in it, in a URL with no scheme or
  colon, or any number of slashes, and in a URL another holds; a URL's host shown with an `@` after it; a long word read
  in linear time; and why a fetch failed, kept where the client read the whole login, and replaced where it couldn't
  (`withoutLogin`)
- **UtilsTest** — Utility functions: parseHostPort, parseEndpointList, sanitizeUrl, appendQueryParams, toJsonElement,
  setLogLevel, each name setting its own level, in any case, exceptionDetails, which names an exception with no message
  by its class alone; an endpoint with no host, or with anything but `:port` after a bracketed IPv6 address, refused;
  failureKey, which keys a failure by its gRPC status code, wrapped or not, and one without a status by its class, and
  its message only when asked; setLogLevel without Logback warning and setting nothing, and no main class but
  `LogbackLevels` naming a Logback class, since the library leaves Logback to the app

These support helpers also live here (not test classes themselves):

- **TestPorts** — canonical port constants shared across the unit, harness, and container suites, so no test
  hard-codes a port literal. The ones that mirror the proxy/agent config defaults and the fixed container ports are
  for asserting those defaults and for container-internal ports; anything a test binds on the host uses a dedicated
  entry instead, one no demo publishes, since a proxy, agent, or Prometheus already running on the machine holds the
  defaults. `TestUtils.startProxy` / `startAgent` bind the `HARNESS_*` gRPC, admin, and metrics ports unless a spec
  passes its own
- **TestCerts** — the repository's test certificates (`testing/certs`): their paths, text, and base64, for the specs
  that give TLS material as PEM, and their NotAfter dates, with a chain whose intermediate expires first, a client
  certificate and key another CA signed, and RSA and EC keys in their older forms
- **TestOptions** — factories that build `ProxyOptions` / `AgentOptions` from a list, `ConfigVals` from a HOCON
  fragment merged with the reference config, and `ProxyOptions` / `AgentOptions` from a temp config file; and
  `shouldBeRejected`, the `ConfigLoadException` an embedded agent throws for a setting it rejects, with the
  `IllegalArgumentException` that rejected it as its cause; and `thrownByStart`, what an embedded agent's start threw,
  stopping one that started anyway
- **SettingsTestSupport** (`dashboard/`) — lookups into a Settings view's groups (`group`, `value`) and all of its text
  (`text`), to search for a secret, shared by `CommonSettingsTest`, `ProxySettingsTest`, and `AgentSettingsTest`
- **ScriptTestSupport** (`dashboard/`) — a dashboard script's bytes and text (`scriptBytes`, `scriptText`) and a
  function's body in it (`functionBody`), a classpath resource's bytes (`resourceBytes`), a file of the htmx WebJar
  the dashboards serve (`htmxText`), and the script tags a page renders, read back from its markup: each deferred
  file's URL in its head and its `data-config`, parsed
  (`scriptTags`, `scriptSrcs`), the inline scripts (`inlineScripts`), and any script in its body (`bodyScripts`); and
  the checks of what a dashboard serves at a versioned URL: `shouldServeAsset`, an asset's bytes as its type, kept for
  good (`YEAR_CACHED`, `max-age=31536000, public, immutable`), plain to a request that takes no gzip and gzipped to one
  that does (`gunzip`), each with `Vary: Accept-Encoding`, and `shouldServePageScripts`, which checks a page's scripts
  are the files it should load, in order, each served so, to the session when the page has one, and a 401 without it;
  and `shouldPrecede`, snippets in the order a text first holds them, failing on one it lacks, every spec's check of
  an order, `CiHygieneTest`'s of the release's steps among them; shared by the script specs, the page specs,
  `DashboardResponsesTest`, and the harness specs that fetch the scripts
- **EmbeddedTestServer** — `EmbeddedServer.startAndAwaitReady()`, which starts a Ktor server with `wait = false`
  and polls with real HTTP probes until it serves several consecutive clean replies before returning the port, and
  `servingFile`, which serves one file, a config read from a URL, on a loopback port for the length of a block
- **RawSocketServer** — `rawServer(respond) { port -> … }`, a plain socket server on a loopback port that runs
  `respond` with each connection it accepts, on a daemon thread of its own, for the length of a block, then closes
  the server and every connection it accepted, which ends a client still reading one; for a response no HTTP server
  sends, one that stalls, drips, or is cut short, shared by `ConfigUrlTest`, `AgentHttpServiceTest`, and
  `EachAddressEngineTest`; and what the specs that speak HTTP over a plain socket share, `Socket.readHead()`, a
  request's lines through its last header, `Socket.sendGet(target, headers)`, and `rawRequest(port, target, method)`, a
  request's whole answer as it came, body and all
- **WithoutAccess** — `File.withoutAccess { … }`, which runs a block with a file or directory closed to everyone, and
  skips it as root, which opens any file; shared by the specs of a config, an include, or a certificate that can't be
  read
- **ConnectProxy** — `withConnectProxy(login) { httpProxy, address -> … }`, an HTTP proxy that only tunnels, on a
  loopback port for the length of a block, to anyone or to whoever sends its login, and lists the tunnels it opened and
  refused, shared by `HttpConnectProxyTest`, `TargetCertificatesTest`, and `AgentHttpProxyTest`; and
  `withProxySelector(selector) { … }`, which runs a block with another `ProxySelector` as the JVM's
- **ReloadedClassPath** — this JVM's class path, or a part of it, loaded again in a loader of its own, for the specs of
  an agent in an app whose class path differs: `RuntimeLibrariesTest`, `ProxyChannelTest`, and
  `RegistryMetricsSourceTest`
- **SilentPort** — `withSilentPort { port -> … }`, a loopback port that never answers a connect, as a gone host's
  doesn't, by a listening socket whose backlog is full, for `AgentGrpcServiceTest` and `EachAddressEngineTest`
- **LogCapture** — `captureLogs<T>(level) { … }`, which runs a block and returns what `T`'s logger emitted, optionally
  at a lower level, restoring the logger's appenders and level afterward, `watchLogs`, which gives the block the events
  as they're logged, to wait for a line another thread logs, `levelsOf(text)`, the levels of the captured lines holding
  some text, in order, and `withLogLevelsRestored`, which puts the root and `io.prometheus` loggers' levels back after a
  block that sets them, as a `logLevel` does
- **TracingMocks** — `collectInto(spans)`, a span handler that keeps a copy of each span a Tracing finishes, as it was
  when it finished, for the specs that read what was traced, and `collectingScrapeTracing(spans)`, a `ScrapeTracing`
  whose spans land there
- **MetricsMocks** — `mockProxyForMetrics()` / `mockAgentForMetrics()`, mocks that stub only what `ProxyMetrics`
  and `AgentMetrics` read when they are built and scraped, for the metrics specs and `misc/DashboardMetricNamesTest`,
  the proxy's with no paths counted and an empty relay registry, and the agent's with no path waiting, no relay, and no
  in-process source; and `CountingProxyMetrics`, a relaxed `ProxyMetrics`
  whose counters and connection duration histogram are real, unregistered collectors, so a spec reads what a call
  counted (a relaxed mock's labeled counter can't be incremented: its `labelValues` answers a plain
  `DataPoint`); `CountingAgentMetrics`, the agent's counterpart, its collectors labeled `launch_id` first; and
  `registeredMetricNames()` / `registeredSnapshot<T>(name)` / `registeredCounts(name, label)`, what the default
  registry holds; and `written(writer)`, what a format's writer, protobuf's unless given another, writes of a registry's
  snapshots, and `protobufNames(body)`, the families in a protobuf body
- **DeadlineExceeded** — `deadlineExceeded(elapsed)`, a `DEADLINE_EXCEEDED` `StatusException` described as
  grpc-java describes one, elapsed time included, for the specs that check a repeating failure is compared by its
  status code rather than its message
- **DaemonAwait** — `awaitOnDaemonThread { … }`, which runs a block on a daemon thread and suspends until it
  returns, so the spec's timeout can fail a CPU-bound call, such as a backtracking regex, that ignores cancellation
- **LateArrival** — `lateArrival(wait, arrive)`, what a timed wait returns when something arrives just as its timeout
  passes: on runBlocking's one thread, the wait suspends, the arrival runs while the thread is held, and the thread
  stays held past the timeout, so the wait's resumption and its timeout meet without a race, and a wait that takes an
  element and is then cancelled by its timeout loses it every time
- **ReachableAfterGc** — `reachableAfterGc(refs)`, how many weakly held objects something still holds once the garbage
  collector has had its chances, for the specs that check a stream lets go of what it has read
- **Lincheck** — the Kotest tag every `*LincheckTest` carries, which the default test run excludes

### Unit Tests — Misc (`misc/`)

- **AgentProtocolDocTest** — `docs/AGENT_PROTOCOL.md`, which an agent in another language is written from, gives the
  causes the agent retries a refused path for (`AgentPathManager.RETRYABLE_CAUSES`), how many paths the JVM, Go, and
  Rust agents ask for at once, the limits every proxy has, how long an agent may take to open its request stream, and
  the time the conformance suite allows a program to exit. `WebsiteConfigKeysTest` checks the settings and defaults it
  gives
- **AgentSkillTest** — the plugin users' coding assistants install (`plugins/prometheus-proxy`): every fenced code
  block of its skill, at any indent, as a list item's, is the snippet section the `<!-- snippet: file:section -->`
  comment above it names, found from the docs site's snippet base paths, so it shows what the build compiles or tests;
  every link the skill makes to the docs
  site reaches a page and the section it names, and every link to a file of its own reaches the file and section; its
  `SKILL.md`'s front matter names it as its directory is named, in lowercase words of at most 64 characters, with a
  description of at most 1,024, and the file runs to at most 500 lines; and `.claude-plugin/marketplace.json` lists the
  plugin, at its directory, whose manifest names it as the skill is named, at the version the docs' Maven coordinate
  gives. `WebsitePages` adds the skill's files to the pages whose config keys, defaults, and metric names
  `WebsiteConfigKeysTest` and `DashboardMetricNamesTest` check, and `ConfigFileKeysTest` checks its HOCON blocks
- **TestRunLocksTest** — a test run holds the locks its build took for it (`TestRunLocks` in `build.gradle.kts`),
  so another checkout's run finds them taken, and each lock's file names this checkout (see Runs in Two Checkouts)
- **CiHygieneTest** — every job in `.github/workflows` sets `timeout-minutes`, every tool image the `Makefile` runs
  (`*_IMAGE`) and every third-party image `ContainerTestSupport` gives the container suite is pinned by digest, in a
  form Testcontainers pulls by digest, the suite's Prometheus is the `Makefile`'s, every image each demo's compose file
  (`demos/*/docker/compose.yml`, every demo's but the Kubernetes demo's) pulls is pinned by digest and any Prometheus it
  runs is the `Makefile`'s, as is every image the Kubernetes demo's manifests and kind configs (`demos/kubernetes/k8s`
  and `demos/kubernetes/kind`) name, the kind node image among them, every `astral-sh/setup-uv` step installs a pinned
  uv, the same one in each, the Kubernetes and CRD schemas `helm-lint` validates against come from fixed commits, and
  the `helm` job keeps them for its next run, `docs.yml` uploads and deploys the site only from the `workflow_dispatch`
  `make release` starts with `make gh-docs`, every job `RELEASE_REQUIRED_JOBS` lists is one a workflow runs, under the
  name `make release-check` reads (a matrix job's per value), `docs.yml`'s `build` among them, every workflow a push or
  pull request runs runs on `develop` and `master`, only the slow jobs, none of them a matrix, skip the repository
  owner's own pull requests into `develop`, and a release requires, and `make pre-merge` runs, each of those, the image
  scan, a matrix, leaves out the same pull requests in every one of its steps, so that its required checks still report,
  no run of a push shares its concurrency group with another, in which a newer one would cancel it while it waits, the
  daily cleanup's script, run against a stub `gh`, deletes only the finished runs past the log retention, never one for
  having been skipped, every Dependabot update goes to `develop`, Dependabot ignores no Gradle dependency outright,
  `protoc` and `kotlin-reflect` are held behind protobuf-java and Kotlin in the catalog, and neither Dependabot nor
  `make versions` proposes raising them, the
  Gradle wrapper pins its distribution's SHA-256, which `make upgrade-wrapper` writes, `make release` is cut from
  `develop`, which `master` must be able to fast-forward to, and fast-forwards `master` to it, never forced, between the
  GitHub release and the docs deploy, and the `Base Branch` check's script, run with each pair of branches, passes a
  pull request into `master` only from a `hotfix/` branch, so a hung job gives its check back, what CI runs changes only
  with a diff here, a push leaves the live site alone, a release waits for the build its deploy repeats, and `master`
  shows visitors only the last release. It reads the `Makefile`'s assignments whatever operator makes them (`=`, `:=`,
  `?=`, …); `make zizmor` (`ZIZMOR_IMAGE`) runs the zizmor the zizmor workflow's every step does; and the nginx demo's
  `agent-legacy` runs release 4.6.0's agent, pinned by digest, which its Dependabot entry ignores
- **CliReferenceTest** — the CLI Reference's tables against the code: each row's options are all the names of one
  JCommander `@Parameter` of its role's options or `BaseOptions`, and every option has a row; each row's variable is
  one its role's options read (an `EnvVars` entry they import), every one they read has a row, and every `EnvVars`
  entry is read by one role or the other; each row's `<span id>` is its key; each option sets its row's key, the
  options built from it equal to those built from `-D<key>=<value>` (`true` for a flag); each variable is read in the
  options' source by the call that takes its row's option's field, or, without an option, names its key's last part,
  or by a `valueIn` whose fallback names it;
  each configuration page row that links to the CLI Reference links to its key's row and gives its option, variable,
  and default, and a configuration page's row for a key that has an option or a variable links to it; and every link
  to the CLI Reference, from any page, lands on an anchor it has. For each role, an option put on another option's key
  is told apart, so options that failed to build alike can't pass every row
- **ConfigFileKeysTest** — every setting in a HOCON config the repo ships or its tests load (`config/test-configs`,
  `examples`, `testing`, `etc/compose`, each demo's `demos/<name>/config`, the container suite's agent configs, and the
  bundled `reference.conf`) is one `config/config.conf` declares, with the same shape, since HOCON ignores a key it
  doesn't know, and each one the repo ships (in `examples`, `etc/compose`, and the demos) loads over the bundled
  defaults as the proxy and agent load it; a list's entries are checked against the fields its schema entry gives, as
  for `proxy.auth` and `agent.pathConfigs`, and a discovery targets file's `paths` entries against `agent.pathConfigs`'.
  The same goes for every `proxy.` or `agent.` key a test source under `src/test/kotlin` passes as a `-D` setting in a
  string literal, which HOCON ignores just the same, but the one `SettingsSchemaTest` passes on purpose; a key built at
  run time isn't seen. So does every key an `EmbeddedAgentConfig.setting()` call spells out, which the builder doesn't
  check, in the tests, the main sources, both subprojects, the demos' apps, the docs site's pages, the READMEs, `docs`,
  `llms.txt`, and the plugin's skill, but for the misspelled keys `EmbeddedAgentConfigTest` gives on purpose and the
  unknown one `SettingsSchemaTest` does; and every setting in a fenced HOCON block of those docs, with the snippet-file
  sections the docs site includes in it, checked as a proxy or agent config, a discovery targets file, or a lone entry
  of any list of objects the schema declares, found in it, such as an `agent.filters` or `proxy.dashboard.screens`
  entry; a block that doesn't parse fails too. The HOCON YAML holds in a block scalar is checked the same way: a Helm
  values file's `config` and `discovery.targets` and a ConfigMap's `*.conf` keys, in the YAML files under `charts` and
  `demos` (not a chart's templates) and in the YAML blocks of those docs and the charts' READMEs
- **ConfigValsTest** — ConfigVals auto-generated from HOCON schema (validates default values, including the empty
  `proxy.dashboard.links`); a config that still sets the retired `proxy.dashboard.recentScrapesQueueSize` loads
- **DashboardMetricNamesTest** — the Grafana dashboards, the alert rules, those the website gives for a pair of
  proxies, every demo's dashboards and rule files
  (found under `demos/*/grafana/dashboards` and `demos/*/prometheus`), the docs' PromQL, and the metric names on the
  website's pages all name series the proxy and agent expose (a counter only with its `_total` suffix); no dashboard
  gives a key twice in one object, of which Grafana takes the last; a query that matches two series takes its one side
  once for each set of labels it matches on, so two targets for one proxy can't fail it; every success rate and error
  count leaves out the requests for `/`; the alert on paths an agent doesn't ask for again names every cause the agent
  doesn't retry, but for two it leaves out on purpose; each of the pair's alerts is one of `grafana/alerts.yml`'s, with
  its wait and severity; proxy panels filter by the job and instance pickers and agent panels by the agent picker, each
  dashboard having some; every counter is declared with the `_total` name it is exposed as; and the latency bucket
  ranges in `metrics-and-grafana.md`'s tables, and the bounds it and the website's Monitoring page list, are
  `SCRAPE_LATENCY_BUCKETS`. The changelog names every series,
  but four older than any it names, and each demo's `NEEDS_RELEASE_AFTER` is no older than the last release without a
  series the demo or its page names, by the oldest section of the changelog that names it. The metrics it builds are
  closed after the spec, which must leave none of their shared collectors registered
- **DataClassTest** — Config data classes (AdminConfig, MetricsConfig, ZipkinConfig parsing), each admin and metrics
  config built, as the options build it, from the enabled flag, port, and host its section sets; the buffer pool,
  compilation, and native memory export flags each turn on only their own MetricsConfig field
- **DemoHttpProxyTest** — an HTTP proxy that Docker's own config names for its containers reaches none of the compose
  demos': `demos/no-http-proxy.env` blanks its variables, in capitals and in lowercase, and every service of each demo
  has it as its `env_file`. The Go demo's Squid, an HTTP proxy the demo does use, sets its file limit and takes a client
  from any address
- **DemoLibTest** — `bin/demo-lib.sh`, the helpers every demo's `demo.sh` sources, run in bash with stubs on the `PATH`:
  `check_jdk` reads the version after a `Picked up JAVA_TOOL_OPTIONS` line, and names a `java` that gives no version;
  `load_saved_ports` reads a `docker/.env` port as compose does (a CR, `export`, quotes, a comment) and refuses one with
  no number, and `save_ports` replaces an `export` line rather than add a second; `version_after` compares three numbers
  in base 10 and refuses any other form; `check_tour_from` reads `08` as part 8; a part links to the section of the
  demo's page its `TOUR_PARTS` entry names, which neither its title nor the contents show; `wrap` passes over an empty
  argument; a failed scenario ends the tour saying so, and how to start the part again where the tour puts the demo back
  first (`TOUR_HEALS`); `cmd_open` runs `open` only on macOS; every `curl` has a time limit; `need` looks only on the
  `PATH`; `discovered_paths` and `prom_number` read the proxy's and Prometheus's answers; a number another program
  printed is read in a locale with a decimal comma; `print_sockets` lists what a service listens on and the connections
  it has open, but for Docker's DNS server's; `wait_until` stops at its time; `cmd_down` removes a demo's volumes and
  its on-demand services; `pull_images` pulls only the images Docker lacks; `bring_up` notes the images and the Grafana
  a demo's start replaces before it runs, and ends the script when it fails; and `check_docker` gives `docker info`'s
  reason
- **DemoMakefileTest** — in a clone whose path has a space, each demo's `make` runs the demo's scripts from the demo's
  directory, whether it's run there, from the repository's root with `-C` or `-f`, or from elsewhere with `-C`, and the
  root's `make demos-up` reaches every demo: the `Makefile`s run in a copy of the repository's layout, with stand-ins
  for the scripts, by `make`, and by `gmake` too where there is one
- **DemoReleaseGateTest** — each demo's `make up` (its `demo.sh`'s `cmd_up`, run with a stubbed `docker` and
  `start_demo`) builds from the checkout while the release the docs give is no later than its `NEEDS_RELEASE_AFTER`,
  or while Docker Hub answers that it has no image of the release, and runs the release once Docker Hub has it; the
  Docker demos also run a release whose images Docker has without asking Docker Hub, and leave a Docker Hub they can't
  reach to the pull, while the Kubernetes demo, whose clusters pull the images themselves, stops. A Docker demo that
  builds says what the build takes. Each demo's `NEEDS_RELEASE_AFTER` is a release no later than the docs'
- **DemoScenariosTest** — the basics, Ktor, Spring Boot, plain Kotlin, and Rust demos' own scenarios, each `demo.sh`
  sourced in bash with `docker`, `curl`, and `sleep` stubbed on the `PATH`: a basics tour that begins at part 9 starts
  agent-rogue first and waits until the proxy's discovery lists its path, and `logs` covers the on-demand services; the
  Ktor demo's knobs work with a `curl` that has no `--fail-with-body`, and say why the shop refused, its `debug` shows
  an unhealthy check from `/healthcheck`'s 500, and its `secrets` reads version 1.1 after a finished deploy and a proxy
  stopped; `peek`, and the Spring Boot demo's `settings`, `proxy-stop`, and `stop-app`, say how to start what isn't
  running; the plain Kotlin demo's scale-in keeps the first ovens by number, whatever gaps the numbers have, and goes on
  when a stopped oven logged none of the stop's lines; a misconfigured oven's scenario removes its oven once, even when
  its wait gives up, showing the oven's last lines, or compose can't start it, whose error it keeps; the Rust demo's
  thief is removed once too, even when its wait gives up or a Ctrl-C ends the script; its scenario shows what the proxy
  that refused it logged, the standby when the primary is stopped; and sending the Rust demo's machines home starts a
  stopped primary before it restarts the standby, and does nothing when they're on the primary already
- **DemoScreensLinksTest** — for each demo whose tour runs in a proxy's screens page (its `DEMOS`), every link into the
  page in its `demo.sh` (`$SCREENS_URL#…`), README, and docs page (the page's address at the default port, such as
  `http://localhost:8094/screens#…`) parses as the page parses it and names only the proxy's tab, the grid, or a screen
  its proxy config lists (read without the environment, and checked as the proxy checks it at startup), split into
  panes as the page splits them, each file has one, and the links include a screen, a screen's view, and two screens
  side by side, and none ends in punctuation or is followed by a `)` or `]` (a Markdown link's own `)` aside); every
  screen's `url` reads a `${?…}` variable that compose gives the page's proxy, set from the port compose publishes the
  screen on, so a moved port moves its tab; a demo whose page lists Grafana lets Grafana be framed, on a line of its
  compose file that isn't a comment (`GF_SECURITY_ALLOW_EMBEDDING`); its `./demo.sh help` says `open` opens the page,
  and its README and docs page, and the repository's README, say `make up` prints the screens page's URL; while the
  page's proxy is stopped, a demo that stops it points at a screen's own URL, not the page; and every config under
  `demos/*/config` that lists screens is one of its `DEMOS`, so a demo moved onto a screens page isn't left unchecked
- **DemoScreenshotsTest** — the root `make screenshots` (`bin/screenshots-all.sh`, run in a copy of the repository's
  layout with stub demos, a stub `make`, and stub tools) starts its demos one at a time and runs their
  `bin/screenshots.sh` at once, each as soon as its demo is up; a demo that fails to start, or whose shots fail, fails
  the run, named with its log, without stopping the rest; a demo with no `bin/screenshots.sh` stops the run before any
  starts; the `Makefile`'s `DEMOS` lists every demo, each with its script; and the target's recipe hands the script
  `DEMOS` and never names `$(MAKE)`, which would have `make -n screenshots` run it
- **DemoStartTest** — what each compose demo's `make up` does once it has chosen (its `demo.sh`'s `start_demo`, run in a
  copy of it and of `bin/demo-lib.sh`, with `docker` and the build tools stubs that record each call), from a release and
  from the checkout: it notes its images and its Grafana before it changes any, then has Prometheus read its config
  again, restarts a Grafana that was already running, though not one it has just created, and removes the old images; and
  no compose demo's script has steps of its own for that, or for the choice of a release
- **DemoTourTablesTest** — each demo's README and its page on the docs site have a What This Demo Shows table that names
  the demo's tour parts, its `TOUR_PARTS` in `demo.sh`, in order; a README's rows link to their parts' sections of its
  Guided Tour, each headed with its part's name; a page's rows, where they link, link only to sections below the table;
  each tour part links, through the `#<section>` its `TOUR_PARTS` entry ends with, to the section its page's row links
  to, and a part whose row links nowhere to none; each link of the docs site's Demos page to a demo's part lands on that
  part's section, or on the What This Demo Shows table for a part with none; the Demos page's tables, and the root
  README's, list every demo in `demos/`; each `demo.sh`'s `PAGE_URL`, which `make up` and `make tour` print, is its
  page, and every section of the page it or the `bin/demo-lib.sh` it sources links to (`${PAGE_URL}#running-it`) is one
  the page has, as is every other page of the docs site it links to, with the section the link names; a step of a demo's
  `bin/screenshots.sh` that names a tour part, `Part <n>: <name>`, names that part as `TOUR_PARTS` does; and no
  `demo.sh`, nor `bin/demo-lib.sh`, prints a Markdown file's path, only a comment may name one, since a raw `.md` file
  isn't readable without a viewer
- **DocsCodeBlocksTest** — the fenced blocks of the docs site's pages, the maintainer docs, and the READMEs: every HOCON
  block that has an agent scrape its own metrics port, `localhost:8083`, turns the port on too, as it's off by default;
  no line of a Mermaid diagram's `accDescr`, the text a screen reader gives for it, ends with a word broken at its
  hyphen; the Go, Rust, or Kotlin code a demo's README shows is its program's, as it is; and in the Prometheus configs
  of those files, the plugin's skill, `llms.txt`, and the release notes, a job that lists the proxy's scrape port names
  a `metrics_path`, a service discovery job, the demos' aside, keeps the path as the `metrics_path` label, on which the
  Proxy Dashboard page's Prometheus link selects, and one that renames its series' `instance` renames only its targets'
- **DocsExamplesTest** — every `examples/*.conf` loads through `AgentOptions` and `ProxyOptions` (a discovery
  targets file through `FileDiscoverySource`) with labels service discovery can serve; `simple.conf` and
  `prom-agent.conf` fetch the proxy's metrics from `PROXY_HOSTNAME`, as an agent in its own container needs, or from
  `localhost`; no `docker run` command in the README, `llms.txt`, or the website's pages and snippets combines `--rm`
  with `--restart`, which Docker refuses, or publishes an admin or metrics port beyond `127.0.0.1`; and every port a
  compose file publishes (`etc/compose`, each demo's `docker/compose.yml`, and the compose snippets in those docs),
  and every port `bin/docker-agent.sh` and `bin/docker-proxy.sh` publish, is on `127.0.0.1`, since Docker publishes
  past the host's firewall. Every agent those commands and stacks run on its proxy's Docker network connects to it
  directly where Docker's own config names an HTTP proxy, which sets `HTTPS_PROXY` in each container and can't find one by
  its name. The docs' `docker run` commands may publish the scrape and agents' ports on every interface, as the Quick
  Start and the Production Setup do for a Prometheus or an agent on another host. The cloud-proxy example, which
  publishes the agents' port with a token and TLS, isn't read. The BOMs the docs and the coding-agent skill have a Maven
  app import are at the catalog's versions
- **DocsTabLabelsTest** — every tab label on the docs site's pages (`=== "…"`) is one the spec lists, since the site
  links tab sets across pages by their labels' text (`content.tabs.link`): a variant of a listed label, by case or
  punctuation (`Config File`) or by name (`CLI`, `Environment Variables`), or one qualifying it (`CLI (Mutual Auth)`),
  fails with the label to use, naming the page and line, and so does a label the spec doesn't list; and a tab set
  gives `Gradle (Kotlin DSL)` before `Maven`, and `Kotlin` before `Java`. It groups the tabs into sets as
  pymdownx.tabbed does, which a fixture checks
- **GithubReleaseTest** — `make github-release`, run in a temporary directory against a stub `gh`, which keeps the
  release in files, and a stub `gpg`: it creates the release as a draft with no files, uploads each, and publishes it
  once the draft has them all, through an upload that's dropped and one whose reply is lost (the file kept, the upload
  failed); a draft a stopped run left gets only the files it lacks or holds otherwise; a file whose uploads never land
  fails the target after three tries and leaves the draft unpublished; and a published release is only checked, failing
  on a file that isn't this build's or a signature that isn't the release key's. The stub runs `gh`'s `--jq` filters
  with `jq`
- **GoAgentDocsTest** — the Go agent's docs against its code (`go/`): each Go block of the READMEs, the release notes,
  and `llms.txt`, and the package comment's, is a section of `go/examples/docs`, which `make go-check` compiles; every
  `go get` of the agent names its package, since the module alone leaves a program that doesn't build; the Go version,
  and the one the Go demo's image builds with, is the module's; and the settings, defaults, variables, limits, and log
  lines of the Go Agent page, and of the skill's `references/go.md`, are the agent's, as are the times the Go demo's
  page, README, and tour give
- **GoReleaseTest** — `make go-release`, run in a clone of a repository made for it, against a stub `gh` that gives CI's
  jobs and a stub `go` that answers for Go's module proxy: it tags HEAD, pushes the tag, and only then asks the module
  proxy for the version; it publishes nothing without a yes, nor a malformed version, a commit the `go` job hasn't
  passed for, a checkout that isn't `origin`'s `develop` as it is, or a version `origin` has on another commit; and a
  run the module proxy failed can be finished. `make release-tag`, which tags as it does, never moves a tag.
  `_check-go-agent`, which `make release-check` runs, passes only once `origin` has a tag of the agent's in HEAD's
  history, the newest by number, and fails when what a program gets of the module, not its tests, the files they read,
  its examples, or its README, has changed since
- **HeapExhaustionFlagTest** — each command that runs the proxy or the agent as a service, the images' entry points,
  the Homebrew formulas' scripts, and the production page's systemd unit, has the JVM flag that ends it once its heap
  runs out
- **HelmChartsTest** — the Helm charts' defaults, which `make helm-lint` renders but doesn't judge: each chart gives a
  384 MiB heap, the proxy's 30,000 paths' worth, and its container at least 300 MiB more; the Scaling & Sizing page and
  each chart's README give the memory and JVM options the charts set; and every link the charts make to the docs site
  reaches a page it has, and the section it names
- **HomebrewFormulaTest** — every line of the Homebrew formulae in `etc/homebrew`, with the version and checksum
  `make homebrew-formulae` fills in, fits within 118 characters, the limit of the `brew style` check the tap's CI runs
  and this repository's 120 doesn't hold a formula to
- **KubernetesDemoTest** — the Kubernetes demo's `demo.sh`, run in bash with stubs on the `PATH` for `docker`, `kind`,
  `kubectl`, and `helm`: `help` answers without asking Docker for the cluster's ports, where `status` asks;
  `cluster_exists` finds a cluster whose `kind get clusters` dies of SIGPIPE after naming it; `apply_files` names the
  object a failing `kubectl` couldn't create, and `switch_agent_config` stops when `helm upgrade` fails, rather than
  pass either over from inside an `if`; `ensure_tls`, with the real `openssl`, writes its keys `0600`, keeps
  certificates it can, and issues one again for a missing or unpaired key, a new address, or an end within 30 days, a
  CA's with both certificates; `agent-without-cert` shows the `CERTIFICATE_REQUIRED` WARN wherever the log has it;
  `watch_replacement` times the scrapes' gap by the clock; `up` refuses a port the running cluster doesn't publish
  before it builds; and `install_target` applies targets-sync's Deployment only after its script's ConfigMap
- **LeanModelTest** — each Lean model in `specs/lean` copies the Kotlin functions it models, and those they call whose
  work it builds in, each between `/- kotlin: <source> <function>` and `-/`, an extension function named with its
  receiver (`String.hasSeparator`, `List<Regex>.matchesEither`) and a property with its modifiers (`private const val
  COUNTER_TYPE`), and each copy is the function as its source has it, every overload of its name, from its `fun` line to
  the brace that closes it, or, for an expression body, to its last line, so the proofs are of what the proxy and agent
  run; every model holds a copy, and a comment that opens like a copy but isn't of that form fails rather than going
  unchecked
- **LlmEvalCasesTest** — the cases `make llm-evals` runs, under `plugins/prometheus-proxy/evals/`, are the ones
  `make llm-evals-check` knows (`CASE_CHECKS`), no more and no fewer; each has a `prompt.md`, an `llm` grader, and the
  `tool_used: Skill` indicator; and no prompt names the docs site, `llms.txt`, an artifact's coordinate, the skill, or
  a config key, which would tell the run without the skill what the skill would have
- **LlmsTxtTest** — every link `llms.txt` makes to the docs site, a page or its Markdown (`<page>/index.md`), reaches a
  page the site has, and the section it names; `llms.txt` holds no snippet marker, since the site's `llms.txt`, which
  `make build-site` writes from it with `scripts/llms_export.py`, would carry one unresolved; `make build-site` runs
  that script after `zensical build`; and the Using a Coding Agent page's block for an app's `AGENTS.md`
  (`CodingAgent.txt:agents-md`), read in the app's repository, sends a coding agent to the skill or to `llms.txt`,
  links to the docs site's pages and sections absolutely, opens with a `##` heading, and holds no fence or version.
  `WebsitePages` adds `llms.txt` to the pages whose config keys, defaults, and metric names `WebsiteConfigKeysTest` and
  `DashboardMetricNamesTest` check
- **LocalTestConfigTest** — no test source under `src/test/kotlin/io` names `raw.githubusercontent.com`, so a spec
  reads its config from the checkout, and a renamed or deleted one fails instead of testing a copy on GitHub `master`
- **LogbackConfigTest** — the fat JARs' `logback.xml` (`src/shadow/resources`, kept out of the library jar), loaded
  from inside a JAR, and `logback/docker-logback.xml`, loaded from disk, configure without a WARN status, so neither
  makes logback print its status list at every start, and give the JDK's HTTP client logger a level of its own, INFO,
  so a root at DEBUG doesn't log a config URL's `Authorization` header; both keep gRPC's warning for each message too
  large out of the log, and, with the Ktor and plain Kotlin demos' configs, its warning at each failed lookup of a name,
  which they do in java.util.logging too; and every `io.prometheus` logger in both follows the level `--log_level`
  sets, at DEBUG and at OFF, none keeping a level of its own
- **LogoTest** — the website's header (`zensical.toml`'s `logo`), the README's title, and the dashboards' login pages
  show the logo, `website/prometheus-proxy/docs/images/logo.svg`, and the website's tabs (`favicon`) and the
  dashboards' tabs and bars show its small-size cut, `favicon.svg`; the dashboards carry both inline
  (`DashboardLogo.LOGO_SVG` and `SMALL_LOGO_SVG`) as the same markup
- **NetworkDemoTest** — the network demo's `demo.sh`, sourced and run in bash with a stub of `toxiproxy-cli` that keeps
  the WAN's links and toxics in files: every link it expects is one `config/toxiproxy.json` gives, as its `link_config`
  reads the file; `heal`'s `reset_wan` creates a link the WAN lacks, as a Ctrl-C between `recreate_link`'s delete and
  its create leaves it, from that file; a command that needs a missing link says `heal` creates it again, and `status`
  shows it missing; and `proxy-down` on a proxy stopped already, or `proxy-up` on one running already, says so and
  changes nothing
- **NginxDemoTest** — the nginx demo's `demo.sh`, sourced with a stubbed `docker` that keeps the containers' state in
  files: `keepalive` refuses an interval past the proxy's int, one that would wrap around in bash's arithmetic
  included, before it stops nginx, and reads one in base 10; a recreate of the proxy that fails, a new proxy that
  doesn't answer, and a Ctrl-C each start nginx again, and a failed recreate doesn't claim the new interval; `reset`
  starts a stopped nginx before it runs anything in its container; a config scenario says nginx isn't running rather
  than that it refused the config, and a config nginx refuses shows nginx's reason; and `make up` restarts nginx,
  once, when it recreated the proxy and not nginx
- **OptionsTest** — ProxyOptions and AgentOptions config file loading
- **PackagesDocTest** — `docs/packages.md`, the Dokka module page, links every public top-level type and function of
  the main sources (`embeddedAgent` among them), and no other, so a type made public or internal again changes the page
  too
- **ReleaseCheckTest** — the parts of `make release-check` that read the checkout, run as `make` runs them:
  `_check-version-files`, given the version as the previous one, names every line of the files step 2 of
  `docs/RELEASE.md` bumps that gives the version (the Quick Start's JAR links among them, and the line that opens the
  README's New Features section), and passes the tree as it is; `_check-changelogs` passes only on
  the day both changelogs date a release, and names the date a changelog gives; and `_check-demos-pull-release`
  refuses a release at or below a demo's `NEEDS_RELEASE_AFTER`, or a demo whose value it can't read (in a temporary
  copy of the demos). `make github-release-notes` gives a release's `RELEASE_NOTES.md` section with each paragraph and
  list item on one line, its headings a level up, and the full changelog's link last. Step 2 of `docs/RELEASE.md` and
  the publishing-release skill name the files `RELEASE_VERSION_FILES` lists, no more and no fewer, and every file git
  doesn't ignore that gives the docs' release where a bump changes it, as `_check-version-files` finds, is on it, but
  the history the release docs keep (the changelogs, the upgrade notes, `docs/PRODUCT.md`, and the reviews). The
  security guide gives the release key's fingerprint, `RELEASE_KEY_FINGERPRINT`; `_check-gpg-env`, run against a
  stub gpg and keychain on the `PATH`, passes only a `GPG_SIGNING_KEY_ID` that names that key, by its primary key's
  fingerprint, and no other; the publish targets sign as the maintainer's other projects do, giving Gradle, run without
  a daemon, the key they export and its passphrase from the keychain, and each published project signs only when given
  the key; `docker-push` gives each image an SBOM and provenance; and `github-release` gives the GitHub release
  `release-sums`' `IMAGE_DIGESTS` and signed `SHA256SUMS`, and checks a published one's signature. Every file these
  checks read is an input of `unitTest` (`checkedFiles()` in `build.gradle.kts`), so an edit to one reruns them
- **ReleaseCommitTest** — `make release-check`, run in a clone of a repository made for it, with stand-ins on the `PATH`
  for what it asks and what a release publishes with, and the targets that publish from the checkout, the question
  `make release` asks before them included: they publish the commit `release-check` passed, the GitHub release's JARs
  built from it again, and nothing when another commit is checked out, even one from while `release-check` ran, or from
  while the target before it ran in the same make, when a file is edited or added, or when no commit passed there; and
  they go on once the commit is back, or in another clone given it as `RELEASE_COMMIT`
- **RustAgentDocsTest** — the Rust agent's docs against its code (`rust/`): each Rust block of the README, the release
  notes, and `llms.txt` is a section of `rust/examples/docs` or a block of the crate's README, all of which
  `make rust-check` compiles; the crates the docs have a user add are at the versions its `Cargo.toml` gives, and the Rust
  version, and the one the Rust demo's image builds with, is the crate's; and the settings, defaults, variables, limits,
  and log lines of the Rust Agent page, and of the skill's `references/rust.md`, are the agent's, as is the time between
  attempts the Rust demo's page, README, and tour give
- **RustReleaseTest** — `make rust-release`, run as `GoReleaseTest` runs its target, with a stub `cargo`: it builds the
  package, asks, publishes it, and only then tags HEAD and pushes the tag; it publishes nothing without a yes, nor a
  malformed version, one that isn't `Cargo.toml`'s, a commit the `rust` job hasn't passed for, a version whose tag
  `origin` has on another commit, or a package that doesn't build; it tags nothing crates.io refuses; and when cargo
  fails to publish the version, or its tag can't be pushed, the command it prints tags the commit and pushes the tag.
  `_check-rust-crate`, which `make release-check` runs, passes only once crates.io's index, from a stub `curl`, has
  `Cargo.toml`'s version, not yanked, and `origin` has its tag, and fails when the agent's sources, but its tests, or
  its manifest, but its dev dependencies, have changed since. The crate's and the Rust demo's `Cargo.lock` give the
  crate the version its `Cargo.toml` does, and `docs/RELEASE.md`'s steps for the next version update both
- **ScreenshotsLibTest** — `bin/screenshots-lib.sh`, the code every demo's `bin/screenshots.sh` sources, run in bash
  in a copy of the repository's layout with stubs on the `PATH`: a `CHROME` that names no program, or names a
  directory, fails rather than being passed over, and `check_tools` fails a caller with no `set -e`; every `curl` has a
  time limit; the shots are taken in `build/screenshots`, which the exit trap clears; a capture that writes no shot
  says so with Chrome's last lines, even over an old shot, leaving no profile behind, one whose Chrome exits nonzero
  after writing it passes, and one that runs past `CAPTURE_SECS` is stopped and fails; `release_relay` stops
  `hold_relay`'s Chrome, at once when it takes the TERM and 5 seconds on when it ignores one; a Grafana pane is drawn
  once, with no refresh in the virtual time a shot gives it, which would end its graphs past Prometheus's last scrape,
  and every demo's script takes its links to Grafana from `grafana_pane`; `run_demo` keeps a command
  quiet, and prints what a failed one said; `wait_for_history` waits at least its limit, or not at all with
  `SKIP_HISTORY_WAIT=1`; and each demo's `make screenshots` checks the tools, as its recipe runs the check, before
  `up-local`'s build
- **ShadowServiceFilesTest** — every class listed in the pinned fat-JAR service files
  (`src/shadow/resources/META-INF/services/`) loads and implements its service, so a stale provider name fails here
  instead of only in the container suite
- **SiteVersionTest** — `make site-version` prints the version the docs site's image tags and Maven coordinate give:
  the Docker examples' tag, a release version, whatever `gradle.properties` holds. It skips `latest` and a full stop
  after a tag, and fails when the site gives two versions or none, the Spring Boot starter's coordinate counted. Every
  file a page includes with `--8<--` is under the directories it reads, or names no version. `bin/docker-*.sh` read
  their version from it, not from `gradle.properties`, whose `-SNAPSHOT` between releases has no image, and, run with a
  stubbed `docker`, say so when Docker Hub has no image of it rather than leave it to `docker run`. `docker-agent.sh`
  has the agent reach the proxy's container without the HTTP proxy Docker's config may name, but not a `PROXY_HOSTNAME`
  that's set
- **TestingGuideTest** — every `*Test.kt` under `src/test/kotlin` is named in its package's section of this
  document, every spec of a subproject that `settings.gradle.kts` includes (`ktor-plugin`, `spring-boot-starter`) in
  its subproject's section, and every support file under `src/test`, the subprojects' included, somewhere in it.
  Every `make` target it names is in the `Makefile`, or, for a demo's own (`make up`), in every demo's; every job
  `make ci` runs (`CI_JOBS`) is named here, and `make all-tests`' entry names every target it runs
- **WebsiteConfigKeysTest** — every `proxy.` and `agent.` config key the website's pages, or
  `docs/AGENT_PROTOCOL.md`, name is in `config/config.conf`, since HOCON ignores a key it doesn't know; and the default the pages' tables give for a key is
  the number, boolean, or string `config/config.conf` declares, or a tscfg spec's default (`double | 1.0`), and, for a
  setting it leaves to gRPC (`long | -1`), gRPC's own: `GrpcUtil`'s server and client keepalive defaults, the server
  builder's handshake timeout, and `INT_MAX` for a limit that's off; and the two gRPC defaults `ProxyOptions` names for
  the startup log and the dashboard are gRPC's. A list's or an object's default isn't checked, nor the `logLevel` the
  CLI Reference gives

Four support helpers also live here (not test classes themselves):

- **AgentDocs** — the Go or the Rust agent's page on the docs site and the skill's reference on it, with what
  `GoAgentDocsTest` and `RustAgentDocsTest` check of both alike: the language version, the variables, and the log lines
- **MakeRecipes** — a `Makefile` target's recipe, for `CiHygieneTest` and `ReleaseCheckTest`
- **ReleaseCheckout** — a clone of a repository made for the test, with the `Makefile`, a stub `gh` that gives CI's jobs,
  and the stubs a spec adds, and an agent's release run in it, or refused, for `GoReleaseTest` and `RustReleaseTest`,
  and for `ReleaseCommitTest`, which runs the proxy's targets
- **WebsitePages** — the docs site's pages, the plugin's skill files, `llms.txt`, and the Using a Coding Agent page's
  block for an app's `AGENTS.md` with their fenced code blocks removed, and the inline code in them, for
  `DashboardMetricNamesTest` and `WebsiteConfigKeysTest`; the skill's files, for `AgentSkillTest` and
  `ConfigFileKeysTest`; the block, for `LlmsTxtTest`; and the page a link to the site reaches and the sections the page
  has, for `AgentSkillTest`, `DemoTourTablesTest`, and `LlmsTxtTest`; and a doc's tables and a directory's snippet
  sections, for `CliReferenceTest`, `GoAgentDocsTest`, and `RustAgentDocsTest`

### Integration Tests (`harness/`)

Integration tests exercise full proxy+agent workflows with real instances:

- **InProcessTestNoAdminMetricsTest** — In-process gRPC tests without admin/metrics
- **InProcessTestWithAdminMetricsTest** — In-process gRPC tests with admin/metrics enabled
- **NettyTestNoAdminMetricsTest** — Netty transport tests without admin/metrics
- **NettyTestWithAdminMetricsTest** — Netty transport tests with admin/metrics enabled; each admin port's `/debug`
  page naming its component; both metrics endpoints serve
  the JVM buffer pool and compilation metrics `harness.conf` turns on, and no native memory metrics, which need
  `-XX:NativeMemoryTracking`; and the proxy's limits, identity series, and agent screens held in part on `/metrics`,
  with two consolidated agents sharing a path, which goes from 2 agents to 1, with a termination's connection lifetime
  recorded, to none as they stop, both stopped after however the case ends (`TestUtils.withServices`)
- **TlsNoMutualAuthTest** — the standard harness suite over a real TLS channel (Netty), without mutual
  authentication, and the TLS certificate expiry on `/metrics`: the proxy's `cert` and the agent's `trust` alone
- **TlsWithMutualAuthTest** — the standard harness suite over a real mutual-TLS channel (Netty, client certs), and the
  TLS certificate expiry on `/metrics`: `cert` and `trust`, the proxy's and the agent's

Each integration test class runs a standard suite defined in `AbstractHarnessTests`, with its agent's chunk size at
1 KB (`HarnessConstants.DEFAULT_CHUNK_SIZE_KBS`), the smallest `agent.chunkContentSizeKbs` takes, so a scrape's
chunked transfer crosses the spec's transport:

1. Scrape metrics through proxy
2. Chunk a scrape larger than the chunk size: the proxy reassembles it from as many chunks as the agent's chunk size
   cuts it into, and the client gets it intact; with metrics on, the agent counts one chunked result
3. Answer scrapes in flight at once: four paths, each with a target of its own whose body is several chunks long, and
   each target answering only once all four scrapes have reached it, so every client must get its own target's body
4. Return not found for missing path
5. Return not found for invalid path
6. Add/remove paths correctly
7. Add/remove paths under concurrent access
8. Handle invalid agent URL gracefully, scraping a port nothing listens on
9. Timeout when scrape exceeds deadline

#### Targeted harness specs

The classes above all run that same standard suite. These run their own scenario instead, each pinning one
mechanism that the standard suite cannot reach:

- **AdminDefaultPathTest** — Admin endpoints with default paths (ping, version, health, thread dump)
- **AdminEmptyPathTest** — Admin endpoints with empty paths (disables endpoints)
- **AdminNonDefaultPathTest** — Admin endpoints with custom paths
- **AgentConformanceTest** — what [`docs/AGENT_PROTOCOL.md`](AGENT_PROTOCOL.md) asks of an agent in any language, over
  Netty, seeing the agent only as the proxy and Prometheus do. It runs the JVM's agent, which proves the suite, or, with
  `-PconformanceAgent=<program>`, a program that wraps another, which that document describes: what the agent registers;
  bodies of every size, byte for byte, one of them over gRPC's largest message even gzipped, so it has to come in
  chunks, and scrapes at once each getting their own; the `name[]` parameters, and an `Accept` header without protobuf
  for a consolidated path; protobuf bodies, byte for byte, unless `-PconformanceLeavesOut=protobuf` says the agent
  leaves them out; unless it lists `notices`, a path another agent took coming back once that agent leaves, and not
  before, also when a second proxy gives the path back meanwhile, or refuses it for good, a path the proxy refused an
  agent served as soon as the proxy says it's free, sooner than a timed retry would, and one it refused two agents going
  to one of them, which keeps it, both with the proxy's `freedPathNoticeDelaySecs` at 0, the takeovers counted from the
  proxy's log; a slow path timing out alone at its scrape's deadline, 300 scrapes of one, sent within a second, holding no
  other path's scrape up once they've run out of time, a failing one and one too large, with the agent still connected;
  a proxy that restarts, evicts the agent, or fails over and back; heartbeats alone keeping an idle agent from eviction;
  the token, refused and then taken; TLS, a certificate for another host refused, and mutual TLS; a held path retried on
  the same connection and a denied one tried once; consolidated agents; a prompt stop, connected or not; the transport
  filter disabled; a connection past the proxy's `maxConnectionAgeSecs` replaced with no call refused, by connecting
  again, or with the filter disabled, under the same agent ID; and, through a reverse proxy (`ReverseProxyStandIn`),
  streams kept open by keepalives, a reconnect when any one of them ends, and, with the transport filter on, over the
  one connection it shares and keeps open, an agent refused until the one that has it leaves, and one that restarts or
  is evicted served again
- **AgentRelayHarnessTest** — the dashboard relay, end to end, with a real proxy and agent: a watched agent's paths
  reaching the proxy's registry and stopping once unwatched, the launch gate (`proxyWantsRelay`), no tab for an agent
  with `showOnProxy` off or from a proxy with agent screens off, scrapes still answered with no relay, a relay stream
  that fails while the agent keeps its connection, the agent's metrics path reporting `agent_dashboard_relay_up` at 1
  and its failures at 0 while the proxy shows it, and no relay series with agent screens off, and a stopped agent's tab
  dropped; and a watched agent's paths reaching the registry over Netty, with the transport filter on and off, where
  the proxy takes the update stream's agent from its first message
- **AgentWebDashboardTest** — the agent's dashboard, served by a real agent, and each path row's `data-path` and
  `data-state`, which `demos/basics/bin/screenshots.sh` reads: with its proxy down, failing, with the endpoint's error,
  every path pending, the target's password kept off the page, and its WebSocket pushing the status bar at once and then
  the regions each view asks for; connected, one path registered and one refused, with the proxy's reason, the detail
  pane as a page and as htmx's fragment, the page selecting the path its route names, whatever a query of the same name
  names, and keeping its URL's filter in its list and its rows' links, the page's scripts, `bar.js` then `dashboard.js`,
  each its file as JavaScript from the URL the page names, kept for good and gzipped to a client that allows it
  (`shouldServePageScripts`), the connection's endpoint, connects, and token, and the root's redirect; a scrape through
  the proxy in the path's strip and Recent scrapes, and Scrape now fetching the target from the agent through the path's
  filter, recorded nowhere, framing allowed (the default), refused without the page's header or for a path the agent
  doesn't know, saying why, and working with the proxy down, logged with the client's address from X-Forwarded-For, the
  loopback being a trusted proxy in its config; with Scrape now off, no button and no route; with a password and
  `framingEnabled = false`, the login page under the agent's name, not cached or framed, and a cookie named for the
  agent; and no dashboard without `--dashboard`; and its Activity view showing the agent connecting and a refused path,
  filtered, and pushing the disconnect, with the failure that ended it, and failing connects to an open page when the
  proxy stops; and, with the agent's metrics on, its connect, its refused path, its disconnect, and its dashboard
  sign-in counted, and a request from another site's page in `agent_dashboard_refusals_total`
- **AgentDiscoveryTest** — dynamic target discovery: the agent reconciles a watched file's paths, adding, editing,
  replacing and removing them with no restart, each change checked by a scrape through the proxy: a discovered path
  serves its target's body, an edited URL the new target's, and a removed path is a 404
- **AgentMetricFilterTest** — per-path metric filtering: a denied metric family never reaches the proxy, in text or in
  protobuf, whose kept native histogram arrives byte for byte; a filter that leaves nothing gives an empty 200
- **AgentPathAuthTest** — per-agent identity with path-glob authorization, over Netty so the token header
  actually crosses the wire; a security boundary. A path outside the identity's globs is refused as `NOT_AUTHORIZED`,
  with the proxy's reason naming the identity. Its `proxy.auth` list is in `config/test-configs/path-auth.conf`,
  read through `HarnessConstants.localConfigFile`
- **AgentPathTakeoverTest** — two agents of different launches register the same exclusive path, and the later takes it
  over: the proxy tells the first, which shows the path as taken over rather than registered, waits while the second
  holds it, and takes it back on its own connection, within seconds of the second leaving, which a 60s retry couldn't
  do; the first is told while scrapes of its other path keep it busy; and, with the path in its static config, it still
  waits after losing its connection and reconnecting, then takes the path back on the new connection once the second
  leaves. And two agents the proxy refused a path, told together that it's free: one gets it, and the other waits rather
  than taking it, while two consolidated agents both serve it. Its configs are `config/test-configs/path-takeover.conf`
  and `path-takeover-static.conf`
- **AgentLossTest** — an agent lost under the proxy: over Netty, a scrape in flight as its agent stops fails at once
  with a 503, recorded as `agent_disconnected`, with nothing left in the scrape map, and a new launch of the agent then
  serves the path; over Netty, a consolidated path serving the agent left, with a 200 of its body alone, when the
  other's target fails and when the other agent leaves; and, in-process, an idle agent with its heartbeat off evicted
  past `maxAgentInactivitySecs`, which reconnects and registers its static path again
- **AgentProxyFailoverTest** — the agent lands on its second endpoint once the first proxy stops. Netty
  only: an in-process channel ignores host and port, so failover cannot be expressed there
- **AgentHttpProxyTest** — an agent reaches its proxy through an HTTP proxy's `CONNECT` tunnel, with a login and over
  TLS, and is scraped through it, its own scrapes of its target staying out of it; one whose login is refused logs the
  HTTP proxy's 407, and shows it on its dashboard, without the login. Netty only, as an in-process channel dials nothing
- **AgentRejectedPathRetryTest** — a static path rejected because a live agent of another identity serves it registers
  within seconds of that agent disconnecting, with the proxy's `freedPathNoticeDelaySecs` at 1, though the agent retries
  every 60s, with no reconnect, while a path the agent's identity may never register reaches the proxy once rather than
  on every retry, whether static or discovered; a path taken from an agent, which went to one of another identity, comes
  back as soon; and, at the default delay, a path whose agent restarts goes back to it, not to the agent of another
  identity that waits on it, and two agents of one identity, switched to consolidated one after the other, both serve
  their path within seconds; Netty, so each token resolves to its own identity
- **EmbeddedAgentApiTest** — the public `startAsyncAgent()` handle connects from a config file, reports its
  identity, and disconnects on `shutdown()`; the `EmbeddedAgentConfig` builder's `start()` starts an agent from
  settings built in memory, whose path the proxy serves, and the overload of `startAsyncAgent()` that takes an
  in-memory `Config` throws `ConfigLoadException` for a setting it can't use; the handle's `isConnected` and
  `proxyEndpoint` report the connection once the proxy serves the agent's path, go false after `shutdown()` or once the
  proxy goes away, and are false before the first connection; a path given a username and password with the builder
  reaches a target that demands them as Basic Auth, whatever their characters; a path the builder's `source()` adds
  serves what its source writes, through the proxy; a program's default registry, served with `source()`, and the
  agent's own metrics, served with `agentMetricsAt()`, each series at one path, the agent's connection among them and
  no JVM metrics; a registry's native histogram, asked for in protobuf, arriving byte for byte; and a config served from
  a URL with credentials that holds a setting the agent rejects, whether its options or its constructor reject it,
  throws `ConfigLoadException`, with the credentials in none of its messages, its cause chain, or the log
- **AgentMetricsProxyPathTest** — a standalone agent with `agent.metrics.proxyPath` set and its metrics port off
  serves, through the proxy, its own `agent_*` series and the JVM metric groups its `agent.metrics` settings turn on,
  which it registers itself, since only the port's service did; its `toString()` names the path; and, with discovery
  reading a file with one unusable entry, its waiting paths and takeovers at 0, that entry skipped, its relay failures
  at 0, and no relay or stuck sources series
- **EmbeddedAgentMetricsTest** — with metrics on, an agent started again after `shutdown()` and two agents at
  once each connect and count their own connects without a registry clear in between; a stopped agent's series go
  with it; and a host metric with an agent metric's name fails `startAsyncAgent()`, with the registry's rejection
  as the cause
- **AgentTokenAuthTest** — the legacy pre-shared agent token, over Netty so the header crosses the wire: a
  matching token registers, one that ends in another line break than the proxy's included, and a wrong one is rejected
  with UNAUTHENTICATED and never registers; a security boundary
- **InProcessClientCancelledScrapeTest** — a scrape Prometheus abandons before a slow target answers is
  still recorded, as `client_cancelled`, rather than vanishing from the metrics, `/debug`, and the dashboard
- **InProcessScrapeTimeoutHeaderTest** — a client's `X-Prometheus-Scrape-Timeout-Seconds` reaches the agent, which
  stops a slow target's scrape at that deadline (408) instead of running to its own longer `scrapeTimeoutSecs`
- **InProcessHealthCheckTest** — the agent and proxy scrape-backlog health checks through the admin
  endpoint, including both unhealthy branches
- **InProcessHeartbeatDisabledTest** — with the heartbeat disabled the connection stays usable and shutdown
  still completes promptly (finding 6 in `docs/archive/CODE_REVIEW_JULY_2026.md`)
- **InProcessHeartbeatEvictionTest** — a heartbeat reporting eviction ends the connection so the run loop
  reconnects with a fresh agent id, rather than leaving a zombie agent, and heartbeats that fail end it only once the
  agent sends nothing else
- **InProcessIdleShutdownTest** — stopping an idle connected agent must not deadlock (finding 1 in
  `docs/archive/CODE_REVIEW_JULY_2026.md`)
- **InProcessReconnectTest** — the full disconnect → reconnect → re-register cycle, in-process; then a scrape
  chunked at 1 KB arrives intact over the new connection's stream
- **InProcessStaleAgentCleanupTest** — the eviction thread staying off, and being forced on by the
  transport-filter mode
- **InProcessTransportFilterDisabledTest** — both sides with the transport filter off: a scrape succeeds,
  and the request stream's own termination is what reclaims the agent context; an agent that
  `maxAgentsPerIdentity` refuses, with `RESOURCE_EXHAUSTED`, keeps retrying, and connects once another agent leaves
- **InProcessZipkinTest** — with Zipkin on, the proxy and the agent each start, serve a scrape, and stop, against a
  collector that can't be reached; with it on for both and a stand-in collector, the agent's client spans and the
  proxy's server spans arrive under their configured service names, in one trace, a scrape's scrape, forward, and fetch
  spans form a trace of their own, and an agent that heartbeats reports no heartbeat span; and at a sample rate of 0,
  neither side reports a span
- **ProxyWebDashboardTest** — the dashboard service rather than the renderer: page, WebSocket push, selection
  round-trip, both layouts, an agent's page selecting the agent its route names, whatever a query of the same name
  names, the versioned asset and brand icon routes (a year's `max-age`, an icon served as `image/svg+xml` with `nosniff`
  and a `sandbox` CSP, and a 404 off the allowlist or without the version), a registered path's target, source, and the
  config's links built from its job label, one of them an icon the page's head gives its mark, a root-mounted base path,
  with `allowedHosts` set a 403 on every route for a request naming an unknown host, and with none listed and no login a
  403 for an unknown host while `localhost` and an IP address pass, an agent's page and detail fragment with framing
  allowed (the default), page GETs and WebSocket messages rendering the cached snapshot while a topology change still
  shows on the next page, a gone path staying in the path layout after more scrapes than the retired recent-scrapes
  queue held, an agent's identity in both layouts with the path search filtering from the URL and over the socket, a
  path the agent's identity may not register in the Activity view, from a GET and a push, and a session kept open
  through a push that fails to render, and a scrape-now against a stub target returning what it had, its Activity row
  naming the client a trusted reverse proxy's X-Forwarded-For gives, not one the client wrote before it, framing
  allowed, while the proxy's and the agent's scrape metrics, the History, and the agent's Recent scrapes stay as
  Prometheus's scrape left them and the agent counts it in `agent_dashboard_scrapes_total`, refused within its cooldown,
  for an unknown path, saying why, without htmx's header, or from another origin, and absent when off; and an Activity
  page sent its table over a real socket in the first frame rendered from its message, left out of the ticks after it
  while nothing is recorded, and sent again for a new message and once an agent's connection is recorded
- **ProxyWebDashboardLoginTest** — the dashboard with a password set and framing refused (`framingEnabled = false`),
  split from ProxyWebDashboardTest, a proxy per spec: a page navigation without a session sent to the login page with
  its path as `next`, and anything else (the WebSocket handshake, the scrape action, an asset, `/session`) a 401 with no
  `WWW-Authenticate`; the login page, not cached or framed; a wrong login answered with the alert, and one WARN for two,
  never naming the username; a right one setting the session cookie (`HttpOnly`, `SameSite=Lax`, the base's `Path`, 7
  days, `Secure` from an https origin) and returning to `next`, never off-site; the dashboard, not cached or framed, its
  scripts, `bar.js` then `dashboard.js` from the URLs the page names (each its file as JavaScript, kept for good,
  gzipped to a client that allows it, and a 401 without the session, as `shouldServePageScripts` checks), its
  WebSocket, and `/session` working with the cookie; Log out ending the session; a foreign origin refused on the login
  and Log out forms; an oversized or chunked login body refused; Basic Auth for
  scripts; past 10 wrong logins from one address, every login from it refused with a 429 and `Retry-After`, the right
  one included, from the form or as Basic Auth; behind a trusted reverse proxy (`trustedProxies`), a limit and a WARN
  for each client X-Forwarded-For names, its rightmost entry, and a refused Origin noticed at INFO once for each client;
  from a peer that isn't trusted, the header ignored, so it can't walk around the limit; an open page's WebSocket closed
  once its session ends (`VIOLATED_POLICY`), without waiting for a reconnect; a browser's saved Basic login (a request
  with `Sec-Fetch-Mode`) ignored, the page, `/session`, and the WebSocket included, and not logged as wrong; a root
  mount's login at `/login`; with no password, no login page and no Log out; each login counted in
  `proxy_dashboard_logins_total` by outcome, a script's right Basic Auth not counted as a sign-in; and each request
  refused for its Origin in `proxy_dashboard_refusals_total`
- **ProxyRelayPagesTest** — a relayed agent's dashboard on a real proxy, with a real agent connected in-process
  (`proxy.dashboard.agentScreens` on): its Paths page at its launch, waiting for the agent's state while no page of it
  is open, its scripts served from the proxy's dashboard at the URLs it names (`shouldServePageScripts`), its other
  views and a selected path's page, and a 404 for a launch the proxy doesn't hold or one outside the launch ID's
  pattern; a row click's detail pane,
  a 204 before any state; its page's socket getting the agent's frames once it says what it shows, its opening having
  the agent send its state and its closing letting the proxy drop it, and a socket for an unknown launch told the agent
  is gone; a socket open before its agent registers, as after the proxy restarts, getting the agent's state without a
  reload; Scrape now through the relay, a 403 without the `HX-Request` header, and the agent's 404 for a path it doesn't
  know; with a login, a page sent to the login page and Scrape now, `/session`, and the socket refused with a 401, all
  working once signed in, with Log out at the proxy's dashboard and its scripts served to the session alone; and with
  agent screens off, the pages, Scrape now, and the socket all a 404
- **ProxyScreensTest** — the proxy's screens page on a real proxy (`config/test-configs/web-ui-screens.conf`, two
  screens): with none listed, `/screens` a 404, the root a 302 to the dashboard, and no link to it on the dashboard;
  with screens listed and a login, the root a 302 to `/screens` before any login; with screens, a page of its own with
  the proxy's tab first and no socket, and the dashboard's bar linking to it; behind the login, a 303 to the login page
  with `/screens` as `next`, and signing in returning there with the session cookie at `/dashboard` and `/screens`,
  the page's two scripts, `bar.js` and `screens.js`, served to the session as `shouldServePageScripts` checks and a 401
  without it;
  with `framingEnabled = false`, the dashboard and the page framed only by their own origin, and with no screens, by none;
  with `agentScreens` alone, the page served, the root a 302 to it, its framing same-origin, and its agent list empty
  and `no-store` (a 404 with agent screens off); a connected agent named in the list and on the page, the list a 401
  without a login, and polling it keeping no session from being the least recently used; and a restarted agent listed
  under its new launch, its old one listed as gone, its launch kept, not connected
- **TlsMutualAuthRejectionTest** — the negative mutual-TLS path over a real Netty handshake, which the
  in-process TLS specs cannot perform (item 28 in `docs/archive/CODE_REVIEW_JUNE_2026.md`), the proxy logging the
  refused handshake at WARN, and the agent showing the alert it was sent; and the agent refusing the proxy's
  certificate, once trusting only the JVM's store, which lacks the test CA, and once dialing the proxy by a name its
  certificate doesn't give, each never connecting and logging the handshake's failure at WARN, in a line that says why,
  as its dashboard does; and an agent whose proxy comes up later, with a certificate it refuses, logging the refused
  connection and then the certificate at WARN, once each, though it tries every second
- **TlsPemTest** — TLS over Netty with every certificate and key given as PEM, none as a file: the proxy's as base64
  `-D` settings, and an embedded agent's as PEM text, set with the builder; a scrape crosses the channel one-way and
  with mutual TLS

#### Harness Infrastructure (`harness/support/`)

- **HarnessSetup** — Base class providing `setupProxyAndAgent()` / `takeDownProxyAndAgent()` lifecycle; before each
  spec it clears the default registry and has `SystemMetrics` forget it, so each spec's proxy and agent register the
  JVM metric groups again
- **HarnessHelpersTest** — `awaitPortFree()` returns on a port of the spec's own and fails when a port stays taken,
  `awaitPortReady()` fails on a port nothing listens on, held for the test by a socket bound but not listening, so no
  other process can take it meanwhile, and `HarnessConstants.localConfigFile()` fails for a missing test config rather
  than fetching one from GitHub; `startProxy()` and `startAgent()` bind the `HARNESS_*` ports, not the product
  defaults; and `setupProxyAndAgent()` fails, naming why, and stops the proxy it started, when the agent never connects
- **TestUtils** — Utility functions: `startProxy()`, `startAgent()`, `stopAll()`, which stops each service given
  whatever another's stop does, and even in a cancelled coroutine, then throws the first failure,
  `withTeardown()`, a `try`/`finally` whose teardown's failure, after a block that failed, is suppressed in the
  block's rather than thrown in its place (`StopAllTest`), `withServices()`, whose block hands each service to
  `stopAfter` as soon as it's built, and which stops them all after, so a service is stopped when a later one fails to
  start or connect, and `Proxy.ownerOf()`, the one agent serving a path
- **EmbeddedAgentScrape** — `withEmbeddedAgentScraped()`, which starts a proxy, a scrape target, which can demand
  Basic Auth, and an agent built with `embeddedAgent { }`, waits until the proxy serves the target's metrics, and tears
  all three down; `EmbeddedAgentApiTest` and `TlsPemTest` share it
- **AgentUnderTest** — the agent `AgentConformanceTest` runs, started from an `AgentSettings`: the JVM's, embedded, its
  refused paths retried at the default pace, so only a notice from the proxy brings one back within seconds, or the
  program `-PconformanceAgent` names, whose log goes to `build/reports/conformance`. Its `stop()` fails for an agent
  that had already ended, or a program that takes longer than `STOP_LIMIT` to exit or exits with other than 0
- **ReverseProxyStandIn** — a gRPC relay standing in for nginx, which passes on any call without knowing its messages,
  ends one that has been quiet for its idle timeout, and can end a method's calls and count what agents sent on them
- **AbstractHarnessTests** — Abstract base defining the standard 9-test suite
- **BasicHarnessTests** — Reusable test implementations (missing path, invalid path, add/remove paths, the TLS
  certificate expiry series on `/metrics`, etc.)
- **HarnessTests** — Core integration logic: `proxyCallTest()` (sequential, parallel, concurrent queries, every
  server's body scraped), `chunkedScrapeTest()` (a target several chunks long once gzipped, checked against the proxy's
  DEBUG summary of the transfer it reassembled, and the agent's `chunked` result count when metrics are on),
  `concurrentScrapeTest()` (`HarnessTests.CONCURRENT_SCRAPES` scrapes held at their targets until all have arrived),
  and `timeoutTest()`

Two more live one level up, in `harness/` itself:

- **HarnessConfig** — Enum defining test scale configs (MINI, SMALL, MEDIUM, LARGE, XLARGE, XXLARGE); MINI, which CI
  runs, has three servers, eight parallel queries, four concurrent clients, and 20 repetitions, so scrapes and
  registrations overlap there too, for seconds of cost
- **HarnessConstants** — Test constants (ports, delays, config paths) and the active `HarnessConfig`, selected by
  the `HARNESS_CONFIG` env var or `-PharnessConfig` (default MINI, as CI runs; `make medium-tests` and
  `make xxl-tests` run the heavier profiles)

### Container Tests (`containers/`)

End-to-end Testcontainers specs that build the proxy and agent images from `etc/docker/*.Dockerfile`, stand them up
alongside `nginx:1.31-alpine` metrics stubs (and `prom/prometheus:v3.14.0` where needed), each pinned by digest as
well as tag, and exercise the full Prometheus → proxy → agent → endpoint scrape path over real network transport.
Every spec is gated on `RUN_CONTAINER_TESTS=true`; shared factories live in
`containers/support/ContainerTestSupport.kt`. With `RUN_CONTAINER_TESTS=true` the test task builds the fat JARs first,
since the images are built from them, so `make container-tests` and container-tests.yml are one Gradle invocation.

`containers/support/ContainerTestsConfig.kt` is the Kotest config of a run of only the container specs (`--tests`
naming nothing else, as `make container-tests`, `make scaling-tests`, and container-tests.yml do), which
`build.gradle.kts` selects with `kotest.framework.config.fqn`: it runs three specs at a time. Each spec starts its own
containers on a network of its own, with random host ports, and shares only the two images, which build once, so the
specs spend most of their time waiting on containers to start, side by side. A run with any other spec stays one spec
at a time. A spec whose tests share one stack starts it in `beforeSpec` with `startOrTearDown`, which runs the spec's
teardown, as its `afterSpec` does, when a container doesn't start: Kotest skips `afterSpec` once `beforeSpec` throws,
so the containers already started, the network, and the HTTP client would otherwise outlive the spec.

`containers/support/LoopbackPortBindings.kt` publishes every container port on `127.0.0.1` instead of
Docker's `0.0.0.0` default. It has no call sites: it is registered through
`src/test/resources/META-INF/services/org.testcontainers.core.CreateContainerCmdModifier`, which is what
lets it cover containers built directly by a spec as well as Testcontainers' own Ryuk reaper. Deleting that
service file silently disables it. Without it a wildcard-published port can collide with a loopback-specific
listener already on the host — both binds succeed, and the OS then routes the test's requests to the other
process, which surfaces as a wait strategy timing out against a status the container never produced.

- **ContainersSmokeTest** — baseline: Prometheus scrapes a single metric through the proxy and agent, and the agent
  scrapes a target by a host name with an underscore, which the JDK's HTTP client refuses; and Prometheus, with no
  `fallback_scrape_protocol`, scrapes an OpenMetrics target (`containers/openmetrics.txt`, which the stub serves as
  `application/openmetrics-text` by `containers/nginx/nginx-openmetrics.conf`), its Content-Type and `# EOF` reaching
  Prometheus through the agent and the proxy, `up` at 1 and its `info` family stored
- **ContainersServiceDiscoveryTest** — Prometheus finds an agent's two paths only through `http_sd_configs`, with
  `sdTargetPrefix` given as a URL and the job as the docs give it, and scrapes them (`up == 1`), each in a series of its
  own, though the paths have no labels
- **ContainersProxyHttpTest** — HTTP surfaces: registered-path scrapes, 404/503 passthrough, admin servlets,
  self-metrics, service discovery; with the agent's every path registered before the cases run, the upstream 404
  counted as `path_not_found`, not `invalid_path`, the proxy's answer for a path it doesn't know
- **ContainersConsolidatedTest** — two consolidated agents register the same path; the proxy merges responses
- **ContainersLargePayloadTest** — forces the chunked + gzipped scrape path with a large synthetic payload, which
  arrives whole: every metric line, and the payload byte for byte
- **ContainersReconnectTest** — agent reconnects to a replacement proxy and scrapes resume
- **ContainersMovedTargetTest** — a target's name moved to a container with another address, whose metrics the agent's
  path gives within seconds, not the 30 the JVM remembers an address for
- **ContainersAgentTokenAuthTest** — pre-shared agent-token authentication on the gRPC channel
- **ContainersTlsTest** / **ContainersHttpsTargetTest** — server-only and mutual TLS on gRPC, and TLS with the
  certificates and key given as `*_PEM` environment variables, no file mounted, in the distroless images; HTTPS
  upstreams, one the agent refuses without trust-all, its log naming the certificate failure
- **ContainersDiscoveryTest** — dynamic target discovery in the packaged JARs: a path reconciled from a
  watched file, with no static `pathConfigs`, scrapes end to end
- **ContainersProxyFailoverTest** — two proxies on distinct network aliases; the agent moves to the standby
  when the active one stops, and when it stops answering, its container paused, within the bound its heartbeat and
  call deadlines set
- **ContainersLegacyAgentTest** — release 4.6.0's agent, the nginx demo's digest-pinned image
  (`ContainerTestSupport.LEGACY_AGENT_IMAGE`), against the checkout's proxy with 2-second stream keepalives: idle for
  five intervals, it stays on its first connection, with no stream ended and no late result, since the proxy sends it no
  keepalive, and its path scrapes
- **ContainersNativeHistogramTest** — a real Prometheus that scrapes native histograms scrapes itself through the proxy:
  it stores its HTTP request histogram in the native form alone, in both with `always_scrape_classic_histograms`, and in
  the classic form from release 4.6.0's agent; a filtered path gives the native form too, and its dropped families stay
  dropped
- **ContainersNginxTest** — the proxy behind nginx, which ends the agent's TLS and passes its gRPC calls on
  (`grpc_pass`), with the transport filter off on both sides and nginx's stream timeouts cut to 10 seconds: a scrape
  reaches the target, and the stream keepalives then keep the idle agent connected (one connect, no stream ended,
  checked throughout), while with them off nginx cuts it off, the control that shows the timeouts bite
- **ContainersWebDashboardTest** — the dashboard against the real fat JAR, which is the point: htmx and the
  dashboards' own scripts, `bar.js` and `dashboard.js`, ship as resources served from the classpath, so a packaging
  regression would leave the page loading a 404
- **ContainersAgentScreensTest** — an agent's dashboard through the proxy (`proxy.dashboard.agentScreens`) from the
  packaged JARs, as every demo runs it, with no port of the agent's published: the agent list names the agent, the
  screens page and the agent's page load their scripts, the page's open socket brings the agent's paths, and Scrape now
  returns its target's metric
- **ContainersPortBindingTest** — every published port binds loopback rather than the wildcard address
- **ContainersPackagingTest** — the images run as UID and GID 1001, given by number, as the charts expect, and own
  `/app`; their JVM knows its user and uses UTF-8 (the distroless base has neither a user at 1001 nor locales); and
  each fat JAR's `META-INF/NOTICE` and `META-INF/LICENSE` carry every dependency's notice and license text
- **ContainersScalingTest** — parameter-driven scaling (see below)

#### Scaling Test (`ContainersScalingTest`)

A single parameter-driven spec that stands up a fresh topology per scenario and verifies every path is
scrapable end-to-end, then asserts the proxy's own `proxy_agent_map_size` / `proxy_path_map_size` gauges match
the expected counts. Each scenario (a `ScalingScenario`) scales four dimensions:

| Dimension | `SCALE_*` env var | Default |
|-----------|-------------------|---------|
| Number of agents | `SCALE_AGENTS` | table |
| Endpoints (paths) per agent | `SCALE_ENDPOINTS_PER_AGENT` | table |
| Series per endpoint (payload size) | `SCALE_SERIES_PER_ENDPOINT` | table |
| Consolidated fan-out agents (share one path) | `SCALE_CONSOLIDATED_AGENTS` | table |
| Concurrent vs sequential scrape verification | `SCALE_CONCURRENT` | table |
| Max in-flight checks when concurrent (0 = unbounded) | `SCALE_CONCURRENCY_LIMIT` | `0` |

All agent configs and per-endpoint exposition payloads are generated at runtime (no fixture files). With no
overrides, a small CI-safe default table runs (a baseline row, an agents × endpoints row, a large-payload row,
and a consolidated-fan-out row). Setting **any** `SCALE_*` variable collapses the run to a single tuned
scenario built from those values (with modest fallbacks), letting the inputs be dialed up via
`make scaling-tests SCALE_...=...` without editing code.

### Load Tests (`load/`)

The load harness proves the proxy and agents scale: that latency and the proxy's memory stay bounded as the agents and
paths grow, that the proxy's ceiling sits well above the rate Prometheus scrapes at, that it sheds an overload and
recovers, and that it lets go of everything once its agents have gone. **LoadHarnessTest** runs nine scenarios in
order on one proxy, each a test that fails listing every gate it broke, and writes a report of what it measured. It
carries the Kotest `Load` tag (`common/Load.kt`), which the default tag expression leaves out, so it runs only with
`make load-tests` or the manual **Load Tests** workflow (`.github/workflows/load-tests.yml`, which runs the smoke or
small profile, all a hosted runner's 4 cores hold, and puts the report in the run's summary), never in CI or
`make all-tests`:

```bash
make load-tests                                  # The small profile, the default (about 15 minutes)
make load-tests LOAD_PROFILE=smoke               # Every scenario in miniature (about 5 minutes)
make load-tests LOAD_PROFILE=large               # Up to 1,000 agents and 99,000 paths (about 30 minutes)
make load-tests LOAD_PROFILE=smoke LOAD_P99_MS=1 # A bound no run can meet, to see a gate fail
make load-tests LOAD_AGENT=go                    # The small profile, with the Go agent (go/); needs Go
make load-tests LOAD_AGENT=rust                  # The small profile, with the Rust agent (rust/); needs Rust
```

A `LOAD_` variable on its command line that the harness doesn't read, a misspelling or the `Makefile`'s own
`LOAD_SETTINGS`, the banner's summary of the settings given, fails the run before it starts, naming the ones it reads.
Given `LOAD_SETTINGS=large`, the run once took the small profile under a banner that said large.

Three kinds of process run on the one machine. The proxy is the shipped fat JAR (`./gradlew proxyJar`, which a run with
the `Load` tag builds first), in a JVM of its own on `TestPorts`' `LOAD_PROXY_*` ports, with its metrics (every JVM
group) and admin servlets on and every other setting at its default, so a pass shows the defaults scale. The agents run
in agent farms (`support/AgentFarm.kt`), JVMs of up to 250 embedded agents each (`LOAD_AGENTS_PER_FARM`), started with
`embeddedAgent { }` as an app embedding the agent starts one, beside a target server on a port of its own
(`LOAD_TARGET_BASE_PORT` and up); the test JVM drives each farm with commands on its stdin (`FarmCommand`), which a
farm answers on its stdout, and a farm exits when its stdin closes, so it never outlives the test JVM. The test JVM
drives the scrapes: open-loop, as Prometheus scrapes, each scrape sent when it's due whatever is still in flight, and
its latency measured from when it was due, so a stall shows as latency rather than as fewer scrapes (coordinated
omission), to its last byte, so the driver's unzipping isn't in it. Each scrape carries Prometheus's `Accept` and
`Accept-Encoding: gzip` headers, so the proxy gzips each response of 1 KiB or more as it does for Prometheus, and a
10-second `X-Prometheus-Scrape-Timeout-Seconds`, at which the driver gives up on it, as Prometheus does. A 200 counts
only when its body, unzipped, holds the line only its own path's body has, so a body routed to the wrong path fails the
step. A step whose driver fell behind, sending late or not at all, fails as driver-bound, saying the load generator,
not the proxy, set the pace, and how long its own garbage collector paused it during the step (`driverGcPauseSeconds`
in `results.json`), to tell a paused driver from one the machine starved.

`LOAD_AGENT=go` has the farms run the Go agent instead, and `LOAD_AGENT=rust` the Rust one: `go/internal/loadfarm`, a Go
program, or `rust/internal/loadfarm`, a Rust one, that takes the same commands and runs as many agents, which
`make load-tests` builds first. The proxy, the driver, the scenarios, and the gates are the same, and so is each agent's
number of scrapes at once, one for the fleet, where a Go or Rust program's agent runs four unless told otherwise, so the
agents' reports compare. Neither agent scrapes a URL, so its farm has no target server and serves every path in-process,
the payload and concurrency scenarios' too. Its run refuses `LOAD_TARGETS=http` and `LOAD_FARM_HEAP`, a JVM's `-Xmx`;
`LOAD_JFR` records only its proxy and driver; and its report is in `<profile>-go-<time>/` or `<profile>-rust-<time>/`.
It has one gate more, on what the agents leave behind in the program that runs them (No Leaks). The manual workflow runs
the JVM agent alone.

The harness reads the proxy's gauges, its heap, threads, and CPU from its metrics port through the `name[]` filter of
the Prometheus client's servlet, only the families it needs (`ProxyProcess.metricsUri`): the whole page holds series
for each path, and at the large profile's 99,000 paths, fetched and parsed whole every quarter second while the fleet
registered, it ran the driver out of heap and spent the proxy's CPU on the harness. The fleet ladder measures the
whole page once after each step, streamed and never held, as Prometheus scraping the proxy itself gets it.

The fleet's and dense agents' paths are in-process sources, an embedded agent's `source(path, …)`, unless
`LOAD_TARGETS=http` makes them HTTP targets. A source takes the same path through the agent but for its HTTP client: the
filter, gzip, chunking, and gRPC. The agent's HTTP client (Ktor's CIO, without pipelining) opens a connection for each
scrape and closes it first, which holds the local port in TIME_WAIT, and on one machine, where every agent shares the
kernel's ports, they run out at a few hundred scrapes a second on macOS (16,384 ports, held 30 seconds each), though
each agent in production, on a host of its own, wouldn't. Linux reuses a loopback TIME_WAIT port (`tcp_tw_reuse=2`), so
`LOAD_TARGETS=http` holds there. A JVM run's payload and agent concurrency scenarios always scrape HTTP
targets, at rates one machine sustains. The driver and the probes of the proxy use the JDK's HTTP client, which keeps
its connections open, as Prometheus does.

| # | Scenario | What it does | Its gates |
|---|----------|--------------|-----------|
| 1 | Fleet Ladder | Adds agents in place, step by step; at each, once the proxy shows every agent and path registered, scrapes every path at the Prometheus rate | Each step: 99.9% good scrapes, the p99 bound, 97% of the offered rate achieved, not driver-bound. p50 at the largest step at most 3x the smallest's (or under 20 ms). The proxy's heap after a GC per agent, a least-squares slope across the steps, within the profile's budget |
| 2 | Ceiling Ramp | On the whole fleet, multiplies the rate by 1.5 a step until a step breaks a gate | The knee, the last rate that passed, at least the profile's headroom (3x for all but large's 1.5x) over the Prometheus rate. The report says whether the proxy, the driver, or the machine was the limit |
| 3 | Overload and Recovery | Slows the targets to a second and offers 2,000 scrapes a second, twice the 1,000 the proxy holds in flight, and far more than the fleet, each agent scraping one at a time, serves, so the proxy holds its limit throughout; then steps back to the Prometheus rate | The proxy stays up, its `/ping` answers within a second throughout, it refuses what it can't take with 503s, and every other failure is a 504, a 408, or the scrape's own timeout, never a 500, a reset, or a wrong body; a step at the Prometheus rate passes within 30 seconds |
| 4 | Churn Soak | Scrapes the fleet at the Prometheus rate for the soak while 5% of its agents restart every 10 seconds | The scrapes of agents not restarting at that moment keep the step's gates; each restarted agent serves every path again within 10 seconds: its last path, which it registers with its last few, then its first and middle |
| 5 | Fleet Teardown | Stops every agent | The proxy's agent, path, scrape, and chunk maps empty within 30 seconds |
| 6 | Dense Agents | A few agents of thousands of paths each, on one gRPC stream apiece, added step by step | The fleet's step gates, and the proxy's heap per path within its budget |
| 7 | Payload Sizes | Scrapes of 1,000 to 100,000 series, gzipped and chunked past 32 KB | The step gates, at a looser p99 |
| 8 | Agent Concurrency | One agent whose targets answer in 100 ms, running 1, 4, and 16 scrapes at once (`maxConcurrentClients`, the Go agent's `MaxConcurrentScrapes`, or the Rust agent's `max_concurrent_scrapes`), as fast as it answers | Each level's throughput at least 70% of its ideal (level / 100 ms), and 16 at least 8x 1's |
| 9 | No Leaks | Starts the whole fleet, scrapes it for 5 seconds at the Prometheus rate, and stops it, four times over, reading the proxy's heap after a GC each time its agents have gone | Each round's scrapes 99.9% good, the maps empty, the heap at most 4 MiB larger after the last round than after the first, and the threads near their baseline: gRPC's event loops at most twice the cores, the coroutines' default dispatcher at most the cores, and every other kind of thread at most 20 more together. With the Go or Rust agent, the farms' tasks, their agents stopped, at most 10 more after the last round than as the farms launched, so one left by any scenario's agents counts, and their heap at most 4 MiB larger after the last round than after the first. A Go farm's tasks are its goroutines, and its heap is read after a GC; a Rust farm's are tokio's tasks and the paths' sources its agents still have, and its heap is the bytes allocated and not freed |

The overload's timeouts are the client's: an admitted scrape queued behind slow ones outlives Prometheus's patience, and
the client gives up first, a second before the proxy would stop waiting. The proxy then lets the scrape go (Ktor's
`HttpRequestLifecycle` cancels its call), so the recovery gate shows it frees the slot.

| Profile | Interval | Fleet ladder (agents x paths) | Dense ladder | Payloads (series) | Soak | Heaps (proxy, farms) | p99 bound |
|---------|----------|-------------------------------|--------------|-------------------|------|----------------------|-----------|
| smoke   | 1 s  | 2, 10 x 5              | 1, 2 x 200       | 1,000 to 10,000  | 25 s   | 256m, 512m | 500 ms |
| small   | 15 s | 10, 50, 100 x 10       | 1, 3, 5 x 2,000  | 1,000 to 50,000  | 2 min  | 512m, 1g   | 250 ms |
| medium  | 15 s | 50, 200, 500 x 20      | 2, 6, 10 x 5,000 | 1,000 to 100,000 | 5 min  | 1g, 2g     | 250 ms |
| large   | 60 s | 100, 500, 1,000 x 99   | 4, 7, 10 x 9,900 | 1,000 to 100,000 | 10 min | 2g, 3g     | 500 ms |

The large profile's 99 paths an agent, 99,000 in all, stay under `proxy.internal.maxPathsPerIdentity` (100,000, which
every agent shares with auth off) with room for a churned agent's registration. It scrapes each path every minute, 1,650
times a second, since a 15-second interval's 6,600 would take every core of an 18-core workstation (see Measured on
macOS).

`LOAD_PROXY_HEAP` and `LOAD_FARM_HEAP` change the heaps, `LOAD_DURATION_SCALE` stretches or shrinks every step,
`LOAD_P99_MS` sets the steady steps' p99 bound, and `TEST_MAX_HEAP_SIZE` the driver's heap (2g by default for a load
run). `LOAD_JFR=true` has the proxy, every farm, and the driver record themselves with Java Flight Recorder, at its
profile settings, into `proxy.jfr`, `farm-N.jfr`, and `driver.jfr` beside the report, to show where a step's CPU went or
what held the driver back (`jfr print`, or JDK Mission Control). Kotest's own filter, `kotest_filter_tests`, picks
scenarios: a regex, `*` standing for any text, that a test's whole path, its spec's name included, must match (a comma
joins patterns a test must match all of, not any). The ramp, overload, and churn soak need the fleet ladder before them:

```bash
make load-tests LOAD_PROFILE=medium LOAD_JFR=true kotest_filter_tests='*the (fleet ladder|ceiling ramp)*'
```

Each run writes `build/reports/load/<profile>-<time>/`: `report.md`, which `make load-tests` prints the summary of, and
`results.json`, every step's numbers, both rewritten as each scenario ends, so a run that stops part way keeps what it
measured; `proxy.log` and `farm-N.log`, each process's WARN and ERROR lines; and the Logback config the children ran
with. The report leads with the machine, the JVM, the commit, and a row for each scenario, its result and findings (the
ceiling, the heap per agent and per path, the size of the proxy's own metrics page, the recoveries, the lines the proxy
logged at ERROR, which it reports rather than gates), then each scenario's steps: agents, paths, the offered and
achieved rates, success, p50, p99, and max latency, every failure by status or exception (each exception with the first
message along its first one's causes), the proxy's heap after a GC and its threads, and the CPU of the proxy, the farms
together, and the driver, in cores, each read by the process itself (the proxy's `process_cpu_seconds_total`, a farm's
reply to `cpu`), since macOS doesn't tell one process another's, and `other`, the cores the rest of the machine kept
busy meanwhile (the JDK's `getCpuLoad`, less the run's own). The run shares the machine, so an IDE or another build
lowers what it measures: the ceiling ramp names the machine as its limit when 85% of its cores were busy, and a ceiling
that falls short then calls for a quieter machine, not a change to the proxy. Its charts are Mermaid `xychart-beta`s,
which GitHub draws in the workflow's summary.

#### Measured on macOS

Measured on December 19, 2026, on an 18-core Apple Silicon Mac with 128 GiB, macOS, and JDK 25 (Temurin), the fleet's
paths on in-process sources: the four profiles one after another, at one version of the harness, every gate passing, the
no-leaks one in its earlier form (see Measured on Linux). A run's report says where its time and CPU went; these are a
workstation's numbers, not bounds, and the gates leave room above them.

| | smoke | small | medium | large |
|---|---|---|---|---|
| Run time | 4.3 min | 14 min | 20 min | 29 min |
| Fleet, largest step | 10 agents, 50 paths at 50/s: p50 6.9 ms, p99 12.5 ms | 100 agents, 1,000 paths at 66.7/s: p50 4.5 ms, p99 6.8 ms | 500 agents, 10,000 paths at 667/s: p50 1.2 ms, p99 3.1 ms | 1,000 agents, 99,000 paths at 1,650/s: p50 0.5 ms, p99 2.0 ms |
| Proxy heap per fleet agent | 191 KiB (5 paths) | 84 KiB (10 paths), r² 0.99 | 118 KiB (20 paths), r² 1.00 | 466 KiB (99 paths), r² 1.00 |
| Ceiling | past 225/s, 4.5x the fleet's rate, every step passing | 5,126/s, 77x; 7,689/s broke it, 17.5 of 18 cores busy, 2.4 with other work | 3,375/s, 5.1x; 5,063/s broke it, 17.7 of 18 cores busy, 3.4 with other work | 3,713/s, 2.3x; 5,569/s broke it, 17.6 of 18 cores busy, 1.8 with other work |
| Cores at the ceiling: proxy, agents, driver | not reached | 7.8, 5.0, 2.1 | 7.8, 5.9, 1.8 | 6.9, 7.2, 1.8 |
| Overload | 93.3% shed with 503s, recovered at once | 93.7% shed with 503s, recovered at once | 92.1% shed with 503s, recovered at 5 s | 86.2% shed with 503s, recovered at once |
| Churn | 1 restart, serving again within 0.11 s | 55 restarts, each serving again within 0.12 s | 725 restarts, each serving again within 0.16 s | 2,950 restarts, each serving again within 1.0 s; the other agents' p99 204 ms |
| Dense agents, largest step | 2 agents, 400 paths at 400/s: p99 2.2 ms; 5.8 KiB a path | 5 agents, 10,000 paths at 667/s: p99 2.5 ms; 4.3 KiB a path | 10 agents, 50,000 paths at 3,333/s: p99 8.8 ms; 4.4 KiB a path | 10 agents, 99,000 paths at 1,650/s: p99 1.6 ms; 4.3 KiB a path |
| Payloads, largest | 262 KiB a scrape, 50 KiB gzipped: p99 27 ms | 1.4 MiB a scrape, 249 KiB gzipped, 27 MiB/s unzipped: p99 29 ms | 2.7 MiB a scrape, 496 KiB gzipped, 55 MiB/s unzipped: p99 49 ms | 2.7 MiB a scrape, 496 KiB gzipped, 55 MiB/s unzipped: p99 51 ms |
| Agent concurrency (ideal 10, 40, 160/s) | 10.1, 39.0, 153/s | 9.7, 38.4, 152/s | 9.4, 37.2, 147/s | 9.3, 37.2, 147/s |
| No leaks | heap 26 MiB after a GC, from 13; threads 72, from 44 | heap 28 MiB after a GC, from 13; threads 72, from 45 | heap 33 MiB after a GC, from 13; threads 72, from 43 | heap 38 MiB after a GC, from 13; threads 72, from 38 |
| Proxy metrics page, largest step | 143 KiB, 50 paths | 2.4 MiB, 1,000 paths: 2.5 KiB a path | 24.7 MiB, 10,000 paths: 2.5 KiB a path | 245 MiB in 2.8 million lines, 99,000 paths: 2.5 KiB a path |

The ceiling is the measure most at the mercy of the machine, which set it in all three runs that reached one: at the
step that broke, the proxy, the agents, the driver, and the machine's other work kept nearly every core busy. An early
medium run broke at 2,250/s while an IDE and another build kept about 11 of the 18 cores busy. At small's ceiling,
5,126/s, a scrape cost 1.5 ms of CPU in the proxy, 1.0 ms in the agents, and 0.4 ms in the driver. At that cost,
scraping the large profile's 99,000 paths every 15 seconds, 6,600 times a second, would take about 19 cores for the
proxy, farms, and driver together, more than this machine has, so the large profile scrapes them every minute; the
proxy's share would be about 10.

The proxy's CPU for a scrape doesn't rise steadily with the rate: past a point it jumps, and gzip brings that point
nearer. That was measured apart from the profiles, on one proxy with medium's 500 agents, by turning gzip on and off in
turn at each rate, with a temporary switch in the driver that the harness doesn't keep. A scrape of 2.3 KiB cost the
proxy 0.8 to 1.2 ms without gzip up to 2,250 a second, and 3.6 ms at 2,500; with gzip, 1.0 to 1.3 ms up to 1,750, and
3.5 to 5.1 ms from 2,000 to 2,500. At 3,000, past both points, it cost 2.8 ms either way. The jump is the kernel's
time, not the compression's: at 2,000 a second the proxy spent 7.1 cores in the kernel with gzip and 1.3 without, at
1.7 times the context switches, nearly all of it on the coroutine dispatcher's threads, and the agents' and driver's
costs rose with it. Where it comes varies: medium's own ramp, with gzip, still cost 1.4 ms at 2,250. Linux has the jump
too, a smaller one (Measured on Linux).

Short of that point, gzip itself cost the proxy 0.2 to 0.45 ms for a 2.3 KiB body. It cost 4.4 ms for one of 262 KiB
and 13.8 ms for one of 2.7 MiB, which took 9.8 and 24 ms of the proxy's CPU in all, at 20 scrapes a second.

A Flight Recorder profile of an earlier medium run (`LOAD_JFR`), from before the driver asked for gzip, put the proxy's
CPU at the ceiling about 40% in coroutine scheduling and continuations, about a third in Ktor's HTTP server, and under
a tenth in the proxy's own code, with no lock contention.

Large's churn soak failed four times before it first passed, each on the driver, never the proxy: its scheduler sent
scrapes over 100 ms late at p99 while the agents restarted. Its recovery probe scraped every path of each restarted
agent at once, a burst past the system's ceiling every 10 seconds, so it now probes three; and its scheduler yielded or
called `delay` between scrapes, spending a core in kotlinx.coroutines' own dispatching, so it now parks until each
scrape is due. No run's since have been over 13 ms late at p99. Restarting 50 agents, 4,950 paths, every 10 seconds
still raises the other agents' p99 from the fleet step's 2 to 7 ms to between 140 and 250 ms, within the gates. One
soak had 51 of their 986,000 scrapes fail to connect to the proxy, and the four since none.

The proxy's own metrics page grows by about 2.5 KiB, some 28 lines, for each path: its scrape latency histogram by
outcome and its response size histogram by encoding each carry a `path` label, with no setting to leave them out. At
the large profile's 99,000 paths, Prometheus scraping the proxy itself gets 245 MiB at each scrape.

The overload's 1,735 unanswered scrapes in the small run each left an ERROR line and a stack trace in `proxy.log`
(`Unhandled server error: "Call context was cancelled by HttpRequestLifecycle plugin"`), which the report counts rather
than gates on. The proxy has since come to end such a call with a line at DEBUG.

#### Measured on Linux

Measured on December 19, 2026, in Docker Desktop's Linux VM (kernel 7.0.14, aarch64) on the same Mac, given 18 cores and
31 GiB, with JDK 25: a VM on a workstation, not a server. The docs site's Scaling & Sizing page
(`website/prometheus-proxy/docs/scaling.md`) is written from this section, with the worse of large's two runs, so change
the two together.

| | small | medium | large, first run | large, second run |
|---|---|---|---|---|
| Fleet, largest step: p99 | 7.0 ms | 2.3 ms | 4.1 ms | 3.5 ms |
| Its proxy cores, and heap after a GC | 0.2, 25 MiB | 0.8, 76 MiB | 3.3, 475 MiB | 3.9, 475 MiB |
| Proxy heap per fleet agent | 85 KiB (10 paths) | 117 KiB (20 paths) | 467 KiB (99 paths) | 468 KiB (99 paths) |
| Ceiling, the load generator the limit | 7,689/s, 115x | 7,594/s, 11x | 12,530/s, 7.6x | 8,353/s, 5.1x |
| Overload | recovered at 5 s | recovered at once | recovered at once | recovered at once |
| Churn: slowest recovery, the other agents' p99 | 0.12 s, 6.5 ms | 0.15 s, 2.6 ms | 0.52 s, 27 ms | 0.55 s, 38 ms |
| Dense agents, largest step: p99 | 2.0 ms | 6.6 ms | 3.4 ms | 3.8 ms |
| Its proxy cores, heap after a GC, and heap a path | 0.8, 86 MiB, 4.3 KiB | 5.5, 273 MiB, 4.4 KiB | 2.5, 500 MiB, 4.3 KiB | 2.6, 499 MiB, 4.3 KiB |
| Payloads, 1,000 and 10,000 series: p99 | 13, 18 ms | 17, 25 ms | 19, 26 ms | 19, 24 ms |
| Payloads, largest: p99 | 37 ms (1.4 MiB) | 101 ms (2.7 MiB) | 54 ms (2.7 MiB) | 51 ms (2.7 MiB) |
| Agent concurrency at 1, 4, and 16 | 9.7, 38.5, 153/s | 9.6, 38.4, 153/s | 9.4, 37.7, 150/s | 9.5, 37.7, 150/s |

With `LOAD_TARGETS=http`, the fleet ladder and the ramp alone:

| | medium | large |
|---|---|---|
| Fleet, largest step: p99 | 4.6 ms | 5.0 ms |
| Its proxy cores, and heap after a GC | 1.5, 78 MiB | 2.8, 480 MiB |
| Proxy heap per fleet agent | 120 KiB (20 paths) | 472 KiB (99 paths) |
| Ceiling, and its limit | 5,063/s, 7.6x, the load generator | 5,569/s, 3.4x, the machine |

Every gate passed but the no-leaks one of large's first run, described below. At 67, 667, 1,000, 2,250, and 5,063
scrapes a second, the proxy took 0.2, 0.8, 1.1, 4.0, and 5.1 cores in medium's run, and 0.2, 1.5, 2.2, 2.7, and 3.9 in
its HTTP one.

An HTTP client's selector holds a thread, between scrapes too: a farm of 250 agents ran about 530 threads at the fleet's
rate and up to about 800 in the ramp, in at most 1.1 GiB. When a farm's clients shared the 64 of `Dispatchers.IO`,
medium over HTTP got 7.5% of its scrapes at 200 agents and 5.8% at 500 (`AgentHttpServiceThreadsTest`). It passed only
with 50 agents to a farm, where its p99 at 5,063 a second was 11 ms, against 60 with 250 now.

Take 7,500 scrapes a second, which every profile passed, as what the proxy sustains here, not the 12,530 at the top of
large's first ramp, where the p99 was 8.9 ms: the second run broke at that rate, at 658 ms and 99.7%, as did three steps
that went straight to 12,500.

The proxy's CPU for a scrape has its jump on Linux as on macOS, at about the same rates but a smaller one: for medium's
500 agents, with gzip, from 1.2 to 1.4 ms at 1,000 a second to 2.4 ms at 2,000, and down to 1.4 by 4,000. The cause
isn't known on either.

The no-leaks gate once read the heap a single time and allowed it 32 MiB over the baseline. The macOS runs, small,
medium, and large's first run used that form, which failed large here, at 49.5 MiB, with nothing leaking: the proxy
keeps more to reuse the harder it was pushed, 93 MiB after three steps at 12,500 a second, the last of which added 0.3.
In a test of its own, 648,000 restarts of large's agents in three rounds left the heap 0.3 MiB higher after the last
round than after the first. Large's second run used the gate as it is now, and its rounds left the heap at 50.8, 51.0,
51.0, and 51.0 MiB, from a baseline of 13.

The earlier gate would also have passed a proxy changed to keep every `AgentContext`, at 44.4 MiB, which this one fails:
it grew 2.3 MiB a round, 2.4 KiB an agent. Only large starts enough agents to show a leak that small: medium's 500 would
grow the heap 3.5 MiB over the rounds, and small's 100 would grow it 0.7, within the 4 allowed. A tighter bound for the
smaller profiles could fail on noise: 10 agents grew it 1.0 and 1.2 MiB in two clean smoke runs.

#### Measured with the Go Agent

Measured on December 24, 2026, on the Mac of Measured on macOS, with the Go agent (`LOAD_AGENT=go`, Go 1.27.5): the four
profiles, at one version of the agent and the harness, every gate passing. An IDE was open, and work outside the run
kept 1 to 4 cores busy.

| | smoke | small | medium | large |
|---|---|---|---|---|
| Run time | 4.8 min | 14 min | 21 min | 30 min |
| Fleet, largest step | 10 agents, 50 paths at 50/s: p50 6.7 ms, p99 10.6 ms | 100 agents, 1,000 paths at 66.7/s: p50 4.1 ms, p99 6.0 ms | 500 agents, 10,000 paths at 667/s: p50 1.1 ms, p99 3.5 ms | 1,000 agents, 99,000 paths at 1,650/s: p50 0.6 ms, p99 1.0 ms |
| Proxy heap per fleet agent | 197 KiB (5 paths) | 81 KiB (10 paths), r² 0.99 | 117 KiB (20 paths), r² 1.00 | 458 KiB (99 paths), r² 1.00 |
| Ceiling | past 225/s, 4.5x the fleet's rate, every step passing | 5,126/s, 77x; 7,689/s broke it, 16.8 of 18 cores busy, 2.7 with other work | 5,063/s, 7.6x; 7,594/s broke it, 16.9 of 18 cores busy, 4.1 with other work | 5,569/s, 3.4x; 8,353/s broke it, 17.1 of 18 cores busy, 1.6 with other work |
| Cores at the ceiling: proxy, agents, driver | not reached | 11.2, 1.1, 2.1 | 10.9, 1.2, 1.8 | 10.8, 1.3, 3.0 |
| Overload | 93.3% shed with 503s, recovered at 5 s | 92.4% shed with 503s, recovered at once | 80.3% shed with 503s, recovered at once | 69.3% shed with 503s, recovered at once |
| Churn | 1 restart, serving again within 0.12 s | 55 restarts, each serving again within 0.12 s | 725 restarts, each serving again within 0.17 s | 2,950 restarts, each serving again within 0.52 s; the other agents' p99 33 ms |
| Dense agents, largest step | 2 agents, 400 paths at 400/s: p99 3.1 ms; 5.8 KiB a path | 5 agents, 10,000 paths at 667/s: p99 4.2 ms; 4.3 KiB a path | 10 agents, 50,000 paths at 3,333/s: p99 3.7 ms; 4.4 KiB a path | 10 agents, 99,000 paths at 1,650/s: p99 2.8 ms; 4.3 KiB a path |
| Payloads, largest | 262 KiB a scrape, 50 KiB gzipped: p99 24 ms | 1.4 MiB a scrape, 249 KiB gzipped, 27 MiB/s unzipped: p99 26 ms | 2.7 MiB a scrape, 496 KiB gzipped, 55 MiB/s unzipped: p99 41 ms | 2.7 MiB a scrape, 496 KiB gzipped, 55 MiB/s unzipped: p99 40 ms |
| Agent concurrency (ideal 10, 40, 160/s) | 10.6, 41, 162/s | 10.1, 40.0, 160/s | 10.0, 39.6, 158/s | 9.9, 39.5, 158/s |
| No leaks, the proxy | heap 29 MiB after a GC, from 13 | heap 31 MiB after a GC, from 13 | heap 36 MiB after a GC, from 13 | heap 41 MiB after a GC, from 13 |
| No leaks, the farms after every round | goroutines 1, as at launch; heap 1.4 MiB | goroutines 1, as at launch; heap 3.8 MiB | goroutines 2, as at launch; heap 9.5 MiB | goroutines 4, as at launch; heap 15.5 MiB |

A farm holds one goroutine with no agent running, so large's four farms hold four. Their heap is the bodies they serve
and what Go's runtime keeps, and stayed within 0.1 MiB from round to round at every profile.

Medium was run with each agent, one after the other, on that day:

| | Go agent | JVM agent |
|---|---|---|
| Fleet, 500 agents, 10,000 paths at 667/s: p50, p99 | 1.1 ms, 3.5 ms | 1.3 ms, 4.1 ms |
| Its cores: proxy, agents | 1.4, 0.18 | 0.9, 0.85 |
| Registering the last 300 agents | 0.3 s | 3.1 s |
| Ceiling | 5,063/s | 5,063/s |
| At the ceiling: p99 (the bound is 250 ms) | 3.3 ms | 248 ms |
| At the ceiling, cores: proxy, agents | 10.9, 1.2 | 6.4, 6.6 |
| Churn: slowest recovery, the other agents' p99 | 0.17 s, 5.1 ms | 0.16 s, 6.3 ms |
| Dense agents, 50,000 paths at 3,333/s: p99, the agents' cores | 3.7 ms, 0.7 | 9.3 ms, 4.3 |

So the Go agents took about a fifth of the CPU the JVM's did. Both kinds share the machine with the proxy and the
driver, and it set both ceilings, so what the agents don't use, the proxy can: the rows at the ceiling say more about
that than about how fast either agent is. In production an agent runs on a host of its own, at a rate where either
kind's CPU is next to nothing.

Three rows of the two agents' reports don't compare. A JVM run's payload and agent concurrency scenarios scrape HTTP
targets, with a connection for each scrape, where the Go agent calls a handler. In the overload, the JVM farm's slow
in-process sources each hold a thread, of the 64 `Dispatchers.IO` has in a JVM, so medium's two farms answer 128 scrapes
a second between them, where the Go farms, whose handlers hold no thread, answered 389, and shed less.

As three of large's no-leaks rounds started, 32, 38, and 11 of the 1,000 agents connecting at once had their connections
reset, as 47 of medium's 500 did in one, and each connected on a later try. That's macOS's queue of connections not yet
accepted, 128 for each listener (`kern.ipc.somaxconn`): a Go listener with no agent or proxy behind it resets
connections the same way at 500 at once, and none at 100. Medium's JVM agents, which take longer to start, had
none.

#### Measured with the Rust Agent

Measured on December 26, 2026, on the Mac of Measured on macOS, with the Rust agent (`LOAD_AGENT=rust`, Rust 1.88.0):
the four profiles, at one version of the agent and the farm, every gate passing. An IDE was open, and work outside the
run kept 1 to 5 cores busy.

| | smoke | small | medium | large |
|---|---|---|---|---|
| Run time | 4.8 min | 14 min | 21 min | 30 min |
| Fleet, largest step | 10 agents, 50 paths at 50/s: p50 8.5 ms, p99 14.3 ms | 100 agents, 1,000 paths at 66.7/s: p50 4.4 ms, p99 6.5 ms | 500 agents, 10,000 paths at 667/s: p50 1.1 ms, p99 2.8 ms | 1,000 agents, 99,000 paths at 1,650/s: p50 0.5 ms, p99 1.9 ms |
| Proxy heap per fleet agent | 190 KiB (5 paths) | 83 KiB (10 paths), r² 0.99 | 117 KiB (20 paths), r² 1.00 | 464 KiB (99 paths), r² 1.00 |
| Ceiling | past 225/s, 4.5x the fleet's rate, every step passing | 7,689/s, 115x; 11,533/s broke it, 16.9 of 18 cores busy, 2.5 with other work | 7,594/s, 11x; 11,391/s broke it, 17.0 of 18 cores busy, 3.7 with other work | 5,569/s, 3.4x; 8,353/s broke it, 17.0 of 18 cores busy, 2.9 with other work |
| Cores at the ceiling: proxy, agents, driver | not reached | 10.7, 1.2, 2.8 | 10.3, 1.4, 2.8 | 11.2, 1.3, 2.0 |
| Overload | 93.3% shed with 503s, recovered at 5 s | 92.3% shed with 503s, recovered at once | 80.2% shed with 503s, recovered at once | 69.5% shed with 503s, recovered at once |
| Churn | 1 restart, serving again within 0.11 s | 55 restarts, each serving again within 0.13 s | 725 restarts, each serving again within 0.17 s | 2,950 restarts, each serving again within 0.68 s; the other agents' p99 132 ms |
| Dense agents, largest step | 2 agents, 400 paths at 400/s: p99 2.4 ms; 5.1 KiB a path | 5 agents, 10,000 paths at 667/s: p99 3.5 ms; 4.3 KiB a path | 10 agents, 50,000 paths at 3,333/s: p99 6.1 ms; 4.4 KiB a path | 10 agents, 99,000 paths at 1,650/s: p99 1.7 ms; 4.3 KiB a path |
| Payloads, largest | 262 KiB a scrape, 50 KiB gzipped: p99 26 ms | 1.4 MiB a scrape, 249 KiB gzipped, 27 MiB/s unzipped: p99 26 ms | 2.7 MiB a scrape, 496 KiB gzipped, 55 MiB/s unzipped: p99 42 ms | 2.7 MiB a scrape, 496 KiB gzipped, 55 MiB/s unzipped: p99 43 ms |
| Agent concurrency (ideal 10, 40, 160/s) | 10.4, 40.1, 160/s | 9.9, 39.3, 157/s | 9.8, 39.3, 157/s | 9.8, 39.2, 157/s |
| No leaks, the proxy | heap 29 MiB after a GC, from 13 | heap 31 MiB after a GC, from 13 | heap 37 MiB after a GC, from 13 | heap 43 MiB after a GC, from 13 |
| No leaks, the farms after every round | tasks 0, as at launch; heap 0.4 MiB | tasks 0, as at launch; heap 1.8 MiB | tasks 0, as at launch; heap 3.4 MiB | tasks 0, as at launch; heap 3.8 MiB |

The Rust and Go agents did about the same. At medium's fleet step the Rust agents took 0.17 cores and the Go agents
0.18; at 5,063 scrapes a second, 1.1 and 1.2, with p99s of 5.8 and 3.3 ms; and with 50,000 paths on 10 agents, 0.7 each,
with 6.1 and 3.7 ms. Each is one run, two days apart, so neither agent is shown to be the faster. The Rust runs' higher
ceilings at small and medium are one step of the ramp, half as much again, and the machine set them, as it set the Go
runs'. What doesn't compare between the Go and JVM agents' reports doesn't between the Rust and JVM agents' either.

One of medium's other steps, 6 dense agents at 2,000 scrapes a second, had a p99 of 69 ms, within its gate, where the
steps before and after it had 4 and 6 ms. What held those scrapes up wasn't looked into.

The agents' connections were reset here too as hundreds connected at once: 72 of the 300 that medium's last fleet step
added, which took 3.1 s to register, and, over large, about 1,150 connects, 786 of them in one no-leaks round. Each
agent connected on a later try, 3 seconds on. It's the queue described under Measured with the Go Agent, not either
agent: with 1,000 agents starting at once and the proxy stopped (`SIGSTOP`) for 100 ms meanwhile, 872 were reset in each
of two rounds of either kind, which is all but the 128 the queue holds. With the proxy running, from none to 307 of the
Go agents were in a round, and from none to 322 of the Rust ones, by how soon the proxy got to its queue.

#### Load Harness Support (`load/support/`)

- **LoadRun** — one run: the proxy process, the farms, launched as agents need them, the driver, and the report; it
  starts and stops agents in blocks, waits for the proxy to show them registered, and measures steps
- **Scenarios** — the nine scenarios in order (`SCENARIOS`), each with its name in the report, the claim that names its
  test, and what runs it, a `LoadRun` extension returning a `ScenarioResult`
- **LoadProfile** — the profiles, their SLO bounds (`SloLimits`), the fleet's `TargetMode`, the agent the farms run
  (`AgentKind`), and the `LOAD_*` overrides
- **ProxyProcess** — the proxy's process: its start, `/ping`, metrics, heap after a `jcmd` GC, threads by kind,
  and CPU
- **FarmProcess** — the test JVM's side of a farm: what launches it, for each agent, its commands and replies, and its
  stop
- **AgentFarm** — a JVM farm's `main`: its agents, its target server, and its command loop (`Farm`, `FarmTargets`). The
  Go agent's is `go/internal/loadfarm`, and the Rust agent's `rust/internal/loadfarm`
- **FarmCommand** — the line protocol between the test JVM and a farm, of any kind
- **ChildJvm** — how the proxy and farms are launched (the test JVM's `java` and classpath, a Logback config at WARN
  to stderr) and waited for as they stop, `jcmd`, and the free-port check
- **LoadDriver** — the open- and closed-loop drivers (`ArrivalSchedule`), which ask for gzip and unzip what they get
- **LoadHttp** — the JDK's HTTP client, which the driver and the probes of the proxy share, and why it's that one
- **StepStats** — a step's latencies and lags (HdrHistogram), statuses, errors, wrong bodies, and the bodies' bytes,
  unzipped and as they came, as a `StepResult`
- **Slo** — the gates, each returning the violations it found
- **ScalingFit** — the least-squares fit of the heap ladders
- **LoadReport** — `report.md` and `results.json`
- **ChurnTracker** — when each restarted agent was down, so the churn soak counts its scrapes apart

#### Load Harness Specs

The support's own specs, untagged, run in `unitTest`, in seconds:

- **LoadProfileTest** — the profiles fit the proxy's default path limits and the farms' ports, the `LOAD_*`
  variables override them or fail naming themselves, the `Makefile`'s `LOAD_VARS` are the ones read,
  `make load-tests` refuses any other `LOAD_` variable on its command line, and `LOAD_AGENT=go` or `rust` builds that
  agent's farm and refuses a JVM farm's settings
- **SloTest** — each gate passes what it should and fails, saying why, on each way it should
- **StepStatsTest** — what a step counts, its percentiles in milliseconds, and its rates, from many coroutines at once
- **ScalingFitTest** — the least-squares slope, intercept, and r², and no fit through fewer than two x values
- **LoadReportTest** — the report's summary, step rows, failures, and charts, `results.json`, and which agent it names
- **FarmCommandTest** — every command parses back from the line it renders, a malformed one fails saying why, and the
  commands and replies are those in the Go farm's `testdata`, which the Rust farm's tests read too
- **FarmProcessTest** — the test JVM's side of a farm against a MockK `Process` whose streams are a fake farm's pipes:
  replies, log lines, refusals, timeouts, and stopping; and what launches a farm of each kind
- **AgentFarmTest** — a farm in the test JVM, with no proxy, on `LOAD_FARM_TEST_PORT`: its command loop and its target
  server's bodies, the same as the Go farm's, and delay
- **LoadDriverTest** — the arrival schedule, and the open- and closed-loop drivers against a stub: what they count, the
  in-flight cap, the client's timeout, the headers each scrape carries, and gzipped and corrupt bodies. How late the
  open loop sends is checked everywhere but on GitHub (`GITHUB_ACTIONS`), whose shared runners can stall past the bound
- **ProxyProcessTest** — a `jcmd Thread.print` dump's threads counted by kind, and what grew
- **ChurnTrackerTest** — which scrapes overlapped their agent's restart

### Spring Boot Starter Tests (`spring-boot-starter/`)

The starter is a Java subproject, so its tests are JUnit 5 with AssertJ, in the Spring Boot idiom, under
`spring-boot-starter/src/test/java/`. `./gradlew :spring-boot-starter:test` runs them, and so does `build`. They run
at Spring Boot's versions of the agent's libraries, enforced as an app's dependency management enforces them, so the
agent runs with what it gets in an app. They run twice: `test` at the Spring Boot the starter compiles against, and
`oldestSpringBootTest`, which `test` runs too, at the oldest it supports (`spring-boot-oldest` in
`libs.versions.toml`, Spring Boot 4.0's last release), with kotlinx-coroutines and the Prometheus client set as the
Spring Boot Starter page tells such an app to set them. A run that names tests with `--tests` filters `test` alone,
and leaves `oldestSpringBootTest` out. `TestingGuideTest` fails on a spec of the starter's that isn't named here, or a
support file that isn't named in this document.

- **PrometheusProxyAgentAutoConfigurationTest** — the auto-configuration, through `ApplicationContextRunner`: the agent
  stays off without a proxy, starts and stops with the context with one, the agent itself stopped through its handle, in
  the last phase, and isn't made with `enabled=false`; each property becomes its `EmbeddedAgentConfig` setting,
  `metrics-proxy-path` and its labels included, with the secrets out of `toString`, one under a `settings` key written
  with hyphens or misspelled included, a YAML file's empty list in `settings` an empty list, and a target URL's user
  info and query values, and a login in the proxy's address, masked in the properties' own, as the agent masks them, and
  labels without a path are warned of; the default name (the app's, with its build's version) and path (`<app>_metrics`,
  the name's characters a path can't hold made `_`, so an app named with a space starts its agent, or
  `application_metrics`); a `paths` entry without a URL failing the settings; the registry served, or not with
  `source=none` or no `PrometheusRegistry` bean; `settings` keys keeping their case from a properties file, and losing
  it from an environment variable; customizers running after the properties in their order, a builder method of one
  replacing a property but not a `settings` entry, which only its `setting()` replaces; a customizer's proxy, or a
  `settings` key's, starting the agent with no `proxy` property, a required one too; `start()` on a running agent
  keeping it; the started line naming no proxy, which a customizer can change; `required` failing the app without a
  proxy, on a bad setting, on a setting only the agent rejects as it starts (a certificate it can't read), which only
  `start()` reaches, or on a customizer's failure, a checked exception included, and the app running without the agent
  otherwise, whatever stopped it: a setting the builder or the agent rejects, a certificate it can't read, a `settings`
  key its config can't hold, or a customizer that throws; and the `prometheusAgent` health indicator, from its own
  auto-configuration: UNKNOWN while off or connecting, or, with `proxy` `stopped` and a failed agent's failure class,
  once the agent has stopped for good; turned off by `management.health.prometheusagent.enabled`; absent for an app with
  two agents of its own; and absent without spring-boot-health, which the app then starts without.
- **PrometheusProxyAgentIntegrationTest** — a `@SpringBootTest` app with Actuator and no web server, its agent pointed
  at a proxy in the same JVM, on fixed ports that the root project's `TestPorts` lists (`STARTER_PROXY_*`): the proxy
  serves the app's Micrometer meter and Spring Boot's JVM metrics at
  `/roastery_metrics`, its service discovery has the path's labels, and the health component is UP with the agent's
  name and proxy; and a second app on the same proxy, once closed, has its path dropped.
- **ConfigurationMetadataTest** — the configuration metadata in the jar, which IDEs complete the properties from: every
  property has a description, and the defaults are the fields' initial values. An incremental compile drops the
  descriptions, so the build compiles the starter in full.
- **StarterExamplesTest** — the Spring Boot Starter page's examples: `website/application.yml`, in the test resources,
  reads the agent's settings from the environment, with its stop timeout, and with `PROMETHEUS_PROXY_CERT` checks the
  proxy's certificate against the name `fromEnvironment()` does, `PROMETHEUS_PROXY_AUTHORITY` or `prometheus-proxy`;
  **AgentCustomizations** (`website.AgentCustomizations`), with its stand-ins **SecretStore**, **BatchJobs**, and
  **Alerts**, sets the certificate, serves a second registry, and alerts why an agent couldn't start; and
  **ActuatorSanitizing** (`website.ActuatorSanitizing`) masks the agent's secrets in what Actuator shows, those Spring
  Boot's likely-sensitive keys miss among them: the keys ending in `pem`, and an HTTP proxy's URL.
- **PropertiesPageTest** — the Spring Boot Starter page's table of properties against the configuration metadata: every
  property it gives is the starter's, and every one has a row (the login's username, in its password's); each default
  in backticks is the metadata's; and the `paths` row names each field of an entry. The page is an input of the test
  tasks, so an edit to it reruns them.

### Ktor Plugin Tests (`ktor-plugin/`)

The Ktor plugin is a Kotlin subproject, with Kotest specs under `ktor-plugin/src/test/kotlin/`. `./gradlew
:ktor-plugin:test` runs them, and so does `build`; the root project aggregates their coverage, so the coverage floors
count them. `TestingGuideTest` fails on a spec of the plugin's that isn't named here, or a support file that isn't named
in this document.

- **AgentLifecycleTest** — the lifecycle's events raised by hand on a mocked app's monitor, with the agent's start
  replaced: the app's `ApplicationStarted` starts the agent and puts its handle in the app's attributes, and another
  app's, as a development-mode reload gives, doesn't; the agent stays off when disabled or without a proxy, and a
  required one fails the start; a proxy that only the file's `settings` or an agent block's `setting()` names starts
  it; a start that throws leaves the agent off, or, when required, fails the app's start with
  the exception, a checked one wrapped, and a start that returns none, as `startIfConfigured()` does for a failure,
  leaves it off; `ApplicationStopPreparing` begins the stop without waiting for it, and `ApplicationStopping` waits for
  that stop, its agent's `shutdown()` held until the disposal is in its join, stops an agent the engine didn't, and
  gives up waiting once the stop timeout and the second it adds are up, warning that the agent is still stopping, once
  whichever come, waits through an interrupt, which the thread keeps, with a stop timeout and without one, and waits
  for a stop the engine's stop is still beginning; an agent whose start ends after the app's stop began is stopped,
  and waited for when the disposal comes after; a second start event, or one after the stop began, starts nothing; an
  agent that fails to stop doesn't fail the app's; another app's `ApplicationStopping` or `ApplicationStopped` on the
  same monitor, as a reload gives, neither stops the agent nor takes the app's handlers; and the handlers are gone once
  the app stops.
- **PrometheusProxyAgentConfigTest** — `prometheus-proxy.agent` in HOCON, YAML (`full-section.yaml`), and a
  `MapApplicationConfig` builds the tree the same builder calls do, `metrics-proxy-path` and its labels included; a
  blank value, such as YAML's empty default for an unset environment variable (`unset-proxy.yaml`), counts as unset; the
  dashboard login's default username; a boolean as HOCON's `yes`, `on`, `no`, or `off`, in any case; a value that
  isn't a boolean, `enabled`'s and `required`'s each, or a number; metrics proxy path labels without a path
  warned of; a `paths` entry without a `url`; a `path` or `labels` the plugin can't read failing the settings, not the
  install; the registry served at its path, and refused without one; the install block's settings taking precedence, and
  every `agent { }` block running in turn; a key of the section, or of a `paths` entry, the plugin doesn't read warned
  of once, with the nearest name it reads (`stop-timout`, `paths[0].urll`), the same key in the section a misspelled one
  is near (`lables.team`), or none, and none for a section of every name it reads, in HOCON, YAML, or text; and every
  name the plugin's sources read (`string("proxy")`, `target.string("url")`, …, found by `sourceReads()` in
  **TestSupport.kt**) one `FileSettings` lists, so a new setting isn't warned of as unknown; a secret under a
  `settings` key written with hyphens, or misspelled, masked as the settings are shown; and an empty `settings` value an
  empty list where the agent takes a list.
- **PrometheusProxyAgentPluginTest** — the plugin in a `testApplication`, with a real agent pointed at a port nothing
  listens on (`closedPort()`, in **TestSupport.kt**): started by the file's proxy or the install block's, and stopped
  with the app; off when the file disables it; off on a setting it rejects, which fails the app's start when required;
  and labels in the file it can't read leaving a disabled agent off and the app running, and telling an enabled one's
  `onFailure`.
- **PrometheusProxyAgentIntegrationTest** — a `testApplication` with Micrometer and the plugin, its agent pointed at a
  proxy in the same JVM on fixed ports that the root project's `TestPorts` lists (`KTOR_PLUGIN_PROXY_*`): the proxy
  serves the app's meter and Micrometer's JVM metrics at `/ktor_app_metrics`, its service discovery has the path's
  labels, the handle reports the connection, and once the app stops, the proxy no longer has the path.
- **ServerBindFailureTest** — an app on the CIO engine with the plugin (**TakenPortApp**), run in a JVM of its own,
  whose port the spec holds (`KTOR_PLUGIN_TAKEN_PORT` in the root project's `TestPorts`): its start fails with the
  `BindException` after the agent started, and the JVM exits with status 1, its app disposed by Ktor's shutdown hook,
  rather than run on with its agent.
- **KtorPluginExamplesTest** — the Ktor Plugin page's examples, in `website/KtorPluginExample.kt` and the test
  resources' `website/application.conf`: the module runs without the agent where `PROMETHEUS_PROXY` isn't set, and its
  health route says so; the file starts the agent with the environment's proxy and the file's name, and leaves it off
  without one, and builds settings that serve the registry at its path, with the environment's token, and with no key
  the plugin warns of; and the health route says `stopped` for an
  agent that stopped for good, and names what ended a failed one.
- **KtorPluginPageTest** — the Ktor Plugin page's table of keys against `FileSettings`: every key it gives, a `paths`
  entry's among them, is one the plugin reads, and every name the plugin's sources read has a row (the login's
  username, in its password's); and each default in backticks is the one the key takes, the plugin's or the agent's.
  The page is an input of the test task, so an edit to it reruns the specs.

### Dashboard Script Tests (`src/test/js/`)

The dashboards' scripts, `bar.js`, `dashboard.js`, and `screens.js`, run in a browser, so the Kotlin specs above that
check them read their source text, which passes as long as a line is there, whatever the code around it does. `make
js-tests` runs the scripts themselves, in jsdom, a browser's document in Node, with Node's own test runner (`node
--test`) and no framework: it installs `src/test/js`'s packages with `npm ci --ignore-scripts`, from its committed
`package-lock.json` (jsdom, at an exact version, which Dependabot's `npm` entry for the directory updates), then runs
each `*.test.js`. CI's `build` job runs it after `make js-check`, as `make ci-build` does; without Node and npm it skips
locally and fails in CI. Gradle runs none of it, and none of it counts toward Kover's coverage.

Support: **page.js** — a page in jsdom that loads `bar.js`, then a page's script, from
`src/main/resources/io/prometheus/dashboard`, each with the `data-config` the proxy gives it, once the body is parsed,
as the page's deferred tags do (`openPage`; `withPage` closes it, and `withScreens` opens the screens page); a `fetch`
that answers the agent list, at the stage's `data-agent-list`, with what a test sets and each probe as answered, with
the status a test gives each or none (`setStatus`), another origin's hidden from the page, and keeps what it was asked
(`requests`), a `matchMedia`, and an `IntersectionObserver` a test fires (`near`), which jsdom lacks; the page's clock
and intervals, which move only as a test has them (`elapse`); and the errors jsdom reports, an
uncaught one in a script's handler among them, which each test expects empty. jsdom has no `BroadcastChannel`, so a
page opened with a link is the page at once. **fixtures/** — the pages' bodies, the agent list, and the scripts'
configs, as the proxy renders them, which `ScriptFixturesTest` holds them to, so a change to what a script reads fails
there (`UPDATE_JS_FIXTURES=true ./gradlew unitTest --tests '*.ScriptFixturesTest' --rerun` writes them again).

- **screens.test.js** — `screens.js`: a link's path at a root mount, whatever slashes or backslashes it starts with,
  loading the proxy's own site, never another (`pathUrl`), and a path joined to its screen's url with one slash, a query
  or fragment alone with none, an empty one the url itself, and a bare id loading its screen's start; an agent list
  entry as the proxy lists one; the agent list (`applyAgents`) adding a connected agent's screen once, after every
  other, built from its name as text, and none for a launch only kept, applying no entry whose id isn't an agent's,
  setting each dot by its relay and marking down an agent it names gone, and a new launch taking over its gone
  namesake's screen where it is, its old launch kept or dropped in the same round, never one of another identity, or of
  another name that gives the same alias; a screen of the page's origin down on a 502 or above (`probe`), and another
  origin's only with no answer, the proxy's probe alone carrying the page's cookies; the proxy's pane covered while it's
  down and not reloaded after, as a tool's is, but for a frame first loaded then; every agent down while the list isn't
  answered (`agentListLost`), a name two connected agents share opening neither then either, round after round, and a
  frame loaded while the list didn't name its agent loaded again, once, when it does (`proven`), at once or when it next
  shows, and no other, which keeps the reader's place; a dashboard's frame that loads a page in an outage no round saw
  loaded again (`frameLoads`), whether it's first opened, fires a load, or its page says it leaves, which costs no load
  while the proxy answers; and a gone agent's screen departing (`departed`) once the proxy no longer keeps its launch,
  or a connected agent of its name and identity has a screen, never while it's shown (`isShown`): alone, Split's right
  one, or a tile near All's view, leaving at a later round once hidden.
- **dashboard.test.js** — `dashboard.js`: each message the page sends numbered, with its selection, view, and filter,
  and a frame stamped below the count dropped, by the stamp on its first tag alone, which neither a later tag's nor an
  escaped one in the status region's own attributes can stand in for; a page that hears nothing (`checkQuiet`): a `HEAD`
  of `/session` at the config's `home` after 10 seconds of silence, one at a time, with the page's view sent again under
  the same count, the page left live when the dashboard and the socket answer, whatever the dashboard says, and down
  when nothing does, a 502 or above comes, or a server takes the question and never answers, connected again once it's
  answered or shown live by a message; a page whose socket alone is dead connecting again; a page or a screens page's
  pane shown in an outage, its new socket never opening, down in the same time; and nothing asked by a page whose socket
  closes, which the extension connects again, nor asked or said by a hidden page or a paused one; and a page the screens
  page holds telling it as it leaves for another.

### Go Agent Tests (`go/`)

`make go-check` runs them, with the race detector, and CI's `go` job runs it, then `make go-demo-check`, the Go demo's
truck's tests (`demos/go/app`), and `make go-conformance`, at the oldest Go the module supports. They need no JVM:
`fakeproxy_test.go` is a proxy that keeps what an agent sends it and fails as a test asks, which a real one can't be
made to, and `fakedns_test.go` a name server that knows the names a test gives it. What an agent has to do for the real
proxy is `AgentConformanceTest`'s.

The connection's tests run in a `testing/synctest` bubble, over an in-memory network. Its clock moves only when
everything in it waits, so they run the agent at its real timings and assert the exact moment of each call, and an hour
of retries takes well under a second. A goroutine the agent leaves behind fails its test.

- **agent_test.go** — `Run`: what the agent registers; scrapes answered, and how many at once; heartbeats and
  keepalives; what ends a connection, and that a heartbeat that fails while results go out doesn't; refused paths,
  retried or not; failover, and the pause between attempts; a prompt stop, whatever it's doing; the token reaching only
  the proxy; an endpoint with an IPv6 zone; a limit on scrapes at once as large as an `int` holds; a program whose gRPC
  codec takes only its own messages; the two of gRPC's errors the docs explain; and what's logged, and how often: a new
  cause of a failed connect at once, one that differs only in its numbers as the same, no more than five causes in 10
  minutes, and the whole of a long one, which ends with the name a certificate isn't for
- **paths_test.go** — a path another agent took: taken back at once when it's free, asked for less and less often until
  then, and never taken from an agent that serves it, whatever the connection does meanwhile, nor at a proxy it was lost
  at once another has given it back; one the proxy refused because another agent has it, counted as lost; each takeover
  warned of once; a free path soon asked for again when the call for it fails; a notice that comes before the answer to
  the registration it's about; a proxy with no notices; a path refused for good while it's lost; a proxy that no longer
  knows the agent, which isn't a refusal of its path; an agent run again, which takes its paths afresh; and many paths,
  as the agent connects and when they fall due together, asked for several at once, but not too many, and no longer once
  one fails as it connects; and why a path was refused, in words in a JSON log too
- **binding_test.go** — a connection past the proxy's age limit, which takes no more calls: an idle agent, and a busy one
  at its next call, connecting again, with no call on a connection that didn't give the agent its ID; one retired as the
  agent registers, whose log line says so; one that goes on over another connection with the transport filter off; and a
  dial that gRPC called off retires nothing
- **dial_test.go** — which HTTP proxy a connection goes through, by `HTTPS_PROXY` and `NO_PROXY`, read as the other agents
  read them; one the agent can't use, ignored with a warning, and never sent its login; its tunnel, and one it refuses,
  answers without end, or never answers; the next address of its name, tried when one gives no tunnel or is slow to
  answer, while the slow one still can; and an agent connected through one
- **config_test.go** — each setting `New` refuses, what `ConfigFromEnv` reads, a certificate in quotes among it, and the
  token left out of a printed or logged `Config` or `Agent`
- **scrape_test.go** — the request a handler gets, its `Accept` header above all, and how a handler that panics, hangs,
  or answers with too much fails only its scrape, while one that stops when its scrape times out leaves its path served;
  and an answer cut short, or in a `Content-Encoding`, failing its scrape, while one only marked with an encoding is
  served
- **result_test.go** — which form a body is sent in, and the chunks' counts and checksums
- **pb_test.go** — that a program can link messages with the names of the proxy's proto's
- **loadfarm/main_test.go** — the load harness's Go farm: the commands it takes, the replies it gives, and its scrapes'
  bodies, against the files in its `testdata`, which `FarmCommandTest` and `AgentFarmTest` hold the harness's side to;
  its agents started, stopped, and restarted; a handler that stops waiting once its scrape has timed out; and nothing
  left running, agents or goroutines, once they've stopped or the farm's input has ended
- **examples/docs/docs_test.go** — the code the docs show, in the examples' module, since it uses the Prometheus client:
  that each example's settings are ones the agent takes. `GoAgentDocsTest` checks the docs' copies of it

### Rust Agent Tests (`rust/`)

`make rust-check` runs them, with the crate's default features, so on aws-lc-rs, and with all, `prometheus-client` and
`ring` among them, which has the agent use ring. CI's `rust` job runs it, then `make rust-demo-check`, the Rust demo's
vending machine's tests (`demos/rust/app`), and `make rust-conformance`, at the oldest Rust the crate supports. They
need no JVM, and are the Go agent's cases, but for those of what only one of the two has: `tests/proxy.rs` is a proxy
that keeps what an agent sends it and fails as a test asks. The examples in the crate's documentation and its
`README.md` are compiled, and those that can be are run. It builds the crate from its package too, as `cargo publish`
does.

The connection's tests run the agent at its real timings, on tokio's paused clock, over an in-memory network, and assert
the moment of each call. `tests/proxy.rs` says how, and how a test waits for a source's thread, which that clock knows
nothing of.

- **tests/agent.rs** — `run`: what the agent registers; scrapes answered, and how many at once; heartbeats and
  keepalives; what ends a connection, and what the agent does once one takes no more calls, whichever call finds out, as
  behind an nginx that takes a few on each, and may refuse those that come before the agent has its settings (`nginx`,
  in `tests/proxy.rs`), or is closed at once, or never answered; a call that was refused unhandled, made again; a
  heartbeat that fails while results go out, which doesn't count; an error tonic can't decode, or a gateway's page in
  place of an answer; failover, and the pause between attempts; a prompt stop, whatever it's doing, and a source that
  hangs not keeping the program from ending; an agent ID it can't take; and what's logged, and how often
- **tests/paths.rs** — a path another agent took, or the proxy refused: when it's asked for again, that it's never taken
  from an agent that serves it, nor at a proxy it was lost at once another has given it back, the notices that come
  before an answer, a proxy or a gateway with no notices, and the causes that are retried; and many paths asked for
  several at once, but not too many, and no longer once one fails as the agent connects
- **tests/config.rs** — each setting `build` refuses, what `from_env` reads, and that no secret is shown
- **tests/dial.rs** — which HTTP proxy a connection goes through, by `HTTPS_PROXY` and `NO_PROXY`, and its tunnel, and
  that one that never answers is named; a name's addresses, the HTTP proxy's too: which failures have an attempt go on
  to the next, which one it tells of, that they share the attempt's time, so several that never answer hold up the next
  proxy no longer than one, with enough for each on a slow link, that a proxy that is down doesn't count against the
  HTTP proxy, and that a later connection can be to any of them; and a lookup that hangs not keeping the program from
  ending
- **tests/tls.rs** — real handshakes, with the certificates in `testing/certs`: the name the proxy's certificate has to
  have, a client certificate, also with the rest from the environment, and that a CA given in code replaces the
  machine's, which one test checks in a process of its own, with `SSL_CERT_FILE` set; and a proxy's certificate that is
  itself the one to trust, as `openssl req -x509` makes it, whether its issuer, which the proxy also sends, has expired,
  or the agent trusts a newer one by that name, with ones made as the test runs; and a server that takes TLS but not
  HTTP/2, such as a web server
- **rust/tests/program.rs** — a program of its own, on rustls's defaults, that has the agent as a dependency: rustls
  still makes it a TLS configuration, and its gRPC client can still bring TLS of its own
- **tests/scrape.rs** — what a source is given, the time its scrape has left included, and how one that fails, panics,
  hangs, or gives too much fails only its scrape
- **tests/result.rs** — which form a body is sent in, and the chunks' counts and checksums
- **tests/registry.rs** — a `prometheus-client` registry in each format, and a native histogram in every one
- **tests/log.rs** — the capture of the agent's log lines the others read, and that a certificate's problem counts as
  the same one each time
- **internal/loadfarm/src/tests.rs** — the load harness's Rust farm: the commands it takes, the replies it gives, and
  its scrapes' bodies, against the files in the Go farm's `testdata`; its agents started, stopped, and restarted; a
  source that stops waiting once its scrape is over; the heap it counts; and nothing left, tasks or sources, once its
  agents have stopped or its input has ended
- **examples/docs** — the code the docs show, a module for each example with its test below it: that each example's paths
  and settings are ones the agent takes, and that those which run an agent start it, or stop it, as they say. The
  worker's program, which reads its proxy from the environment, runs in a process of its own. `RustAgentDocsTest` checks
  the docs' copies

### LLM Eval Check (`evals/`)

Not tests of the product: the code that checks what a coding agent wrote in `make llm-evals`, which runs `claude plugin
eval` on the prometheus-proxy skill's cases, with the skill and without it, and keeps each run's directory
(`--keep-temp`). `make llm-evals` spends money on Claude Code and `make llm-evals-check` needs Docker and `mvn`, so CI
and `make all-tests` run neither; their specs here run with every other, but for the two that run the real tools,
`docker compose` and `mvn`, which resolve Ktor, Netty, and the Kotlin compiler from Maven Central and so run only with
`RUN_LLM_EVAL_TOOL_TESTS=true` (`RUN_LLM_EVAL_TOOL_TESTS=true ./gradlew unitTest --tests
'io.prometheus.evals.ToolChecksTest' --rerun`), as the container specs do with `RUN_CONTAINER_TESTS`. `make
llm-evals-check` (it passes the Makefile's images to `./gradlew llmEvalsCheck`) runs **LlmEvalsCheck.kt**'s `main` on
the newest pass under `plugins/prometheus-proxy/evals/results/` (`RESULTS=<dir>` names another): it copies each run's
files to `build/llm-evals/<pass>/<case>/<arm>-<run>/`, checks their settings, runs the case's tool checks, and prints a
table, below which each failure's reason is listed, to `build/llm-evals/<pass>/summary.md` too. It reads the skill's
release from `plugin.json`, its files and its charts' templates from that release's git tag, which must be in the
checkout (`git fetch --tags`), and the Spring Boot starter's from the release's jar, which `mvn dependency:get` fetches.
The checks' Maven build is `etc/llm-evals/pom.xml`.

Support: **EvalRuns.kt** (`aggregate-result.json`'s runs and their kept directories), **Release.kt** (what a release
declares: its schema, variables, starter properties, chart values, and the values its charts pass through `toYaml`),
**SettingsCheck.kt** (the settings a run's files give that the release doesn't have), **YamlDocuments.kt** (the one YAML
parser the checks use: anchors, merge keys, and several documents), and **ToolChecks.kt** (each case's compile, Compose,
Helm, and `promtool` checks).

- **EvalRunsTest** — `evalRuns` reads each case's runs in each arm, with the run's directory two levels above its trace,
  none for a run that kept nothing, and passes a run only when it has grader results, every grader it scores passed, and
  the cost ceiling skipped none of its paid graders, whatever the run's own `passed` says; `gatherFiles` opens the
  harness's read-only run and its mode-000 `sealed` directory, copies what the coding agent wrote, and skips a symlink
  rather than follow it out of the run.
- **SettingsCheckTest** — a HOCON key, a `setting()` key, a Spring Boot property in any relaxed form, the Ktor plugin's
  section, a container's variable, and a chart's values key are each unknown only when the release lacks them; a file
  that doesn't parse is a finding, and a mandatory substitution doesn't stop the rest of a config from being checked;
  YAML with anchors, merge keys, profile documents, or only comments parses, a value a chart passes through `toYaml`
  takes any key, and an `include` in a HOCON config reads and fetches nothing.
- **ToolChecksTest** — the commands each check runs, read-only on the run's files, in the Makefile's images; a check
  whose file is missing, a command that fails or outlasts its limit, and the catalog's versions; with
  `RUN_LLM_EVAL_TOOL_TESTS=true`, a compose file and a Ktor app through the real `docker compose` and `mvn`.
- **LlmEvalsCheckTest** — a run passes only when the suite did and its files, settings, and checks do; the summary's row
  for each run with the suite's score, each case's passes in each arm, and each failure's reason below the table.

## Testing Patterns

### Mocking with MockK

Tests use relaxed mocks for dependencies that aren't central to the test:

```kotlin
val mockProxy = mockk<Proxy>(relaxed = true)
every { mockProxy.options.transportFilterDisabled } returns true
```

A chained stub like that one adds to the child mock MockK makes for the property, `options` here, which every chain
through it shares. Once something returns a mock of its own for the property, `every { mockProxy.options } returns
mockOptions`, a chained stub has MockK make a new relaxed child and return it in place of the one configured, so every
other stub on it is lost, and a setting reads 0 or false: `AgentHttpServiceTest`'s retry-bound test passed with no
retries at all that way, and `ProxyServiceImplTest`'s relay tests named for a disabled transport filter ran with it on.
So a builder stubs the child MockK made rather than returning a mock (`createMockProxy` in `ProxyServiceImplTest`, and
`MetricsMocks`), and a test given a mock that was returned stubs it through a local:

```kotlin
val options = mockAgent.options
every { options.scrapeTimeoutSecs } returns 3
```

MockK keeps every call to a mock, with its stack trace, past the end of the spec, and no setting turns that off. A spec
that makes a great many leaves the specs after it short of `unitTest`'s 1 GiB heap, so it frees them after each test
with `afterTest { clearAllMocks() }`, as `ProxyPathManagerTest` and `ProxyServiceImplTest` do. That clears every stub
too, so a spec that sets its mocks up once for all its tests can't.

### Test Mode

Some components support a `isTestMode` flag that disables certain behaviors (like health check registration):

```kotlin
val manager = ProxyPathManager(proxy, isTestMode = true)
```

### Coroutine Testing

Specs are `StringSpec` classes that declare their tests in an `init {}` block. Kotest test bodies are already
suspending, so a test calls suspend functions directly with no `runBlocking` wrapper, and MockK's `coEvery` /
`coVerify` stub and verify suspend functions:

```kotlin
class PathDiscoveryServiceTest : StringSpec() {
  init {
    "a successful read reconciles the desired set" {
      val desired = [DiscoveredPath("a", "a_metrics", "http://a/m", "{}")]
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val service = PathDiscoveryService(pathManager, { desired }, 30)

      service.reconcileOnce()

      coVerify(exactly = 1) { pathManager.reconcileDiscoveredPaths(desired) }
    }
  }
}
```

`runBlocking` is only needed from non-suspending code, such as a lifecycle callback.

### Harness Test Scaling

Integration tests scale via `HarnessConfig` (MINI to XXLARGE), which controls the number of agents, paths, and
iterations used in integration tests. Even MINI runs scrapes and registrations at once, and every profile runs the
standard suite's concurrent scrapes.

### Bug Regression Tests

Several tests serve as regression guards for specific bugs, documented inline:

- **ChunkedContextTest** — Validates chunk sequencing and input validation
- **AgentHttpServiceHeaderTest** — Each scrape's own Accept and Authorization headers through a cached HTTP client

## Coverage

Generate coverage report:

```bash
./gradlew koverHtmlReport
# Report available at build/reports/kover/html/index.html
```

Coverage excludes generated code, as configured in `configureCoverage()` in `build.gradle.kts`: the gRPC stubs
(`io.prometheus.grpc.*`), `io.prometheus.BuildConfig` (buildconfig plugin), and `io.prometheus.common.ConfigVals`
with its nested classes (tscfg).

Two gates enforce it, and CI runs both in one invocation, as `make coverage-verify` does:

```bash
./gradlew koverVerify koverVerifyPerClass
```

`koverVerify` checks the total floors (line and branch coverage across the project); `koverVerifyPerClass` checks
every hand-written class at 80% line coverage on its own. The per-class floor skips compiler-generated lambda
classes and the `Proxy`/`Agent` entry points, so a new class needs its own tests.

## Writing New Tests

1. Place tests in the appropriate package under `src/test/kotlin/io/prometheus/`
2. Use Kotest matchers (`shouldBe`, `shouldNotBeNull`, etc.)
3. Use MockK for mocking (`mockk`, `every`, `verify`)
4. Write each spec as a `StringSpec` with its tests in an `init {}` block; call suspend functions directly
5. Add `@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")` to avoid lint warnings
6. Add comments for complex test scenarios explaining what is being validated
7. For integration tests, extend `AbstractHarnessTests` and use the harness support infrastructure
