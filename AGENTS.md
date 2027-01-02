# AGENTS.md

This file provides guidance to AI coding agents when working with code in this repository.

## Build System and Common Commands

All commands from project root.

```bash
./gradlew check unitTest --rerun harnessTest --rerun  # All checks (lint + tests), rerunning the tests (make tests)
./gradlew agentJar proxyJar              # Generate standalone JARs
./gradlew generateProto                  # Regenerate protobuf stubs
make ci                                  # Run the CI workflow's jobs locally (needs Docker)
```

### Code Quality

```bash
./gradlew lintKotlinMain lintKotlinTest  # Run kotlinter linter
./gradlew detekt                         # Run detekt static analysis
./gradlew formatKotlin                   # Auto-format code
make go-check go-conformance             # Check the Go agent (go/), and run it against this checkout's proxy (needs Go)
make rust-check rust-conformance         # The same for the Rust agent (rust/; needs Rust, through rustup)
make go-demo-check                       # Check the Go demo's truck against this checkout's Go agent (needs Go)
make rust-demo-check                     # The same for the Rust demo's vending machine and the Rust agent (needs Rust)
make zizmor                              # Audit .github/ workflows and dependabot.yml (needs Docker)
make advisories                          # Check the shipped libraries against security advisories (needs gh, logged in)
make codescene                           # CodeScene's pull request check, run locally with its cs CLI
```

The `zizmor` check fails a pull request on any finding, so a workflow change must keep the conventions it enforces:
actions pinned to a commit SHA with the version in a trailing comment, `persist-credentials: false` on every
`actions/checkout`, least-privilege `permissions`, and a `cooldown` on every Dependabot entry. The Makefile and the
workflow pin the same zizmor version; update them together.

`make advisories` checks the libraries the agent, the proxy, the Spring Boot starter, and the Ktor plugin ship against
GitHub's advisory database and the advisories each library's own project published, which the database, and so
Dependabot, can lack, with the `com.pambrose.advisories` Gradle plugin. `make release` runs it after `release-check`,
and `advisories.yml` every Monday on `master`, the last release. No pull request does, since a new advisory would fail
them all. In `build.gradle.kts`, `advisories { ignore("GHSA-…", "reason") }` leaves out an advisory that doesn't apply,
and `repository("group:name", "owner/repository")` names the project of a library the plugin doesn't know, which
otherwise fails the check. `library(…)` names one that isn't a dependency: htmx, whose files the build copies.

The `CodeScene Code Health Review (develop)` check comes from CodeScene's GitHub app, not a workflow, and isn't
required. `make codescene` runs the same delta analysis with the local `cs` CLI (signed in with `cs auth login`) on the
branch's changes since `origin/develop` (`CODESCENE_BASE`), uncommitted and untracked files included, and fails as the
check does: on a code health finding that's new or worse outside `src/test/`. Both read
`.codescene/code-health-rules.json`, which turns off, for every Kotlin source, the rules that flagged the code's
intended shape rather than a problem (Primitive Obsession, String Heavy Function Arguments, Excess Number of Function
Arguments, Global Conditionals), and the first two for the Spring Boot starter's `PrometheusProxyAgentProperties`, a
JavaBean of the agent's settings; the function-level rules stay on, so split a function CodeScene rates complex or bumpy
rather than working around a rule. It turns every rule off for the docs site's vendored third-party builds
(`website/prometheus-proxy/docs/vendor`) and the Go and Rust agents' generated messages, which `.codacy.yml` excludes
too, and for Go tests, which sit beside the code, and Rust ones; the other Go sources, the agent's and the Go
demo's, have Primitive Obsession and String Heavy Function Arguments off, and the Rust agent's `tls.rs` Excess Number of
Function Arguments, as it implements a trait of rustls's whose method takes six.

Always run lint and build before completing tasks:
`./gradlew detekt && ./gradlew lintKotlinMain && ./gradlew build -x test`

### Before Each Commit

CI's slow jobs skip the repository owner's own pull requests into `develop` (see Branches), so nothing but these local
runs tests a change before it merges. Run this before each commit, and don't commit past a failure:

```bash
./gradlew check koverVerify koverVerifyPerClass   # Lint, detekt, the tests, and the coverage floors
```

Gradle reruns only what the change affects, so a docs edit reruns `unitTest` but not the harness specs. A change to
one of these needs more:

| Change | Also run |
|--------|----------|
| The dashboards' scripts | `make js-check js-tests` |
| `go/`, the Go demo's truck, the proto, or what the proxy expects of an agent | `make go-check go-demo-check go-conformance` |
| `rust/`, the Rust demo's machine, the proto, or what the proxy expects of an agent | `make rust-check rust-demo-check rust-conformance` |
| `specs/tla/`, or the locking, ordering, or lifecycle it models | `make tla-checks` |
| The public API, a dependency, the Ktor plugin, the Spring Boot starter, or a JVM demo's app | `make consumer-check spring-boot-demo-check ktor-demo-check plain-kotlin-demo-check` |
| The scrape path, the fat JARs, or the Dockerfiles | `make container-tests` (needs Docker) |
| `charts/` | `make helm-lint helm-smoke` (needs Docker, kind, kubectl, and Helm) |

`make pre-merge` runs every job those pull requests skip but the image scan, on the working tree: `make ci`,
`make container-tests`, and `make helm-smoke`, one after another, about 10 minutes in all, listing the ones that failed
at the end. The maintainer runs it when a change seems to need it. Don't run it before a merge, or hold one for it,
unless asked: the push to `develop` runs the same jobs on GitHub.

### Useful Make Targets

Run `make help` for the current target list with descriptions (auto-extracted from `## …` annotations in the
`Makefile`). The container and scaling targets need Docker.

