---
name: verify
description: Use when verifying a prometheus-proxy change by running it — builds the proxy and the JVM, Go, and Rust agents, runs them against each other on spare ports, and reads what the proxy serves.
---

# Verify a Change by Running It

A scrape through a real proxy and agent is the surface. The Go and Rust agents are libraries, so run their conformance
programs, which use only their public API.

## Build

```bash
OUT=$(mktemp -d)
./gradlew -q agentJar proxyJar && cp build/libs/prometheus-{agent,proxy}.jar "$OUT"
(cd go && go build -o "$OUT/go-agent" ./internal/conformance)
(cd rust && cargo build -q --release --target-dir "$OUT/target" -p conformance)
cp "$OUT/target/release/conformance" "$OUT/rust-agent"
```

Build the base commit's agents too (`git worktree` needs the user's OK; a `git archive` into `$OUT` doesn't), since a
before and after says more than an after.

## Run

```bash
cd "$OUT" && echo 'up 1' > up.txt
echo 'agent.pathConfigs: [ { name: "a", path: "jvm-0", url: "http://localhost:18094/go-0" } ]' > jvm.conf
java -jar prometheus-proxy.jar --port 18094 --agent_port 15063 -Dproxy.service.discovery.enabled=true > proxy.log 2>&1 &
PROMETHEUS_PROXY=127.0.0.1:15063 ./go-agent --name go --path go-0=up.txt > go.log 2>&1 &
PROMETHEUS_PROXY=127.0.0.1:15063 ./rust-agent --name rust --path rust-0=up.txt > rust.log 2>&1 &
java -jar prometheus-agent.jar --name jvm --proxy 127.0.0.1:15063 --config jvm.conf > jvm.log 2>&1 &
curl -s localhost:18094/go-0         # A scrape
curl -s localhost:18094/discovery    # Every path the proxy serves, and its agent
```

`--path` repeats. The JVM agent scrapes a URL for each path, here the Go agent's path through the proxy.

## Flows Worth Driving

- Many paths over a slow link: put a TCP relay that delays each direction 20 ms between agent and proxy.
- The proxy killed, or an agent sent SIGTERM, while paths are being registered.
- A path limit (`-Dproxy.internal.maxPathsPerAgent=40`), and an edit of a discovery file at that limit.
- A second agent that takes the first's paths, then leaves.
- nginx in between (`nginx:1.31-alpine`), with the transport filter off on both sides (`--tf-disabled`).

## Gotchas

- 8080, 8082, 8092, 50051, and the demos' ports may be in use: take ports of your own, and check `TestPorts.kt`, as the
  user may be running the tests.
- In nginx, give the host's IPv4 address, not `host.docker.internal`, which can resolve to two addresses, one
  unreachable, and then fails every call at once with a 502.
- Two dozen agents starting at once overflow macOS's listen backlog of 128, which looks like an agent failing.
- An agent's attempts are 3 seconds apart, counted from the start of the last.
- Stop what you started by its PID, never by a pattern.
