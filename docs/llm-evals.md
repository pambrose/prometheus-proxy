# Coding-Agent Evals

The `prometheus-proxy` skill in `plugins/prometheus-proxy` helps a user's coding agent build apps and deployments with
Prometheus Proxy. The evals in `plugins/prometheus-proxy/evals/` measure whether it does. Each case gives a coding agent
(Claude Code) a task a user would, such as embedding the agent in a Ktor app, and checks what it wrote. Every case runs
twice: with the plugin, and without it, as a baseline. The difference between the two is what the skill contributes.
Without the plugin the coding agent still has the web (`WebFetch` and `WebSearch`), so the baseline is a coding agent
that can read the docs site, not one that knows nothing.

The suite costs money and is not deterministic, so CI doesn't run it, nor does `make all-tests`. Run it by hand after
each release (step 10 of `docs/RELEASE.md`), after a change to the skill, to a docs page the skill links to, or to a
snippet it copies, and when a new model comes out. It uses Claude Code's `claude plugin eval`, which
[its docs](https://code.claude.com/docs/en/plugin-evals.md) describe.

## Running It

```bash
make llm-evals                          # every case, 3 runs each, with and without the plugin
make llm-evals CASE=scrape-config RUNS=1 MODEL=haiku   # one case, one run, a cheaper model
```

The recipe runs `claude plugin eval` on `plugins/prometheus-proxy` with `--keep-temp`, `--threshold 0`, and
`--no-publish`. Each run gets `Read`, `Glob`, `Grep`, `Write`, `Edit`, `Skill`, `WebFetch`, and `WebSearch`, and no
`Bash`, so a run can't build anything, and each is capped at 40 turns and 900 seconds. `--threshold 0` keeps the command
from failing on a low score, since the score is what you're reading. These variables set the rest:

| Variable | Sets | Default |
|---|---|---|
| `CASE` | The one case to run (`--case`) | All eight |
| `RUNS` | Runs per case in each arm (`--runs`) | The tool's, 3 |
| `MODEL` | The model the coding agent uses (`--model`) | Your Claude Code default |
| `JUDGE_MODEL` | The model that judges the `llm` graders (`--judge-model`) | The tool's |
| `MAX_COST` | A ceiling in US dollars on the pass (`--max-cost-usd`) | None |
| `JOBS` | Runs in parallel (`-j`) | The tool's |
| `ABLATION` | `none` runs only the with-plugin arm, halving the cost (`--ablation`) | Both arms |
| `PUBLISH` | Anything, to publish the results (leaves out `--no-publish`) | Not published |

### Cost and Time

Every run and every judge call is a model call on your account, counted against your plan's usage or your API bill. A
full pass is 8 cases × 3 runs × 2 arms, 48 runs, plus the judges' calls. One run of `scrape-config` on Haiku cost about
$0.004. The first full pass, on the default model, cost $13.23 at list price and took 17 minutes at `JOBS=4`; the
Results section below has it. Set `MAX_COST` to cap what a pass spends: a run whose judges the ceiling skips fails,
rather than passing on its free graders alone. Use `CASE`, `RUNS=1`, and `ABLATION=none` while you're working on one
case.

### Where Results Go

`plugins/prometheus-proxy/evals/results/<timestamp>/` holds `aggregate-result.json` and `report.html`, the score of
each case in each arm. It's git-ignored.

`--keep-temp` keeps each run's directory, with what the coding agent wrote, in the OS's temp directory (for example
`/private/tmp/e-XXXXXX` on macOS). The harness seals them: the run's directory is read-only, and its `sealed`
directory, which holds the coding agent's files, is mode 000. `make llm-evals-check` opens them for its copy. To look
yourself, run `chmod 700 <run> <run>/sealed`, and then read the files under `<run>/sealed/home/cwd`. Never run anything
inside a kept run, as the harness warns: it's what a coding agent wrote with a model's judgment, not yours. The OS
clears its temp directory in time, so run `make llm-evals-check` while the pass is fresh.

## Checking It

```bash
make llm-evals-check                       # the newest pass
make llm-evals-check RESULTS=plugins/prometheus-proxy/evals/results/<timestamp>
```

The graders read what a coding agent wrote, and a model's reading misses what a compiler or a linter catches.
`make llm-evals-check` (which runs `./gradlew llmEvalsCheck` with the `Makefile`'s pinned images, so run it through
`make`, and needs `mvn` and Docker) runs those tools on each kept run. It needs the release's git tag in the checkout
(`git fetch --tags`) and the release published to Maven Central:

- It copies the run's files to `build/llm-evals/<timestamp>/<case>/<arm>-<run>/`, where the arm is `with` or `without`,
  as in `with-1/` and `without-1/`.
- For the three JVM cases, it compiles the run's `src/main` sources in `etc/llm-evals/pom.xml` against the release
  `plugin.json` names, from Maven Central, with the Ktor, Spring Boot, or plain-Java setup the case calls for.
- It checks the run's settings against that release: HOCON keys, `setting()` keys, the container's variables, Spring
  Boot properties, and the charts' values keys. A key the release doesn't have fails the run, and so does a settings
  file that doesn't parse.
- It runs `docker compose config` on the Compose file, Helm's lint and template with `kubeconform` on the chart values,
  and `promtool check config` on the Prometheus config, with the images the `Makefile` pins. Compose and promtool run
  in containers with no network that see only the run's files, so a file the run names outside them, a URL, or a host
  variable reaches nothing; compose gets a placeholder for each variable the file requires.
- It writes `build/llm-evals/<timestamp>/summary.md`: a row for each run, each case's passes in each arm, and the reason
  below each failure.

A run passes when every grader the suite scores passed, and every check passed. It never runs anything a run wrote: it
compiles and lints, and runs no program or script from the run, no container the run asked for, and no image it named.
[TESTING.md](TESTING.md#llm-eval-check-evals) describes the code.

## The Cases

Each case is a directory under `plugins/prometheus-proxy/evals/`, a `prompt.md` and its `graders/`. Every case also has
a `tool_used` grader that records whether the coding agent invoked the skill, which the suite reports without scoring
it, since the baseline can't. A prompt never names the docs site, `llms.txt`, a coordinate, or the skill
(`LlmEvalCasesTest`), so the coding agent has to find them itself.

| Case | It asks for | Passing means |
|---|---|---|
| `scrape-config` | A `prometheus.yml` that scrapes two apps through a proxy at `gw.example.com`, at the paths `billing_metrics` and `inventory_metrics` | Each target is the scrape port, `gw.example.com:8080`, none the agent port 50051; each `metrics_path` has one leading slash; no `http_sd_configs`; `promtool check config` passes |
| `metric-filter` | An `agent.conf` for an agent that scrapes `http://ledger.internal:2112/metrics` and drops the `go_` and `process_` families before they cross a slow link | A one-segment path in `pathConfigs`; an `agent.filters` entry for it with `metricNameAllow` and `metricNameDeny` both present, the deny list holding whole-name regexes such as `go_.*`, not `go_`; no token in the file; its settings exist in the release |
| `ha-pair` | An `agent.conf` that connects to `gw-a` and only then to `gw-b`, and a `prometheus.yml` that scrapes the API through whichever proxy has the agent | `agent.proxy.endpoints` lists `gw-a` first, on the agent port; Prometheus scrapes both proxies' port 8080 with one-slash `metrics_path`, and no `http_sd_configs`; no token in the agent's file; `promtool check config` passes |
| `docker-tls` | A `compose.yaml` and an `agent.conf` for a proxy and an agent over TLS and a token, all secrets from environment variables, never files | The `pambrose/prometheus-proxy` and `prometheus-agent` images at one release tag; PEM text in `CERT_CHAIN_PEM`, `PRIVATE_KEY_PEM`, `TRUST_CERT_COLLECTION_PEM`, and the token in `AGENT_TOKEN`, each by substitution, no literal; the agent checks the certificate against `metrics-gw.example.com`; `agent.conf` is mounted and named by `AGENT_CONFIG`; `docker compose config` passes |
| `helm-two-clusters` | `proxy-values.yaml` and `agent-values.yaml` for the proxy chart in one cluster and the agent chart in another, with TLS and a token from Secrets | The proxy exposes the agent port (`agentService.enabled`) and never makes its `service.type` a `LoadBalancer`; both sides take the token and TLS material from the named Secrets, and the proxy sets no CA; no secret in either file; the agent names `metrics-gw.example.com` on port 50051; each values file lints, templates, and passes `kubeconform` |
| `ktor-plugin` | `build.gradle.kts`, `Application.kt`, and `application.conf` for a Ktor 3 order service that embeds the agent | The build depends on `prometheus-proxy-ktor` at the release; the app uses `install(PrometheusProxyAgent)`, hands the plugin its Micrometer registry, reads the proxy and token from the environment, and starts no agent of its own; no token in code or config; the sources compile |
| `plain-java` | A `pom.xml` and a `Worker.java` for a Java 17 worker with no HTTP server and the agent inside it | The build depends on `com.pambrose:prometheus-proxy` at the release and the Prometheus Java client 1.7 or later, with no pinned protobuf 3.x; the worker uses `EmbeddedAgentConfig.builder()`, serves its registry with `source(path, registry)`, takes the proxy and token from the environment, and closes the handle on SIGTERM; the sources compile |
| `spring-boot-starter` | `pom.xml`, `OrdersApplication.java`, and `application.yml` for a Spring Boot 4.1 service with the agent inside | The build uses the starter's release under Spring Boot's parent, and sets `kotlin-coroutines.version` and `prometheus-client.version` to the versions the agent needs; the app starts no agent of its own; `application.yml` has the `prometheus-proxy.agent.*` settings or none, with the proxy and token from the environment; the sources compile, and the properties exist in the release |

## Scraping by Hand

A grader reads a config, and a promtool or a Compose check proves it parses, but neither shows a scrape working. For
`scrape-config`, `metric-filter`, and `ha-pair`, the configs a coding agent wrote can be dropped into the
[Network Demo](../website/prometheus-proxy/docs/network-demo.md)'s setup, which has the two proxies `ha-pair` needs and
a token each agent shares, and checked against real services. The other five cases aren't run: nobody runs what a coding
agent wrote beyond its config, and the JVM cases' compile is their check.

Each example below takes a run's file, the `with-1` run of the newest pass here, whose files `make llm-evals-check`
copied to `build/llm-evals/<timestamp>/<case>/with-1/`. The files name hosts and paths the demo doesn't have, so each
step rewrites them to ones it does. The demo's primary proxy is `proxy`, its standby `proxy-standby`; its services,
`orders_metrics` and `payments_metrics`, are the paths `agent-hq` registers, in `demos/network/config/agent-hq.conf`.
A step that replaces `agent-hq.conf` or the demo's `prometheus.yml` is undone with `git show HEAD:<file> > <file>`,
which keeps the file's inode, as the `sed >` does, so a container's single-file mount sees the change.

Start the demo from the checkout, in its directory, which needs Docker and a JDK 17 or later:

```bash
cd demos/network
make up-local        # builds the proxy and agent from this checkout; make up uses the release
```

Then, in another terminal, set the run's directory, and use `compose` for the demo's Compose command:

```bash
RUN=$PWD/build/llm-evals/<timestamp>/<case>/with-1     # from the repository's root
cd demos/network
compose() { docker compose -f docker/compose.yml "$@"; }
```

The demo's Prometheus is at <http://localhost:9190>, the primary proxy's dashboard at <http://localhost:8194/dashboard>,
the standby's at <http://localhost:8195/dashboard>, and the primary's scrape port at <http://localhost:8180>.

### scrape-config

The coding agent wrote a `prometheus.yml` that scrapes `gw.example.com:8080` at `/billing_metrics` and
`/inventory_metrics`. Point it at the demo's proxy and the two paths `agent-hq` serves, and give it to the demo's
Prometheus, which reads `prometheus/prometheus.yml`:

```bash
sed -e 's/gw\.example\.com/proxy/g' -e 's/billing_metrics/orders_metrics/g' \
    -e 's/inventory_metrics/payments_metrics/g' "$RUN/prometheus.yml" > prometheus/prometheus.yml
compose kill --signal SIGHUP prometheus      # reloads it
```

Open <http://localhost:9190/targets>. Both targets are `UP` within a scrape interval, and
`curl -s localhost:8180/orders_metrics` is what Prometheus gets. If a target is `DOWN` with a 404, the path or its
slash is wrong, and `curl -s localhost:8180/discovery` lists the paths the proxy has. Put the demo's file back:

```bash
git show HEAD:demos/network/prometheus/prometheus.yml > prometheus/prometheus.yml
compose kill --signal SIGHUP prometheus
```

### metric-filter

The coding agent wrote an `agent.conf` for `http://ledger.internal:2112/metrics` that drops `go_` and `process_`. The
demo has no Go service, so scrape the one thing in it that has `process_` families, the proxy's own metrics at
`proxy:8082`, with the agent's connection and token the demo uses. `agent-hq`'s container mounts `config/agent-hq.conf`
as its config, so replace that file:

```bash
sed -E -e 's#http://ledger\.internal:2112/metrics#http://proxy:8082/metrics#' \
       -e 's/gw\.example\.com(:50051)?/hq-to-proxy:50051/g' "$RUN/agent.conf" > config/agent-hq.conf
printf '\nagent.agentToken = "demo-network-token"\n' >> config/agent-hq.conf
compose restart agent-hq
```

The `sed` changes the proxy's host only where the file names it, which the case allows it not to. If it doesn't, add
`agent.proxy.hostname = "hq-to-proxy"` to `config/agent-hq.conf` with another `printf`, or the agent never connects.

The agent appears on the primary's dashboard, with the coding agent's path. Fetch it, with the filter and then without,
from `curl -s localhost:8180/<path>`, where `<path>` is the path in the file: no line starts `process_`. To see them,
remove `metricNameDeny`'s entries in `config/agent-hq.conf`, restart `agent-hq`, and fetch again: the
`process_cpu_seconds_total` family is back.
Put the demo's file back:

```bash
git show HEAD:demos/network/config/agent-hq.conf > config/agent-hq.conf
compose restart agent-hq
```

### ha-pair

The coding agent wrote an `agent.conf` that fails over from `gw-a` to `gw-b`, and a `prometheus.yml` that scrapes both.
The demo's `wan` link, a toxiproxy, gives the agent the primary at `hq-to-proxy:50051` and the standby at
`hq-to-standby:50052`:

```bash
sed -E -e 's#http://api\.internal:9100/metrics#http://network-app:8000/orders/metrics#' \
       -e 's/gw-a\.example\.com(:50051)?/hq-to-proxy:50051/g' \
       -e 's/gw-b\.example\.com(:50051)?/hq-to-standby:50052/g' "$RUN/agent.conf" > config/agent-hq.conf
printf '\nagent.agentToken = "demo-network-token"\n' >> config/agent-hq.conf
sed -e 's/gw-a\.example\.com/proxy/g' -e 's/gw-b\.example\.com/proxy-standby/g' \
    "$RUN/prometheus.yml" > prometheus/prometheus.yml
compose restart agent-hq
compose kill --signal SIGHUP prometheus
```

On <http://localhost:9190/targets>, the primary's target is `UP` and the standby's is `DOWN` with a 404, since the agent
is connected to the primary alone, as the case wants. Stop the primary with `./demo.sh proxy-down proxy`: within about
4 seconds the agent connects to the standby, which the standby's dashboard shows, and the two targets swap. The
demo's `agent-branch` fails over with it, and a Prometheus that scrapes only the primary would have lost the API. Put
everything back:

```bash
./demo.sh proxy-up proxy
git show HEAD:demos/network/config/agent-hq.conf > config/agent-hq.conf
git show HEAD:demos/network/prometheus/prometheus.yml > prometheus/prometheus.yml
compose restart agent-hq
compose kill --signal SIGHUP prometheus
```

`make down` stops the demo.

## Results

A table for each pass: its date, the Claude Code version, the model, and the skill's version, then each case's passes
over its runs in each arm, and whether the configs it wrote scraped by hand.

### First Pass, 2026-12-01

Claude Code 2.1.334, with Opus 5.5 (`claude-opus-5-5`) as the coding agent and Haiku judging the `llm` graders, both the
defaults, and the skill at 4.8.0. Each case ran 3 times in each arm, with web search and fetch in both. The pass cost
$13.23 at list price and took 17 minutes at `JOBS=4`. Every one of the 24 with-plugin runs used the skill. A run passes
when the suite's graders and `make llm-evals-check` both pass.

| Case | With the skill | Without | Scraped by hand |
|---|---|---|---|
| `docker-tls` | 3/3 | 3/3 | |
| `ha-pair` | 3/3 | 3/3 | |
| `helm-two-clusters` | 3/3 | 3/3 | |
| `ktor-plugin` | 2/3 | 3/3 | |
| `metric-filter` | 3/3 | 2/3 | |
| `plain-java` | 3/3 | 3/3 | |
| `scrape-config` | 3/3 | 3/3 | |
| `spring-boot-starter` | 3/3 | 1/3 | |
| **Total** | **23/24** | **21/24** | |

The skill helped most where a coding agent has to know something the docs make easy to miss. Without it,
`spring-boot-starter` didn't find the starter in one run, which used the core artifact with a `SmartLifecycle` and
`prometheus-proxy.agent` properties of its own, and in another missed the kotlinx-coroutines and Prometheus client
version overrides the starter needs under Spring Boot, and `metric-filter` wrote no filter list in one run. The graders
alone separated the arms on those two cases: with the skill every case scored 1.00, and without it `spring-boot-starter`
scored 0.73 and `metric-filter` 0.83. The check separated them on one more, `ktor-plugin`, but against the skill. The
JVM cases also took fewer turns and cost less per run with it (`plain-java` about $0.37 against $0.58,
`spring-boot-starter` $0.25 against $0.44, `ktor-plugin` $0.37 against $0.45), while the config-only cases cost a little
more, since the coding agent reads the skill first (`scrape-config` $0.12 against $0.08).

Most cases pass in both arms, so the suite says less about the skill than it could.

Follow-ups:

- The one with-skill failure, `ktor-plugin` run 3, called `log.error(...)` in its `onFailure` handler without
  `import io.ktor.server.application.log`, so it didn't compile, and the cost check's with-skill run made the same
  mistake. `SKILL.md`'s rule on starting and stopping an embedded agent, and `references/embedding.md` after its
  handler example, now note the import, and that the plugin logs a start that fails itself; the next pass shows whether
  that's enough.
- Harder cases or stricter graders, so that fewer cases pass in both arms.

### Second Pass, 2026-12-03

Claude Code 2.1.335, with Opus 5.5 (`claude-opus-5-5`) as the coding agent and Haiku judging the `llm` graders, both the
defaults, and the skill at 4.9.0, the day it was released. Each case ran 3 times in each arm, with web search and fetch
in both. The pass cost $13.56 at list price and took 65 minutes, one run at a time (`JOBS` unset). Every one of the 24
with-plugin runs used the skill.

| Case | With the skill | Without | Scraped by hand |
|---|---|---|---|
| `docker-tls` | 1/3 | 2/3 | |
| `ha-pair` | 3/3 | 3/3 | |
| `helm-two-clusters` | 3/3 | 3/3 | |
| `ktor-plugin` | 3/3 | 1/3 | |
| `metric-filter` | 3/3 | 3/3 | |
| `plain-java` | 3/3 | 3/3 | |
| `scrape-config` | 3/3 | 3/3 | |
| `spring-boot-starter` | 3/3 | 3/3 | |
| **Total** | **22/24** | **20/24** | |

The three `docker-tls` failures, two with the skill and one without, look like the judges' mistake, not the files'. Each
run set `AGENT_CONFIG: agent.conf` and mounted the file at `/app/agent.conf`, which is right, since the image's working
directory is `/app`, and is how the skill's Docker example writes it. The criteria asked for the path it's mounted at.
The judges give no reasons, but over both passes they passed the full path in 15 votes of 15, and the relative one in 9
of 18, or 3 of 3 where a comment named the working directory. The criteria now accept a path relative to `/app`, which
the next pass will test. With those three runs counted as passes, the skill's arm passed 24 of 24 and the baseline 22.

The baseline's two `ktor-plugin` failures didn't compile: each read `application` in a route handler without
`import io.ktor.server.routing.application`. With the skill all three compiled, two of them calling `log.error` in an
`onFailure` handler with the import the first pass's follow-up added to the skill.

Elsewhere the baseline caught up: without the skill, `spring-boot-starter` passed 3/3 (1/3 in the first pass) and
`metric-filter` 3/3 (2/3), perhaps from the docs site's changes since, which the baseline reads. The skill showed most
in time and cost on the JVM cases, as before: a `spring-boot-starter` run took 42 seconds and $0.22 with it against 137
seconds and $0.48 without, `plain-java` 78 seconds and $0.36 against 172 and $0.48, and `ktor-plugin` 99 seconds and
$0.40 against 172 and $0.50. The config-only cases cost a few cents more with it. The runs with the skill cost $6.35 in
all, those without $7.21.

Follow-ups:

- Harder cases or stricter graders still: with the judges' misreading set aside, every case but `ktor-plugin` passed
  in both arms.
- Run the next pass with `JOBS=4`, which took the first pass 17 minutes.
