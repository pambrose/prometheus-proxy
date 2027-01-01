---
icon: lucide/circle-arrow-up
---

# Upgrading an Embedded Agent

What each release since 4.0 changed for code that [embeds the agent](embedded-agent.md), and what to do about it.
A release that changed nothing an embedding app sees isn't listed; the
[changelog](https://github.com/pambrose/prometheus-proxy/blob/master/CHANGELOG.md) lists every change. For the proxy
your app's agent connects to, and the standalone agents beside it, see
[Upgrading the Proxy and Agents](upgrading.md), including which versions work together.

## Upgrading from 4.11.0

- A Prometheus scrape job that asks for protobuf gets it from a `PrometheusRegistry` the agent serves in-process, once
  the proxy is upgraded too. Prometheus then usually stores no `_bucket`, `_sum`, or `_count` series for a histogram
  that has a native form, as the Prometheus Java client's do by default. A job asks for protobuf with
  `scrape_native_histograms: true`, on the job or under `global`, from Prometheus 3.8; with
  `--enable-feature=native-histograms`, before 3.9; or with `PrometheusProto` in `scrape_protocols` or the feature flag
  `created-timestamp-zero-ingestion` or `st-storage`, which end the classic series only before 3.8. To keep those
  series, set `always_scrape_classic_histograms: true` on the job before you upgrade, or, on Prometheus 2.x, from 2.45,
  `scrape_classic_histograms: true` ([Native Histograms](configuration/agent.md#native-histograms)). A histogram built
  with `nativeOnly()` loses its `_sum` and `_count` series even so, and before Prometheus 2.53, a scrape with only
  `PrometheusProto` or `created-timestamp-zero-ingestion` fails. For either,
  [keep the job on text](configuration/agent.md#keep-a-job-on-text).
- For such a job, a path with a [metric filter](configuration/agent.md#metric-filtering) (`agent.filters`) moves to
  protobuf, which has no lines: have an alert or dashboard that reads its `agent_filter_lines_dropped_total` read
  `agent_filter_bytes_saved_total` instead. Name an info metric in a rule with its `_info`, as `build_info`, which
  matches in every format; `build` alone matches it only in OpenMetrics.
- For such a job, the `accept` header a `MetricsSource` of your own is given offers protobuf, where it held only text
  formats. One that writes only text needs no change. One that chooses its writer by that header, as with the Prometheus
  client's `ExpositionFormats.findWriter(accept)`, must return that writer's content type, not a fixed one, and must use
  a text writer when the one it found says `isAvailable()` is false. An app without the client's
  `prometheus-metrics-exposition-formats` module can't write protobuf, though `findWriter` still picks it, and the
  scrape fails with a 503. If the source only writes a registry, serve that with `source(path, registry)` instead, which
  does both by itself.
- A path with a metric filter gives a Prometheus whose `metric_name_escaping_scheme` is `dots` or `values` its names
  with underscores instead: change the rules, queries, and alerts written for those spellings. Have a rule for a name
  with a dot match it both ways, as `billing[._]secret.*` does.
- A scrape can't change or add to a query parameter that a filtered path's URL sets, such as `collect[]`. If a job's
  `params` does, set the parameter in only one of the two
  ([the query parameters a filter lets through](configuration/agent.md#filter-query-params)).
- A `PrometheusRegistry` the agent serves in-process obeys the Prometheus Java client's `io.prometheus.exporter.filter`
  settings, such as `io.prometheus.exporter.filter.metric_name_must_not_start_with`, where the agent served every
  metric. An app that sets them no longer gives Prometheus the metrics they exclude through the agent. To go on getting
  one, take it out of the settings. Micrometer's and Spring Boot's own endpoints don't apply these settings, so in such
  an app the agent's path now has less than the app's endpoint. The path `agentMetricsAt` gives the agent's own metrics
  doesn't follow them ([Metrics Served In-Process](embedded-agent.md#metrics-served-in-process)).
- If a scrape job names metrics of such a registry with `name[]`, it can now get more of them: a name also brings each
  metric whose name it starts with, as on the Prometheus Java client's own HTTP server. A job that asks only for
  `http_server_requests_seconds_max`, which Micrometer keeps beside a timer, now gets the `http_server_requests_seconds`
  histogram too. Drop what you don't want with the path's [metric filter](configuration/agent.md#metric-filtering), or
  with the job's `metric_relabel_configs`.
- A path's metric filter now covers text that isn't valid UTF-8 too. With only a `metricNameAllow` list, a path whose
  target puts another encoding in a label then gives only what the list names.
- The agent goes out through the HTTP proxy that `HTTPS_PROXY` names in the app's environment, in capitals or lower
  case, where it ignored the variable and connected directly. An app that sets it for its own requests changes the
  agent's route too, and the agent can't connect if the HTTP proxy won't tunnel to the Prometheus Proxy: many tunnel to
  port 443 alone, not 50051. To keep the agent direct, add the Prometheus Proxy's host to the app's `NO_PROXY`. In a
  container, [Docker may have set `HTTPS_PROXY`](docker.md#dockers-http-proxy). The JVM's own proxy settings,
  `-Dhttps.proxyHost` or the app's default `ProxySelector`, take precedence over the variable.
- A proxy address with anything after its host and port, such as `https://proxy.example.com/`, fails the start, even as
  one of several. Most such agents never connected: they used port 443 with TLS, and 80 without, though the log named
  50051. If yours connects, as through nginx on port 443, its app runs on without its metrics once you upgrade, or
  doesn't start where the agent is required or `start()` is called. So look at what the app gives `proxy()`, the
  `proxy` property, `PROMETHEUS_PROXY`, or `PROXY_HOSTNAME`, and write the host and that port before you upgrade:
  `proxy.example.com:443`. An `http://` or `https://` in front is still fine. A host the agent could never dial, such as
  `127.1`, fails the start too, where 4.11.0 found out only when it got to it in the list.
- In an app whose JVM has an HTTP proxy, from `-Dhttp.proxyHost`, `-Dhttps.proxyHost`, or the app's default
  `ProxySelector`, the agent scrapes through it a target that it scraped directly: a path whose URL has a login with a
  space, a tab or another control character, a backtick, or one of `"<>[]^{|}` that isn't percent-encoded. To keep such
  a target direct, add its host to `-Dhttp.nonProxyHosts`, or have the app's selector leave it direct.
- The certificate of an HTTPS target, a path given by its URL, must name the URL's host in its `subjectAltName`, as
  Prometheus requires of a target it scrapes directly: a host name for a host name, and an IP address for an address.
  One with only a common name, or only names of the other kind, is refused, even at an address whose reverse DNS name it
  has, and the path answers 503. Before you upgrade, put a name the certificate has in the URL, or give the target a
  certificate that names what's there
  ([What a Target's Certificate Must Name](security/index.md#what-a-targets-certificate-must-name)). An agent that
  trusts every certificate, with `agent.http.enableTrustAllX509Certificates`, which is for development only, still takes
  one with only a common name ([Trusting Any Certificate](security/index.md#trusting-any-certificate)). A path the agent
  serves in-process has no certificate.
- `startAsyncAgent` and `startSyncAgent` read the files a config includes when it's given by its name alone, as
  `"agent.conf"`, where they skipped them without a word, and, however it's given, those of a file it includes by its
  name alone, as `include file("other.conf")`. Settings in an included file that never applied now do, and an error in
  the file fails the start: look for `include` in such a config or file before you upgrade. An included file that's
  skipped, as one that can't be read, is now logged.
- With `agent.discovery`, a [discovery file](configuration/agent.md#dynamic-target-discovery) with no `paths` key, such
  as an empty one or one of comments alone, no longer removes the discovered paths: the agent keeps them and logs a
  warning. If a script empties the file to remove every path, or leaves the key out when it has none, have it write
  `paths = []` instead, which still removes them.
- `agent.proxy.httpProxy` names an HTTP proxy for the agent alone, with a login in its URL if it takes one
  ([Going Out through an HTTP Proxy](configuration/agent.md#going-out-through-an-http-proxy)). A Spring Boot app whose
  Actuator endpoints show values has to mask that login itself
  ([Secrets in Actuator's Endpoints](spring-boot-starter.md#secrets-in-actuators-endpoints)).
- An agent token with a character a gRPC header can't carry, such as a tab, an accented letter, or a line break in the
  middle, fails the start, naming the setting. A line break at the token's end is dropped, so a token read from a file
  works, with a proxy from 4.11.0 or earlier too if the proxy's token has no line break. If the agent has run with such
  a token, make a new one when you upgrade
  ([What a Token Can Hold](security/index.md#what-a-token-can-hold)).
- An empty `agent.internal.zipkin.serviceName` fails the start while [tracing](advanced.md#zipkin-tracing) is on.
  Through 4.11.0, the agent started and never connected.
- On Spring Boot 4.0.7 or earlier, set `netty.version` to `4.2.22.Final` before you upgrade, or move to 4.0.8 or later.
  Those releases set a Netty the agent can't run on. Through 4.11.0, the agent started and never connected. It now
  refuses to start, so an app that marks the agent required, or calls `start()`, no longer starts.
- The same goes for a Maven app that lists a library on an older Netty before the agent, such as Lettuce 6 or Redisson
  3: import Netty's BOM first ([An App with the Same Libraries](embedded-agent.md#an-app-with-the-same-libraries)).
- In a Gradle app, the agent, with the Ktor plugin or without it, raises every Ktor module to its version, 3.6.3, or
  keeps a later one. Through 4.11.0 it raised only the modules it uses, and an app on an older Ktor could fail as it
  started, or, on Ktor 3.2 or 3.3 with `ktor-server-metrics-micrometer`, answer each request to a route with a 500.
- htmx's WebJar, `org.webjars.npm:htmx.org`, no longer arrives through the agent, which now holds the two files its
  dashboard serves. If your app's pages use the WebJar and the app doesn't declare it, declare it. An app that declares
  another version keeps that one, and the agent's dashboard works beside it, where one of the two lost its scripts.
- In a Maven app, the agent brings `kotlin-reflect` 2.2.21, where it brought 2.5.0, so that it runs on the older
  `kotlin-stdlib` a library listed before it, such as OkHttp 5, may bring. If your app needs a later one, declare it.
- The agent runs on protobuf-java 4.31.1 or later, where it needed 4.36.2, which your build still gets unless a library
  you list before the agent, or a BOM you import, sets an older one, as MySQL's driver and Google Cloud's BOM do.
- With a protobuf-java or a Netty too old for it, the agent refuses to start, naming the version found. Unless it's
  required, `startIfConfigured()`, the Ktor plugin, and the Spring Boot starter log that and run the app without the
  agent. They do the same when another library lacks a class or a method the agent's start needs. Through 4.11.0, the
  app ended at startup, or its agent never connected.

## Upgrading from 4.10.0

- A `PrometheusRegistry` served in-process, with `source(path, registry)`, the Ktor plugin, or the Spring Boot starter,
  to a Prometheus that allows UTF-8 names, as Prometheus 3 does, writes a metric or label name outside the legacy
  character set as it is, as the Prometheus client's own HTTP handler does. A counter named `my.requests` is stored as
  `my.requests_total`, where earlier releases stored `my_requests_total`. Change the queries, rules, alerts, and
  dashboards that name such a series with underscores, or set the scrape job's `metric_name_escaping_scheme` to
  `underscores`.
- Inside the Ktor plugin's `agent { }` block, `path`, `registry`, `labels`, `enabled`, and `required` no longer compile
  without a receiver. Each set the install block's property after the plugin had read it, so it did nothing. To read
  one there, name its receiver, as `this@install.required`.
- `BaseOptions.dynamicParams` is a read-only `Map`, so Kotlin code that changed it no longer compiles. Code compiled
  against an earlier release runs unchanged.
- `EmbeddedAgentInfo` gains `isRunning` and `failure`, which tell an agent that stopped for good from one reconnecting.
  The Spring Boot starter's `prometheusAgent` health component shows a stopped agent as UNKNOWN, with `proxy`
  `stopped`, where it showed `reconnecting`.
- `start()` fails on a certificate or trust collection that holds only OpenSSL `BEGIN TRUSTED CERTIFICATE` blocks,
  and the agent sends a config URL's user info to its server as Basic auth, as a standalone agent does
  ([Upgrading](upgrading.md#upgrading-from-4100)).

## Upgrading from 4.9.0

- The agent, the Ktor plugin, and the Spring Boot starter depend on the Ktor server modules they use rather than
  `io.ktor:ktor-server`, which brought every Ktor server plugin onto the app's classpath. An app that uses a Ktor
  server plugin it didn't declare, which came with the agent, must now declare it.
- `start()` fails on a path of `.` or `..`, percent-encoded or not, one with a `\` or an encoded `/` or `\`, and one
  with an invisible formatting character, such as U+202E, whether a `source()`'s or a configured one, and
  `startIfConfigured()` returns null. So does an agent dashboard `path` other than letters, digits, `-`, `.`, `_`, and
  `~` between slashes, while the agent's dashboard is on.
- The agent's dashboard, without a login or `allowedHosts`, answers only to `localhost`, the machine's host name, the
  name it listens on, and IP addresses: list the names viewers use in `allowedHosts`, or set a login.
- The agent warns at startup when a setting sets `http.clientTimeoutSecs` or `internal.cioTimeoutSecs`, which have no
  effect: remove it.

## Upgrading from 4.8.0

- An app written in Kotlin needs Kotlin 2.4 or later to compile. The agent, the Ktor plugin, and the Spring Boot
  starter are built with Kotlin 2.5, and Kotlin 2.3 refuses their classes on the compile classpath, even where the
  app's code names none of them: `module was compiled with an incompatible version of Kotlin. The binary version of its
  metadata is 2.5.0, expected version is 2.3.0`. 4.8.0 compiled with Kotlin 2.3. A Java app isn't affected.
- The agent logs a WARN at startup for each setting it's given that isn't one, naming the nearest: a key of the
  `Config` given to `startAsyncAgent`, a `setting()` key, and the Ktor plugin's and the Spring Boot starter's
  `settings` keys. The Ktor plugin warns the same way about a key of its `prometheus-proxy.agent` section that it
  doesn't read. Such a setting never had an effect: fix its name.

## Upgrading from 4.7.0

- The agent's relayed [dashboard](agent-dashboard.md#showing-it-on-the-proxy) shows on any proxy with
  `proxy.dashboard.agentScreens` on, through the agent's connection, whether or not the app turns its direct dashboard
  on: its paths, target URLs, scrapes, and activity, to everyone who can sign in to that proxy's dashboard. To keep the
  app's agent off every proxy, call `setting("dashboard.showOnProxy", false)`, or set the Ktor plugin's or the Spring
  Boot starter's `settings.dashboard.showOnProxy` to `false`. Unless you do, an agent with its direct dashboard off now
  keeps its activity feed in memory, within `dashboard.activityLogSize`, and refuses to start with a
  `dashboard.refreshIntervalSecs`, `dashboard.pathHistorySize`, or `dashboard.activityLogSize` that isn't positive;
  4.7.0 checked only the last two, and only with the direct dashboard on.
- The agent's direct [dashboard](agent-dashboard.md), when it's on, allows framing by default, so any page can show it
  in a frame, such as a portal's. 4.7.0 refused framing on every dashboard response. To keep refusing it, call
  `setting("dashboard.framingEnabled", false)`, or set the Ktor plugin's or the Spring Boot starter's
  `settings.dashboard.framingEnabled` to `false` (see [Exposure](dashboard-exposure.md#exposure)).
- `shutdown()` and `close()`, and `Agent.stop()`, throw an `IllegalStateException`, with the
  `java.util.concurrent.TimeoutException` as its cause, for an agent without a `stopTimeout` that doesn't stop within
  30 seconds. Through 4.7.0 they threw the `TimeoutException` itself, which they didn't declare, so Java code couldn't
  catch it, and a catch of `RuntimeException` missed it. Kotlin code that caught `TimeoutException` there should catch
  `IllegalStateException` (see [`EmbeddedAgentInfo`](embedded-api.md#embeddedagentinfo)).
- The Spring Boot starter's stop waits for the agent at most its new `prometheus-proxy.agent.stop-timeout`, 30 seconds
  by default, then returns, with a warning, and the agent goes on stopping on a separate daemon thread. Through 4.7.0
  it waited the agent's 30 seconds, then threw out of `stop()`. Set `stop-timeout` inside the window your platform
  gives the app to stop (see [Properties](spring-boot-starter.md#properties)).
- `startIfConfigured(onFailure)` logs an exception its `onFailure` throws, and still returns `null`, as it does for the
  handlers the builder's new `onFailure` adds. Through 4.7.0 the exception escaped the call. An app that can't run
  without its agent should call `start()`, which throws, instead.
- An agent refuses a path of more than one segment, such as `app/metrics` or `//metrics`, which no scrape could reach:
  through 4.7.0 the agent started with it and served nothing there. A `pathConfigs` entry in the config
  `startAsyncAgent()` is given now fails its start with `ConfigLoadException`, naming the path. The builder's `path()`,
  `scrapeSelf()`, `source()`, and `agentMetricsAt()` throw it as they're called, before `startIfConfigured()` can catch
  it. A Ktor plugin or Spring Boot starter path, its `path`, `metrics-proxy-path`, or a `paths` entry's, keeps the agent
  off, telling the `onFailure` handlers, or fails a `required` agent's app. Give each path one segment, such as
  `app_metrics`.
- The builder's `path()` throws `ConfigLoadException` for a blank URL, and `path()` and `scrapeSelf()` for `/` alone as
  a path, as they're called. Through 4.7.0 they took them, and the agent skipped the target at startup with only a
  warning. A Ktor plugin or Spring Boot starter `paths` entry without a `url`, as an unset environment variable leaves
  it, or with `/` alone as its `path`, therefore keeps the agent off, telling the `onFailure` handlers, or fails a
  `required` agent's app, where the agent started without that target. Give the entry its URL, or leave it out. A file
  `path` or `labels` the Ktor plugin can't read, such as `labels = "team=web"` where a section belongs, fails the
  agent's start in the same way, where it failed `install(PrometheusProxyAgent)`, the agent enabled or not.
- An agent refuses to start with a proxy endpoint it can't dial: one with no host, such as `:50051` or `[]`, or with
  anything but `:port` after a bracketed IPv6 address, such as `[::1]50051`, whether it comes from `proxy()`,
  `fromEnvironment()`'s `PROMETHEUS_PROXY`, a `setting()`, or `PROXY_HOSTNAME`. `start()` throws
  `ConfigLoadException`, naming it, and `startIfConfigured()` logs that and returns `null`. Through 4.7.0, as the only
  or first endpoint, one with no host failed the start with a less clear message; as a later failover entry, it let the
  agent start and failed each connect that reached it, and `[::1]50051` dialed `[::1]` on the default port. Write the
  endpoint in full, such as `[::1]:50051`.
- A TLS certificate, key, or trust collection file that exists but can't be read, such as one the app's user may not
  open, and TLS material the agent can't build its TLS context from, fail the start with `ConfigLoadException`, naming
  the setting, as any setting the agent rejects does. Through 4.7.0 they reached the app as a `FileNotFoundException`
  or an `SSLException`. Code that caught either there should catch `ConfigLoadException`.

## Upgrading from 4.6.x

- The agent no longer brings Logback. Through 4.6.0, `ch.qos.logback:logback-classic` came with it, at runtime
  scope, and displaced an application's SLF4J provider: Spring Boot failed to start an app on Log4j2, or ignored
  its Log4j2 configuration. The agent's loggers now go to your application's provider. An application that logged
  through the Logback the agent brought, with no SLF4J provider of its own, now gets SLF4J's warning that it found
  none, and no logs, so add Logback to it (see [Logging](embedded-debugging.md#logging)).
- The agent reads `DASHBOARD_ENABLED`, `DASHBOARD_PORT`, `DASHBOARD_PATH`, `DASHBOARD_HOST`, `DASHBOARD_USERNAME`,
  `DASHBOARD_PASSWORD`, and `METRICS_PROXY_PATH` from your application's environment, which through 4.6.0 only the
  proxy read, or nothing did. If your application sets any of them for its own use, the agent now opens its dashboard,
  on port 8095 unless `DASHBOARD_PORT` names another, or serves its metrics at that path, and a value it can't parse,
  such as an empty `DASHBOARD_PORT`, or a dashboard port that's taken, fails its start.
- An agent started with `startAsyncAgent()` or `EmbeddedAgentConfig` registers no JVM shutdown hook. Through 4.6.0 it
  did, and on SIGTERM it stopped at the same time as your application's hooks, in no set order. Stop it with
  `shutdown()` or `close()` where your application stops its services (see
  [`EmbeddedAgentInfo`](embedded-api.md#embeddedagentinfo)); one that's never stopped ends with the JVM, without draining the scrapes
  in flight.
- An agent started with `startAsyncAgent()` or `EmbeddedAgentConfig` runs on a daemon thread, so it no longer keeps the
  JVM running. Through 4.6.0 its thread did: an application that failed after starting the agent never exited, and a
  program whose `main()` only started the agent kept running. That program now exits at once, unless the agent's admin
  or metrics port is on, whose servers' threads keep the JVM running until the agent stops. Keep `main()` running for
  as long as the agent is needed, or start the agent as the standalone agent does, with `startSyncAgent()`.
- In an application on Spring Boot 4.0 or 4.1, set `kotlin-coroutines.version` to `1.11.0` and
  `prometheus-client.version` to `1.10.0`: Spring Boot's dependency management sets kotlinx-coroutines and the
  Prometheus Java client below the versions the agent runs on. The agent now checks both as it starts, and refuses to
  start with either too old, naming the property to set, where it failed once it ran. Spring Boot 4.0.7 and earlier
  need `netty.version` set to `4.2.22.Final` too, and Spring Boot 4.2 needs none of them
  (see [Spring Boot Starter](spring-boot-starter.md)).
- A JVM `Error`, such as an `OutOfMemoryError`, in the agent's connection to the proxy stops the agent, as one in a
  scrape already did, and the app runs on without it, with `isConnected` false. Through 4.6.0 it ended only the
  connection, and the agent reconnected and ran on in whatever state the `Error` left it in.

## Upgrading from 4.4.x

- `startAsyncAgent()` throws `ConfigLoadException` for a config that loads but holds a setting the agent can't use,
  as listed under [`Agent.startAsyncAgent()`](embedded-api.md#agentstartasyncagent). Through 4.4.2 those escaped as an
  `IllegalArgumentException` or a Typesafe `ConfigException`, and a `ConfigException`'s message began with the config
  URL, credentials included. Code that caught either should catch `ConfigLoadException`; the
  `IllegalArgumentException` is now its cause.
- The library jar no longer carries a `logback.xml`. Through 4.4.2 it did, and Logback, and Spring Boot ahead of
  your `logback-spring.xml`, took it for your application's configuration. An application with no Logback
  configuration of its own now gets Logback's default, which logs everything at DEBUG, so add one (see
  [Logging](embedded-debugging.md#logging)); one whose configuration was being replaced gets it back.
- Maven builds now get Jackson 2.23.0 and netty-tcnative 2.0.86.Final, natives included, through the agent, where
  they got Jackson 2.12.7 and the 2.0.84.Final natives. A Jackson your build declares itself still wins.
- The agent's generated gRPC classes need protobuf-java 4.31.1 or later. Maven and Gradle builds now resolve 4.36.2
  through the agent, where they got 3.25.9. Your code generated by protoc 3.x keeps working on it. A build that pins
  protobuf-java to 3.x must move the pin to 4.31.1 or later, or the agent refuses to start.

## Upgrading from 4.1.x

- The agent moved from the Prometheus Java client 0.x (`io.prometheus:simpleclient` 0.16.0) to 1.x
  (`io.prometheus:prometheus-metrics-core` 1.9.0), and its metrics now register in the 1.x default registry. A
  host that serves the 0.x `CollectorRegistry` no longer exposes them. To serve both from one endpoint, serve the
  1.x registry and bridge your 0.x metrics into it: add `io.prometheus:prometheus-metrics-simpleclient-bridge`,
  at the same version as the `prometheus-metrics-core` the agent brings, and call
  `SimpleclientCollector.builder().register()` once at startup.
- `simpleclient` no longer arrives through the agent. If your application relied on getting it that way,
  declare it yourself.
- With the agent's metrics endpoint on, the `_created` series of its counters and histograms are gone (set
  `IO_PROMETHEUS_EXPORTER_INCLUDE_CREATED_TIMESTAMPS=true` to bring them back), and with the JVM exports on, the
  JVM memory metrics are renamed (see [JVM Metrics](monitoring.md#jvm-metrics)).

## Upgrading from 4.0.x

- `grpc-netty-shaded` no longer arrives through the agent, which uses the unshaded `grpc-netty` transport.
  If your application relied on getting it that way, declare it yourself.
- `startAsyncAgent()` now waits for the agent to start and throws if it fails, where it used to return a
  handle to an agent that had failed (see [`Agent.startAsyncAgent()`](embedded-api.md#agentstartasyncagent)).
- When a config URL's error message has to be redacted, the `ConfigLoadException`'s cause is a stand-in
  exception with the redacted message and the original stack trace, not Typesafe's `ConfigException`, so
  code that checks `cause is ConfigException` no longer matches it.
