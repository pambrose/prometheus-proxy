---
icon: lucide/circle-fading-arrow-up
description: >-
  How to upgrade a shared proxy and then its agents, what a proxy restart interrupts, and which releases work together.
---

# Upgrading

Upgrade the shared proxy first, once, in a window you announce. Each team upgrades its agents later, when it suits
the team, since a proxy and agents of different releases work together
([Versions That Work Together](#versions-that-work-together)).

- **Impact.** Every team's scrapes go through the proxy, so its restart changes all of them at once: no path is
  scraped, every agent reconnects, and the dashboard loses its Activity view, each path's History, and its sign-ins
  ([What a Proxy Restart Interrupts](#what-a-proxy-restart-interrupts)).
- **Check.** Read what the new release refuses at startup, and note how many agents and paths the proxy has
  ([step 1](#check-before-you-upgrade)).
- **Upgrade.** Put the new release in place and restart the proxy ([step 2](#upgrade-the-proxy)). Then each team
  upgrades its agents ([step 3](#upgrade-the-agents)). With a primary and a standby, upgrade the primary first
  ([Which to Upgrade First](#which-to-upgrade-first)).
- **Verify.** The proxy's log says it's up, and the agent and path counts match what you noted
  ([step 2](#confirm-the-upgrade)).
- **Go back.** Put the previous release back, and every team's agents reconnect to it ([Going Back](#going-back)).

For an app that embeds the agent, [Upgrading an Embedded Agent](embedded-upgrading.md) covers what its code sees.

## 1. Check Before You Upgrade { #check-before-you-upgrade }

Find out which releases you run. The proxy and the agent each log their version as they start, as `--version` prints
it. From 4.7.0 on, their metrics give it too, in the `version` label of `proxy_build_info` and `agent_build_info`. An
agent whose metrics are scraped without `agent_build_info` is older:

```promql
count by (version) (agent_build_info)
```

<span id="what-each-release-changes"></span>Then read the "Before you upgrade" section of each release between yours
and the new one, in the [release notes](https://github.com/pambrose/prometheus-proxy/blob/master/RELEASE_NOTES.md). It
lists the changes you have to act on first.

Look hardest for what the new release refuses at startup: a proxy that refuses its config doesn't start, and while
it's down, no team's paths are scraped. The boxes below give what the last six releases change for a standalone
proxy and its agents. From 4.11.0, read the first; from 4.10.0, open the second too, from 4.9.0, the third, from 4.8.0,
the fourth, from 4.7.0, the fifth, and from 4.6.x, the sixth as well.

!!! warning "Upgrading from 4.11.0"

    <span id="upgrading-from-4110"></span>Once the proxy and an agent are both upgraded, a scrape job that asks for
    protobuf gets it, as when it scrapes the target directly, where 4.11.0 gave it text. Prometheus then usually stores
    no `_bucket`, `_sum`, or `_count` series for a histogram that has a native form, as the Prometheus Java client's do
    by default, so queries, rules, alerts, and dashboards that read them find nothing new, though `up` stays 1. These
    settings make a job ask for protobuf:

    - `scrape_native_histograms: true`, on the job or under `global`, from Prometheus 3.8.
    - `--enable-feature=native-histograms`, for every job, before Prometheus 3.9.
    - `PrometheusProto` in `scrape_protocols`, or the feature flag `created-timestamp-zero-ingestion` or `st-storage`.
      With only these, Prometheus 3.8 and later keep the classic series, and earlier releases store neither form.
      Before 2.53, the scrape fails: [keep the job on text](configuration/agent.md#keep-a-job-on-text).

    To check a job on Prometheus 2.49 or later, find it on its Status → Configuration page: the job asks for protobuf if
    its `scrape_protocols` there names `PrometheusProto`, and is unchanged if not.

    To keep the classic series of a histogram that has both forms, set `always_scrape_classic_histograms: true` on the
    job before you upgrade, or, on Prometheus 2.x, from 2.45, `scrape_classic_histograms: true`. A histogram with only a
    native form loses its `_sum` and `_count` series even so:
    [keep the job on text](configuration/agent.md#keep-a-job-on-text) until nothing reads them. Go's client makes one
    when it's given a `NativeHistogramBucketFactor` and no `Buckets`, and the Java client with `nativeOnly()`. See
    [Native Histograms](configuration/agent.md#native-histograms).

    Such a job can also store some names and labels another way. From Prometheus 3.4, a Go target's names and labels
    with dots come with underscores, for counters and gauges too: `http.server.duration` becomes
    `http_server_duration`. On Prometheus 2.x, whole numbers in `le` and `quantile` labels change for a target that
    doesn't serve OpenMetrics: `le="1"` becomes `le="1.0"`, and `go_gc_duration_seconds{quantile="1"}`, which most Go
    programs have, becomes `{quantile="1.0"}`. Until you've changed the queries, rules, alerts, and dashboards that read
    the old ones, [keep the job on text](configuration/agent.md#keep-a-job-on-text), which leaves native histograms off
    it.

    For such a job, a path with a [metric filter](configuration/agent.md#metric-filtering) moves to protobuf, which has
    no lines, so its `agent_filter_lines_dropped_total` stops growing. Have an alert or dashboard that reads it read
    `agent_filter_bytes_saved_total` instead, which counts both formats. A filter rule that names an info metric without
    its `_info`, such as `build` for `build_info`, matched it in OpenMetrics and doesn't in protobuf: write it with the
    `_info`, which matches in every format.

    A Prometheus whose `metric_name_escaping_scheme` is `dots` or `values` gets a filtered path's names with underscores
    instead, whatever the job scrapes. Change the filter rules, queries, and alerts written for those spellings, and
    have a rule for a name with a dot match it both ways, as `billing[._]secret.*` does.

    A scrape can't change or add to a query parameter that a filtered path's `url` sets, such as `collect[]`. If a job's
    `params` does, set the parameter in only one of the two. See
    [the query parameters a filter lets through](configuration/agent.md#filter-query-params).

    A path's metric filter now covers text that isn't valid UTF-8 too, such as a body with a Latin-1 name in a label. A
    path with only a `metricNameAllow` list then gives only what the list names, so check that it names what you read.
    `agent_filter_fail_open_total` no longer counts such a body: look for `is not valid UTF-8` in the agent's log.

    The proxy now counts each request for `/` on its scrape port, as a load balancer or an uptime monitor makes every
    few seconds, under the `missing_path` type of [`proxy_scrape_requests_total`](monitoring.md#counters). It isn't a
    scrape, so the new `ProxyScrapeSuccessRateLow` rule and the dashboards' success and error panels leave it out. The
    old rule counts it, and can fire on a proxy with nothing wrong, so load `grafana/alerts.yml` and import the
    [dashboards](grafana.md) again as you upgrade the proxy. In a success rate of your own, divide by
    `proxy_scrape_requests_total{type!="missing_path"}`, and in a count of errors, ask for
    `type!~"success|missing_path"`. A request for a longer path, such as a monitor's `/health/live`, now counts as
    `invalid_path`, as one for `/health` always did, and lowers the rate: have the monitor ask for `/`, which gives it
    the same 404, or, if you've turned the admin port on (`ADMIN_ENABLED=true`), for `/ping` there, which gives a 200.

    Other rules in that file change too. `ProxyPathRejections` now fires for a path the proxy keeps refusing, which it
    did by chance or never, and no longer for frequent deploys, and the new `ProxyPathNotRetried` fires as soon as the
    proxy refuses a path that its agent won't ask for again until it reconnects, which can be as you load it.
    `ProxyAgentConnectRefusals` gives its alerts the proxy's `job` and `instance` labels, `ProxyScrapeLatencyHigh` fires
    above 2.5 seconds, not 2, and `ProxyBacklogGrowing` is gone, as it never fired for
    [a busy agent](monitoring.md#a-busy-agent). For a high-availability pair of proxies, two of the rules need
    [another form](production.md#alerting-on-an-ha-pair).

    An agent's backlog, in `agent_scrape_backlog_size` and its `/healthcheck`, no longer includes the scrapes that are
    running, up to `agent.http.maxConcurrentClients`. If you raised `agent.internal.scrapeRequestBacklogUnhealthySize`,
    or the threshold of an alert, to make room for them, lower it again.

    A [consolidated](advanced.md#consolidated-mode) path's targets get up to half a second less than Prometheus's
    `scrape_timeout`, which leaves the proxy time to answer with the other agents' metrics when one hangs. If such a
    target takes almost the whole timeout, its series now go missing from the path's scrapes, which still succeed with
    the other agents', so raise the job's `scrape_timeout`. For the same reason the path's `up` stays 1 while one of its
    targets hangs, where it was 0 at the default timeouts. In place of an alert on `up`, alert on the
    `upstream_timed_out` and `timed_out` types of the proxy's
    [`proxy_scrape_requests_total`](monitoring.md#counters).

    Such a path's `up` also stays 1 while one of its targets answers with a web page or JSON, such as a login page. The
    proxy [leaves that answer out](advanced.md#left-out-answers), where 4.11.0 merged it, and Prometheus could usually
    read none of the path. Alert on the `invalid_response` type of the same metric.

    On a path that several consolidated agents serve, the proxy also leaves out an OpenMetrics answer that doesn't end
    with the `# EOF` line the format requires, where 4.11.0 merged it. If one of the targets never sends the line, its
    series go missing: have it send the line, or serve the text format. The path's `up` stays 1, so look for
    `invalid_response` here too, or the proxy's warning that names the agent. To check a target before you upgrade, run
    this on its agent's machine, with the target's URL:

    ```bash
    curl -s -H 'Accept: application/openmetrics-text' -w '%{content_type}\n' http://localhost:9100/metrics | tail -2
    ```

    It prints the answer's last line and its content type. If the type is `application/openmetrics-text`, the line has
    to be `# EOF`. With any other type, there's nothing to check.

    In [service discovery](service-discovery.md#paths-several-agents-serve), such a path's `agentName` and `hostName`
    labels now list its agents sorted by name, not in the order they registered. A path whose agents were listed in
    another order starts new series, once. Change a query, rule, or alert that names the old order, as
    `agentName="web-2, web-1"` does.

    The proxy serves one agent on a connection while its [transport filter](configuration/proxy.md#transport-filter) is
    on, the default, and refuses a second one there. If your agents reach it through something that handles HTTP/2
    itself, such as Envoy, Caddy, an HTTP/2 ingress, or a service mesh's sidecars, set
    `proxy.transportFilterDisabled = true` on the proxy and `agent.transportFilterDisabled = true` on every agent that
    uses it, one that connects directly included, at the same time, since the proxy refuses an agent whose setting
    differs. With no agent behind such a thing, or with nginx, which already needs this, there's nothing to change.
    The proxy and the agents:

    - Read the files a config includes when it's given by its name alone, as in `--config proxy.conf` or
      `PROXY_CONFIG=proxy.conf`. 4.11.0 skipped them without a word, unless the name had a directory, as `./proxy.conf`
      does. However the config was given, it also skipped those of a file the config includes as
      `include file("other.conf")`, by its name alone, which are read now too. Settings that never applied now do:
      tokens in an included file refuse the agents that don't send them, TLS refuses those without it, and an error in
      the file stops the proxy or agent from starting. Before you upgrade, look for `include` in each config and file
      named either way, and read what it names. Giving 4.11.0 the same names as `./proxy.conf` and
      `include file("./other.conf")` shows what will change.
    - End once their heap runs out, with status 3, in the Docker images, the Helm charts, and the Homebrew formulas.
      4.11.0 might go on, though often without serving anything. A container or service with no restart policy now stays
      stopped, so set one before you upgrade: `--restart unless-stopped` in Docker, or `restart: unless-stopped` in
      Compose. Kubernetes and `brew services` start it again by themselves. In a systemd unit, add
      `-XX:+ExitOnOutOfMemoryError` before `-jar`, as [Running as a Service](production.md#running-as-a-service) does,
      and run `sudo systemctl daemon-reload` before you restart the service. When it's the proxy that ends, every agent
      connects again once it's back. If that happens more than once, see
      [The Proxy or Agent Ends with Status 3](troubleshooting.md#out-of-memory).
    - End with status 1, not 0, when a fatal error stops them while they run, so a restart policy of `on-failure` starts
      them again.
    - Log each included file they skip: at WARN one they can't read, and at INFO one that isn't there. For a file that
      has to be read, write [`include required("other.conf")`](configuration/index.md#hocon-basics).
    - Refuse to start with an [agent token](security/index.md#what-a-token-can-hold) that has a character a gRPC header
      can't carry, such as a tab, an accented letter, or a line break in the middle. Printable ASCII, spaces included,
      is fine. They drop a line break at the token's end, as one read from a file has, so the token works, but only once
      both sides are upgraded: until then, take it out of the token. If a JVM agent has run with such a token, make a
      new one when you upgrade.
    - Refuse to start with an empty `internal.zipkin.serviceName` while [tracing](advanced.md#zipkin-tracing) is on.
      4.11.0 started, but no agent could connect to such a proxy, and such an agent never connected.

    The proxy:

    - Refuses to start with a private key that isn't its certificate's. 4.11.0 started, and failed every agent's TLS
      handshake.
    - Refuses to start with a token, `proxy.agentToken` or an identity's, that holds nothing but line breaks, and with
      two tokens that differ only in the line break at the end.
    - Logs a line for each request to its scrape port with `--log_level debug` or `trace`, as `requestLoggingEnabled`
      says, where 4.11.0 left them out. To go without them, set `proxy.http.requestLoggingEnabled = false`. In a Logback
      config that showed them by setting `io.ktor.server.Application` to DEBUG, name `io.prometheus.proxy.RequestLog`
      instead.

    In a copy of `logback/docker-logback.xml`, add its two new loggers, `io.grpc.internal.ManagedChannelImpl` and
    `io.grpc.netty.NettyServerStream`, both at ERROR, which leave out two of gRPC's warnings that repeat
    ([Logging](production.md#logging)).

    The agents:

    - Go out through the HTTP proxy that `HTTPS_PROXY` names, in capitals or lower case, where 4.11.0 ignored it and
      connected directly. An agent on a machine that sets it for other programs changes its route, and can't connect if
      the HTTP proxy won't tunnel to the Prometheus Proxy: many tunnel to port 443 alone, not 50051. Check each agent's
      environment before you upgrade it, and to keep an agent direct, add the Prometheus Proxy's host to its `NO_PROXY`.
      An agent whose JVM is given `-Dhttps.proxyHost` keeps the route it has.
    - Follow, in a container, an `HTTPS_PROXY` you may not have set: Docker adds it when its own config names an HTTP
      proxy, which can't find a container or a compose service by its name. An agent that reaches its proxy by such a
      name needs `NO_PROXY` set to it, as the Docker page's examples now have
      ([Docker's HTTP Proxy](docker.md#dockers-http-proxy)).
    - Refuse to start with a proxy address that has anything after its host and port, such as
      `https://proxy.example.com/`, even as one of a failover list. Most such agents never connected: they used port 443
      with TLS, and 80 without, though their log named 50051. One that does connect, as through nginx on port 443, stops
      at its upgrade, so look in `--proxy`, `PROXY_HOSTNAME`, the config, and your chart's values, and write the host
      and that port before you upgrade it: `proxy.example.com:443`. An `http://` or `https://` in front is still fine.
      They refuse a list with a host they could never dial too, such as `127.1`, which 4.11.0 found out only when it got
      to it.
    - End the line they log when they can't connect, `Cannot connect to proxy at …`, with why, such as
      `ConnectException: Connection refused`, where most ended with `StatusException: UNAVAILABLE: io exception`. Change
      a log alert that matches `UNAVAILABLE` there to match the start of the line.
    - Refuse an HTTPS target whose certificate doesn't name the host in the target's URL in its `subjectAltName`, as
      Prometheus does when it scrapes a target directly: a host name for a host name, and an IP address for an address.
      The path then answers 503. Look for a certificate with only a common name, as `openssl` and `keytool` make by
      default, and for a URL with an IP address whose target's certificate names its host but not the address, even the
      host that reverse DNS gives for it. Before you upgrade, put a name the certificate has in the path's `url`, or
      give the target a certificate that names what's there.
      [What a Target's Certificate Must Name](security/index.md#what-a-targets-certificate-must-name) has the commands,
      to see what one names and to make another. An agent with `--trust_all_x509`, which is for development only, still
      takes one with only a common name and, at a host name or an IPv4 address, one with only names of the other kind.
      At an IPv4 address, it now refuses one that names only other addresses.
    - Ask an HTTPS target at an IPv4 address for its certificate by that address, where they gave its reverse DNS name.
      A target that picks its certificate by the name it's asked for, and refuses the address, needs its host name in
      the path's `url`.
    - Keep their discovered paths when the [discovery file](configuration/agent.md#dynamic-target-discovery) has no
      `paths` key, as an empty file or one of comments alone doesn't, and log a warning, where 4.11.0 removed them all.
      If a script empties the file to remove every path, or leaves the key out when it has none, have it write
      `paths = []` instead, which still removes them. Do so too for a file that starts empty, or the agent's discovery
      shows as failed until it's filled.
    - Scrape through the JVM's HTTP proxy, `-Dhttp.proxyHost` or `-Dhttps.proxyHost`, a target that 4.11.0 scraped
      directly: one whose URL has a login with a space, a tab or another control character, a backtick, or one of
      `"<>[]^{|}` that isn't percent-encoded. To keep such a target direct, add its host to `-Dhttp.nonProxyHosts`.

    As it starts, an agent logs the HTTP proxy it uses, as `httpProxy: squid.corp.example:3128 (HTTPS_PROXY)`, or
    `(none)`. [Going Out through an HTTP Proxy](configuration/agent.md#going-out-through-an-http-proxy) describes the
    settings, and [Troubleshooting](troubleshooting.md#through-an-http-proxy) what each error means.

    The Helm charts:

    - Give each pod 768Mi of memory, from 512Mi, and request 512Mi for the proxy's, from 256Mi. Check that your nodes
      and quotas have the room. The heap is now half of the limit, not three quarters: if you set
      `resources.limits.memory` but not `javaToolOptions`, raise the limit by half to keep the heap you have. If the
      proxy's limit is below 512Mi, set its `resources.requests.memory` to no more than the limit, or the upgrade fails,
      since Kubernetes refuses a request above the limit. If your `javaToolOptions` has `-XX:MaxRAMPercentage=75.0`, the
      old default, change it to 50.0, or the pod can still be killed. `helm upgrade --reuse-values` keeps the old limit
      and share, so upgrade with your values file, as below, or, from Helm 3.14 on, with `--reset-then-reuse-values`.
    - Add a `metrics_path` label to each path in the proxy chart's `serviceMonitor.paths`, so its series, `up` included,
      start again. Change a query, rule, or alert that a new label breaks, such as a join that matches on every label.
      Don't trust the old series of a metric that two of the paths have, since Prometheus had stored them as one.
    - Don't render with `tls.caFile` but no `tls.secretName` for the proxy, or, for an agent, with only one of
      `tls.certFile` and `tls.keyFile`, or with both but no `tls.secretName`. `helm upgrade` stops with a message that
      names the missing value, and changes nothing. Set that value before you upgrade, or clear the others. If it's
      `tls.secretName`, clear the others to go on as now: that proxy or agent has been running without TLS. Setting
      `tls.secretName` turns TLS on for that side alone, and agents can't connect until the other side has TLS too.
    - Put back the `discovery.targets` in the values, as every upgrade does, over an edit of the ConfigMap the agent
      chart makes, and nothing says so. Only Helm 4, and only for a release that Helm 4 installed too, fails on the edit
      instead. If you edited it, copy its list into the values before you upgrade; if Helm 4 still fails, add
      `--force-conflicts`. See
      [discovery in the agent chart](https://github.com/pambrose/prometheus-proxy/blob/master/charts/prometheus-agent/README.md#changing-targets-without-a-restart).

??? warning "Upgrading from 4.10.0"

    <span id="upgrading-from-4100"></span>4.11.0 fixes two Netty advisories rated high, CVE-2026-147423 and
    CVE-2026-147407, so upgrade from 4.10.0 or earlier promptly. The
    [release notes](https://github.com/pambrose/prometheus-proxy/blob/master/RELEASE_NOTES.md) describe both.

    The proxy:

    - Refuses to start with a `proxy.auth` path pattern that is blank, `""` or `"/"`, or has whitespace, a control or
      invisible formatting character, or `#`, naming the identity and the pattern. No path could match one.
    - With service discovery on, refuses to start with a `targetPrefix` whose port is outside 1-65535, or whose path
      has an encoded `/` (`%2F`).
    - Counts each scrape's unzipped body against `proxy.internal.maxInFlightResultMBytes` and its per-identity share
      until it has answered, and holds a consolidated path's agents' bodies to `maxUnzippedContentSizeMBytes` together.
      A proxy with many large scrapes in flight can answer 503 where 4.10.0 answered 200, and a consolidated path can
      leave an agent's body out as a 413: give it more heap, or raise the limit.
    - Refuses a path past its path budgets as `PATH_BUDGET_FULL`, which 4.11.0's agents retry. An older agent tries the
      path again only when it reconnects.

    The proxy and the agents:

    - Skip a `BEGIN TRUSTED CERTIFICATE` block in a certificate or trust collection with a WARN, and refuse to start
      with a file or PEM value that holds no other kind: write it out as a plain certificate with
      `openssl x509 -in trusted.pem -out ca.pem`.
    - Send a config URL's user info to its server as Basic auth. A server that refuses credentials it doesn't expect
      answers 401 and the process doesn't start: take user info the server doesn't need out of the URL.
    - Take a `-D` value as written, so write each backslash once, and refuse to start with a `-D` key that isn't a
      config path, such as `-D.agent.name`.

    In a copy of `logback/docker-logback.xml`, remove the `<logger>` for `io.prometheus.agent.AgentHttpService`, so
    `--log_level` sets the agent's scraping logger.

    An app that embeds the agent and serves a `PrometheusRegistry` in-process now gives Prometheus 3 a name outside the
    legacy character set as it is, which renames such series
    ([Upgrading an Embedded Agent](embedded-upgrading.md#upgrading-from-4100)).

??? warning "Upgrading from 4.9.0"

    <span id="upgrading-from-490"></span>The proxy:

    - Without a login or `proxy.dashboard.allowedHosts`, answers on its dashboard's port only to `localhost`, the
      machine's host name, the name it listens on, and IP addresses, against DNS rebinding. A viewer who opens the
      dashboard by another name, such as a load balancer's, gets a 403: list the names viewers use in `allowedHosts`,
      or set a login. The agents' dashboards do the same, with `agent.dashboard.allowedHosts`.
    - Refuses to start, while its dashboard is on, with a dashboard `path` other than letters, digits, `-`, `.`, `_`,
      and `~` between slashes, or with a `.` or `..` segment. So do the agents.
    - Bounds the memory its paths hold, one identity's scrapes and results in flight, and the agents on a consolidated
      path, by default from its heap (4.10.0's **Before you upgrade** gives each limit). A proxy with many paths or
      large results on a small heap can refuse registrations or scrapes that 4.9.0 took: give it more heap, or raise
      the `proxy.internal` limit.
    - Refuses at registration a path of `.` or `..`, percent-encoded or not, one with a `\` or an encoded `/` or `\`,
      and one with an invisible formatting character, such as U+202E.

    The agents:

    - Refuse to start with such a configured path, and skip such a discovered one.
    - Fail to read a discovery file with an `include` of any kind, or a `${...}` substitution of an environment
      variable, as they fail on a malformed one.
    - Warn at startup when `agent.http.clientTimeoutSecs` or `agent.internal.cioTimeoutSecs` is set. Neither has an
      effect: remove it.

    With `--log_level debug` or `trace`, each sets only its own loggers, not its libraries': set a library's level in
    a Logback config. The proxy's and the agents' Grafana dashboards, and `grafana/alerts.yml`, have panels and alerts
    for 4.10.0's new metrics: import them again.

    An app that embeds the agent and uses a Ktor server plugin it didn't declare must now declare it
    ([Upgrading an Embedded Agent](embedded-upgrading.md#upgrading-from-490)).

??? note "Upgrading from 4.8.0"

    <span id="upgrading-from-480"></span>A proxy or an agent that starts on 4.8.0 starts on 4.9.0 too. After the
    upgrade:

    - Each logs a WARN at startup for each key of its config section, `proxy` or `agent`, that isn't a setting, naming
      the nearest one. Such a key never had an effect: fix its name, or remove it.
    - The proxy's and the agents' Grafana dashboards, and `grafana/alerts.yml`, have panels and alerts for 4.9.0's new
      metrics: import them again.
    - On the [screens page](screens-page.md), give a Prometheus screen `probe = "/-/healthy"`, which stops the
      browser's console logging an error every 5 seconds.

    An app written in Kotlin that embeds the agent needs Kotlin 2.4 or later to compile
    ([Upgrading an Embedded Agent](embedded-upgrading.md#upgrading-from-480)).

??? warning "Upgrading from 4.7.0"

    <span id="upgrading-from-470"></span>The proxy:

    - Refuses to start with a `proxy.auth` pattern that has a `/` after its leading one, such as `team_a/*`. With
      service discovery on, it also refuses a `proxy.service.discovery.path` of whitespace, `/` alone, or two leading
      slashes. A pattern with one leading slash, such as `/team_a_*`, now matches, where it matched no path.
    - Lets any page frame its dashboard, and so do the agents, where 4.7.0 refused framing on both. To keep refusing
      it, set `proxy.dashboard.framingEnabled = false`, and `agent.dashboard.framingEnabled = false` on an agent whose
      dashboard is on.
    - Pins each origin in `proxy.dashboard.allowedOrigins` to its scheme: if viewers open the dashboard over both
      `http` and `https`, list both origins.
    - Answers a script that sends the dashboard's login as Basic Auth with a browser's headers as it answers a browser,
      with the login page or a 401. Those headers are `Accept: text/html`, `Upgrade-Insecure-Requests`, `Origin`, and
      `Referer`; drop them from the script.
    - In the Helm charts, runs its pods, and the agents', without a Kubernetes API token. If something added to the pod
      needs one, such as a sidecar, set the chart's `automountServiceAccountToken` to `true`.

    The agents:

    - Refuse to start with a configured path of more than one segment, such as `app/metrics` or `//metrics`, or with a
      proxy endpoint they can't dial, such as `:50051` or `[::1]50051`. A discovered path of more than one segment is
      skipped.
    - Keep their activity feed in memory from startup, within `agent.dashboard.activityLogSize`, even with their
      dashboard off. They refuse to start with an `agent.dashboard.refreshIntervalSecs`, `pathHistorySize`, or
      `activityLogSize` that isn't positive. An agent with its direct dashboard off and
      `agent.dashboard.showOnProxy = false` does neither, and shows on no proxy's screens page.

??? warning "Upgrading from 4.6.x"

    <span id="upgrading-from-46x"></span>The proxy:

    - Refuses a path with more than 64 labels, `proxy.internal.maxLabelsPerPath`, and a path past the 100,000 that one
      identity's agents may register together, `proxy.internal.maxPathsPerIdentity`. With agent auth off, or every
      agent on the shared `proxy.agentToken`, every agent is one identity, so the limit counts your whole fleet. Raise
      either, or set it to `0` for none, before you upgrade. They apply to agents of any release.
    - Refuses framing on every dashboard response, as the agents do; 4.8.0 allows it again by default.
    - In the Helm chart, listens for its dashboard on the pod's loopback only (`dashboard.host`, `127.0.0.1`). To
      publish the dashboard through a Service or an Ingress you add, set `dashboard.host` to `0.0.0.0`, and require
      a login.
    - In `etc/compose/proxy.yml`, publishes its ports on `127.0.0.1` only, and the agents' port, 50051, not at all.

    The agents:

    - Read `DASHBOARD_ENABLED`, `DASHBOARD_PORT`, `DASHBOARD_PATH`, `DASHBOARD_HOST`, `DASHBOARD_USERNAME`,
      `DASHBOARD_PASSWORD`, and `METRICS_PROXY_PATH`, which only the proxy read, or nothing did. An agent whose
      environment sets them, such as one that shares the proxy's env file, opens its direct dashboard, on port 8095
      unless `DASHBOARD_PORT` names another, or serves its metrics at that path. It refuses to start on a value it can't
      parse, or on a dashboard port that's taken. Check each agent's environment before you upgrade it.

Note how many agents are connected and how many paths are registered, to compare after the upgrade.
`proxy_agent_map_size` and `proxy_path_map_size` give them, and so do the dashboard's Agents and Paths views. Then tell
the teams when the proxy will restart.

## 2. Upgrade the Proxy { #upgrade-the-proxy }

In the JAR, Docker, and Helm tabs, the first command sets `NEW` to `x.y.z`. Change it to the release you're upgrading
to, as its [release page](https://github.com/pambrose/prometheus-proxy/releases) names it.

=== "JAR"

    These commands are for a proxy run by the systemd unit in
    [Running as a Service](production.md#running-as-a-service). Download the new JAR beside the running one, and check
    its version:

    ```bash
    NEW=x.y.z   # the release you're upgrading to
    BASE=https://github.com/pambrose/prometheus-proxy/releases/download/$NEW
    cd /opt/prometheus-proxy
    sudo curl -fLo prometheus-proxy.jar.new "$BASE/prometheus-proxy.jar"
    # Prints Version: and the new release:
    java -jar prometheus-proxy.jar.new --version
    ```

    Once it prints the new release, keep the running JAR to go back to. Then move the new one into place, so the
    running proxy's JAR isn't written over, and restart the proxy:

    ```bash
    cd /opt/prometheus-proxy
    sudo cp prometheus-proxy.jar prometheus-proxy.jar.previous
    sudo mv prometheus-proxy.jar.new prometheus-proxy.jar && sudo systemctl restart prometheus-proxy
    journalctl -u prometheus-proxy -f   # follow its log
    ```

=== "Homebrew"

    The tap has only its current release, so note the one you run first: going back runs its JAR.

    ```bash
    # The release you run now:
    brew list --versions prometheus-proxy
    brew update
    brew upgrade pambrose/tap/prometheus-proxy
    brew services restart prometheus-proxy
    # Follow its log:
    tail -f "$(brew --prefix)/var/log/prometheus-proxy.log"
    ```

    The upgrade keeps a `prometheus-proxy.conf` you've edited, and puts the new release's default beside it, as
    `prometheus-proxy.conf.default`.

=== "Docker"

    Pull the new image before you stop the container, so the gap is only the start:

    ```bash
    NEW=x.y.z   # the release you're upgrading to
    docker pull "pambrose/prometheus-proxy:$NEW"
    # Its IMAGE column has the tag to go back to:
    docker ps --filter name=prometheus-proxy
    ```

    Once the pull succeeds, stop and remove the container:

    ```bash
    docker stop prometheus-proxy && docker rm prometheus-proxy
    ```

    Then start it with the `docker run` you started it with, with `pambrose/prometheus-proxy:$NEW` as its image. For
    [Production Setup](docker.md#production-setup)'s, run this from the directory that holds its certificate, key, and
    token:

    ```bash
    --8<-- "DockerExamples.txt:docker-proxy-production-run"
      "pambrose/prometheus-proxy:$NEW"
    ```

    With Compose, change the image's tag in the compose file, and run `docker compose up --detach`. It recreates each
    container whose image changed.

=== "Helm"

    Clone the repository at the new release, whose charts run its images. Then upgrade the release with the values file
    it was installed with:

    ```bash
    NEW=x.y.z   # the release you're upgrading to
    git clone -c advice.detachedHead=false --depth 1 --branch "$NEW" \
      https://github.com/pambrose/prometheus-proxy.git "prometheus-proxy-$NEW"
    # The revision to go back to:
    helm history prometheus-proxy --namespace monitoring
    helm upgrade prometheus-proxy \
      "prometheus-proxy-$NEW/charts/prometheus-proxy" \
      --namespace monitoring -f proxy-values.yaml
    # Wait for the new pod, then follow its log:
    kubectl -n monitoring rollout status deployment/prometheus-proxy
    kubectl -n monitoring logs deploy/prometheus-proxy -f
    ```

    Without that file, `helm get values prometheus-proxy --namespace monitoring -o yaml > proxy-values.yaml` writes the
    values the release has. If it sets `image.tag`, change it to the new release, or remove it: unset, the chart runs
    its release's image.

<span id="confirm-the-upgrade"></span>The log gives the new release's version and says the proxy is up. Then it logs
each agent's paths as the agent reconnects and registers them again:

``` { .text .pp-output .pp-output--ok title="The proxy's log" }
All Proxy services healthy
Added path /team_b_orders for agentId 3446402293664822
```

Once the agents are back, `proxy_agent_map_size` and `proxy_path_map_size`, or the dashboard's Agents and Paths views,
match what you noted. `proxy_build_info` gives the new version.

### Going Back { #going-back }

If the new release refuses the proxy's config, it logs why, after `Invalid configuration:`, and exits with status 1
(see [The Proxy or Agent Exits at Startup](troubleshooting.md#the-proxy-or-agent-exits-at-startup)). Its supervisor
starts it again, and it fails the same way. Correct the setting, as the release notes say. Or put the previous release
back, as for any other problem the upgrade brings, and every team's agents reconnect to it:

=== "JAR"

    ```bash
    cd /opt/prometheus-proxy
    sudo mv prometheus-proxy.jar.previous prometheus-proxy.jar
    sudo systemctl restart prometheus-proxy
    ```

=== "Homebrew"

    Homebrew can't install the previous release, since the tap has only its current one. Until a release fixes what
    sent you back, run the previous release's JAR with the service's config. Set `OLD` to the release you upgraded
    from, as `brew list --versions` showed it, and download its JAR:

    ```bash
    OLD=x.y.z   # the release you upgraded from
    BASE=https://github.com/pambrose/prometheus-proxy/releases/download/$OLD
    curl -fLO "$BASE/prometheus-proxy.jar"
    ```

    Once it's downloaded, stop the service, and run the JAR on the Java the formula installed. It runs in your terminal
    until you stop it with Ctrl+C:

    ```bash
    brew services stop prometheus-proxy
    "$(brew --prefix openjdk@25)/bin/java" -jar prometheus-proxy.jar \
      --config "$(brew --prefix)/etc/prometheus-proxy.conf"
    ```

    To keep it running after you close the terminal, start it with `nohup`, as in the Quick Start's
    [Keep it running](getting-started.md#start-the-proxy).

=== "Docker"

    Set `OLD` to the tag `docker ps` showed before the upgrade, and stop and remove the new release's container:

    ```bash
    OLD=x.y.z   # the release you upgraded from, as docker ps showed it
    docker stop prometheus-proxy && docker rm prometheus-proxy
    ```

    Then start it with the `docker run` you started it with, with `pambrose/prometheus-proxy:$OLD` as its image. For
    [Production Setup](docker.md#production-setup)'s, run this from the directory that holds its certificate, key, and
    token:

    ```bash
    --8<-- "DockerExamples.txt:docker-proxy-production-run"
      "pambrose/prometheus-proxy:$OLD"
    ```

    With Compose, put the previous tag back in the compose file, and run `docker compose up --detach`.

=== "Helm"

    ```bash
    # Back to the revision before the upgrade:
    helm rollback prometheus-proxy --namespace monitoring
    ```

    It restores the previous revision's chart and values, and so its image.

Going back from 4.8.0 to 4.7.0, the config loads as it is, since 4.7.0 ignores the settings it doesn't have, but:

- A `proxy.auth` pattern with a leading slash, such as `/team_a_*`, matches no path on 4.7.0, so that identity's agents
  can register none of their paths. Write it as `team_a_*` before you go back.
- The screens page, `/screens`, is gone, and with it the relayed agent dashboards.
- Every dashboard refuses to be framed again, whatever `framingEnabled` says, so a page of yours that frames one shows
  nothing there.
- `proxy.dashboard.trustedProxies` does nothing, so behind a reverse proxy, every viewer shares one limit on wrong
  logins again.

## 3. Upgrade the Agents { #upgrade-the-agents }

Each team upgrades its agents the same way, with `prometheus-agent` in place of `prometheus-proxy`. That covers its
JAR, unit, formula, image, container, and chart, with the agent's values file and namespace.

An agent's restart takes only its paths off the proxy. Their scrapes fail until it registers them again, seconds
after it starts, unless another agent serves the same path in [consolidated mode](advanced.md#consolidated-mode). It
logs:

``` { .text .pp-output .pp-output--ok title="The agent's log" }
Connected to proxy at proxy-host.example.com:50051 using plaintext
Sending stream keepalives to proxy proxy-host.example.com after 30s without a result
Registered http://localhost:9100/metrics as /my_app_metrics with labels {} (static)
```

With `proxy.dashboard.agentScreens` on, an agent from 4.8.0 on also logs
`Proxy proxy-host.example.com shows this agent's dashboard on its screens page`, and gets a tab there for its relayed
dashboard. An agent whose config the new release refuses logs why, after `Invalid configuration:`, and exits. Step 1's
[release changes](#what-each-release-changes) name what each release refuses. Going back is as for the proxy.

## What a Proxy Restart Interrupts

- **Scrapes.** None of the proxy's paths is scraped until the proxy is back and each agent has registered its paths
  again, so Prometheus records those scrapes as failed, `up` 0. A path it finds through service discovery can also be
  [missing until its next refresh](service-discovery.md#when-a-paths-agent-goes-away).
- **Every agent's connection.** Each agent tries to reconnect every `agent.internal.reconnectPauseSecs`, 3 seconds by
  default, so it's back within seconds of the proxy. An agent from 4.6.0 or earlier with one proxy endpoint waits out
  gRPC's backoff instead. That backoff grows the longer the proxy is down, up to 2 minutes, so such an agent can
  return that much later.
- **Failover.** An agent with more than one endpoint in `agent.proxy.endpoints` moves to the next, and returns to the
  first at its next reconnect.
- **The pod, in Kubernetes.** The chart replaces the proxy's pod with the `Recreate` strategy: it stops the old pod
  before it starts the new one. So the gap includes the JVM's start, and pulling the new image if the node doesn't
  have it.
- **The dashboard.** The proxy keeps its Activity view, each path's History, and its sign-ins in memory, so they start
  empty, and everyone signs in again.

## Which to Upgrade First

Upgrade the proxy first, then the agents. That way the shared proxy restarts only once, and a newer proxy with older
agents is the pairing the nginx demo runs. Each team's agents gain the features that need both sides as the team
upgrades them.

With `proxy.dashboard.agentScreens` on, every agent upgraded to 4.8.0 or later shows its relayed dashboard on the
proxy's screens page, with its paths, target URLs, scrapes, and activity. Everyone who can sign in to the proxy's
dashboard sees it, other teams included, unless the agent sets `agent.dashboard.showOnProxy = false`. Tell each team
before it upgrades (see [The Dashboard on a Shared Proxy](security/index.md#the-dashboard-on-a-shared-proxy)).

With a [primary and a standby](production.md#high-availability), upgrade the primary first. Its agents fail over to
the standby within seconds, and stay there. Once the primary is back, give it a few seconds, then upgrade the standby:
its restart sends each agent back to the first endpoint in its list, the upgraded primary.

In the other order, the
agents stay on the standby after the primary's upgrade, until their connection to it drops. `AgentNotOnPrimary`, in
`grafana/alerts.yml`, fires for each agent left on a backup endpoint for 30 minutes. A new version of an app that
carries its agent connects to the primary meanwhile, so
[both proxies serve its path](production.md#scraping-an-ha-pair) until the old version stops.

## Versions That Work Together

When an agent registers, it and the proxy each say which newer features they support. Each uses a feature only when
the other supports it too, and otherwise behaves as its release did before. So a proxy and agents of different
releases still connect, register their paths, and scrape. A mixed pair goes without only the features its older side
lacks.

Each of these needs both the proxy and the agent on the release named, or later:

- **Stream keepalives, 4.7.0**, which keep a reverse proxy's idle timeout from closing an agent's streams. Without
  them, an agent behind nginx or another reverse proxy is cut off whenever a stream stays quiet for the idle timeout,
  and reconnects. Until both are upgraded, raise the timeouts ([nginx Reverse Proxy](advanced.md#nginx-reverse-proxy)).
- **Takeover notices, 4.7.0**, which tell an agent that another agent took its path. Without them, the displaced agent
  shows the path as registered, and takes it back only when it reconnects, whoever serves it then
  ([An Agent Is Connected but Serves No Paths](troubleshooting.md#an-agent-is-connected-but-serves-no-paths)).
- **Agents' dashboards on the [screens page](screens-page.md#agent-screens), 4.8.0.** An agent from 4.7.0 or earlier
  gets no tab there.
- **Retrying a path the path budgets refused, 4.11.0.** An agent from 4.10.0 or earlier tries such a path again only
  when it reconnects.
- **Notice that a refused path is free, the release after 4.11.0.** With it, an agent the proxy refused a path that an
  agent of another [identity](security/index.md#per-agent-identities-and-path-authorization) serves can have the path
  about 30 seconds after that agent leaves. Without it, the agent asks again by itself,
  at most 5 minutes after the path is free.
- **[Native histograms](configuration/agent.md#native-histograms), the release after 4.11.0.** With either side older,
  Prometheus gets classic histograms, whatever the scrape job asks for.

The [Go](go-agent.md) and [Rust](rust-agent.md) agents, whose versions are separate, have all of these but the
dashboard, so with one of them only the proxy has to be on the release named.

The project names no range of releases that work together, and its tests run a proxy and agents of the same release.
The [nginx demo](nginx-demo.md#nginxs-stream-timeouts-cut-off-an-agent-from-460-every-minute) does mix them: its proxy
is the current release, and one of its agents runs 4.6.0 on purpose.

An agent newer than its proxy says, as it connects, which of these the proxy lacks:

``` { .text .pp-output title="The agent's log, with a proxy from 4.6.0" }
Sending no stream keepalives to proxy proxy-host.example.com: it gives no interval
Proxy proxy-host.example.com predates path notices; a path another agent takes over stays shown here
```