Each demo under `demos/` is self-contained, with its own Makefile run from its directory (`make -C demos/<name> help`
lists its targets). The root `Makefile`'s demo targets, `demos-up`, `demos-up-local`, and `demos-down`, run every
demo's `up`, `up-local`, or `down` in turn (its `DEMOS` list), and keep going past a demo that fails.
Each demo's `demo.sh` sources the repository's `bin/demo-lib.sh`, which holds what they share (`REPO_DIR` and the make
to run, the output's wrapping, the ports a compose demo saves in `docker/.env`, the release and tool checks, `make up`'s
choice of a release or the checkout, the pull of a release's images, the steps around a demo's start, the waits, the
reads of the proxy's service discovery and of Prometheus, `make open`, `make down`, and the tour's parts and steps), so
change a shared step there, not in one demo's script; a demo that needs another version of one defines its own after
sourcing it, as the Kubernetes demo does `check_tools`. A compose demo's `start_demo` has `bring_up` run the function
that starts its services, since `bring_up` notes which images and which Grafana the demo had before anything replaces
them; noted after, the old images would pile up and Grafana would keep its old dashboards, with no error
(`DemoStartTest`).
Each service in a demo's `docker/compose.yml` has `env_file: ../../no-http-proxy.env` beside its `image`, which keeps the
HTTP proxy that Docker's own config may give every container out of it, health check included (`DemoHttpProxyTest`).
A tour part its page covers in a section of its own ends its `TOUR_PARTS` entry with that `#<section>`, the one the
page's What This Demo Shows table and the Demos page link the part to, and the tour prints the link; every docs-site link
a `demo.sh` prints must reach a page and section the site has (`DemoTourTablesTest`).
Each demo's `make screenshots`, which `make help` leaves out, retakes its website page's screenshots with its
`bin/screenshots.sh`; those scripts source the repository's `bin/screenshots-lib.sh`, which holds what they share
(finding Chrome, the captures, their window sizes, and the time each may take, the waits, the time limit on every
`curl`, `run_demo`, which runs a `demo.sh` command quietly and prints what it said if it fails, the agent-row reads,
`shoot_relayed`, which holds an agent's page as the proxy shows it open while a shot of its tab is taken,
`grafana_pane`, which makes every link to a Grafana dashboard, with a refresh too long to run in Chrome's virtual time,
since that runs ahead of the clock and a refresh in it draws graphs past Prometheus's last scrape, the WebP), so
change a shared step there, not in one demo's script. They take their shots in `build/screenshots/`, not `$TMPDIR`,
whose `/tmp` a snap's Chromium doesn't share, and each demo's `make screenshots` runs the library's `check_tools`
before `up-local`, so a missing tool fails before the build (`ScreenshotsLibTest`). The root `make screenshots` (`bin/screenshots-all.sh`), which `make help` leaves
out too, takes every demo's at once: it starts the demos built from the checkout one at a time, since they share the
`:local` images and the checkout's Gradle build, and runs each one's script in the background as soon as it's up,
logging to `build/screenshots/<demo>.log` (`make screenshots DEMOS="nginx ktor"` takes some, given as an argument,
since the `Makefile`'s own `DEMOS` overrides one from the environment). Its recipe gets the make that ran it through
an exported `MAKE`, never `$(MAKE)`, which would have `make -n screenshots` take them (`DemoScreenshotsTest`).
The nginx demo's `agent-legacy` runs release 4.6.0's agent image on purpose, as an agent from before the stream
keepalives, so keep it pinned there (Dependabot ignores it).

The Ktor demo's coffee shop, `demos/ktor/app`, is a Gradle project of its own, outside the root build, that
embeds the agent through the Ktor plugin, which reads its Micrometer registry in-process, and reads
`gradle/libs.versions.toml` (its Ktor and Micrometer entries are there for it). CI's `consumer-check` job builds it
against the checkout with `make ktor-demo-check` (`./gradlew -p demos/ktor/app -PlocalProxy build`, a composite
build, which lints it too; its `settings.gradle.kts` substitutes `:ktor-plugin` for `com.pambrose:prometheus-proxy-ktor`,
since the project's name isn't the artifact's), so a change to the plugin or to `EmbeddedAgentConfig` must keep it
compiling. Its metrics carry its version, as Micrometer's common tag `version`, which keeps a rolled-back deploy from
counting 1.0's whole total as new orders, so a query for the shop has to aggregate over it.
IntelliJ imports it as a second linked Gradle project (`.idea/gradle.xml`); its `gradle/wrapper/gradle-wrapper.properties`
is a symlink to the root's, so the IDE syncs it with the root's Gradle instead of generating a wrapper of its own.

The Spring Boot demo's roastery, `demos/spring-boot/app`, is a Maven project, a Spring Boot app in Java that embeds the
agent through the Spring Boot starter, with no agent code of its own: `application.yml` sets the starter's
`prometheus-proxy.agent.*` properties, and exposes only Actuator's health. Spring Boot's dependency management sets the
versions of some of the agent's libraries, older than the agent's own (`./demo.sh versions` compares them); `make
spring-boot-demo-check` (in CI's `consumer-check` job) builds it against the snapshot `consumer-check` publishes, the
starter's included, and runs its `RoasteryAgentTest`, which starts the agent against a proxy in the same JVM and scrapes
through it, so a change to the starter, or a Spring Boot release that breaks the agent at runtime, fails there. Its
`prometheus-proxy.version` is a release version literal; while the release the docs give predates what the demo shows
(`demo.sh`'s `NEEDS_RELEASE_AFTER`) or isn't on Docker Hub yet, `make up` builds the library from the checkout.

The plain Kotlin demo's oven, `demos/plain-kotlin/app`, is a Gradle project of its own, like the coffee shop: a plain
Kotlin program with no framework or HTTP server that takes orders from a Redis queue (through Jedis, whose version is in
`gradle/libs.versions.toml` for it) and embeds the agent in its `main` with `embeddedAgent { }`, `fromEnvironment()`,
`source(path, registry)` of the Prometheus Java client's default registry, `agentMetricsAt(path)`, and
`startIfConfigured().use { }`. The website's Plain Kotlin Demo page shows that `main` between snippet markers, and its
Java tab is `src/test/java/website/PlainKotlinDemoJavaExample.java`, which `make consumer-check` compiles. Each
replica's paths are named after its container's host name, and Prometheus finds them through the proxy's service
discovery, so `demo.sh scale` adds and removes targets with no Prometheus change. CI's `consumer-check` job builds it
against the checkout with `make plain-kotlin-demo-check` (`./gradlew -p demos/plain-kotlin/app -PlocalProxy build`, a
composite build, which lints it too), so a change to `EmbeddedAgentConfig`, `MetricsSource`, or `EmbeddedAgentInfo` must
keep it compiling. IntelliJ links it as the coffee shop is, its wrapper properties a symlink to the root's.

The Go demo's food truck, `demos/go/app`, is a Go module of its own, a program with no HTTP server that embeds the Go
agent. Its `go.mod` takes the agent from the checkout's `go/` with a `replace`, so the demo doesn't wait for a `go/v*`
tag, and its image is built with `go/` as a second build context (`additional_contexts` in `docker/compose.yml`). The
website's Go Demo page shows its `main` and its fridge's handler between snippet markers. The trucks are on an internal
network whose only way out is Squid, which tunnels to 443 alone, so the demo's proxy takes its agents there. CI's `go`
job runs `make go-demo-check` (gofmt, `go mod tidy -diff`, vet, and its tests), so a change to the Go agent's API must
keep it compiling. Its agents have no dashboard, so its screens page has no agent tabs.

The Rust demo's vending machine, `demos/rust/app`, is a Cargo package of its own, outside the crate's workspace, a
program of plain blocking code with no HTTP server that runs the Rust agent on a thread. Its `Cargo.toml` takes the
agent from the checkout's `rust/` by path, and its image is built with `rust/` as a second build context, as the Go
demo's is with `go/`. The three machines are one program, run for the gym, the office, and the station, and the tour's
thief is that program too, with the gym's token and another site's name. They connect over mutual TLS, each with a token
that allows only its site's paths, to a primary proxy or, while that's down, a standby, whose config includes the
primary's and which serves the screens page. An agent goes back to its first proxy only when its connection ends, so
`demo.sh` starts the machines once both proxies answer, and restarting the standby sends them home. The website's Rust
Demo page shows the machine's `main` between snippet markers. CI's `rust` job runs `make rust-demo-check` (rustfmt,
clippy, and its tests), so a change to the crate's API must keep it compiling. A global git ignore may hide its
`Cargo.lock`, which has to be committed, since the check and its image build with `--locked`.

The Spring Boot starter, `spring-boot-starter/`, is one of the build's two subprojects (`:spring-boot-starter`), in Java,
published alongside the agent at its version as `com.pambrose:prometheus-proxy-spring-boot-starter`: auto-configuration
(`io.prometheus.agent.spring`) that runs an embedded agent as a `SmartLifecycle` bean from the `prometheus-proxy.agent.*`
properties and serves the app's `PrometheusRegistry` bean in-process (the builder's `source(path, registry)`). Once the
customizers have run, it starts the agent only where `EmbeddedAgentConfig.namesProxy()` says the settings name a proxy,
a required agent with `start()` and any other with `startIfConfigured()`; deciding from the `proxy` property alone, as
it once did, left out a customizer's proxy, a `settings` key's, and `PROXY_HOSTNAME`. Its POM names no Spring
Boot artifact and imports no BOM, so an app's own Spring Boot is the one it runs with: the Spring Boot artifacts are
`compileOnly`, through the BOM at `spring-boot` in `libs.versions.toml`, and its JUnit 5 tests run the agent at Spring
Boot's versions, enforced as an app's dependency management enforces them (`./gradlew :spring-boot-starter:test`, part
of `build`), and again, in `oldestSpringBootTest`, which `test` runs, under the oldest Spring Boot it supports
(`spring-boot-oldest`, 4.0's last release, which `make versions` doesn't list as behind, as
`configureVersions()` leaves out the `oldestSpringBoot*` configurations), with kotlinx-coroutines and the Prometheus client set as the starter's page
tells such an app to set them. An embedded agent refuses to start on a version of those two, protobuf-java, or Netty
that it can't run on (`RuntimeLibraries`), naming the Spring Boot property that sets each; Spring Boot 4.0.7 and
earlier set such a Netty, which the agent finds by loading what it needs of Netty, whose modules a Maven app can have at
several versions. Kover, detekt, and kotlinter don't cover it. Its `compileJava` runs in full and isn't cached,
since an incremental compile drops the configuration metadata's descriptions (`ConfigurationMetadataTest`), and the
docs site's Spring Boot Starter page shows a YAML file and a customizer from its tests, which `StarterExamplesTest` runs.

The Ktor plugin, `ktor-plugin/` (`:ktor-plugin`), in Kotlin, is the other, published alongside the agent at its version
as `com.pambrose:prometheus-proxy-ktor`: `install(PrometheusProxyAgent)` (`io.prometheus.agent.ktor`) runs an embedded
agent with a Ktor app and serves the `PrometheusRegistry` it's given in-process. Its settings are the
`prometheus-proxy.agent` section of the app's config file, read through Ktor's `ApplicationConfig` by the starter's
property names (`FileSettings`), then the install block's. `AgentLifecycle` starts the agent on `ApplicationStarted`,
begins its stop on `ApplicationStopPreparing` on a thread of its own, so the engine's grace period stays the app's, and
waits for it on `ApplicationStopping`, as long as the settings' `stopTimeout` lets the handle's `shutdown()` (30
seconds unless the file's `stop-timeout` or an agent block sets another), and a second more, through an interrupt
(Guava's `joinUninterruptibly`); keep that split. Its state changes under a lock, so the stop's thread is published with
the agent taken, a second `ApplicationStarted` starts nothing, and an agent whose start ends after the stop began is
stopped at once. Ktor raises `ApplicationStarted` before the engine binds, and an
engine that can't bind throws without disposing the app, so no stop event comes: the embedded agent's daemon thread is
what lets that app's JVM exit (`ServerBindFailureTest`). Once the file and the install block have made the settings, it
starts the agent only where `EmbeddedAgentConfig.namesProxy()` says they name a proxy, a required agent with `start()`,
and any other with `startIfConfigured()`, which logs a failure itself and tells the settings' `onFailure` handlers.
A failure before the start, a file value the builder rejects or an agent block that throws, goes to them too: the
plugin runs every block whatever failed (`PrometheusProxyAgentConfig.applyTo`), then calls `Builder.reportFailure`, as
the starter does with its properties and customizers. Its POM puts the agent and `ktor-server-core` at
compile scope, since its API names their types (the `PrometheusRegistry` it takes comes with the agent's), and
`make consumer-check` resolves it as a Ktor app does (the consumer check's `ktor` profile) and compiles the docs site's
Ktor Plugin examples, which `KtorPluginExamplesTest` runs. Ktor's BOM, which the agent brings at runtime and the plugin
at compile time too, raises every Ktor module of a Gradle app's: raised in part, an app on Ktor 3.2 or 3.3 answered its
routes with a 500.
It applies kotlinter and detekt (the root's `config/detekt/detekt.yml`), and the root aggregates its coverage
(`kover(project(":ktor-plugin"))`), so the coverage floors cover it; `./gradlew :ktor-plugin:test` runs its Kotest
specs, and so does `build`.

The Go agent, `go/`, embeds in a Go program as the JVM's does in a JVM app, for metrics alone. It's a Go module of its
own (`github.com/pambrose/prometheus-proxy/go`), versioned apart from the proxy by `go/v<version>` tags and outside the
Gradle build. `agent.New(agent.Config{…})` checks the settings, and `Run(ctx)` connects (`connection.go`), reconnects,
and fails over until its context is done; a path is an `http.Handler`, called in-process (`scrape.go`). It follows
`docs/AGENT_PROTOCOL.md`, takes native histograms and path takeover notices, and leaves out the rest of what that
document lets an agent leave out. Its rules:

- The module depends on gRPC and protobuf alone, so `examples/`, which use the Prometheus client, are a module of their
  own. `examples/orders` is the program for users to run; `examples/docs` holds the code the docs show, whose sections
  the docs site's Go Agent page includes. Both READMEs and the package comment copy its `quick` section, and
  `GoAgentDocsTest` fails a copy that isn't the section as it is, and a setting, limit, or log line the page, or the
  coding-agent skill's `references/go.md`, gives that isn't the agent's.
- Its messages (`internal/pb/proxy_service.pb.go`) are generated from a copy of the proxy's proto that has a package,
  and `client.go` makes the calls by hand; `generate.sh` says why. A change to `proxy_service.proto` needs `make
  go-proto`, or `make go-check` fails.
- A path another agent took stays lost (`servedPath.lostAt`), across reconnects too, until each proxy it was lost at
  has accepted the agent's reclaim of it (`paths.go`), and is never registered without `reclaim` meanwhile, at any
  proxy, which would have two agents take it from each other: a second proxy can give it back while the agent that took
  it still serves it at the first. Only another `Run` starts afresh, as another agent would. A path the proxy refused
  the agent counts as lost too, at once if for `HELD_BY_ANOTHER_AGENT`, whose notice the agent may never read, and
  otherwise once the proxy says it's free, which a reclaim asks for as well. A notice that comes while a registration is
  being answered wins over its answer, since the two come on different streams, and asking again for a path the agent
  has does no harm.
- Each attempt is a new gRPC channel, whose backoff would otherwise delay the next. The channel's interceptors add the
  token to each call (`dialOptions`); never put it in a context a handler gets, whose own gRPC calls would send it
  elsewhere. Its credentials (`binding`) refuse it a second connection once the agent has its ID, unless the proxy's
  transport filter is off, and `Run` connects again.
- The agent reads `HTTPS_PROXY` and `NO_PROXY` itself, and asks the HTTP proxy for the tunnel (`dial.go`), and every
  other connection has `grpc.WithNoProxy()`: gRPC takes an `https://` or a SOCKS URL for an `http://` one, and sends its
  login in the clear. A value means what it does to the other two agents, whose tests read the same table
  (`testdata/no_proxy.txt`), so a new case goes there. No error or log line quotes the URL. From an address of the HTTP
  proxy's that gives no tunnel, `tunnelPast` goes on by dialing the name again with that address refused. Don't loop over
  the addresses: Go's dialer races IPv6 and IPv4, and a loop would wait seconds on an IPv6 one that never answers. An
  address that hasn't answered in its share of the time stays open while the next is asked, since a slow HTTP proxy is
  slow at all of them, and hanging up on each would never get the agent through.
- The agent's calls name a codec of their own (`pb.Codec`), since gRPC has one for the whole program, which may have
  replaced it with one that takes only its messages. Its name stays blank, or the calls' content type would change.
- Printing a `Config` shows the token only as set, and printing an `Agent` only its name and proxy (`String`). `Token`'s
  `json:"-"` tag keeps it out of JSON, that of `slog` included. Once a version is out, don't add such a tag to another
  field: a program that reads its `Config` from JSON would silently lose that setting.
- A handler's panic or hang fails only its scrape, and `Run` never waits for one, but for the 100 ms (`handlerStopTime`)
  one whose scrape has just timed out gets to return before its path counts as stuck. Nor does it wait longer than
  100 ms (`closeSoon`) for gRPC to close a connection, which can take 5 seconds when the network is gone.
- `internal/loadfarm` is the load harness's Go farm (`make load-tests LOAD_AGENT=go`), the counterpart of
  `AgentFarm.kt`: a change to `FarmCommand`, or to what `FarmTargets` serves, changes all three farms and the files in
  its `testdata`, which each one's tests read. It binds no port and serves only in-process handlers, which must stop
  with their scrape's context, since a path whose handler outlasted a scrape is refused until it returns. Its `held`
  reply is what the No Leaks scenario gates the Go agent's goroutines and heap on (`Slo.farmLeak`), which nothing does
  for a JVM farm.
- A failure that every connection can repeat is logged with `Agent.warn`, at DEBUG for 10 minutes after a warning of its
  cause, or of five others, since an agent that can't connect, or is refused its paths, tries every 3 seconds. gRPC gives
  most failed connects one code and only text for why, so their cause is that text, less its digits.

`make go-check` runs its checks and tests, which run the agent at its real timings on a fake clock (`testing/synctest`),
and `make go-conformance` runs `AgentConformanceTest` with it; CI's `go` job runs both, and a release waits for it.
`make go-release GO_VERSION=v0.1.0` publishes the module, by pushing its tag, once that job has passed for `develop`'s
commit (`docs/RELEASE.md`'s The Go Agent); never push a `go/v*` tag by hand, since a Go version can't be taken back
(`GoReleaseTest`). It shares `release-check`'s checks of the checkout, the tag, and the CI jobs
(`_check-release-checkout`, `_check-release-tag`, `_check-ci-jobs`), so a change to one of those changes both releases,
and the Rust agent's, which goes through them as this one does (`_check-agent-release`).

The Rust agent, `rust/`, embeds in a Rust program as the Go agent does in a Go one, with the same features, and is
versioned apart from the proxy too. It's the crate `prometheus-proxy-agent`, at the root of a Cargo workspace outside the
Gradle build, whose internal members, `internal/conformance`, `internal/loadfarm`, and `internal/protogen`, aren't
published.
`Agent::builder()` checks the settings, and `run(shutdown)` connects, reconnects, and fails over until `shutdown`
completes; a path is a closure, or, with the `prometheus-client` feature, that library's `Registry` (`registry.rs`). It
follows `docs/AGENT_PROTOCOL.md`, and the Go agent's rules above hold for it too. Its own:

- A change to what an agent does changes both, `go/agent` and `rust/src`, whose files match, as do their tests:
  `agent.rs`, `connection.rs`, `paths.rs`, `scrape.rs`, `result.rs`, `config.rs`, and, for the HTTP proxy, `dial.rs`. The
  rest of `dial.rs`, and `tls.rs`, do what Go's libraries do for it.
- No tonic, prost, or hyper type is public, so a breaking release of one isn't the crate's. `prometheus-client`'s are,
  behind its feature, so each breaking release of it is one of the crate's.
- Cargo builds one rustls and one tonic for the agent and its program, with every feature either asks for, so turn on
  none of theirs that changes them for the program. The library for rustls's cryptography is the crate's `aws-lc-rs`
  feature, on by default as in rustls, or `ring`, for a program on ring: with both on, rustls panics in a program that
  hasn't installed a provider, and with neither, the crate doesn't compile. The agent does its TLS itself (`tls.rs`),
  over the connection it gives tonic, and reads the machine's certificates, since with any of tonic's features for TLS
  on, tonic refuses a program's gRPC client that brings its own, as one over hyper-rustls does. `tests/program.rs`
  checks both from a program on rustls's defaults, so no dev dependency may turn on `ring` or tonic's TLS either.
- Its messages (`src/pb/proxy_service.rs`) are generated by `internal/protogen` and checked in, so the crate's users need
  no `protoc`. A change to `proxy_service.proto` needs `make rust-proto`, or `make rust-check` fails; one to its comments
  alone doesn't, as the generator leaves them out.
- Each attempt is a new tonic `Channel`, which dials again by itself once its connection drops, or takes no more calls,
  as nginx has one an hour old do. Its connector (`dialer`) lets it only for a proxy whose transport filter is off: with
  it on, the agent's ID belongs to one connection, so being refused another ends the agent's (`Redials::refused`). tonic
  doesn't send a call again that the old connection never took, or that nginx refused with `REFUSED_STREAM`, as grpc-go
  and grpc-java do, so make each call through `Connection::call`, which does. Without it, an agent with so many paths
  that nginx's limit of 1,000 calls on a connection falls among those that open its streams starts over for ever.
- tonic panics on an error whose `grpc-status-details-bin` isn't base64, which would end `run` and the program's metrics
  with it, so `readable` drops that header before tonic sees it. It empties the page a gateway answers a call with, too,
  which tonic would read as a message, not as the 404 of a gateway that doesn't know the call.
- hyper-util goes on to a name's next address only from one TCP can't connect to, where grpc-go and grpc-java go on from
  one whose TLS or HTTP/2 fails too. So `Connection::reach` does, within the attempt, from an address where nothing
  answered as a proxy does (`Reason::is_silence`) to those left (`Untried`). The addresses share the attempt's 30
  seconds, with at least 5 for each of an address's answers (`Untried::share`), so a new wait on the way to the agent's
  ID takes its limit from there. Keep nothing of it for the next attempt, which may be at another proxy behind the same
  HTTP proxy, whose address did its part. A channel's later connections can be to any of the addresses.
- `Verifier` (`tls.rs`) has the agent take a proxy's certificate that is itself the one to trust, as the docs' `openssl
  req -x509` one is and as the other two agents do. rustls alone takes a trusted certificate only as an issuer. It checks
  such a certificate with no issuers at all, since rustls could refuse it over one.
- A connection is one future, `Connection::serve`, a `select!` over its streams, scrapes, paths, and heartbeats, so
  dropping it leaves nothing of the agent running but a source that hasn't returned. Don't `tokio::spawn` any of them.
- What may hang, a source or a name's lookup, runs on a thread of its own (`on_own_thread`), never with `spawn_blocking`:
  tokio waits for those tasks as its runtime shuts down, so one that hangs would keep the program from exiting.
- The HTTP proxy's `CONNECT` is the agent's own (`dial.rs`), since hyper-util's tunnel drops what comes right behind the
  answer, as a plaintext proxy's first frame does. Its limit (`TUNNEL_LIMIT`) is below the attempt's, whose end wouldn't
  name the HTTP proxy.
- What the proxy or another agent said goes in a log line through `shown`, which cuts it, and can be logged only with
  `?`, which escapes it. As it came, in the message or with `%`, it could forge a line.
- `examples/orders.rs` is the program for users to run, and `examples/docs` holds the code the docs show, one example
  whose modules each have a section the docs site's Rust Agent page includes, and its tests. The root `README.md` copies
  the crate's README, whose blocks cargo compiles too, and `RustAgentDocsTest` fails a copy that isn't either's as it is,
  a crate's version or the Rust version the docs give that isn't `Cargo.toml`'s, and a setting, limit, or log line the
  page, or the skill's `references/rust.md`, gives that isn't the agent's. The metrics libraries the examples use are dev
  dependencies, which the published crate's users don't get.
- `internal/loadfarm` is the load harness's Rust farm (`make load-tests LOAD_AGENT=rust`), what `go/internal/loadfarm`
  is for Go. Its `held` reply counts tokio's live tasks and the sources the agents still have, and the bytes its
  allocator (`heap.rs`) has given out, the workspace's only unsafe code. `make load-tests` builds it optimized, since a
  run measures its CPU.

`make rust-check` runs its checks and tests, with its default features and with all, on tokio's paused clock where no
source's thread runs, and clippy with `ring` alone too. `make rust-conformance` runs `AgentConformanceTest` with it; CI's
`rust` job runs both, and a release waits for it. `make rust-release RUST_VERSION=v0.1.0`, whose version has to be
`rust/Cargo.toml`'s, publishes the crate to crates.io once that job has passed for `develop`'s commit, and then tags it
(`docs/RELEASE.md`'s The Rust Agent). Never run `cargo publish` or push a `rust/v*` tag by hand, since a crates.io
version can't be replaced (`RustReleaseTest`).

The plugin users' coding assistants install, `plugins/prometheus-proxy`, isn't this repository's tooling, which is
`.claude/`: it's a Claude Code plugin the repository's `.claude-plugin/marketplace.json` lists, so
`/plugin install prometheus-proxy --marketplace pambrose/prometheus-proxy` installs it. It holds one Agent Skill,
`skills/prometheus-proxy`, a `SKILL.md` and the `references/` it reads as it needs them, which helps an app's
assistant embed the agent, in a JVM app or a Go or Rust program, configure the proxy and standalone agents, and write
Prometheus's scrape config. Each of its
code blocks is a copy of a snippet section, named in the `<!-- snippet: file:section -->` comment above it, and
`AgentSkillTest` fails a copy that isn't the section as it is, so a change to a snippet it copies needs its copy
changed too; its config keys, defaults, metric names, and links to the docs site are checked as the website's are.
Its `plugin.json` `version` and its coordinates are the release's, bumped with the others (`RELEASE_VERSION_FILES`).
`claude plugin validate . --strict` checks the manifests. It has evals under `evals/`, which `make llm-evals` runs
and `make llm-evals-check` checks, kept out of CI because they cost money; `docs/llm-evals.md` has them.

## Branches

Pull requests go to `develop`, never `master`: open them with `gh pr create --base develop`, since GitHub offers
`master`, the default branch, as the base. Branch from, plan against, and rebase onto `origin/develop`. `master` holds
the last release, which GitHub shows visitors: the README, the files the docs site's `blob/master` links name, and the
Claude Code plugin's marketplace, which reads `plugins/prometheus-proxy` from the default branch. Only `make release`
moves it, fast-forwarding it to the release commit on `develop` (`make release-promote`), so never squash, merge, or
rebase `develop` into it, which would leave the two histories apart. The `Base Branch` workflow fails a pull request
into `master` from any branch but a `hotfix/` one, and `master`'s branch protection requires it. Both branches'
protection requires the CI checks, strictly, so a pull request goes behind when its base moves.

The repository owner's own pull requests into `develop` skip `ci.yml`'s `build`, `tla`, `go`, `rust`, and
`consumer-check` and `container-tests.yml`'s two jobs, which the protection takes for passed, so they wait only for the
quick checks. Their two `image-scan` checks pass within seconds **without scanning anything**: those of a skipped matrix
job would never report, so its steps are skipped instead. Everyone else's, Dependabot's included, and any into `master`
run them all, as does each push to `develop`. So watch `develop`'s run after a merge: a failure there, such as one only
Linux shows, or an image with a fixable HIGH or CRITICAL vulnerability, stops the next release until it's fixed.
`make pre-merge` runs the skipped jobs locally, all but the scan, when the maintainer wants them before a merge, and
`gh workflow run ci.yml --ref <branch>` runs `ci.yml`'s on GitHub, as `security.yml` in its place does the scan.
`CiHygieneTest` pins which jobs skip, and that `make pre-merge` runs each.

Dependabot's version updates go to `develop` (`target-branch`), but its security updates always open against `master`,
whatever the config says: retarget each with `gh pr edit <number> --base develop`. A fix the last release can't wait
for goes to `master` from a `hotfix/` branch (`docs/RELEASE.md`'s Hotfixes): released from there with
`make release RELEASE_BRANCH=master`, or, for a docs fix, deployed with `make gh-docs` alone. Then `master` is merged
into `develop`, so `develop` again holds everything `master` does and the next release can fast-forward it: merge
`origin/master` into a branch of `develop`, and merge that branch's pull request with a merge commit
(`gh pr merge --merge`), never a squash. Never open that pull request from `master` itself: it's behind `develop`, so it
can't merge, and updating its branch would merge `develop` into `master`. `make release-check` fails a release that
couldn't fast-forward `master`. `CiHygieneTest` pins the workflows' branches, Dependabot's target, and the release's
fast-forward.

## Architecture

A **Prometheus Proxy** system enabling Prometheus to scrape metrics from endpoints behind firewalls.

### Request Flow

```
Prometheus → Proxy HTTP (:8080) → AgentContext lookup → ScrapeRequest via gRPC stream
    → Agent scrapes actual endpoint → ScrapeResponse via gRPC stream → Proxy → Prometheus
```

### Core Components

Source lives under `src/main/kotlin/io/prometheus/{proxy,agent,common}/`. The proxy runs outside the firewall
alongside Prometheus, the agent runs inside it next to the monitored services, and `common/` holds what both
share (notably `BaseOptions`, the parent of `AgentOptions` / `ProxyOptions`, and `ConfigVals`, auto-generated
from HOCON via tscfg — see `make tsconfig`).

### Public API Surface (Dokka)

Only these types are part of the supported, documented public API. Everything else is `internal`:

- `io.prometheus.Agent` (entry point + companion `main` / `startSyncAgent` / `startAsyncAgent`, which takes a config
  file or URL, or a Typesafe `Config` built in memory; `typesafe-config` is therefore an `api` dependency)
- `io.prometheus.Proxy` (entry point + companion `main`)
- `io.prometheus.agent.AgentOptions` / `io.prometheus.proxy.ProxyOptions` / `io.prometheus.common.BaseOptions`
- `io.prometheus.agent.EmbeddedAgentConfig` and `embeddedAgent { }`: an embedded agent's settings, built in code with
  typed methods (from Java, with `EmbeddedAgentConfig.builder()`). It builds the same `Config` that
  `startAsyncAgent(Config)` takes.
  - `start()` starts the agent, and throws on a setting the agent rejects or a start that fails.
  - `startIfConfigured()` returns null in those cases instead, logging why, and also when no proxy is set, as
    `namesProxy()` tells (the builder's `proxy`, a `setting()` of `proxy.endpoints` or `proxy.hostname`, or
    `PROXY_HOSTNAME`), which the Ktor plugin and the Spring Boot starter read too. A start that fails is told to each
    handler the builder's `onFailure` added, then to the call's own `onFailure`, each guarded, so a handler that throws
    is logged; `start()` tells none of them. They're code, so they reach `EmbeddedAgentConfig`, not the `Config` tree,
    as `source()`'s paths do, and the Ktor plugin's `agent { }` blocks and the starter's customizers add them. The
    builder's `reportFailure(cause)` logs and tells them of a failure before the start, for a host whose own settings
    come before the app's code that adds them; one that runs the app's code first needs none.
  - `stopTimeout` (a Kotlin `Duration`; `stopTimeout(java.time.Duration)` from Java) is the handle's, not the agent's,
    so it isn't in the tree either: `start()` gives it to the `EmbeddedAgentInfo` (`withStopTimeout`), whose
    `shutdown()` then stops the agent on a daemon thread, with `stopAsync()` and `awaitTerminated()`, since `stop()`'s
    `stopSync()` gives up at 30 seconds, throwing, and waits at most that long, through an interrupt. Unset, `shutdown()` is
    `stop()`, which waits those 30 seconds, then throws an `IllegalStateException` whose cause is Guava's checked
    `TimeoutException`, which Kotlin wouldn't declare, so Java callers can catch it. The Ktor plugin sets 30 seconds before the
    file's `stop-timeout` and the agent blocks, and the starter sets its `stop-timeout` property's, 30 seconds by
    default; both read a number alone as seconds.
  - `fromEnvironment()` reads `PROMETHEUS_PROXY`, `PROMETHEUS_AGENT_TOKEN`, `PROMETHEUS_PROXY_CERT`, and
    `PROMETHEUS_PROXY_AUTHORITY`, which nothing else reads. Its `internal` overload takes the lookup function, so
    tests can call it, as with `EnvVars`' parsing. The builder remembers which values it read, until code sets the same
    key, less those a `setting()` of the key or its section shadows whatever the order (`EnvironmentSetting.shadowedBy`,
    in `build()`), and `start()` checks them first with the agent's own parsers (`EnvironmentSetting`), so a value the agent
    refuses names its variable as well as its setting, and never a token or a certificate (an endpoint it can't parse is
    quoted).
  - `agentMetricsAt(path, labels)` sets `agent.metrics.proxyPath` and `agent.metrics.proxyPathLabels`, which a
    standalone agent sets in its config, or with `--metrics_proxy_path` / `METRICS_PROXY_PATH`
    (`AgentOptions.metricsProxyPath`). The agent serves its own metric families there in-process
    (`AgentMetricsSource`), and collects them (`Agent.collectsMetrics`) even when `isMetricsEnabled`, which controls
    the metrics port, is off. A standalone agent's path serves the rest of the default registry too, its JVM metrics,
    whose groups it registers itself with the port off (`registerJvmMetricGroups` in `Agent.kt`), since only the port's
    service does; an embedded agent's (`isEmbedded`) serves only its `agent_*` series, the JVM's being its host's.
- `io.prometheus.agent.MetricsSource` (a host's metrics, which the agent reads in-process for a path added with the
  builder's `source()`, in place of a URL; a source is code, so it reaches the agent in `AgentOptions.metricsSources`,
  not in the `Config` tree, and `AgentHttpService.fetchFromSource` reads it with a target's limits and filter, calling
  it in a scope of its own, so a call that ignores the timeout's interrupt holds only its own thread, and anything it
  throws but a `VirtualMachineError` fails only its scrape). `MetricsSource.of(registry)` and `source(path, registry)`
  serve a `PrometheusRegistry` (`RegistryMetricsSource`), which leaves out the agent's own families when it's the
  default registry and an agent collects them, so each series is served once. Of the rest it serves what the Prometheus
  client's own scrape handler would: the families the client's `io.prometheus.exporter.filter` settings let through, and
  of those the ones a scrape's `name[]` asks for, both matched by the client's `MetricNameFilter`, to which a name takes
  every family it starts with. The path of the agent's own metrics never obeys those settings, though its metrics port,
  the client's servlet, does. Since a source takes a registry, `prometheus-metrics-model` is an `api` dependency, and
  the text formats are an `implementation` one
- `io.prometheus.agent.EmbeddedAgentInfo` (handle returned by `Agent.startAsyncAgent`, with the agent's connection,
  `isConnected` and `proxyEndpoint`, read live for a host's health check, and `isRunning` and `failure`, which tell a
  reconnect from an agent that stopped for good; `AutoCloseable`, `close()` being `shutdown()`)
- `io.prometheus.common.EnvVars`
- `io.prometheus.common.ConfigLoadException` (thrown by `startAsyncAgent` and `startSyncAgent` when `exitOnMissingConfig` is false, and by `startAsyncAgent(Config)` always, on a config that can't be loaded or a setting the options or the Agent reject, with a config URL's credentials redacted from its whole cause chain, so embedded hosts can catch it instead of the JVM exiting)

When promoting a type from `internal` to `public`, also add a cross-reference to it in `docs/packages.md` (the Dokka `includes.from` file). When demoting, remove the link to avoid dangling references in the generated site.

### gRPC Service Definition

Defined in `src/main/proto/proxy_service.proto` — read it for the current RPC set. Note the defaults that
aren't in the proto: a scrape result is sent in chunks once its gzipped size reaches `chunkContentSizeKbs` (32 KB), the heartbeat fires every 5s during inactivity (three that fail in a row end the connection, but one that fails while a result's messages still go out doesn't count, in all three agents), and each stream sends a keepalive after `proxy.internal.streamKeepAliveSecs` (30s) of quiet, so a reverse proxy's idle timeout doesn't close it; the proxy tells the agent the interval for its response streams at registration (`RegisterAgentResponse.stream_keepalive_millis`). On `readRequestsFromProxy` and the two response streams, a side sends keepalives only once the other said at registration that it takes them (the agent's `stream_keepalives`, a nonzero interval from the proxy), since one predating them would take a keepalive for a scrape request or a result. `readPathNoticesFromProxy` sends its keepalive, a `PathNotice` with no path, to every reader, ungated, since every agent that reads that stream ignores one (`AgentPathManager.notePathNotice`). An agent given an interval ends its connection once a stream it reads has been quiet a minute longer than that, so open any new stream the proxy sends on as the others are: with `AgentGrpcService.streamFromProxy`, the Go agent's `read`, or the Rust agent's `messages_of`, which say why. Every wait that ends in a keepalive goes through `receiveCatchingWithin` (`common/Channels.kt`), a `select` with `onTimeout`, never a receive inside `withTimeoutOrNull`, which can take a channel's element as it times out and lose it.

The proxy takes messages of at most 4 MiB (`GrpcConstants.MAX_INBOUND_MESSAGE_BYTES`, which the agent's chunks fit), and, with the transport filter on, where a connection is one agent, at most 64 open calls and 200 stream resets in 30 seconds per connection (`ProxyGrpcService.applyConnectionLimits`); with it off, a reverse proxy may carry many agents on a connection, so those two stay gRPC's. gRPC parses a message before its handler sees it, so the dashboard update stream's marshaller (`RelayUpdateLimit`) refuses one past `RelayCodec.MAX_MESSAGE_BYTES` unparsed, as a mark the stream refuses rather than a throw, which gRPC would log at SEVERE; and `RelayStreams.writeUpdates` refuses a stream the proxy granted no relay before collecting it, so no update is parsed. For the same reason, every service on the agent port is added through `UnreadableMessages.marked`, which gives a message gRPC can't read as a mark, and its server-wide interceptor ends the call with gRPC's status and one throttled WARN; so add a new service through it too. The handler never sees such a message, since any message in its place, even an empty one, would count as the agent's activity or as a binding mismatch. The interceptor also drops a handler's `close` of a call that gRPC has already ended, which gRPC would take for an error of the connection.

The dashboard relay has two more streams, `readDashboardRequestsFromProxy` and `writeDashboardUpdatesToProxy`, which an agent opens only when the registration grants the relay (`dashboard_relay`, set by the agent when it shows on the proxy and echoed by a proxy with agent screens on, so both ways). Their keepalives are ungated, since both streams came in one release and no reader predates them. Every `DashboardUpdate`, keepalives too, carries `agent_id`, since without the transport filter the proxy takes the stream's agent from its first message, the agent's opening keepalive, and refuses a stream whose first message names none. A relay failure never ends the agent's connection: the agent logs it and opens the streams again, and the proxy's registry shows the launch connected with its relay down.

### Key Mechanisms

- **Chunking**: Large metric payloads are split into `ChunkedScrapeResponse` messages to stay within gRPC limits. Configurable via `chunkContentSizeKbs`.
- **Stale agent cleanup**: `AgentContextCleanupService` evicts inactive agents after `maxAgentInactivitySecs` (default 60s).
- **Consolidated mode**: Multiple agents can register the same path for redundancy. A registration first takes the
  path's gone agents, invalidated but not yet swept, off it, and its own agent's stale connections, older live
  contexts of its launch, which it has left (a blank launch ID names none; agentIds rise with each context), orphaning
  one left serving nothing, as `takeOverPath` does; an older connection's late registration is refused as
  `INVALID_AGENT` while a newer one of its launch serves the path (`ConsolidatedJoin.supersededReason`). `ConsolidatedJoin` reads each agent's validity once, for the identity check,
  the charge, the limits, and the entry it stores alike. With none left the path starts afresh, so it never keeps a gone
  agent's labels, another identity's perhaps (`ProxyRegistry.tla`'s `LabelsOfPathIdentity`), nor two connections of one
  agent, each scrape waiting on the one it left (`OneConnectionPerLaunch`).
- **Scrape timeouts**: `ScrapeSpec.forClient` sets a scrape's waits by the timeout its client sent. An exclusive path's
  agent is told all of it, and the proxy waits a second more, for a client whose hanging up Ktor doesn't see. A
  consolidated path's agents are told up to half a second less, and the proxy stops waiting before the client does, so
  one that never answers doesn't cost the path the others' metrics; don't do that for an exclusive path, whose target
  keeps the whole timeout. An agent counts a scrape's wait for its turn against it (`AgentHttpService.fetchInTimeLeft`),
  and never fetches for one with nothing left, or a few targets that hang take every other path down. The wait is timed
  from when the agent reads the request, so all three agents have room for 1,000 waiting (`newConnectionContext`), what
  the proxy has in flight by default: one left on the stream behind a full queue passes for new.
- **Clients that leave**: with the call log on, StatusPages and Ktor can't handle a failure in a call its client's
  leaving has cancelled, and Ktor logs the cancellation at ERROR in its place. So `ProxyHttpConfig` puts one interceptor
  around every plugin, `endCallsOfGoneClients`, which ends such a call quietly, and one inside StatusPages,
  `logFailuresOfGoneClients`, which logs what the route threw. Keep them first and last, and never quiet
  `io.ktor.server.Application`, where real failures are logged. The request lines go to
  `io.prometheus.proxy.RequestLog`, not there, since the log level sets only the `io.prometheus` loggers.
- **Embedded agent**: Agents can run inside other JVM apps via `startAsyncAgent()`. One started that way
  (`Agent.startEmbedded`, which `EmbeddedAgentConfig` uses too) sets `isEmbedded`, so it registers no JVM shutdown
  hook (common-utils' `registersShutDownHook`): its host stops it after the work that needs it, where the hook stopped
  it on SIGTERM alongside the host's own hooks, in no set order. Its service thread is a daemon (`Agent.executor()`),
  so it never keeps the host's JVM up: a host that fails without stopping it, as a Ktor app whose port is taken does,
  still exits, and so does one whose agent's `startUp()` never returns. Its admin and metrics servers' Jetty threads,
  which common-utils builds, aren't daemons. The standalone agent keeps the hook and a thread that isn't a daemon.
- **Proxy failover**: The agent rotates through an ordered `agent.proxy.endpoints` list (`AgentGrpcService.advanceEndpoint` / `resetEndpoint`, chosen by `EndpointFailover.beforeAttempt`); a failed connect or a rejected registration advances, and only a connection that registered and then dropped retries from the head.
  An agent with one endpoint keeps its channel between attempts, so `connectAgent` resets the channel's connect backoff
  after a failed connect (`resetConnectBackoff`); without it, gRPC dialed only on its own backoff, up to 2 minutes, and
  each attempt in between failed at once, so the agent tried every `reconnectPauseSecs` but reconnected up to 2
  minutes late.
  Each address of a name, the proxy's or an HTTP proxy's, has a third of the connect call's deadline to take the
  connection (`AgentGrpcService.connectTimeout`, 10 seconds at most), since Netty's 30 seconds are that whole deadline:
  an agent with a failover list, whose every attempt starts on a new channel at the name's first address, never got past
  one that never answers. An address that takes the connection and then says nothing isn't covered by that:
  `AgentLauncher`'s comment says how the standalone agent gets past one, and why an embedded agent leaves that to its
  host. gRPC sets no limit on such a wait, and the backoff reset does nothing for it, so an agent with one endpoint
  has its channel start over (`ConnectionBinding.startOverIfHeld`) once two connects in a row time out, or once connects
  have failed for two deadlines, a minute at most, with every address down (`isHeld`): gRPC then fails each connect at
  once with the old failure while it waits on a new dial, so none times out. Don't have it do so after one timeout: gRPC
  goes on through a name's addresses between attempts, and starting over begins at the first.
- **Proxy addresses**: `parseEndpoint` (`common/ProxyEndpoint.kt`) reads each address the agent is given for a proxy, as
  `host[:port]`. It drops a scheme and a login, and refuses at startup anything else a URL has, since gRPC ends the host
  at a `/` and then dials port 443 or 80. No message, log line, or setting shown may have the login (`shownEndpoint`, or
  `shownEndpoints` for a list, where a comma in a login splits it). gRPC takes only a name a URL can have (`isUrlHost`),
  which one with an underscore, a Compose service's, isn't, so `proxyChannel` makes such a proxy's channel itself
  (`lookedUpChannel`): it looks the name up with `ProxyNameResolver`, and follows the JVM's own HTTP proxy settings
  (`HttpConnectProxy.ofJvm`), which gRPC's detector reads only for the others. Keep the real name in its target, as the
  logs and the `:authority` show it. No certificate can be checked for such a name, so TLS needs
  `agent.tls.overrideAuthority`, a name with no underscore either, and the agent warns at startup without one.
  `proxyChannel` also brings the DNS resolver and `pick_first` where gRPC found neither, as in an app packed into one
  JAR whose `META-INF/services` files weren't merged: the resolver goes to the agent's channel alone, never the JVM's
  registry, which the app's gRPC reads.
- **Addresses in Docker**: the JVM remembers a name's address for 30 seconds, and the standalone agent, on a network
  whose DNS server is Docker's (`127.0.0.11`), has it and gRPC forget one after 2 (`forgetAddressesSoon`, in
  `AgentLauncher`), since redeployed containers trade addresses. It leaves a time the user set, in any of the three
  places Java and gRPC read one, and has to run before the JVM's first lookup, which is when Java reads it. Docker asks
  the machine's DNS server for any other name, and waiting for that at each scrape had an agent with a thousand targets
  outside Docker fail most of them, so there `TargetAddresses` keeps the address of a target's name with a dot for 30
  seconds itself. It keeps it inside the lookup, which the JVM finishes even once its scrape has timed out; kept
  outside it, a slow answer came too late for every scrape.
- **Outbound HTTP proxy**: `HttpConnectProxy.byEndpoint` picks the HTTP proxy each proxy endpoint is reached through:
  `agent.proxy.httpProxy` for every one, else `HTTPS_PROXY`, but for the endpoints `NO_PROXY` covers (`NoProxy`, which
  reads it as Go's programs do) and those the JVM's own settings route (`jvmRoutes`), which gRPC's default detector
  follows. `HttpProxyVariable` holds the two shared variables, not `EnvVars`: they rank below the config, are read in
  either case, and an unusable `HTTPS_PROXY` is ignored with a WARN, since it's set for the whole machine, where a bad
  setting fails startup. `HttpConnectProxy.routeTo` has the endpoint's channel dial each address of the HTTP proxy's
  name in turn, through a name resolver of its own (`ProxyNameResolver`), since a gRPC `ProxyDetector` can give only
  one. Don't take the addresses by turns, one an attempt: with a failover list, those turns can fall in step with the
  endpoints'. Its login goes in no log line, message, or `toString()`. A target's scrapes never go through it. The Go
  and Rust agents read the two variables the same way (`go/agent/dial.go`, `rust/src/dial.rs`), so a change to what
  either takes changes all three.
- **Failed connects**: the agent's log line, its dashboard's Connection view, and its activity feed name a failed
  connect by its last cause (`rootCause`, `shownRootCause`), with an HTTP proxy or without, since gRPC's own message for
  most of them is only `io exception`; the WARN's stack trace has the whole chain. A failure is news, logged at WARN
  and told to the feed, when its gRPC status code (`failureKey`) or that cause (`causeKey`) changes, but each cause once,
  and five at most, between two 10-minute reminders (`Warned`), so one that goes back and forth, or whose message
  differs every time, isn't a WARN every retry. A connect that runs out of time is another cause of `UNAVAILABLE`
  (`connectFailureKey`), since an outage goes back and forth between the two; any other change of code, such as a
  refused token once the proxy is back, is news each time.
- **JVM Errors**: an agent's connection tasks, response streams, heartbeat, discovery tick, and per-path calls catch
  failures with `runCatchingNonFatal` (`common/NonFatal.kt`), which rethrows a JVM `Error` as well as a
  `CancellationException`, so an `OutOfMemoryError` fails the connection and `Agent.handleConnectionFailure` stops the
  agent, as a scrape's does. Don't catch one there with `runCatching` or common-utils' `runCatchingCancellable`, which
  ended only the connection, and the agent reconnected. A failure those calls see once the agent has left RUNNING is its
  own stop's doing, which fails every call in flight: ask `Agent.isStopping` before counting it, or a disconnect, or
  recording it in the activity feed, and log it with `cutShort`, at DEBUG (`agent/AgentStopping.kt`), rather than
  reading `isRunning` and writing a DEBUG line at each site. A retired connection's failures are the agent's own doing
  too: `endedConnectionBecause` covers both, so ask that before counting a failed call. Its end still counts, though, as
  a disconnect, or, before the agent has registered, as a failed connect, which `registrationFailed` gives the real
  reason for, and which moves the agent on to its next proxy: one whose connections never last through a registration
  would fail every attempt.
- **Exit status**: only the fat JARs' launchers end the process for a service that fails while it runs, with status 1,
  from a listener added last (`exitOnFailure`), so the log says why first. `Agent.main`, `Agent.startSyncAgent`, and
  `Proxy.main` are public, and an app may call them, so they return once the agent or proxy runs, and never end the JVM
  for one that fails after that. An exhausted heap ends the process too, with status 3: what runs the JVM as a service,
  the images' `ENTRYPOINT`, the Homebrew formulas, and the docs' systemd unit, gives it `-XX:+ExitOnOutOfMemoryError`
  (`HeapExhaustionFlagTest`), never in `JAVA_TOOL_OPTIONS`, which the charts set and users replace. So never count on
  getting over an `OutOfMemoryError`. An embedded agent leaves the flag to its app.
- **Retired connections**: a connection past the proxy's `maxConnectionAgeSecs` takes no more calls, though its open
  streams go on (HTTP/2's GOAWAY), and gRPC's channel then dials again for the next call by itself. With the transport
  filter on, the proxy would refuse the agent's ID there, and count it in `proxy_binding_mismatches_total`, whose alert
  takes any for an attack. So once a connect gives the agent its ID, `ConnectionBinding`, a transport filter on the
  channel, shuts the channel down as it makes another connection in its place, before gRPC hands that one a call, and
  the agent connects again; with `agent.transportFilterDisabled`, calls go on over the new connection. One made while
  the channel is ready replaces nothing, so the agent keeps its own: with Happy Eyeballs on, the name's other address can
  come up just after the agent has its ID, and giving up the agent's connection each time left it serving nothing.
- **Registering paths**: an agent asks for up to 16 paths at once as it connects, since thousands, one after another
  over a slow link, took minutes. The JVM's registers its static and discovered paths, unregisters stale ones, and takes
  paths back through `askAtOnce`, whose pass holds `pathMutex` throughout, so what it runs must not take it, and must
  touch only what's safe to share; the Go and Rust agents' go through their `registerPaths` and `Paths::register`. A
  call that fails as the agent connects ends the attempt, and the calls in flight with it, and is the one failure
  reported, while any other's stays with its path. A reconcile finishes its edits before it asks for new paths, since a
  consolidated path's edit takes it off the proxy for a moment, when a new one could take its place under a path limit.
  The JVM's later retries of refused static paths still go one at a time.
- **Path takeover**: a non-consolidated registration takes the path (`ProxyPathManager.takeOverPath`), and a displaced
  agent of another launch stays connected. A displaced context of the registering agent's own launch left with no paths,
  an orphan, is invalidated under the lock, and `addPath` removes it once it lets go of the lock
  (`Proxy.removeAgentContextIfCurrent`, `RemovalReason.REPLACED`), so its scrapes fail at once. A live newer one never
  is: a registration, or a reclaim, from a connection its agent has left, handled after a newer connection of its launch
  registered the path, is refused as `INVALID_AGENT` (`ConsolidatedJoin.supersededReason`), since taking it would
  orphan the newer one, leaving the path to a connection that never answers (`ProxyRegistry.tla`'s
  `NewerKeepsPath`); the agent never reads the refusal, as it ends a connection's calls before it opens the next. The
  proxy tells the agent of another launch on `readPathNoticesFromProxy` (`AgentContext.queuePathNotice`); it keeps the
  path, its `PathEntry` in `AgentPathManager.paths` carrying the takeover and shown `retrying`, and registers it again
  only with `reclaim`, which `ProxyPathManager.reclaimRejection` refuses while a live agent of another launch serves it.
  The path entry's `waiting` list gets a "free" notice when the path is dropped, so the reclaim comes at once: those of
  the leaving agent's identity and mode right then, and the rest, which would serve other metrics there, once the path
  has stayed free for `proxy.internal.freedPathNoticeDelaySecs` (30), so an agent that restarts gets its path back.
  `FreedPaths` keeps those until `Proxy.run`'s loop calls `tellOfFreedPaths`, or a registration of the path puts them
  back on its list (`keepWaiting`), but for those that can join it there: a consolidated agent that starts a path afresh
  has the waiting consolidated ones of its identity told it's free (`PathWaiters.tellThoseThatJoin`), as a notice of who
  holds a path is ignored by an agent that never had it. An agent refused the path for the holder's identity or
  consolidation, reclaiming it or not, waits too (`waitOn`), the last to ask of each other identity, and none in place
  of the holder's own (`PathWaiters.of`). Told it's free, one that never had the path keeps it as a taken-over one
  (`AgentPathManager.keepFreed`, its `PathEntry` with `hadIt` false), so the reclaim task asks for it at once, static or
  discovered, and only ever as a reclaim: every agent waiting is told together, and with plain registrations each of one
  identity took the path from the one before. Never tell it which agent holds the path (`tellHolder`).
  The path map, `PathEntries`, indexes the lists by agent, so a disconnect visits only the paths it waits on, and the
  sweep scans the map only for an agent whose count (`PathCounts`) says it serves a path: every connection to the agent
  port, a port scanner's included, is swept as it closes. `PathEntries.store` is the only way to change an entry, and
  keeps the index in step.
  A reconnect keeps the takeover (`AgentPathManager.clear`), and `registerPaths` leaves such a path to the reclaim task.
  A discovery edit registers its path again as a reclaim too, in place for an exclusive path, and a notice that comes
  while the proxy answers a registration waits until the answer is recorded (`PathNoticeGate`, whose `holding` every
  registration goes through, its record included), as the two come on different streams. Never register a taken-over
  path without `reclaim`: that brings back two agents swapping the path every few seconds (`ProxyRegistry.tla`'s
  `ReclaimNeverDisplaces` and `ReconnectReclaims`). `LostPaths` keeps which proxies a path was lost at, by their
  endpoints, and who has it at each, since its entry in `paths` ends with a refusal for good and with any proxy's
  acceptance: `doRegisterPath` asks every proxy for the path as a reclaim until each of those has accepted it, or the
  path leaves the discovery file. Going by the entry alone had an agent take its path from the one still serving it,
  back from a second proxy, or once reconnected after such a refusal. A refusal as `HELD_BY_ANOTHER_AGENT` is a loss at
  that proxy too, since the agent may never read the notice, and an agent the proxy named before isn't a new takeover.
  A reclaim refused for a cause that can't clear drops the path, but for `INVALID_AGENT` (`reclaimFailed`, which logs it
  at INFO, not as given up); a connection that leaves serving nothing (`AgentPathManager.servesNothing`: no static path
  registered, taken over, or awaiting retry, and no discovery) ends, from the reclaim task as from the static retry
  task, so the agent reconnects or fails over, and `registerPaths` fails a connect it leaves so: with discovery on, a
  connection stays up though the proxy refused every static path.
- **Scraping a target**: the agent's HTTP client dials through `EachAddressEngine`, which goes on to the next address of
  a target's name only when one takes no connection: after that, the target may have the request. The addresses share
  the 5 seconds a name's only one has to connect, so that a target that's gone doesn't hold an agent that runs one
  scrape at a time. Between scrapes only where to start is kept, never the addresses, so a name that moves is followed,
  and only past an address whose host was gone: one that refuses the connection may soon serve the target again. A
  target's certificate must name the URL's host in its `subjectAltName`, a host name or an IP address as the URL has
  one, unless the agent trusts all (`TargetTrustManager`). What a client checks for is part of its `ClientKey`
  (`CertificateName`): one client serves every host name, one every IPv4 address dialed directly, and each IPv6 address,
  or IPv4 address behind an HTTP proxy of the JVM's, has one of its own. Keep the resolver off for an IPv6 address
  (`newHttpClient` says why).
- **Dynamic target discovery**: `PathDiscoveryService` polls a watched file and calls `AgentPathManager.reconcileDiscoveredPaths`; paths are tagged `STATIC`/`DISCOVERED`, and static entries are never touched. A file with no `paths` key is a failed read, which keeps the last good paths, as its writer may have just emptied it; only `paths = []` removes them all. `readSource` reads the file on a thread of its own, one read at a time, since a read from a dead mount never returns, and a connection's end and the agent's stop wait for its tasks: never call `source.read()` in the loop itself. A read past its limit fails the tick, but is used once it ends, as a slow mount's has to be. What the activity feed records of a failure, its `group` included, goes to the proxy, so give it only shown text (`ShownFailure`), never a raw message. A parse error quotes the file, so a discovery failure is logged and shown through `withoutLogins` first, which masks a login with a space or a `/` in it too.
- **Per-agent auth**: `AgentAuthManager` + `AgentAuthServerInterceptor` resolve `proxy.auth` identity tokens and enforce path globs on `registerPath`; legacy `proxy.agentToken` maps to an allow-all identity. Each side reads a token through `AgentToken.of`, which drops the line breaks at its end and refuses any other character a gRPC header can't carry, by its setting's name, never its value; a shared token the proxy is given that's empty after that fails startup (`ProxyOptions.sharedToken`), as an empty one means no authentication. `registerPath` runs `ProxyPathManager.formRejection` (length, form, labels size) before the globs see a path, and `AgentAuthManager.globMatches` matches in time proportional to the path's length; keep both, since a regex or the other order lets one authenticated agent stall the proxy with a long path. A pattern loses one leading slash, as a path does, and one that is blank, has a `/` left, or has a character `AgentValues.pathProblem` refuses in a path (but `?`, the glob's wildcard) can't match a path, so it fails startup (`AgentAuthManager.pathGlobs`). With the transport filter on, a connection serves one agent until its request stream ends (`ConnectionHold`), and a reverse proxy can then keep it open for the next, so find a connection's context through `AgentConnection`, never the transport's attributes. Refuse a second agent at `registerAgent`, never `connectAgent`, whose `FAILED_PRECONDITION` the Go and Rust agents take for a filter mismatch. With `transportFilterDisabled`, where the agent names its own agentId on every call, `readRequestsFromProxy` looks the context up once and removes only that object (`Proxy.removeAgentContextIfCurrent`), and `AgentContextManager.addAgentContextWithinLimit` caps the contexts one identity holds at `proxy.internal.maxAgentsPerIdentity`. In either mode `ProxyPathManager.countPaths` counts each identity's paths beside each agent's (`PathCounts`), for `proxy.internal.maxPathsPerIdentity` (an agent's against the identity of its first path, so a decrement always meets its increment); change `pathCounts` only through it.
- **Agent-supplied values**: the proxy cuts what an agent reports about itself (`ProxyServiceImpl.boundedRegistration`, `proxy.internal.maxAgentFieldLength` / `maxAgentProxyEndpoints`; a login in an endpoint masked before it's cut, as in what its relay says of its proxies, `RelayCut.endpoint` and `endpointText`), about each path (`ProxyPathManager.addPath`: the target URL, redacted before it's cut, to `maxTargetUrlLength`; the labels, at most `maxLabelsPerPath`, kept only as `Proxy.pathLabels` parsed them, never also as sent), and about each scrape result (its agent ID, URL, failure reason, and content type, sent whole or chunked, to `ResultFields.MAX_RESULT_FIELD_LENGTH`, in its `boundedResponse` / `boundedHeader`, which redact the URL and the reason first, as an older agent leaves more in them), and logs every agent-supplied value through `AgentValues.shownValue`, which cuts it and escapes its control characters so it can't forge a log line (`ProxyPathManager.shownPath` for a path or `agentId`, its first 64 characters); bound or cut any new agent-supplied value before storing it, and pass it through `shownValue` before logging it, or, where `/debug` shows it whole, through `AgentValues.escaped`. A WARN a caller can repeat at will goes through `warnThrottled`, at DEBUG past its key's once a minute and its kind's twenty a window, each kind of an owner with more than one an entry in its enum of `KeyedThrottles` (`ProxyServiceImpl.Warning`, `Proxy.ScrapeWarning`) whose KDoc names its key, not a throttle field of its own; a line about a change, which a fleet connecting at once logs for each of its agents or paths, has no such cap: `connectedLines` passes each agent's once a minute, and `RegistrationWarnings.pathChanged` the first 20 of each agent's path, so the log still ends with how things stand after an edit. `formRejection` refuses a path with whitespace, a control character, `?`, or `#` (`AgentValues.pathCharacterProblem`), which the agent checks on its `pathConfigs` at startup too. What a result puts in the scrape's HTTP response is checked in `ScrapeDispatch`: an exposition content type keeps only its formats' parameters (`EXPOSITION_PARAMETERS`), each with a short token for its value, and a `charset` always as `utf-8`, since Ktor encodes the answer in the charset its type names; a status outside 200..599, or a 204, 205, or 304, which can't be served with a body, fails the scrape as a 502 `invalid_response`; and a body, plain or gzipped, past `maxUnzippedContentSizeMBytes`, alone or with the scrape's other agents' bodies, as a 413 `payload_too_large`. A consolidated path's merge (`mergeResponseResults`) joins only the bodies in the format it serves, the type and subtype of the first OK agent whose body holds anything but `# EOF` (`holdsAnything`), and `submitScrapeRequests` warns, throttled, of each it leaves out that holds anything. A body no format could use, a page (`Exposition.isPage`, by its type and its first character both, as PHP sends metrics as `text/html`) or OpenMetrics without its `# EOF` line, never gets to the merge: `MergeCheck` fails that agent's part of the scrape as a 502 `invalid_response`, with a throttled warning that names the agent, so the metrics, the dashboard, and the trace agree, and the path serves the others' metrics. Never do that for a path's only agent, whose answer goes to Prometheus as it is.
- **Path budgets**: `proxy.internal.maxPathMBytes` and `maxPathMBytesPerIdentity` (0 works each out from the heap,
  `PathBytes.budgets`) bound what the paths hold as `PathFootprint` estimates it, its allowances at or above the heap
  measured for each object. Each agent's registration of a path is charged in its `PathTarget.bytes` (`PathBudget`,
  which charges a consolidated joiner for the labels the path keeps), checked under the path map's lock, and added or
  given back through `countPaths` with every change to the counts; each path's waiting list is charged to the path's
  identity in `PathEntries.store` (`PathFootprint.waiting`), which leaves off an agent the budgets have no room for, and
  what a freed path keeps of it in `FreedPaths` is charged too (`PathFootprint.freed`), unchecked, since what the path
  held goes back first and is more, and is what a registration of the path is checked as giving back
  (`FreedPaths.chargeOf`), and a registration's entry is stored only once what it holds and gives back is counted
  (`recordRegistration`), so the list is checked as the registration leaves the budgets; `ProxyMetrics` charges each
  per-path series as a scrape first records it, refusing one past a budget. Re-measure `PathFootprint`'s allowances when
  a path's entry, waiting list, ring, or series gains an object. Service discovery's response is rebuilt only once
  `PathEntries.version` moves, which `store` and the registration of an agent serving paths (`noteAgentChanged`) move.
- **In-flight fairness**: `ScrapeRequestManager.admit` claims a scrape's global in-flight slot, then its identity's
  (the path's, `AgentContextInfo.identityName`, which `ScrapeDispatch.submitScrapeRequests` gives each
  `ScrapeRequestWrapper` as its `identity`, and the route records on each `ScrapeRecord`, never the agent's
  `AgentContext.identityName`, which only `registerAgent` sets), giving the first back when the second refuses; the
  manager's `maxInFlightPerIdentity` is `perIdentityLimit`.
  Each result is charged to `ResultBytes` through its wrapper, a chunk in `readChunk` before it's kept (`chargeChunk`)
  and every result in `assignScrapeResults` for what its chunks didn't cover (`chargeResult`), so a chunked result's
  assembled body costs nothing more; a refusal fails the scrape as `ProxyFailure.RESULT_BYTES_LIMIT`, and the wrapper
  gives back what it held, once, as `removeFromScrapeRequestMap` untracks it. The body is decoded before that, while
  the scrape is tracked, into the scrape's `ScrapeBodies`, which charges it to `ResultBytes` as it's unzipped, for what
  its text holds (`RelayFootprint.text`, two bytes a character past Latin-1), a plain body taking over its result's
  charge in one change (`ScrapeRequestWrapper.handOverResult`, which leaves the result charged for a chunk that comes
  after, never released while tracked), holds a scrape's bodies to `maxUnzippedContentSizeMBytes` together, in bytes,
  decoding them one at a time (a coroutine `Mutex`), since bodies decoded at once take each other's room and can all be
  refused though one fits, and holds each decoded body against the budgets until the route has answered
  (`ScrapeBodies.of(proxy).use { }` around `respondWith`), or the dashboard's scrape-now has merged and summarized them
  (`ScrapeNow.summarized`). The merged copy `mergeContentTexts` makes for a consolidated path and the response's bytes,
  which the bodies bound, aren't charged, nor is the buffer `unzip` decodes into, up to twice the body until its text is
  made, so a decode peaks near three times its charge. `ResultBytes` and `PathBytes` share their two-level budget, its
  refusals, and the per-identity share at 0 (`IdentityBytes`). `maxAgentsPerPath` refuses a consolidated joiner as
  `PATH_FULL`, which the agent's `RETRYABLE_CAUSES` retries.
- **Shared metrics**: `AgentMetrics` / `ProxyMetrics` build their collectors once per JVM in their companion objects and share them through `SharedCollectors`, since the default registry rejects a second collector with the same name and label names, which kept a second agent in a JVM from connecting. Add a new metric to its companion's `SHARED` list (the agent's `COLLECTORS`, whose names `agent.metrics.proxyPath` serves and a registry source of the default registry leaves out); an agent metric takes `launch_id` as its first label and goes in `PER_LAUNCH`, which `COLLECTORS` includes, so a stopped agent's series are removed (and, given the label values, start at zero). On the proxy, a counter or a histogram whose one label takes known values names them in `startingAtZero`, or `rate()` misses each one's first event.
- **TLS material**: each certificate, key, or trust collection is a file (`tls.*FilePath`) or PEM text or its base64
  (`tls.*Pem`, `*_PEM` env vars, no CLI flags), never both (`TlsSource.requireOneSource`); `TlsMaterial` builds the
  gRPC TLS context from either with `GrpcSslContexts`. Netty takes only a PKCS#8 key, so `PrivateKeyPem` wraps an older
  RSA or EC form as one, and finds the key with Netty's own leniency, so that it judges the one Netty uses. The proxy
  refuses a key that isn't its certificate's, and only when it's sure, since a pair that works must never be refused: a
  key that belongs to any certificate of the chain passes, whichever of them Netty takes as the first, and so does a
  kind it can't compare, or any key when it can't read a certificate of the chain. The agent's isn't checked, since one
  with the wrong key still connects to a proxy that asks for no certificate. Never log a PEM value, only whether it's
  set, or put any of a key in a message.
- **Tracing**: `ScrapeTracing` (common) is each process's Brave tracing, owned by `Proxy.tracing` / `Agent.tracing`
  and built on first use (the reporter is assigned after the gRPC server and channel are built). It samples gRPC calls
  with an `RpcRuleSampler` that never samples `sendHeartBeat` or `readPathNoticesFromProxy`, and samples each call it
  serves itself: its gRPC propagation (`ServerSampledPropagation`) drops the sampling decision a call's metadata
  carries and keeps its trace IDs, since Brave's server handler otherwise keeps a caller's `sampled` or debug flag,
  which let any caller have the proxy trace every call. Each decision is a random draw, never one of Brave's samplers,
  for the reasons its comment gives. It traces each scrape: the proxy's `scrape` span
  (`ProxyHttpRoutes`) and a `forward` span per agent (`ScrapeDispatch`), whose context rides `ScrapeRequest`'s
  `trace_context` to the agent's `fetch` span (`AgentHttpService`). Each span's lifecycle goes through
  `ScrapeTracing.traced`, which tags how its block ended and finishes it. Pass spans explicitly, never put them in
  scope: Brave's current span is thread-local, which coroutines break.
- **Native histograms**: Prometheus reads them only in protobuf, the one exposition format that isn't text, so a
  protobuf body is bytes from end to end (`BinaryBody`, beside a response's then empty `contentText`), never a `String`.
  The proxy sets `ScrapeRequest.protobuf` for an exclusive path only (`ScrapeDispatch.submitScrapeRequests`), since a
  consolidated path's agents have to answer in one format; the agent asks the target, or a source, for protobuf only
  when it's set (`AgentHttpService.targetAccept`), and a filtered path's for nothing but the formats a filter reads
  (`filterableAccept`), since a filter lets a body it can't read, such as JSON, through whole; and it always gzips a
  protobuf body, since a result's plain form is a proto `string`, which holds only UTF-8. An older proxy or agent leaves
  the scrape in text.
- **Encoded targets**: the agent asks a target for no `Content-Encoding`, but one can gzip unasked, so
  `AgentHttpService.decoded` undoes it (`TargetEncoding`) before the filter and the sizes see the body, which
  `maxContentLengthMBytes` holds unzipped too. Never go by the header alone: plain text marked with an encoding by
  mistake, often its charset, is served as it is, so look at the bytes. `GzipMembers` unzips a gzipped one, as it does
  an agent's result on the proxy (`ProxyUtils.unzip`), not `GZIPInputStream`, which takes a member with a damaged header
  for the body's end, and so would serve only a part of the metrics, and which recurses at each empty member. The Go
  agent fails a handler's encoded answer (`answerWriter.isEncoded`), by the same look.
- **HEAD of a path**: the proxy answers a 405 with `Allow: GET` for a path an agent serves, and for the service
  discovery path, else a 404, with no body and no scrape (`ProxyHttpRoutes`). Don't install Ktor's `AutoHeadResponse`
  there, which would scrape the target for each one.
- **GETs no route takes**: `handleUnroutedGets` (`ProxyHttpRoutes`), a pipeline phase between the routes and Ktor's own
  404, counts and logs a `GET` of a path with a `/` in it or at its end as `invalid_path`, and one of `/` as
  `missing_path`, a load balancer's check, not a scrape, which every success rate and error count leaves out
  (`type!="missing_path"`). A path that is a whole URL, as a client sends an HTTP proxy, goes through
  `sanitizeUrlsInText`, since it can have a login. Don't make it a route for any path, which would rank against service
  discovery's and answer a `POST` with a 405.
- **Metric filtering**: `MetricFilter` (per-path `agent.filters`) drops whole metric families in `AgentHttpService` before gzip/chunking, from text and from protobuf, whose families' bytes `ProtobufFamilies` keeps or drops whole by the same `keepFamily`. It fails open on a body that's neither, but a protobuf body it can't read fails the scrape: a scrape can ask some targets for protobuf's text encoding, which would carry the denied families out. So does a gzipped body that came as text, which an allow list would empty, leaving the path up with no metrics. Text that isn't valid UTF-8 is filtered as the proxy decodes it, with U+FFFD in place of each malformed part, so its rules hold for what Prometheus gets; don't pass it on unfiltered. A scrape's client chooses what its target is asked for, so `AgentHttpService.filterableAccept` writes a filtered path's `Accept` header afresh, asking only for the formats a filter reads, in UTF-8, with names as `allow-utf-8` or `underscores`, and `QueryFilter` leaves out of its query `debug`, what the path's URL sets, and what the filter's `allowedQueryParams`, if set, doesn't name, in any spelling or behind an encoded `&` that Netdata or PHP is known to read as one (their comments say why). `PathFilters` makes both from the entries, and the path holds each (`PathContext`), as an entry can have the list and no metric rule: its metrics aren't filtered, and a `debug` it lists is sent, as blackbox_exporter takes one. With no list, any other parameter reaches the target, so one that changes its format or names gets around a filter, as the docs say. It drops a name past `MAX_MATCHED_NAME_LENGTH` unmatched and checks the scrape's cancellation at each line or family, since a regex can't be stopped and takes time quadratic in a long name.
- **Agent screens**: with `proxy.dashboard.agentScreens` on (and the proxy's dashboard), an agent's dashboard is shown
  on `/screens` through its gRPC connection, so it needs no port. Both sides say so at registration (`dashboard_relay`:
  the agent's `agent.dashboard.showOnProxy`, echoed by the proxy), and the agent then opens
  `readDashboardRequestsFromProxy` and `writeDashboardUpdatesToProxy` (`agent/relay/AgentRelay`). The proxy asks for the
  state while a page of it is open and the agent sends it whole in batches, then only changes (`RelayDiffer`,
  `RelayCodec`, bounded by `RelayCodec.MAX_MESSAGE_BYTES`), which `AgentRelayRegistry` keeps as a `RelayCopy` per launch
  beside its tab, agent, and Scrape nows. The proxy cuts each relayed string to the `proxy.internal` limit for its kind
  (`RelayCut`), never past `RelayLimits.TEXT`, the 4,096 characters the agent cuts every string to, which a setting
  of 0 gives too (`RelayFieldLimits.of`), since a hostile agent doesn't cut, and with no limit the held feed alone
  could reach a gibibyte, a thousand entries of a 1 MiB string each. What a copy holds, its header, settings, feed,
  and rows, counts against `RelayLimits.MAX_COPY_BYTES` (64 MiB) as `RelayFootprint` estimates its memory: each held
  string at its characters, two bytes each past Latin-1, and an allowance for each object the proxy makes to hold it,
  about two thirds of its measured heap, so the heap held stays under 1.6 times the estimate whatever the agent sends;
  counted at its wire size, as it once was, a hostile agent's tiny rows held 40 times the budget. Re-measure the
  allowances when a held view gains an object (`RelayFootprint`'s KDoc says how), and count what's held, never what
  was sent. A row past the budget is dropped, as is one whose path the proxy refuses (`RelayDecoder.pathOf`, as past
  `maxPathLength`), and so are the feed's oldest entries, checked whenever the feed changes, and the copy marked
  `truncated`, which its page says, with why (`RelayCopy.Partial`, `RelayPageHtml.noticeOf`), never the stream ended,
  which would have the agent send its whole state again, and again. The feed, which the agent's changes index from the
  newest, each its new lines over the run of the last feed it keeps (`tail_from` and `tail_count`, whose 0, as an older
  agent sends, keeps the rest), is held as the start of the agent's, whose whole length the copy counts, so a change
  keeping entries it dropped still applies, bounded by its own caps too (`RelayLimits.FEED` entries, the agent's
  `RelayCodec.MAX_FEED`, of at most `RelayLimits.ENTRY_PATHS`, the agent's `AgentActivityLog.MAX_SAMPLE_PATHS`, paths
  each). An honest agent at the defaults, 20,000 paths of 20 scrapes and a full feed, takes about 50 MiB of the 64. A
  full state is built beside the
  one shown and shares the copy's budget: it takes only what the shown state leaves, and when it needs more, the copy
  lets go of the shown state and shows the new one in part until its `end` (`RelayCopy.letGoOfShown`), its page saying
  the agent is sending it again (`RESENDING`), not that it's larger than the proxy keeps, so an agent that never ends a
  full state can't hold two, and an honest re-send shows in part only until it ends. Every copy, connected or not, also
  counts against one total, `proxy.dashboard.agentScreensMaxMBytes` (96 MiB, positive, about 1.6 times it in heap),
  which `AgentRelayRegistry` reads from the copies themselves, under its lock, as each update applies (`heldBytes`),
  so a dropped copy's bytes leave the total, with no count to keep in step. A copy past what it leaves has the registry
  let go of disconnected launches' copies (`spareCopies`: those nobody watches, then the watched, each the longest idle
  first), whose pages say so (`Page.released`, `RelayPageHtml.RELEASED`), never a connected, watched one's, and is then
  held `truncated`, its page saying the proxy's room is full (`TOTAL_FULL`, `RelayPageHtml.ROOM_FULL`); only a copy's
  header and settings, a message's worth each, are held past it, as past a copy's own budget. What the copies hold,
  `AgentRelayRegistry.heldBytes`, is the `proxy_agent_screens_bytes` gauge, and the total
  `proxy_agent_screens_max_bytes` (`Proxy.agentScreensMaxBytes`), both 0 with agent screens off. Pages are at
  `<base>/agent-dashboard/<launch>/` (`RelayPages`), never under `<base>/agents/`, and the screens page lists them
  through its agent list route (`ScreensHtml.AGENT_LIST_SEGMENT`), which names the gone agents' launches the registry
  still keeps too (`connected` false), so a page keeps a gone agent's tab, down, until the registry drops its launch or
  a connected agent of its name and identity has a tab, never removing a shown one (`screens.js`'s `departed`). Those
  two, as they are, are an agent's `namesake`, whose gone tab a new launch takes over; never compare aliases there,
  since `web.1` and `web_1` share one and `京都` has none. A link names an
  agent's tab by the id its agent's name gives (`Screen.aliasOf`, carried as `alias` / `data-alias`), as a listed
  screen's by its own, since the tab's own id holds the launch ID. Every demo turns `agentScreens` on, its hand-listed
  agent screens left commented out,
  but for the network standby's, which keeps them, as it shows only the agents that failed over to it. Watching is an
  open socket: a screens-page frame that is hidden, or in All far from the view, closes its socket, so only shown agent
  tabs hold a session (`proxy.dashboard.maxSessions`). A relay failure never ends the agent's connection.
- **Dashboard**: Ktor + htmx (in the JAR, no CDN) on its own port, fed by the `ProxyEvent` bus; see `proxy/dashboard/`.
  What a dashboard shares, its server, login, guards, versioned assets, sessions, and push loop, is
  `common/dashboard/DashboardServer`, which serves a `DashboardSite`: the proxy's is in `ProxyDashboardService`, and the
  agent's (`agent.dashboard`, off by default) in `agent/dashboard/AgentDashboardService`, which reads the agent's
  connection, path registration failures, filters, discovery, and each path's recent scrapes (`AgentScrapeHistory`,
  filled by `AgentHttpService.fetchScrapeUrl`) through `AgentSnapshot`, serves the agent's own Scrape now
  (`AgentScrapeNow`), and shows an Activity feed (`AgentActivityLog`, recorded where the agent logs each event at WARN
  or INFO, never a DEBUG repeat, and whose changes wake the push loop). `DashboardPage` and
  `DashboardCss` are the page and stylesheet both render with, `dashboard.js` their script (`DashboardScript` is its
  Kotlin side: the per-page config and the message key), and `RowFilter` and `TableText` the filtered
  tables of both Activity views and the proxy's Paths view.
  The scripts are files, `bar.js` (the theme button and live region, and, as `window.dashboardBar`, what the page
  scripts share: `say`, `showTheme`, `typingIn`, to which a checkbox isn't typing, `request` and `sessionEnded`, a
  request with htmx's header and the 401 that reloads to the login page, and `giveUpAfter` and `isUp`, a request's time
  limit and whether its answer is a server's that's up, not a reverse proxy's for one that isn't), `screens.js` (the
  screens page's, reading `cfg.frameWidth`), and `dashboard.js` (the proxy's, the agent's, and a relayed agent's pages,
  reading `cfg.subject`, `cfg.home`, `cfg.layouts`, `cfg.defaultLayout`, and `cfg.selectionSegment`); every page with
  the bar loads `bar.js`, then its own script, both deferred from its head (`DashboardPage.dashboardHead`), which htmx 4
  cuts from a back or forward's refetched page before it runs the scripts it swaps into `<body>`, so each runs once per
  page load, with no guard against a second run (`bar.js` names the theme button a restore brings on `htmx:after:swap`).
  Never move them into `<body>`, where each back or forward would run them again and stack their listeners. They
  sit in `src/main/resources/io/prometheus/dashboard/`, which `DashboardAssets` serves from `assets/app/<version>/`
  (`DashboardServer.assetRoutes`): `VERSION` is the first 12 hex digits of a SHA-256 over each file's name, length, and
  bytes, so an edit changes the URL and the year-long cache, `immutable` so a reload doesn't revalidate it, never holds
  a stale script, and `pageScripts` renders a page's tags, `bar.js`'s and then its own with the page's `data-config`.
  Every versioned asset, these, htmx's, and the brand icons, is a `StaticAsset`, read and gzipped once, never per
  request, since the port may have no login: `respondAsset` sends the gzip to a client whose `Accept-Encoding` allows
  it, with `Vary: Accept-Encoding`, and keeps off the server's `Compression` plugin, which compresses the pages.
  A constant a script relies on (an id, a size) stays in Kotlin, and `DashboardScriptContractTest` pins each to the
  snippet its file spells it in. `make js-check` (CI's `build` job, and `ci-build`) runs `node --check` on each file,
  since nothing else parses them before a browser does; a new script goes in `DashboardAssets.FILES`.
  With `proxy.dashboard.agentScreens` on, the proxy's site also serves each relayed agent's dashboard at
  `<base>/agent-dashboard/<launch>` (`RelayPages`), drawn from `AgentRelayRegistry` with the agent's renderers
  (`AgentDashboardHtml`, given the proxy's base as `homeBase`, which the assets and Log out are at), behind the proxy's
  login and `pageGuard`, and with a Scrape now of its own limits (`ScrapeNowLimits`: four at once for each launch, a
  `group`, and a cooldown by launch and path), shown only while the agent's and the proxy's `scrapeNowEnabled` are both
  on. A session's view is a `ProxyPageView`, the proxy's own `ProxyView` or a relayed page's `RelayView`, whose launch
  comes from the socket's route, never its query (`DashboardServer`'s `routeParameters`); a relayed page's frames come
  from the registry's version of the agent's page, so the proxy's pushes redraw none whose agent sent nothing, an
  agent's change pushes to its own pages alone (`targetedChanges`), and the open sockets per launch are its viewers
  (`viewsChanged`). A page drawn before the agent's
  state comes, the usual first draw, since a connected agent's state is kept only while a page of it is open, is
  `RelayPageHtml`'s waiting page, which holds every region the view's frames fill.
  A client's address, for the limit on wrong logins, the log's lines for logins and Log out, the throttle on refused
  Origin and Host notices, the WARN for a page past `maxSessions`, and Scrape now's record and log line, comes from
  `DashboardServer.clientAddress` alone (`TrustedProxies`, from `<role>.dashboard.trustedProxies`), which reads
  `X-Forwarded-For` only from a listed peer, never `Forwarded`; don't read `request.origin` for one, or install Ktor's
  `XForwardedHeaders`, which believes the header from any peer and lets a guesser pick a fresh address.
  The Links column's brand icons (`LinkIcon`) come from the Simple Icons WebJar, of which the build's
  `extractDashboardIcons` copies only the SVGs `LinkIcon` names into the main resources, so the 7.5 MB WebJar stays off
  the runtime classpath and out of the POM and the fat JARs; a new icon needs its slug in `configureDashboardIcons` too.
  htmx's two files are copied out of its WebJar the same way (`extractDashboardHtmx`): as a dependency, it shared the
  class path of an app that serves another version of that WebJar, and one of the two lost its scripts.
  The proxy's screens page, `/screens` (`ProxyDashboardService.SCREENS_PATH`), served while `proxy.dashboard.screens`
  (checked at startup by `Screen.parseAll`) lists any or agent screens are on (`ProxyOptions.hasScreensPage`), is a page
  of its own outside the base path, which a login may return to (`DashboardSite.outsidePages`), to which the port's
  root redirects, before any login (`DashboardSite.home`, `DashboardServer.isRootRedirect`), and to which a login with
  no page to return to goes, as after Log out (`DashboardServer.safeNext`): `ScreensHtml` (its
  ids), `ScreensCss`, and `ScreensScript` (its frame size and the `data-config` its script reads). Its script,
  `screens.js`, loads after the theme button's, `bar.js`, which the dashboards share, and shows, hides, and sizes
  frames, and never moves one in the page, which would reload it. With screens listed or agent screens on,
  `framingEnabled = false` is `Framing.SAME_ORIGIN` (`frame-ancestors 'self'`), so the page can frame its own dashboard,
  and the session cookie goes at each outside page as well as the base path (`DashboardServer.cookiePaths`), never at
  `/` but for a root mount, which would send the token to every app on the host and leave a rollback to 4.7.0 reading a
  dead root cookie.

Two load-bearing constraint sets live in `.claude/rules/` (Claude Code loads them when you touch the matching files; other agents should read them first): `dashboard-constraints.md` (dashboard live-region, contrast, and agent-label invariants) and `shadow-jar.md` (fat-JAR service-file merging).

## Configuration

Uses Typesafe Config (HOCON). Precedence: CLI args → env vars → config file → built-in defaults. Reference schema: `config/config.conf`. Example configs in `examples/`.

A config URL is opened through `ConfigUrlHandler` (`BaseOptions.readConfig`), which sends its user info as Basic auth
and bounds the fetch: 10 seconds to connect, 30 a read, 16 MiB, and a minute in all, the limits the configuration page
gives. The fetch, which connects and reads the whole body into memory, runs on a daemon thread of its `fetches` pool,
and the caller waits for it a minute at most, then disconnects it on another and throws the timeout, leaving it behind.
Keep the caller off the socket: the JDK's read of a chunked body loops, holding the stream's lock, for as long as the
server sends its framing, a byte at a time if it likes, and the disconnect waits on that lock, so neither a deadline
checked between reads nor a watchdog that disconnects can end it. Never hand `ConfigFactory.parseURL` a URL with the
JDK's own handler, which sends neither and can wait forever; an `include` in the config still goes through it, as the
page says. A 3xx response the fetch reads, a redirect the JDK didn't follow, as it follows none to another scheme, fails
the load (`failIfRedirected`), since Typesafe would read its body as an empty config and start on defaults. Its `urlOf`
parses the URL with the `URL` class, and its user info from `URL.userInfo`: `URI` finds no host, and so no user info, in
a host with an underscore, a Compose service's name, which a config URL can name. Every message naming a config URL
names it as `ConfigUrlHandler.shownUrl` shows it, masked from its `://` to its last `@` whatever a parse makes of it,
and `readConfig` puts a failure's messages, its log line's and the `ConfigLoadException`'s, through `shownText`, which
masks that part wherever it follows a `://`, as the JDK's and Typesafe's messages write the URL: with a `/`, `?`, `#`,
`\`, or space left unencoded in a password, its start can read as a host, which `sanitizeUrl` shows, and a URL in text
ends at a space. `urlOf` words a `URISyntaxException` and a `MalformedURLException` itself, leaving each out, since the
first quotes the URL whole and the second what it took for a port, part of the password. A load that fails logs its last
cause (`shownRootCause`), since Typesafe wraps all but a 404 as "Cannot load config from URL", so the timeout has no
cause. Both shipped Logback configs keep `sun.net.www.protocol.http.HttpURLConnection` at INFO (`LogbackConfigTest`): at
FINE it logs each request's headers, the `Authorization` header among them, which `LevelChangePropagator` and the
launchers' bridge pass on with the root at DEBUG. They also keep two of gRPC's loggers at ERROR, whose WARNs come with a
stack trace each time and with no throttle: `io.grpc.internal.ManagedChannelImpl`, at each try while a name doesn't
resolve, and `io.grpc.netty.NettyServerStream`, for each message too large. An app that embeds the agent sets the first
itself, as the demos do, and needs the `LevelChangePropagator` for it, since gRPC logs that through java.util.logging,
which only the launchers and Spring Boot bridge to Logback.

A target's URL is shown through `Utils.sanitizeUrl`, which masks the login `UrlLogin.find` finds, unencoded characters
and all, and never a host: a login that could be one is shown, as the docs say. Ktor gets a target's URL, and one a
redirect names, without the login (`AgentHttpService.dropLogin`), since it quotes the URL in its exceptions and TRACE
lines, and sends an HTTP proxy the whole of it; the login goes as a header, from the client's `ClientKey`. Its messages
still quote a URL it can't read as it's written, or just the part of the login it took for a host, so a failed fetch's
goes out through `UrlLogin.withoutLogin`, given the target's URL, on its way to the log and the proxy.

A config's includes are read by `LoggingIncluder`, given to every parse of a file or URL, which has Typesafe read each
and logs a plain one it leaves out, at WARN when it's there but can't be read and at INFO when it isn't there; Typesafe
says nothing of either. It reads a plain one as a required one, to learn why it fails, and only once, since a server's
second answer could hide the first's failure. A load that failed must still fail, so it throws what Typesafe doesn't
skip (`isSkipped`): the failure of an include the included file requires, or an answer that breaks off. It has a name
with no extension read once in each syntax, through the include's options, never as `other.properties`, a name whose
file Typesafe reads as HOCON. Hand Typesafe a config or included file by its absolute path (`parseConfigFile`,
`includeFile`): it finds a file's plain includes in its parent directory, which a `File` of a bare name has none of, so
it skipped them.

The `ConfigVals` class is auto-generated from the HOCON schema using tscfg (`make tsconfig`). The build also copies
`config/config.conf` into the jar as `io/prometheus/common/settings-schema.conf` (`configureSettingsSchema`), from which
`SettingsSchema` warns at startup, in `BaseOptions.loadConfig()` before `ConfigVals` reads the config, about each key of
the process's own section (`agent` or `proxy`) the schema doesn't declare, naming the nearest setting; a key the schema
declares with another shape is left to `ConfigVals`, which rejects it. `ConfigFileKeysTest` checks the repository's
configs and docs with the same comparison. The Ktor plugin warns the same way about a key of its
`prometheus-proxy.agent` section it doesn't read (`FileSettings.unknownKeys`). `EmbeddedAgentConfig` reads the schema
too: `toString()` shows the value of a key it doesn't declare only as set or not, and an empty string for a setting it
declares as a list is an empty list (`withEmptyLists`), which is what Spring Boot makes of a YAML file's `[]`.

JCommander's messages quote the argument they stop at, a token among them, so a failure to parse goes out only as
`CommandLineError` words it, with no exception beside it. Don't have the options take `--option=value` with
JCommander's `separators`: it then splits an option's value that begins as an option does, such as a token that starts
with `-n` and has an `=` in it, which works after a space (`CommandLineErrorTest`).

`AgentOptions` and `ProxyOptions` resolve each option through `BaseOptions`' `resolveIntOption` /
`resolveLongOption` / `resolveStringOption` (where -1 or an empty string marks a CLI value as unset) and
`resolveBooleanOption` (which checks whether the flag was given); resolve a new option the same way, inside the
per-section `assign*` function it belongs to.

## Build Version

`group` and `version` live in `gradle.properties` (single source of truth). The version can be overridden on the command line for CI snapshot publishing:

```bash
./gradlew build -PoverrideVersion=4.0.1-SNAPSHOT
```

`-PoverrideVersion` keeps its `override` prefix because it intentionally only applies when supplied (so the `gradle.properties` default is never accidentally cleared).

`BuildConfig.APP_RELEASE_DATE` and `BuildConfig.BUILD_TIME` are the time of the commit the build is from (`git log -1 --format=%ct`, read by a `ValueSource`; the current time without git), and are not overridable. Every build of a commit therefore makes the same `BuildConfig`, so main isn't recompiled on each Gradle invocation, the configuration cache is reused, and compiled classes and test results can come from the build cache; a release shows the release commit's date. Stamped with the current time, as they once were, they defeated all three.

Releases are signed as the maintainer's other projects sign them: the publish targets export the key
`GPG_SIGNING_KEY_ID` names, which has gpg ask for its passphrase in the terminal, and give it to Gradle in memory
(`GPG_ENV`), with the passphrase from the keychain entry `gradle-signing-password`; each published project signs only
when given the key (`signingInMemoryKey`). Keep it that way: the maintainer chose it over gpg signing for the build
(#716, #740). `_check-gpg-env` fails unless `GPG_SIGNING_KEY_ID` names the release key (`RELEASE_KEY_FINGERPRINT`, the
one the security guide gives) and no other.

Releases follow `docs/RELEASE.md`: after the version bump and changelogs are merged to `develop`, `make release`
publishes to Maven Central and Docker Hub, gated by `make release-check` (clean, up-to-date `develop`, which `master`
can fast-forward to, on which every check, and each CI job `RELEASE_REQUIRED_JOBS` lists, passed; both changelogs'
sections for the version dated the day it runs (`_check-changelogs`), so the last change before `make release` dates
them; the version, and not the previous one, in every bumped file (`_check-version-files`); every demo's
`NEEDS_RELEASE_AFTER` below the version (`_check-demos-pull-release`); the Rust agent's version, which the docs have
users add, on crates.io and tagged, and the agent unchanged since (`_check-rust-crate`); the Go agent tagged, and
unchanged since (`_check-go-agent`); not already published). It keeps the commit it passed in git's directory, and the
targets that publish from the checkout, `publish-maven-central`, `docker-push`, `release-tag`, and `release-sums`, which
`github-release` runs, fail on any other, or on a changed tree (`_check-release-commit`), since the tests run for long
in between and a stopped release is finished later. A new target that publishes from it has to run the check as its
recipe's first line, as they do, not as a prerequisite, which make runs once for all the targets it's given
(`ReleaseCommitTest`).
`RELEASE_VERSION_FILES` in the `Makefile` mirrors step 2's list of hard-coded version literals, as the
publishing-release skill's list does; keep the three in step (`ReleaseCheckTest` compares the files they name, and fails
on a file off the list, but the changelogs' and the reviews' history, that gives the release where a bump changes it). A
demo's `NEEDS_RELEASE_AFTER` isn't one: it's the newest release that lacks what the demo shows, and `make up` runs the
release the docs give only once it's later and its images are on Docker Hub (`published`, in `bin/demo-lib.sh`, for
every demo but the Kubernetes one, whose clusters pull the images, so its `cmd_up` asks Docker Hub alone), building from
the checkout until then, so neither a bump nor a release changes it (`DemoReleaseGateTest`). One older than the last
release without a series the demo or its page names fails `DashboardMetricNamesTest`, which dates each series by the
oldest section of `CHANGELOG.md` that names it, and so fails until the changelog names a new one.

`make release` ends by pushing the release tag (`make release-tag`), which the docs' `git clone --branch` commands check
out, creating the GitHub release on it with the JARs the Quick Start downloads, the images' digests, a `SHA256SUMS` of
them signed with the release key (`make release-sums`), and `RELEASE_NOTES.md`'s section as its notes (`make
github-release`, which finishes a draft a stopped run left and only checks a published release, as releases are
immutable), fast-forwarding `master` to the release (`make release-promote`), and deploying the docs
site from `master` (`make gh-docs`, a `workflow_dispatch` of `docs.yml`), the only run that deploys it: a push to
`develop` or `master` builds the site and the KDocs as a check, without deploying, so the live site describes the last
release until the next one, docs changes merged in between included (`CiHygieneTest` pins this). A demo points its
reader only to its page on the site (`PAGE_URL`), which describes the release its `make up` runs, never to a Markdown
file, which isn't readable without a viewer (`DemoTourTablesTest`). `make gh-docs` by hand deploys `master`, the last
release and any hotfix since. `make site-version` prints the version the site shows as its image tag and Maven
coordinate, the one step 2 bumps, which `bin/docker-*.sh` and the demos run once Docker Hub has it; not
`gradle.properties`, which can hold a `-SNAPSHOT` (`SiteVersionTest`). CI's `docs-site` job (`make build-site`) builds
the site on every pull request; it's named so as not to share a name with the `build` check the branch protection
requires.

## Testing

- **Coverage**: kotlinx-kover. HTML report: `./gradlew koverHtmlReport`. XML report (CI): `./gradlew koverXmlReport`. Console summary: `./gradlew koverLog` (also runs after `koverXmlReport` / `koverVerify` via `onCheck = true`). Generated gRPC stubs, `BuildConfig`, and `ConfigVals` are excluded from report statistics (configured in `build.gradle.kts` `configureCoverage()`). `koverVerify` enforces the total line and branch floors; `koverVerifyPerClass` (the `perClass` report variant) enforces a per-class line floor that skips compiler-generated lambda classes and the `Proxy`/`Agent` entry points, so a new class needs its own tests. Both floors run in one invocation (`./gradlew koverVerify koverVerifyPerClass`, as in CI and `make coverage-verify`); keep Kover at 0.9.10 or later, since 0.9.9 leaked one report variant's filters into another built in the same run.
- **JVMs**: main code compiles for Java 17 (`jvm` in `libs.versions.toml`), the floor the published artifact supports, and at Kotlin API version 2.2 (`apiVersion` in `configureKotlin`), the `kotlin-stdlib` the oldest supported Spring Boot pins under the agent: at its own API version, Kotlin 2.5 compiles suspend calls to stdlib classes 2.2 lacks, and `oldestSpringBootTest` fails; the `Test` tasks run on a Java 25 launcher (`testJvm`), the runtime the Docker images ship. The images copy the JRE out of `eclipse-temurin:25-jre-noble` onto `gcr.io/distroless/base-nossl-debian13` (glibc, no shell or package manager), so the required `image-scan` check sees only a few Debian packages; a step that needs a shell goes in the Temurin stage. Keep the `-noble` tag: the images also copy its C.UTF-8 locale, which has to load under Debian 13's glibc (`ContainersPackagingTest` checks the JVM's encodings). The foojay resolver provisions either toolchain when it isn't installed.

### Test Structure

Integration tests in `src/test/kotlin/io/prometheus/harness/`:
- `InProcessTest*` — uses gRPC in-process server (no network I/O, faster)
- `NettyTest*` — tests over actual network transport
- `TlsNoMutualAuthTest` / `TlsWithMutualAuthTest` — TLS communication tests
- `support/HarnessSetup.kt` — base class that sets up proxy+agent in test mode; it clears the default registry before each spec and has common-utils' `SystemMetrics` forget it (`SystemMetrics.forget`), so every spec's proxy and agent serve the JVM metric groups

`docs/AGENT_PROTOCOL.md` is what an agent in any language must do, and `AgentConformanceTest` checks one against a real
proxy: the JVM's agent, or with `-PconformanceAgent=<program>` a program wrapping another, whose arguments and
environment that document gives. A change to what the proxy expects of an agent changes both; `AgentProtocolDocTest` and
`WebsiteConfigKeysTest` fail on a retryable cause, limit, or default the document gives that the code doesn't. The
suite's cases see an agent only as the proxy and Prometheus do, and wait long enough for one at the default timings, so
don't reach into the JVM agent from one, or shorten a wait to suit it.

A run of every spec splits them between two Test tasks Gradle runs at once, each in its own JVM
(`configureTestPartitions` in `build.gradle.kts`): `harnessTest`, the `harness/` specs, which bind fixed ports and so run
one at a time, and `unitTest`, the rest; `test` only depends on both. A spec that starts a proxy and agent through
`HarnessSetup` or `TestUtils`, or binds a `HARNESS_*` port, goes in `harness/` (`TestPortsTest` checks). A run with
`--tests` (or `--tests=`) or `-x test` isn't split: `test` runs what it names in one JVM. Either partition can still be
run on its own, filtered or not (`./gradlew unitTest --tests …`). A harness profile's heap (`-PharnessConfig`) goes to
the harness JVM alone; `unitTest` keeps 1g. To recompute coverage from the last run without rerunning it, exclude both
partitions: `./gradlew koverVerify koverVerifyPerClass -x unitTest -x harnessTest`.

Runs in two checkouts, worktrees among them, take turns, since the specs bind fixed ports: each Test task, the
subprojects' too, holds a lock the checkouts share (`TestRunLocks` in `build.gradle.kts`, and Runs in Two Checkouts in
`docs/TESTING.md`), and one that waits prints which run it waits for, so let it wait. The locks go with the Gradle
process that holds them, so never delete their files. Call the service only as the function it is: a cast to
`TestRunLocks` in a task's action fails once a daemon has loaded the script's classes twice, as it can after switching
branches.

Gradle reruns a `Test` task when its classpath changes, not when a file its specs open does, so the files specs read
are its inputs (`testConfigFiles()` and `checkedFiles()` in `build.gradle.kts`, listed in `docs/TESTING.md`'s Test
Inputs): the test configs and certificates for every `Test` task, and the docs, workflows, `Makefile`, demos, sources'
text, and other files the `misc/` specs and `TestPortsTest` read for `unitTest` (and `test`) alone, so an edit to them
reruns `unitTest` but not the harness specs. A new spec that reads a file outside those adds it there.

Every `Test` task, the subprojects' too, runs without the variables `EnvVars`, `EnvironmentSetting`, and
`HttpProxyVariable` name, whether a developer's shell or `.env` sets them, and without those the `Makefile` sets with
`?=` and make's own `MAKEFLAGS`, which would give the specs that run make the branch of a `make release
RELEASE_BRANCH=master`. So a spec needs no guard against them: `configureTestEnvironment` removes them as the task
starts, taking the names from the `Makefile` and the enums' sources, each entry on a line of its own, which
`EnvVarsTest` checks.
Keep it in the task's action: reading a task's environment as it's configured stores all of it in the configuration
cache.

Container tests in `src/test/kotlin/io/prometheus/containers/` — a full Testcontainers suite that builds the proxy and agent images from `etc/docker/*.Dockerfile`, stands them up alongside an `nginx:1.31-alpine` metrics stub and a `prom/prometheus:v3.14.0` container, and verifies the full Prometheus → proxy → agent → endpoint scrape path. Shared container/network/HTTP/PromQL factories live in `support/ContainerTestSupport.kt`; `ls` that directory
for the current spec list.

All container specs require Docker and are gated on `RUN_CONTAINER_TESTS=true` (set automatically by `make container-tests` / `make scaling-tests`). Default `./gradlew test` registers placeholders marked SKIPPED. With it set, the test task builds the fat JARs first, and a run that names only container specs with `--tests` runs three specs at a time (`support/ContainerTestsConfig.kt`, selected in `build.gradle.kts`), so a container spec must keep to its own containers and network and share nothing else in the JVM.

Lincheck concurrency specs (`*LincheckTest`) carry the Kotest `Lincheck` tag (`common/Lincheck.kt`) and take minutes, so the `Test` task's default `kotest.tags` expression (`!Lincheck & !Load`) leaves them out of `./gradlew test` and the CI build; run them with `make lincheck-tests` (`-PkotestTags=Lincheck`) or the manual **Lincheck** workflow (`.github/workflows/lincheck.yml`). Tag any new Lincheck spec the same way. Lincheck records an exception thrown inside an operation as that operation's result, not a failure, so a spec's checks must be reported through its `@Validate` function; and keep MockK out of Lincheck specs: its inline mocking rewrites `Object`'s methods JVM-wide, so later specs in the same JVM fail with `Non-determinism found` (see `docs/TESTING.md`).

The load harness, `LoadHarnessTest` in `src/test/kotlin/io/prometheus/load/`, carries the Kotest `Load` tag
(`common/Load.kt`), which the default tag expression leaves out as it does `Lincheck`, and runs only with
`make load-tests` (`-PkotestTags=Load`, which builds `proxyJar` first) or the manual **Load Tests** workflow
(`.github/workflows/load-tests.yml`), never in CI or `make all-tests`. It runs the shipped proxy JAR in a process of its
own, every limit at its default, and agent farms (`support/AgentFarm.kt`), JVMs of up to 250 embedded agents each
started with `embeddedAgent { }`, or with `LOAD_AGENT=go` or `rust` programs of as many Go or Rust agents
(`go/internal/loadfarm`, `rust/internal/loadfarm`), driven over their stdin (`FarmCommand`), and drives scrapes at the
proxy open-loop, latency measured from each scrape's due time, through nine scenarios that each fail on the gates they
break (`Slo`): the fleet ladder, the ceiling ramp, overload and recovery, a churn soak, the fleet's teardown, dense
agents, payload sizes, an agent's concurrency, and no leaks. `LOAD_PROFILE` (smoke, small, medium, large) sets their
size. The `Makefile`'s `LOAD_VARS` lists the variables `LoadProfile.fromEnvironment` reads, and `make load-tests`
refuses any other `LOAD_` variable on its command line (`_check-load-vars`), so a new one goes in both
(`LoadProfileTest`). Each run writes `report.md` and `results.json` under `build/reports/load/`. The fleet's and dense
agents' paths are in-process sources unless `LOAD_TARGETS=http`: an agent opens a connection for each scrape of an HTTP
target and closes it first, so on one machine, macOS above all, their TIME_WAITs take every local port at a few hundred
scrapes a second. Its fast specs, untagged, run in `unitTest`, and its ports are `TestPorts`' `LOAD_*`.
`docs/TESTING.md`'s Load Tests section has the scenarios, gates, profiles, and measured numbers.

TLA+ specs in `specs/tla/` model the design rather than test the code: `ProxyRegistry.tla` covers `AgentContextManager`, `AgentContext`'s invalidate and drain, `ProxyPathManager`'s register and remove, `ScrapeRequestManager`, and `Proxy.removeAgentContext`; `AgentFailover.tla` covers `EndpointFailover`. When you change the locking, ordering, or lifecycle of one of those, update the matching action and run `make tla-checks` (about a minute; it fetches the pinned TLA+ tools into `specs/tla/`, git-ignored, and checks their SHA-256), which CI's `tla` job runs on each push to `develop`; it runs `make tla-checks-full`, which adds the slower `ProxyRegistryReconnect.cfg`, instead when a file under `specs/tla/` or the pinned TLA+ tools (`TLA_VERSION`, `TLA_SHA256`) change, as TLC reads nothing else. Run `make tla-checks-full` locally when you change how a reconnect treats a taken-over path. `specs/tla/README.md` lists the properties.

Lean 4 proofs in `specs/lean/` cover these functions for every input: `AgentAuthManager.globMatches` (over UTF-16 code
units, as Kotlin indexes a `String`, it matches as the glob rules say, in at most (|text| + 1)·(|glob| + 1) steps),
`TrustedProxies.clientAddress` (the address is the peer's or one a chain of listed proxies vouches for, and a range
holds only its block), `RelayDiffer`'s `fitCount` and `batches` (every row in a message that fits, in the fewest
messages), the relayed activity feed (`RelayDiffer.activityChange` and `RelayCopy`'s `takeFeed`: the proxy's feed is the
agent's as it last sent it, and no change is refused for its feed), `PathEntries.store` (the waiting index stays exact,
and each identity is charged what its lists hold), `DashboardServer.safeNext` (a login sends a browser only to a page of
the site), `ScrapeDispatch.mergeContentTexts` (a consolidated path's merge loses no text and ends with one `# EOF` line
at most), `AgentAuthManager.pathGlobs` (it refuses a pattern exactly when no path of a form the proxy accepts matches
it, and `AgentIdentity.isAuthorized` lets an identity register exactly what its patterns match), `KeyedThrottle.admit`
(at most `maxPassesPerInterval` passes a window, and twice that, less one, within any interval), `LoginLimiter` (at most
each limit's wrong logins in any window, for logins taken one at a time, but a known address's don't count toward the
overall limit, nor an address's before its entry was last evicted toward its own, and a known address is never refused
for others'), the relayed path rows (`RelayDiffer`'s `full` and `changes`, and `RelayCopy`: the rows the proxy holds
are the agent's, and a missing one marks the copy shown in part), `MetricFilter.filterText` (it keeps whole lines in
order, and a family's lines go together), and `ProxyPathManager`'s counts (`PathCounts` and the registrations' charges to
`PathBytes` match the path map through any registrations, unregistrations, and disconnects, and a registration the path
budgets let through fits them).
Each model, `<Name>/Model.lean`, follows the Kotlin step for step and holds a copy of each function it models and of
each callee whose work it builds in, which `LeanModelTest` fails on when it isn't the source's, so a change to one of
them needs the copy, the model, and the proof brought along: run `make lean-checks`, which needs elan (it installs the
toolchain `specs/lean/lean-toolchain` pins) and which `make all-tests`, and so `make release`, runs, but CI doesn't.
`specs/lean/README.md` has the details.

What embedders get from Maven Central is checked by a Maven build, not a Gradle one: `make consumer-check` (CI's `consumer-check` job, which `RELEASE_REQUIRED_JOBS` lists) publishes to the local Maven repository at a throwaway `-consumer-check-SNAPSHOT` version and builds `etc/consumer-check` against it. It fails unless the website's embedded-agent examples compile, Maven resolves Jackson, every netty-tcnative native, Netty, gRPC, protobuf, kotlin-reflect, and every Prometheus Java client module at the catalog's versions, no WebJar resolves, no Logback resolves (for the agent alone, or with the Ktor plugin or the Spring Boot starter), and no jar carries a `logback.xml`; it resolves and compiles the examples as a project that depends only on the agent. It then runs a Maven app that lists Micrometer 1.16, OkHttp 5, and the oldest protobuf-java the agent takes before the agent (`older-libraries/`), as Maven takes the first version listed, and checks that a Gradle app on an older Ktor gets every module raised, by the agent alone and by the Ktor plugin (`older-ktor/`). So a type a public class exposes goes in `api(...)`, a pin an embedder needs is declared directly (Maven ignores a dependency's BOM imports, and a classifier jar is its own artifact), every module of a library whose modules must match, as gRPC's and Netty's must, is named (the build fails on one that isn't), `protoc` and `kotlinReflect` stay held back in `libs.versions.toml`, so the agent runs on an app's older protobuf-java and kotlin-stdlib, a resource only the fat JARs need goes in `src/shadow/resources`, as `logback.xml` does, and a dependency only they need in `standaloneRuntimeOnly`, as Logback does, which `Utils.setLogLevel` reaches only through `LogbackLevels`, once it has found Logback on the classpath. The fat JARs' launchers (`ProxyLauncher`, `AgentLauncher`) install the java.util.logging bridge (`routeJulToSlf4j`), so gRPC's lines reach Logback; an embedded agent never does, its app's java.util.logging being the app's.

Specs in `src/test/kotlin/io/prometheus/misc/` check the docs and CI against the code, so a change can fail them without touching a test: `TestingGuideTest` fails when a spec isn't named in its package's section of `docs/TESTING.md`, or a subproject's (`ktor-plugin/`, `spring-boot-starter/`) in its subproject's section, or a support file isn't named there at all, so add each new one, and when a `make` target it names isn't in the `Makefile`, a job in `CI_JOBS` isn't named there, or its `make all-tests` entry leaves out a target `all-tests` runs; `WebsiteConfigKeysTest` and `DashboardMetricNamesTest` check the `proxy.`/`agent.` config keys, table defaults (gRPC's own for a setting left to gRPC), and `proxy_*`/`agent_*` series the website names against `config/config.conf`, gRPC, and the exposed metrics, and `DashboardMetricNamesTest` fails a dashboard's or a rule's query that matches two series without aggregating the one side by the labels it matches on, as Prometheus can have two targets for one proxy for a moment; `CliReferenceTest` checks the CLI Reference's options, variables, and anchors against the options classes' `@Parameter`s, the `EnvVars` they read, and the `-D` key each option sets, and the configuration pages' linked rows against the CLI Reference; `ConfigFileKeysTest` fails on a setting in a shipped or test config (`config/test-configs`, `examples`, …), a `-D` key a test passes in a string literal, a key a `setting()` call spells out, or a setting in a docs page's HOCON block (snippet includes resolved), or in HOCON a YAML file or block holds (a
chart's `config`, a ConfigMap's `*.conf`), that `config/config.conf` doesn't declare; `CiHygieneTest` requires a `timeout-minutes` on every workflow job, a digest on every `*_IMAGE` in the `Makefile`, on every third-party `*_IMAGE` in `ContainerTestSupport`, and on every image a demo runs (its Prometheus the `Makefile`'s `PROMETHEUS_IMAGE`), a pinned uv `version` on every `setup-uv` step, a fixed commit for the CRD schemas, a workflow job for each `RELEASE_REQUIRED_JOBS` entry, the same zizmor in `make
zizmor` and its workflow, and the nginx demo's `agent-legacy` at 4.6.0; `PackagesDocTest` requires `docs/packages.md` to
link every public top-level type and function, and only those; and `SiteVersionTest` pins `make site-version`, which the demos' `make up` and `bin/docker-*.sh` read. `make check-rules` runs `etc/promtool`'s unit tests of `grafana/alerts.yml` and of `src/test/kotlin/website/HaPairAlerts.yml`, the forms of two of its rules for a high-availability pair, which the Running in Production page shows: change the two files together, and give a changed rule a case that fires and one that stays quiet.

Unit tests in `src/test/kotlin/io/prometheus/{agent,proxy,common}/`. Shared test constants live in `src/test/kotlin/io/prometheus/common/TestPorts.kt` (`TestPorts` object) — canonical proxy/agent/Prometheus/nginx port numbers used across the unit, harness, and container suites; reference these instead of hard-coding port literals in new tests. The constants that equal a product default (8080, 8082, 50051, …) are for asserting those defaults and for ports inside containers; never bind one on the host, since a proxy, agent, or Prometheus already running on the machine holds it. Each harness spec's dedicated ports live there too — `TestUtils.startProxy` / `startAgent` bind the `HARNESS_*` ones unless a spec passes its own — and `TestPortsTest` fails on a duplicate, on a port of 32768 or above (the OS's ephemeral range, where another test's outgoing connection can hold it), or on a port a demo publishes on the host (a `demos/*/docker/compose.yml` port, a kind `hostPort`, or a `demo.sh` port default; the product-default constants are exempt, by name), so give a new spec its own entries below that, and move a spec's port rather than a demo's. A subproject's test can't use `TestPorts`, so it spells out its port constants (`*_PORT = <n>`), each of which must be a `TestPorts` port no root test source uses (`STARTER_PROXY_*`, `KTOR_PLUGIN_*`).

`EnvVars.getEnv()` reads `java.lang.System.getenv()`, which can't be set in-process, so its parse-and-throw branches aren't reachable by setting an env var in a test. The numeric/boolean parsing is therefore extracted into `internal` companion helpers (`parseBooleanStrict` / `parseIntStrict` / `parseLongStrict`) that the tests call directly. When adding a new typed `getEnv` overload, follow this pattern so the invalid-value path stays testable. The two variables a blank value leaves unset, `PROXY_HOSTNAME` and `DASHBOARD_USERNAME`, say so on their entries (`blankIsUnset`), and every reader of them goes through the `internal` `valueIn(env)`, given `System::getenv` or a test's lookup, never `System.getenv` and its own blank check. A variable whose name ends in `_PORT` is read as unset the same way when it holds a Service's address: Kubernetes sets `METRICS_PORT=tcp://…` in every pod of a namespace with a Service named `metrics`. So give a new port's variable such a name.

## Code Style

Formatting is pinned in `.editorconfig` and enforced by kotlinter + detekt (`config/detekt/detekt.yml`) — don't
restate those rules here. Beyond them: mimic existing code patterns in nearby files.
