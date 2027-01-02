# Release Notes — Prometheus Proxy

---

## Unreleased

### Before you upgrade

- **Prometheus can stop storing the classic series of some histograms.** Earlier releases gave Prometheus text, whatever
  it asked for. Once the proxy and the agent are both upgraded, a job that asks for protobuf gets it, as when it scrapes
  the target directly. Prometheus then usually stores no `_bucket`, `_sum`, or `_count` series for a histogram that has
  a native form, as the Prometheus Java client's do by default, so queries, rules, alerts, and dashboards that read them
  find nothing new, though `up` stays 1. These settings make a job ask for protobuf:
  - `scrape_native_histograms: true`, on the job or under `global`, from Prometheus 3.8.
  - `--enable-feature=native-histograms`, for every job, before Prometheus 3.9.
  - `PrometheusProto` in `scrape_protocols`, or the feature flag `created-timestamp-zero-ingestion` or `st-storage`.
    With only these, Prometheus 3.8 and later keep the classic series, and earlier releases store neither form. Before
    2.53, the scrape fails: keep the job on text, as the next point shows.

  To check a job on Prometheus 2.49 or later, find it on its Status → Configuration page: the job asks for protobuf if
  its `scrape_protocols` there names `PrometheusProto`, and is unchanged if not.

  To keep the classic series of a histogram that has both forms, set `always_scrape_classic_histograms: true` on the job
  before you upgrade, or, on Prometheus 2.x, from 2.45, `scrape_classic_histograms: true`. A histogram with only a
  native form loses its `_sum` and `_count` series even so: keep the job on text, as the next point shows, until nothing
  reads them. Go's client makes one when it's given a `NativeHistogramBucketFactor` and no `Buckets`, and the Java
  client with `nativeOnly()`. See
  [Native Histograms](https://prometheus-proxy.com/configuration/agent/#native-histograms).
- **Such a job can also store some names and labels another way,** as it does when it scrapes the target directly. From
  Prometheus 3.4, a Go target's names and labels with dots come with underscores, for counters and gauges too:
  `http.server.duration` becomes `http_server_duration`. On Prometheus 2.x, whole numbers in `le` and `quantile` labels
  change for a target that doesn't serve OpenMetrics: `le="1"` becomes `le="1.0"`, and
  `go_gc_duration_seconds{quantile="1"}`, which most Go programs have, becomes `{quantile="1.0"}`.

  Until you've changed the queries, rules, alerts, and dashboards that read the old ones, keep the job on text, which
  leaves native histograms off it. Nothing it stores then changes:
  - On Prometheus 3.x, set
    `scrape_protocols: [OpenMetricsText1.0.0, OpenMetricsText0.0.1, PrometheusText1.0.0, PrometheusText0.0.4]` on it.
  - On 2.49 to 2.55, set the same list without `PrometheusText1.0.0`.
  - Before 2.49, which has no `scrape_protocols`, run Prometheus without `--enable-feature=native-histograms`, which
    leaves native histograms off every job.
  - If the job has a `scrape_protocols` list already, or takes one from `global`, give it that list without
    `PrometheusProto` instead.
- **A path with a metric filter that such a job scrapes is now filtered in protobuf.** Protobuf has no lines, so the
  path's `agent_filter_lines_dropped_total` stops growing: have an alert or dashboard that reads it read
  `agent_filter_bytes_saved_total` instead, which counts both formats. A filter rule that names an info metric without
  its `_info`, such as `build` for `build_info`, matched it in OpenMetrics and doesn't in protobuf: write it with the
  `_info`, which matches in every format.
- **Check your metric filter rules for names with dots.** A name such as `billing.secret.total` reaches the filter as it
  is or as `billing_secret_total`, whichever the scrape asks for, so a rule has to match both, as `billing[._]secret.*`
  does. And a Prometheus whose `metric_name_escaping_scheme` is `dots` or `values` now gets a filtered path's names with
  underscores: change the rules, queries, and alerts written for those spellings.
- **A scrape can't change a query parameter that a filtered path's `url` sets.** On a path with a metric filter, the
  agent now leaves such a parameter out of what it adds from the scrape. If a job's `params` changes or adds to one,
  such as `collect[]`, set it in only one of the two. A path with no filter is unchanged.
- **A metric filter now covers text that isn't UTF-8 too.** When a target puts another encoding in a label, such as a
  name in Latin-1, the agent now drops what the path's rules drop from that answer as well. A path with only a
  `metricNameAllow` list then gives only what the list names: check that it names what you read. The label itself is
  stored as before, with the character U+FFFD in place of what isn't UTF-8. `agent_filter_fail_open_total` no longer
  counts such an answer: look for `is not valid UTF-8` in the agent's log.
- **If you embed the agent, check whether your app filters its metrics.** A `PrometheusRegistry` the agent serves
  in-process now obeys the Prometheus Java client's `io.prometheus.exporter.filter` settings, as the client's own HTTP
  server does. If the app sets them, the metrics they exclude are gone from the agent's path once you upgrade. See
  [Upgrading an Embedded Agent](https://prometheus-proxy.com/embedded-upgrading/#upgrading-from-4110).
- **A scrape job with `name[]` can get more metrics from an embedded agent.** For a registry the agent serves
  in-process, a name now also brings each metric whose name it starts with, as on the Prometheus Java client's own HTTP
  server. A job that asks only for `http_server_requests_seconds_max`, which Micrometer keeps beside a timer, now gets
  the `http_server_requests_seconds` histogram too. Drop what you don't want with the path's
  [metric filter](https://prometheus-proxy.com/configuration/agent/#metric-filtering), or with the job's
  `metric_relabel_configs`.
- **An agent with `HTTPS_PROXY` in its environment now goes out through that HTTP proxy.** Earlier releases ignored the
  variable, in capitals or lower case, and connected directly. An agent on a machine that sets it for other programs, or
  in an app that does, changes its route as it's upgraded, and can't connect if the HTTP proxy won't tunnel to the
  Prometheus Proxy: many tunnel to port 443 alone, not 50051. To keep the agent direct, add the Prometheus Proxy's host
  to `NO_PROXY` before you upgrade it. An agent whose JVM is given `-Dhttps.proxyHost` keeps the route it has.
- **In Docker, check for an `HTTPS_PROXY` you didn't set.** Docker adds it to each container when its own config,
  `~/.docker/config.json`, names an HTTP proxy, and that one can't find a container or a compose service by its name. An
  agent that reaches its proxy by such a name needs `NO_PROXY` set to it, as `NO_PROXY: proxy`, or it can't connect once
  it's upgraded. If you started from `etc/compose/proxy.yml` or the docs' Docker commands, add it: they now have it. See
  [Docker's HTTP Proxy](https://prometheus-proxy.com/docker/#dockers-http-proxy).
- **Check your agents' proxy addresses for anything after the host and port.** The agent now refuses to start with an
  address such as `https://proxy.example.com/`, whether it's in `--proxy`, `PROXY_HOSTNAME`, the config, a chart's
  values, or an app's code, and even when it's only one of a failover list. Most such agents never connected: they used
  port 443 with TLS, and 80 without, though the log named 50051. One that does connect, as through nginx on port 443,
  stops at its upgrade, so write the host and that port before you upgrade it: `proxy.example.com:443`. An `http://` or
  `https://` in front is still fine. The agent also refuses a list with a host it could never dial, such as `127.1`,
  which earlier releases found out only when they got to it.
- **Settings in included files may start to apply.** When a config was given by its name alone, as in
  `--config proxy.conf` or `PROXY_CONFIG=proxy.conf`, earlier releases skipped the files it includes, without a word.
  However the config was given, they also skipped those of a file it includes as `include file("other.conf")`, by its
  name alone. Now they're all read. Tokens in one then refuse the agents that don't send them, TLS settings refuse those
  without TLS, and an error in one stops the proxy or agent from starting. Before you upgrade, look for `include` in
  each config and file named either way, and read what it names. To see what will change, give the release you run now
  the same names as `./proxy.conf` and `include file("./other.conf")`. Every other include is read as it was.
- **A proxy or an agent whose heap runs out now ends, so give each one a restart policy.** The Docker images, the Helm
  charts, and the Homebrew formulas now run the JVM with `-XX:+ExitOnOutOfMemoryError`, which ends the process with
  status 3. Earlier releases might go on, though often without serving anything. When it's the proxy that ends, every
  agent connects again once it's back. Kubernetes and `brew services` start it again by themselves, but a container or a
  service with no restart policy now stays stopped: run a container with `--restart unless-stopped`, or
  `restart: unless-stopped` in Compose. In a systemd unit, add the flag before `-jar`, as
  [Running as a Service](https://prometheus-proxy.com/production/#running-as-a-service) does, and run
  `sudo systemctl daemon-reload` before you restart the service. If one ends more than once, give it more heap. An app
  that embeds the agent isn't changed.
- **The proxy refuses to start with a private key that isn't its certificate's.** Such a proxy started before, but no
  agent could connect to it. The log names both settings.
- **The proxy and the agent refuse to start with tracing on and an empty `internal.zipkin.serviceName`.** They started
  before, but no agent could connect to such a proxy, and such an agent never connected. Give the setting a name, or
  leave it out for the default.
- **An agent whose JVM has an HTTP proxy may scrape a target through it that it scraped directly.** With
  `-Dhttp.proxyHost` or `-Dhttps.proxyHost`, or an app's default `ProxySelector`, a target went past that HTTP proxy if
  the login in its URL had a space, a tab or another control character, a backtick, or one of `"<>[]^{|}` that wasn't
  percent-encoded. To keep such a target direct, add its host to `-Dhttp.nonProxyHosts`, or have the app's selector
  leave it direct.
- **Check your agent tokens for characters a gRPC header can't carry.** The proxy and the agent now refuse to start with
  a token that has one, such as a tab, an accented letter, or a line break in the middle, and the log names the setting.
  Printable ASCII, spaces included, is fine. A line break at the end is dropped, so a token read from a file works, but
  only once both sides are upgraded: until then, take it out of the token. If a JVM agent has run with such a token,
  make a new one when you upgrade. The proxy also refuses to start with a token, `proxy.agentToken` or an identity's,
  that holds nothing but line breaks, and with two tokens that differ only in the line break at the end.
- **An HTTPS target's certificate must name the host in the target's URL.** The agent now looks for it in the
  certificate's `subjectAltName`, as Prometheus does when it scrapes a target directly: a host name for a host name, and
  an IP address for an address. A target fails with a 503 if its certificate has only a common name, as `openssl` and
  `keytool` make by default, or only names of the other kind. That includes one at an IP address whose certificate names
  its host but not the address, even the host that reverse DNS gives for it. To see what a target's certificate names:

  ```shell
  openssl s_client -connect app.internal:8443 </dev/null 2>/dev/null |
    openssl x509 -noout -text | grep -A 1 "Subject Alternative Name"
  ```

  If that prints nothing, and the target is up, its certificate names nothing that counts. If it names the target in
  another way, put that name in the path's `url`. If not, give the target a certificate that does, before you upgrade
  the agent. This makes one that signs itself, for a host name and for an address. Leave out the one the URL doesn't
  use:

  ```shell
  openssl req -x509 -newkey rsa:2048 -nodes -days 365 -keyout app.key -out app.crt \
    -subj "/CN=app.internal" -addext "subjectAltName=DNS:app.internal,IP:10.0.0.5"
  ```

  Or with `keytool`:

  ```shell
  keytool -genkeypair -alias app -keyalg RSA -validity 365 -dname "CN=app.internal" \
    -ext "SAN=dns:app.internal,ip:10.0.0.5" -keystore app.p12 -storetype PKCS12 -storepass changeit
  ```

  An agent that has the old certificate in its trust store needs the new one there too, under another alias, and a
  restart, before the target changes to it.
  [What a Target's Certificate Must Name](https://prometheus-proxy.com/security/#what-a-targets-certificate-must-name)
  has the command. Two cases differ:
  - With `--trust_all_x509`, which is for development only, the agent still takes a certificate with only a common name
    and, at a host name or an IPv4 address, one with only names of the other kind. At an IPv4 address, it now refuses
    one that names only other addresses.
  - At an IPv4 address, the agent now asks for the certificate by the address, where it gave its reverse DNS name. A
    target that picks its certificate by the name it's asked for, and refuses the address, needs its host name in the
    `url`.
- **An empty discovery file no longer removes the discovered paths.** With `agent.discovery`, a file with no `paths`
  key, such as an empty one or one of comments alone, now counts as a failed read: the agent logs a warning and keeps
  the paths it last read. If a script empties the file to remove every path, or leaves the key out when it has none,
  have it write `paths = []` instead, which still removes them all. Do so too for a file that starts empty, or the
  agent's discovery shows as failed until it's filled.
- **The agent's `Cannot connect to proxy` line ends differently.** It gives the cause, such as
  `ConnectException: Connection refused`, in place of gRPC's status, most often
  `StatusException: UNAVAILABLE: io exception`. Change a log alert that matches `UNAVAILABLE` there to match the start
  of the line.
- **With `--log_level debug`, the proxy logs a line for each request to its scrape port.** The docs said so, but since
  4.10.0 it hadn't. To go without the lines, set `proxy.http.requestLoggingEnabled = false`. Their logger is now
  `io.prometheus.proxy.RequestLog`. If your Logback config shows them by setting `io.ktor.server.Application` to DEBUG,
  name the new logger there instead.
- **Add two loggers to your copy of `logback/docker-logback.xml`, if you have one.** Set
  `io.grpc.internal.ManagedChannelImpl` and `io.grpc.netty.NettyServerStream` to ERROR, as the file now does, to leave
  out two of gRPC's warnings that repeat. See [Logging](https://prometheus-proxy.com/production/#logging).
- **Load `grafana/alerts.yml` and import the Grafana dashboards again as you upgrade the proxy.** The proxy now counts
  each request for `/` on its scrape port, as a load balancer or an uptime monitor makes every few seconds, under the
  `missing_path` type of `proxy_scrape_requests_total`. It isn't a scrape, so the new `ProxyScrapeSuccessRateLow` rule
  and the dashboards' success and error panels leave it out. The old rule counts it, and can fire on a proxy with
  nothing wrong. In a success rate of your own, divide by `proxy_scrape_requests_total{type!="missing_path"}`, and in a
  count of errors, ask for `type!~"success|missing_path"`. Other rules change too:
  - `ProxyPathRejections` fires once the proxy has refused a path for half an hour that an agent keeps asking for. The
    old rule fired for one by chance, or never, and could fire for frequent deploys, which the new one leaves out.
  - `ProxyPathNotRetried`, a new rule, fires as soon as the proxy refuses a path for a cause that can't clear, such as
    one the agent's token doesn't allow. It can fire as you load it, for a path refused all along.
  - `ProxyAgentConnectRefusals` leaves out the one connect a Go or Rust agent has refused as it finds out that the
    proxy's transport filter is off. Its alerts now have the proxy's `job` and `instance` labels.
  - `ProxyScrapeLatencyHigh` fires above 2.5 seconds, not 2. The old one could fire for scrapes of just over a second.
  - `ProxyBacklogGrowing` is gone. It never fired for a busy agent, whose scrapes wait in the agent. See
    [A Busy Agent](https://prometheus-proxy.com/monitoring/#a-busy-agent) for what to look at.
  - The rules and the panels on the path, agent, and memory limits no longer fail for a moment when another agent takes
    over the path that serves the proxy's metrics.

  Two of the rules fire all the time for a high-availability pair of proxies, as they always did. The docs now give
  [forms of the two for a pair](https://prometheus-proxy.com/production/#alerting-on-an-ha-pair).
- **If a monitor asks the proxy's scrape port for a longer path, such as `/health/live`, have it ask for `/`,** which
  gives it the same 404, or, if you've turned the admin port on (`ADMIN_ENABLED=true`), for `/ping` there, which gives a
  200. Each such request now counts as `invalid_path`, as one for `/health` always did, and lowers the success rate.
- **An agent's backlog no longer includes the scrapes that are running.** `agent_scrape_backlog_size` and the agent's
  `/healthcheck` counted them, up to `agent.http.maxConcurrentClients`. If you raised
  `agent.internal.scrapeRequestBacklogUnhealthySize`, or the threshold of an alert, to make room for them, lower it
  again.
- **A consolidated path's targets get up to half a second less than Prometheus's `scrape_timeout`.** The proxy uses it
  to answer with the other agents' metrics when one target hangs. If a target on such a path takes almost the whole
  timeout, its series now go missing from the path's scrapes, which still succeed with the other agents': raise the
  job's `scrape_timeout`. Other paths' targets keep all of it.
- **A consolidated path's `up` stays 1 while one of its targets hangs, or answers with a web page or JSON.** It was
  usually 0, as the whole scrape failed. The scrape now succeeds without that target's series, so an alert on `up` no
  longer shows it. Alert on the proxy's `proxy_scrape_requests_total` instead: its `type` is `upstream_timed_out` for a
  target that never answers, `timed_out` for an agent that doesn't, and `invalid_response` for a target that answers
  with a page, such as a login page.
- **Check that the targets of a consolidated path end their OpenMetrics answers with `# EOF`.** The format requires that
  last line, which tells a whole answer from one that was cut short. When several agents serve a path, the proxy now
  leaves out an OpenMetrics answer without it, and logs a warning that names the agent. A target that never sends the
  line was merged before, and its series now go missing, though the path's `up` stays 1: have it send the line, or serve
  the text format. Such an answer counts as `invalid_response` too. A path with one agent is unchanged. To check a
  target, run this on its agent's machine, with the target's URL:

  ```bash
  curl -s -H 'Accept: application/openmetrics-text' -w '%{content_type}\n' http://localhost:9100/metrics | tail -2
  ```

  It prints the answer's last line and its content type. If the type is `application/openmetrics-text`, the line has to
  be `# EOF`. With any other type, there's nothing to check.
- **Some consolidated paths found through service discovery start new series, once.** The `agentName` and `hostName`
  labels now list a path's agents sorted by name, not in the order they registered. Where that order differs, the
  path's labels change as you upgrade the proxy. Change a query, rule, or alert that names the old order, as
  `agentName="web-2, web-1"` does.
- **The Helm charts give each pod more memory.** Both charts' memory limit is now 768Mi, from 512Mi, and the proxy's
  memory request 512Mi, from 256Mi, since a pod was killed once its heap had filled. Check that your nodes and quotas
  have the room. The heap is now half of the limit, not three quarters, so check what your values set:
  - With `resources.limits.memory` but not `javaToolOptions`, raise the limit by half to keep the heap you have.
  - With a limit below 512Mi for the proxy, set its `resources.requests.memory` to no more than the limit. Kubernetes
    refuses a request above the limit, so the upgrade fails without it.
  - With `-XX:MaxRAMPercentage=75.0`, the old default, in `javaToolOptions`, change it to 50.0, or the pod can still be
    killed.
  - `helm upgrade --reuse-values` keeps the old limit and the old share. Upgrade with your values file, or, from Helm
    3.14 on, with `--reset-then-reuse-values`.
- **The proxy chart's ServiceMonitor adds a `metrics_path` label.** If you list paths in `serviceMonitor.paths`, each of
  their series, `up` included, starts again as a new one when you upgrade the chart. Change a query, rule, or alert that
  a new label breaks, such as a join that matches on every label. With two paths or more, don't trust the old series of
  a metric that several of them have: Prometheus had stored them as one.
- **The Helm charts refuse half of a TLS config.** The proxy chart needs `tls.secretName` whenever `tls.caFile` is set.
  The agent chart needs both of `tls.certFile` and `tls.keyFile`, or neither, and `tls.secretName` with them. Otherwise
  `helm upgrade` stops with a message that names the missing value, and changes nothing. Set that value before you
  upgrade, or clear the others. If it's `tls.secretName`, clear the others to go on as now: that proxy or agent has been
  running without TLS. Setting `tls.secretName` turns TLS on for that side alone, and agents can't connect until the
  other side has TLS too.
- **If you edited the discovery ConfigMap the agent chart makes, copy its list into `discovery.targets` before you
  upgrade.** The chart's notes told you to edit it, but it belongs to the release, so this upgrade, like any other, puts
  back the list in your values. The targets you added are then gone, and nothing says so. Only Helm 4, and only for a
  release that Helm 4 installed too, fails on the edit instead, naming `kubectl-edit` or whatever changed the ConfigMap;
  if it still does with the list in your values, add `--force-conflicts`. From then on, change the values, or keep the
  list in a ConfigMap of your own, named in `discovery.existingConfigMap`.
- **Behind Envoy, Caddy, an HTTP/2 ingress, or a service mesh, turn the transport filter off.** The proxy now serves one
  agent on a connection while its transport filter is on, which is the default, and refuses a second one there. If
  anything between your agents and the proxy handles HTTP/2 itself, it can put several agents on one connection, and all
  but one of them would lose their paths. Set `proxy.transportFilterDisabled = true` on the proxy and
  `agent.transportFilterDisabled = true` on every agent that uses it, one that connects directly included, at the same
  time, since the proxy refuses an agent whose setting differs. With no agent behind such a thing, or with nginx, which
  already needs this, there's nothing to change. See
  [Transport Filter](https://prometheus-proxy.com/configuration/proxy/#transport-filter).
- **If you embed the agent on Spring Boot 4.0.7 or earlier, set `netty.version` to `4.2.22.Final` before you upgrade,**
  or move to 4.0.8 or later. The agent can't run on the Netty those releases set. It used to start and never connect,
  and now refuses to start, so an app that marks the agent required, or calls `start()`, no longer starts. The same goes
  for a Maven app that lists a library on an older Netty before the agent, such as Lettuce 6 or Redisson 3: import
  Netty's BOM first, as [Embedded Agent](https://prometheus-proxy.com/embedded-agent/#an-app-with-the-same-libraries)
  says.
- **If you embed the agent, check two libraries your app may get through it.** htmx's WebJar,
  `org.webjars.npm:htmx.org`, no longer comes with the agent, and in a Maven app `kotlin-reflect` comes at 2.2.21, not
  2.5.0. Declare the one your app needs in its build. In a Gradle app, the agent now raises every Ktor module to 3.6.3,
  not only those it uses; a later version stays.

### New Features

- **Embed the agent in a Go program,** which then needs no metrics port. Run
  `go get github.com/pambrose/prometheus-proxy/go/agent`, and give the agent the program's metrics handler, such as
  `promhttp.Handler()`. It's a smaller agent than the JVM's, with failover, TLS, tokens, and native histograms, and
  takes back a path another agent took once that agent leaves. The docs site's
  [Go Agent](https://prometheus-proxy.com/go-agent/) page lists what it leaves out. Its versions are separate from the
  proxy's, and at v0 its API may still change. The coding-agent skill covers it too.
- **Embed the agent in a Rust program** too, with the crate `prometheus-proxy-agent`. It takes a closure that gives the
  program's metrics, or a `prometheus-client` registry, and has the Go agent's features. The docs site's
  [Rust Agent](https://prometheus-proxy.com/rust-agent/) page shows it with three metrics libraries, and in a program
  without tokio. Its versions are separate from the proxy's, and at 0.x its API may still change. The coding-agent skill
  covers it too.
- **A demo of the Go agent.** `demos/go` runs three food trucks, Go programs with no HTTP server, on a network whose
  only way out is an HTTP proxy. Its tour shows their metrics in Grafana, order times as native histograms, the agents
  coming back by themselves after the HTTP proxy stops, and a metrics handler that panics or hangs without taking the
  program, or its other metrics, with it. The docs site's [Go Demo](https://prometheus-proxy.com/go-demo/) page walks
  through it.
- **A demo of the Rust agent.** `demos/rust` runs three vending machines, Rust programs with no HTTP server, each in
  someone else's building. Its tour shows their metrics in Grafana, a stolen machine that can't pose as another, with
  mutual TLS and a token for each site, and the machines moving to a standby proxy by themselves when the first goes
  down. The docs site's [Rust Demo](https://prometheus-proxy.com/rust-demo/) page walks through it.
- **Native histograms.** Prometheus reads them only in its protobuf format, which the agent and the proxy now carry as
  the target wrote it. Set `scrape_native_histograms: true` on the scrape job, or, before Prometheus 3.8, run Prometheus
  with `--enable-feature=native-histograms`; the proxy and the agent need no setting. An app that embeds the agent gives
  the native histograms in its registry too, and a path with a metric filter those its filter keeps. A consolidated path
  still gives classic histograms, as does any path whose agent or proxy is older.
- **Reach the proxy through an HTTP proxy.** An agent on a network whose only way out is an HTTP proxy, such as Squid,
  asks it for a tunnel (HTTP `CONNECT`) that carries its connection, TLS included. It follows `HTTPS_PROXY` and
  `NO_PROXY`, as other programs do, or `agent.proxy.httpProxy` names the HTTP proxy for the agent alone, with a login in
  the URL if it takes one. It tries each address of the HTTP proxy's name. The agent logs the HTTP proxy it goes through
  as it starts, and when it can't connect, why: a 407 for a missing login, or a 403 for a port the HTTP proxy doesn't
  tunnel to. Only the connection to the Prometheus Proxy goes through it; the agent scrapes its targets directly.
- **Limit the query a scrape sends to a target.** Some targets take a query parameter that changes the format or
  names of their metrics, such as Netdata's `prefix`, and any client of the scrape port can add one to get around a
  metric filter. Set the filter's new `allowedQueryParams` to the only parameters a scrape may send, or to an empty list
  for none. It works with no metric name rules too: for an exporter that takes the host to probe as a parameter, such as
  blackbox_exporter, name the host in the path's `url`, and an empty list keeps a scrape from changing the probe.
- **Run the proxy in a service mesh.** An Istio or Linkerd mesh puts several agents on one connection to the proxy, and
  their paths go down. Set the proxy chart's new `agentAppProtocol` to `tcp` in Istio, or annotate the proxy's pod in
  Linkerd. The docs site's [Kubernetes](https://prometheus-proxy.com/kubernetes/#in-a-service-mesh) page has both, and
  what to do behind a gateway that routes gRPC.

### Bug Fixes

- **The agent says why it can't connect.** A proxy that's down, a certificate the agent doesn't trust, one that names
  another host, and a proxy without the TLS the agent expects each read `UNAVAILABLE: io exception` in the agent's log
  line and on its dashboard, with the cause only in the log's stack trace. Both now name the cause, and the docs site's
  Troubleshooting page says what to do about each. When the cause changes, such as a proxy that comes back with a bad
  certificate, the agent logs a warning at once, not up to 10 minutes later.
- **A proxy's name can have an underscore.** An agent told to connect to one such as `prom_proxy`, as a Compose service
  or a container can be named, exited with `Invalid host or port`. It now connects. With TLS, set
  `agent.tls.overrideAuthority` to a name without an underscore that the proxy's certificate has, as Java can't check
  one for such a name.
- **The agent hides a login in a proxy's address, which it doesn't use.** It warns of one as it starts.
- **Redeployed containers no longer answer for one another.** When containers on a Docker network were redeployed
  together, one could get the address another had, and for up to 30 seconds the agent's path for one app gave the
  other's metrics, with nothing logged. A standalone agent now keeps a container's address for only 2 seconds, unless
  the container's name has a dot in it. See
  [How Long an Address Is Kept](https://prometheus-proxy.com/production/#address-cache).
- **The embedded agent connects from an app packed into one JAR.** Packed with Shadow or Maven Shade at their defaults,
  an app's agent never connected, though it did in development. It now does, with no change to the build. The app's
  other libraries may still need their files merged, as
  [Packaging the App](https://prometheus-proxy.com/cloud-platforms/#packaging-the-app) shows.
- **A config's includes are read, and logged when they aren't.** The files a config includes were skipped when it was
  given by its name alone, as in `--config proxy.conf`. They're now read. An included file that can't be read, such as
  one a container's user has no access to, is logged as a warning that says why, and one that isn't there gets an
  informational line; before, neither was mentioned. If the proxy or agent mustn't run without a file, write
  `include required("other.conf")`.
- **A config file that can't be read says why.** The error named only the config, whether its name was wrong, its user
  had no access to it, Docker had made a directory in its place, or a file it requires couldn't be read. It now names
  the file and the reason.
- **A restart policy sees a fatal error.** A standalone proxy or agent that a fatal error stopped while it ran ended
  with status 0, which `restart: on-failure` and systemd's `Restart=on-failure` take for a clean stop, so nothing
  started it again. It now ends with status 1.
- **An agent with nothing to serve says so.** An agent whose settings were outside `agent { }` in its config file
  connected, logged no warning, and served no path. It now logs a warning that says where to look.
- **A discovery file read at a bad moment no longer drops your targets.** When the agent read the file just as a script
  had emptied it to write it again, or with `paths` mistyped, it removed every discovered path, and nothing said why. It
  now keeps them and logs a warning.
- **A discovery file on a dead network mount no longer holds the agent.** While a read of the file hung, the agent
  couldn't reconnect after the proxy restarted, and didn't stop when told to. It now does both, and logs a warning about
  the file.
- **A bad discovery file no longer stops the agent.** One with values nested thousands deep did, its static paths with
  it. It now fails the read, as any malformed file does.
- **A target's login in a discovery file stays with the agent.** When the file can't be parsed, the error can quote a
  target's URL. Its login is now masked in what the agent sends the proxy about it, to show on the proxy's screens page.
- **Private keys work in their older forms.** The proxy and the agent refused a key that begins with
  `BEGIN RSA PRIVATE KEY` or `BEGIN EC PRIVATE KEY`, which cert-manager writes by default, and now take it, as a file or
  as an environment variable. A key they still can't use, such as one with a passphrase, is named by its setting, with
  the reason.
- **HTTPS targets work by IP address.** When a target's URL had an IP address, the agent asked reverse DNS for its name,
  and refused a certificate that named the address and a host but not that name. Behind a DNS server that didn't answer,
  each scrape took 10 seconds. An IPv4 address is now checked as it is, and one the agent dials gets no lookup. Use a
  host name for a target at an IPv6 address, or behind the JVM's `-Dhttps.proxyHost`, which still gets one.
- **The agent tries every address of a target's name.** It tried only the first, so every scrape failed for a target
  whose first address was down, and for one at `http://localhost:8000` that listens on IPv6's `::1` alone, as Node's
  servers and the Prometheus Python client's do when given `localhost`.
- **A user name alone in a target's URL is sent.** With `http://token@host/metrics`, for a service whose token is the
  user name, the agent sent no login, and got a 401. It now sends the name with an empty password.
- **An agent token can end in a line break.** A Secret or a file made with `echo` or an editor usually does, and the
  agent couldn't connect with such a token. The proxy and the agent now drop the line break.
- **Logins and tokens are masked in more places.** A login in a target's URL is masked with a `/`, `?`, `#`, or `\` in
  it, and in a URL without a scheme, in what an older agent sends the proxy too. Percent-encode those characters all the
  same: the scrape fails until you do, and a login that begins as a host does, as in `http://ops:80/…@host`, can't be
  told from one and is shown. Once you've percent-encoded a password, change it too. The agent's HTTP client no longer
  gets the login in the URL, only as Basic Auth, so its log lines don't have a percent-encoded login at any level. The
  Spring Boot starter and the Ktor plugin show a secret under a `settings` key written with hyphens, such as
  `agent-token`, and the value of any key the agent doesn't know, such as a misspelled one, only as set or not. The
  error for an option given as `--option=value`, which the proxy and the agent don't take, names the option alone.
- **A target that always gzips its answer can be scraped.** nginx with `gzip_static always`, or an exporter that gzips
  without being asked, was up when Prometheus scraped it directly and always down through the agent, which didn't say
  why. The agent now unzips the answer, and a body up to `agent.http.maxContentLengthMBytes` (10 MiB) unzipped is
  served. If a target uses an encoding the agent can't undo, the scrape fails with a 503, and the agent's log names the
  encoding.
- **Accented letters in labels survive a wrong charset.** When a server added a charset other than UTF-8 to its metrics'
  content type, as Perl's CGI module does, a label such as `Zürich` was stored as `Z?rich`, or Prometheus refused the
  whole answer. The proxy now serves the metrics as UTF-8, as Prometheus reads them. Only the proxy needs the upgrade.
- **A wrong `metrics_path` shows at the proxy.** One with two parts, such as `/app/metrics`, or a slash at its end can't
  match an agent's path. Its scrapes got a 404 that the proxy never logged or counted. They now count as `invalid_path`,
  with a warning in the proxy's log that gives the path.
- **Slow targets alone no longer make an agent unhealthy.** With `agent.http.maxConcurrentClients` at 25 or more, its
  `/healthcheck` could fail with no scrape waiting, and Kubernetes then took the pod out of readiness.
- **The Connection Age panel shows the first agent to leave.** It missed the first one that left for each reason after
  the proxy started.
- **An identity named `none` no longer breaks the proxy's metrics.** With an agent auth identity of that name, the whole
  metrics page could fail while another agent was connecting.
- **`curl -I` of a path that works no longer says 404.** The proxy answers a `HEAD` of it with a 405 and `Allow: GET`,
  and doesn't scrape the target. An uptime monitor that sends a `HEAD` now gets that 405: have it send a `GET` to see
  the target's status. A path with no agent is still a 404. Only the proxy needs the upgrade.
- **A scrape job with `name[]` gets its metrics from an embedded agent.** For a registry the agent serves in-process, a
  series' name, such as `sales_total` or `latency_seconds_count`, found nothing when the metric was declared as `sales`
  or `latency_seconds`. It now finds the metric, as it does on the Prometheus Java client's own HTTP server.
- **A proxy address that never answers no longer holds up a failover.** When a proxy's host is gone, and doesn't even
  refuse connections, an agent with a failover list now tries the next proxy after 10 seconds, not 30. If the proxy's
  name has another address, the agent tries that one first; before, it never got to it. A standalone agent also gets
  past an address whose host takes the connection and then says nothing, in a quarter of a second, if the name has
  another address where a proxy answers.
- **An agent no longer waits on a dead connection for good.** If the proxy's host died just after it took an agent's
  connection, or a firewall answered for a proxy that was down, an agent with one proxy could wait on that connection
  long after the proxy was back, until someone restarted the agent. It now makes a new one within about a minute.
- **An agent whose first connection drops at once connects again.** If you show agents' dashboards on the proxy
  (`proxy.dashboard.agentScreens`, off by default), an agent whose first connection ended just as it registered, as when
  the proxy restarted at that moment, could stay disconnected until someone restarted it, and an app that embeds the
  agent could hang as it stopped it. And the agent no longer warns `Dashboard relay failed`, or counts it, when its
  whole connection drops. Only the agent needs the upgrade.
- **The embedded agent gets along with an app's other libraries.** In a Maven app, adding the agent could break a
  library the app listed before it, even with no proxy set: the calls of Firebase's Admin SDK, the AWS SDK's async
  clients, or OkHttp 5. Beside MySQL's driver or Google Cloud's BOM, the app exited once a proxy was set. All of these
  now work. So does a Gradle app on Ktor 3.2 or 3.3 with Ktor's Micrometer plugin, whose every route answered 500. And
  an app that serves htmx from its WebJar keeps its version of it, beside a working agent dashboard. The docs site's
  [Embedded Agent](https://prometheus-proxy.com/embedded-agent/#an-app-with-the-same-libraries) page says what an app
  on Micrometer 1.16 or older, with gRPC of its own, with a library on an older Netty, such as Lettuce 6, or on Jetty 11
  or older still adds to its build.
- **An empty list works in the Spring Boot starter's `settings`.** With `metricNameAllow: []`, which a metric filter
  that only denies has to have, the agent stayed off.
- **Zipkin sampling reaches every path.** With a `sampleRate` below 1, some paths could go untraced for good, and others
  were traced more than their share, since paths scraped in the same order each time got the same answers. Each trace is
  now decided at random. A rate that isn't a whole percent, such as 0.015, is kept as it's set, where it was cut to 1%.
- **An app no longer exits when a library is too old for its optional agent.** `startIfConfigured()`, the Ktor plugin,
  and the Spring Boot starter now log which library is too old, and run the app with the agent off. Spring Boot 4.1.0
  and 4.1.1, on which the app exited, now work with the two properties the docs give.
- **A crafted `Accept` header no longer gets around a metric filter.** A client that could reach the proxy's scrape port
  could word the header so that a filtered path's target answered in protobuf, which a filter couldn't read and let
  through whole, the metrics it drops included. Prometheus never sends such a header, so its own scrapes were always
  filtered. A filter now reads protobuf, and a protobuf answer it can't read fails the scrape. A filter still saves
  bandwidth and storage rather than guarding secrets: don't expose a metric that nobody may see.
- **Three more ways around a metric filter are closed.** This affects every agent with a metric filter, in 4.11.0 and
  earlier. A client that could reach the proxy's scrape port could ask a filtered path for its names escaped another
  way, and get metrics the filter drops: ones with a dot in their names, and, from an app that uses the Prometheus Java
  client, any with an underscore. From an app that serves its metrics with that client, a `debug` query parameter could
  get every metric past a filter with no `metricNameAllow` list. And from an app that answers in the character set it's
  asked for, as a Spring app can, asking for UTF-16 could get every metric past any filter. The agent now asks a
  filtered path's target only for names as they are or with underscores, in UTF-8, and never passes it a scrape's
  `debug`. For a target that takes other parameters like it, set the filter's new `allowedQueryParams`.
- **A slow scrape of an embedded agent no longer fails the one behind it.** When a scrape of an app's in-process metrics
  timed out, another of the same path waiting for its turn could be refused with a 503, saying that a call to the source
  hadn't returned, though it was stopping. It now waits a moment, up to 100 ms, and is answered. A source that doesn't
  stop is still refused until it does.
- **A path another agent took over comes back sooner after a failed request.** An agent asks for such a path each time
  it reconnects, and as soon as the other agent leaves. If that request failed, it could wait up to 5 minutes to ask
  again, with no agent serving the path. It now asks again after 10 seconds.
- **An agent that lost a path to a new version leaves it there after a failover.** When an app's new version had taken
  its path from the old one, and only the old one's agent then moved to a second proxy and back, it took the path from
  the new version, which still served it. Prometheus read the old version's metrics until that version stopped. The same
  could happen once the old one's agent reconnected after a proxy had refused to give it the path back, as over a path
  limit. It now waits until the other agent leaves. If that agent's machine died, the proxy takes up to about a minute
  to notice (`proxy.internal.maxAgentInactivitySecs`), and the path waits for that. Only the agent that lost the path
  needs the upgrade, if its proxies are 4.7.0 or later.
- **The proxy tells an agent that a path is free whoever held it.** If an agent of another identity, or consolidated
  agents, had held the path, an agent waiting to take it back wasn't told, so the path could stay down for up to 5
  minutes. It's now told once the path has been free for 30 seconds, which leaves an agent that only restarts time to
  get its path back. Only the proxy needs the upgrade, for agents from 4.7.0 on.
- **Moving an agent to another identity takes effect sooner.** While the old agent still ran, the proxy refused the new
  one its paths, and it could take up to 5 minutes to register them after the old one stopped. The proxy now tells it
  that they're free 30 seconds after the old one stops, and it registers them then, unless another agent got there
  first. If you move several consolidated agents that share a path, the proxy tells only the last that asked for it, and
  each of the others joins it at its next try, up to 5 minutes later. To shorten the 30 seconds, lower the new
  `proxy.internal.freedPathNoticeDelaySecs`. This needs the upgrade on both the proxy and the agent.
- **A limit on connection age no longer sets off a security alert.** If you set `proxy.grpc.maxConnectionAgeSecs`, each
  agent whose connection reached that age was counted in `proxy_binding_mismatches_total`, as one agent posing as
  another, and the `ProxyBindingMismatches` alert fired. The agent now connects again without causing it. Only the agent
  needs the upgrade: until every agent has it, the alert can still fire. The limit is off by default.
- **An agent behind nginx notices when its connection has died.** If a firewall or a network change dropped the
  connection without closing it, the agent could go on looking connected, on both dashboards, while every scrape of it
  timed out. It now connects again after 90 seconds. Only the agent needs the upgrade, if its proxy is 4.7.0 or later
  and hasn't set `proxy.internal.streamKeepAliveSecs` to 0.
- **An agent with many paths connects much sooner over a slow link.** It registered its paths one after another, waiting
  for the proxy each time, and now registers up to 16 at once, discovered paths included. With 1,000 paths and a 40 ms
  round trip to the proxy, that takes 3 seconds, where it took 45, on every connect and reconnect. Taking 1,000 paths
  back from an agent that has left takes 3 seconds too, where it took 45, and renaming 1,000 in the discovery file takes
  6, where it took 87. Only the agent needs the upgrade. If yours connects through nginx, and you set
  `keepalive_requests` below 16, raise it first, or an agent with many paths can't connect; the default, 1,000, is fine.
- **An agent on a slow link no longer drops its connection while it sends a large result.** On a link of about 100 KB/s
  or less, a scrape's result of a few megabytes, gzipped, could fail with a 503 and have the agent reconnect. The agent
  now stays connected while the link takes the result, down to about 50 KB/s. Such a scrape takes longer than
  Prometheus's default timeout of 10 seconds, so its job needs a longer `scrape_timeout`. Only the agent needs the
  upgrade.
- **Targets that never answer no longer take down an agent's other paths.** An agent scrapes one target at a time by
  default, and it went on scraping for Prometheus after Prometheus had given up. With two hanging targets, scraped every
  15 seconds, each of the agent's paths could show `up` 0, healthy ones included. The agent now drops a scrape that ran
  out of time while it waited, and answers a 408 for it. Only the agent needs the upgrade.
- **A consolidated path keeps its other agents' metrics when one target hangs.** At the default timeouts, one target
  that never answered, or one agent that stopped responding, had every scrape of the path fail. Prometheus now gets the
  other agents' metrics, just before its timeout. Only the proxy needs the upgrade.
- **One bad answer no longer spoils a consolidated path.** When one agent's target answered with a login page, an error
  page, or JSON, Prometheus could read none of the path, and `up` was 0 with every agent's metrics lost. The path now
  answers with the other agents' metrics. And when one agent's OpenMetrics answer was cut short, Prometheus could store
  the number it was cut in, such as 98 for 98765, with no error. That answer is now left out. Both are logged with the
  agent's name, and counted as `invalid_response` in `proxy_scrape_requests_total`: alert on that, since `up` stays 1.
  Only the proxy needs the upgrade.
- **Service discovery lists a consolidated path's agents in a fixed order.** A path's `agentName` and `hostName` labels
  listed its agents in the order they registered, so one that reconnected could start new series for the whole path.
  They're now sorted by name. The labels still change when an agent joins or leaves, and when Prometheus refreshes its
  targets while one restarts. The docs site's
  [Service Discovery](https://prometheus-proxy.com/service-discovery/#paths-several-agents-serve) page shows how to drop
  them, so that the path keeps its series. Only the proxy needs the upgrade.
- **A consolidated path with too much to send answers with what fits.** When its agents' answers passed
  `maxUnzippedContentSizeMBytes` (10 MiB) together, some scrapes lost every agent's, even one that fit. Only those past
  the limit are now left out. Only the proxy needs the upgrade.
- **An agent that stops responding no longer gets other agents' scrapes refused behind nginx or HAProxy.** The proxy
  couldn't see Prometheus give up through one of them, and held each such scrape for up to 90 seconds. With a few
  hundred paths, they filled the proxy's limit on scrapes in flight, and it answered the rest with a 503. It now lets go
  of a scrape a second after Prometheus's timeout. Only the proxy needs the upgrade.
- **The proxy no longer logs an error for each scrape Prometheus gives up on.** Each left an ERROR and a stack trace,
  `Unhandled server error: "Call context was cancelled…"`, in the proxy's log: thousands a day for one target that never
  answers. It's now one line at DEBUG. Real failures are still logged.
- **With its transport filter on, the proxy serves one agent on a connection.** Envoy, Caddy, and a service mesh's
  sidecars can put several agents on one. The proxy now takes the connection's calls only with the token its first agent
  uses, and refuses the other agents until that one leaves, with a reason in both logs that names the setting to change.
  The new `shared_connection` reason in `proxy_agent_connect_refusals_total` counts the refusals. Only the proxy needs
  the upgrade.
- **An agent gets back in when what's in front of the proxy keeps its connection open.** Once the proxy had dropped such
  an agent for being quiet, it refused it with `Invalid agentId` at every try, until the proxy or what's in front of it
  restarted. Only the proxy needs the upgrade.
- **An agent's ID no longer names another agent after a proxy restart.** The proxy counts agent IDs up from a random
  number each time it starts, not from 1, so an ID in a log line or a trace has 15 or 16 digits.
- **An agent told to connect to `https://…` without TLS settings says so.** The scheme doesn't turn TLS on, so the agent
  connects in plaintext, as before, but now logs a warning. Set `agent.tls.enabled`, or a certificate to trust, to use
  TLS.
- **A dashboard that has lost its proxy says so.** When the proxy froze, or its host or the network went without closing
  the connection, a page went on saying *live* over old figures, for minutes. It now says *reconnecting…* within 15
  seconds. On the screens page, the relayed agents' tabs turn red too while the proxy doesn't answer, and one first
  opened meanwhile loads its page once the proxy is back, where it kept an error page. The proxy's tab keeps the agent
  or path you selected.
- **Behind a reverse proxy, the screens page shows which tools are down.** A tool at the page's own address stayed green
  when the reverse proxy answered for it, and so did the proxy. A 502 or above from that address now turns a tab red. If
  a tool there answers a `HEAD` of its `url` so while it works, give it a `probe` that it answers.
- **Clicks on the dashboards aren't lost.** A click on a row, a button, or a link did nothing when an update came
  between the press and the release, about one click in twenty.
- **The screens page tells agents with similar names apart.** A new agent could take over the tab of a stopped one when
  the names differed only in punctuation, as `web.1` and `web_1` do, or in letters other than a to z, as `東京-1` and
  `名古屋-1` do. Reload a screens page that stays open through the upgrade, or its agents' old tabs stay down beside
  their new ones.
- **A dashboard with too many pages open says why one won't update.** A page past `proxy.dashboard.maxSessions`, 50 by
  default, flickered between *live* and *reconnecting…*. It now stays at *reconnecting…* until there's room, and the
  proxy's log names the setting. An agent's dashboard does the same with `agent.dashboard.maxSessions`.
- **The Paths view shows a failure by any agent that shares a path.** A
  [consolidated](https://prometheus-proxy.com/advanced/#consolidated-mode) path's row is now about the first agent whose
  last scrape failed, with its name, target, and status. It showed the last agent's result beside the first one's name,
  so a failure could look like another agent's, or not show at all. Such a path now counts as failing in the bar and in
  **Problems only**.
- **A link to an agent on the proxy's dashboard lasts.** It works for as long as the agent's process runs, where a
  reconnect or a restart of the proxy left it showing no agent, or another one.
- **An agent with thousands of paths no longer slows the Agents view.** The view draws the first 500, and the Paths
  view's search finds the rest. On a slow link, the page kept losing its connection.
- **An agent that can't find its proxy's name keeps a short log.** gRPC logged a warning with a stack trace at each try,
  about 1,600 an hour. The agent's own line says why it can't connect, once and then every 10 minutes. An app that
  embeds the agent sets this in its own logging, as [Debugging an Embedded
  Agent](https://prometheus-proxy.com/embedded-debugging/#logging) shows.
- **The proxy logs a message it can't read once a minute for each host.** No agent of this project sends one.
- **The log is clearer about the dashboards.** A viewer whose laptop sleeps no longer leaves an ERROR with a stack
  trace, and the proxy logs each Scrape now from its dashboard, with the browser's address and the result.
- **Check your Prometheus config against the docs.** These corrections are to configs the docs gave, whatever release
  you run:
  - A job that reads the proxy's service discovery needs `relabel_configs` that keep `__metrics_path__` as a label, or
    two paths of one agent can share one series, and their rates and `up` are wrong. The docs now call the label
    `metrics_path`; one you named `path` can stay. Adding the label starts new series. See
    [Prometheus Configuration](https://prometheus-proxy.com/service-discovery/#prometheus-configuration).
  - An alert on `up == 0` can miss a path found through service discovery, since its `up` goes missing once its agent
    has gone. The same page gives an alert that doesn't.
  - The job for a pair of proxies had no `metrics_path`, and overwrote an `instance` that came with the metrics. See
    [Scraping an HA Pair](https://prometheus-proxy.com/production/#scraping-an-ha-pair).
- **Give an app that embeds the agent a label for each instance.** When a deploy fails, the old version's agent takes
  the path back, and Prometheus counts the old version's whole total as new events, unless a label tells the two
  versions' series apart. No release changes this: it's yours to add to the app's metrics, as [A Label for Each
  Instance](https://prometheus-proxy.com/cloud-platforms/#a-label-for-each-instance) shows.
- **The Helm charts' pods no longer run out of memory at their defaults.** The heap could take three quarters of the
  pod's 512Mi, and the rest of the JVM needs more than that left, so Kubernetes killed the proxy, or an agent, once its
  heap had filled, as it does with targets that answer with a few megabytes. Each pod now has 768Mi, with the same heap.
- **Two paths in the proxy chart's ServiceMonitor no longer become one series.** Prometheus couldn't tell the paths in
  `serviceMonitor.paths` apart, so a metric that two of them had, such as `up` or a JVM's, switched between their
  values, and a counter's rates came out far too high. Each path's series now have its `metrics_path`.
- **The proxy chart takes a long release name with `agentService.enabled`.** With one of 40 characters or more, the
  agents' Service got a name Kubernetes refuses, and the install failed.
- **A Kubernetes Service named `metrics` no longer stops the proxy or an agent.** Kubernetes gives each pod a variable
  for every Service in its namespace, and one named `proxy`, `agent`, `dashboard`, `metrics`, or `admin` gives a
  variable that they read as a port, such as `METRICS_PORT=tcp://10.96.31.119:80`. They refused to start on it, and an
  app with an embedded agent ran without its metrics, or failed to start. They now ignore such an address and log that
  they did. The Helm charts' pods weren't affected.

### Documentation

- **Why a small exporter can be up directly and down through the agent.** One that sends neither the length of its
  answer nor `Connection: close` fails with a 503 through the agent. The docs site's
  [Troubleshooting](https://prometheus-proxy.com/troubleshooting/#503-service-unavailable) page now gives the log line,
  and three ways to fix the exporter.
- **How to scrape an app with several pods.** If an agent's `url` names a Kubernetes Service with more than one pod,
  each scrape reaches any one of them, and Prometheus takes their counters for one series, whose rates come out far too
  high, with nothing logged. The docs site's
  [Kubernetes](https://prometheus-proxy.com/kubernetes/#scraping-an-app-with-several-pods) page gives three ways to
  scrape every pod.
- **A renewed TLS certificate needs a restart.** That's as before, but the docs now say it: the proxy and the agents
  read their certificates only at startup, so one that cert-manager renews isn't used until then. See [Renewing a
  Certificate](https://prometheus-proxy.com/security/tls/#renewing-a-certificate).
- **An app with several replicas.** Of replicas that share a path, only one is scraped, with `up` at 1, and the Spring
  Boot starter's default path is the same for every replica, which its page didn't say. The
  [Embedded Agent](https://prometheus-proxy.com/embedded-agent/#an-app-with-several-replicas) page has two ways to
  scrape them all.
- **Targets that change in a running pod.** The Kubernetes page now mounts the discovery ConfigMap as a directory. If
  you mounted yours with `subPath`, as the page's other manifests do, Kubernetes never updates it in a running pod: see
  [Updating Targets](https://prometheus-proxy.com/kubernetes/#updating-targets-without-restarting-the-agent).
- **A pair of proxies under the Prometheus Operator.** The Running in Production page has a
  [`ScrapeConfig`](https://prometheus-proxy.com/production/#with-the-prometheus-operator) that keeps an app's series the
  same across a failover, and whose alert fires once neither proxy serves the path.
- **What losing a node costs.** Kubernetes takes almost six minutes to replace an agent whose node is gone. The agent
  chart's README has the tolerations that cut that to about 80 seconds.

## 4.11.0

_Released 2026-12-20_

4.11.0 is a security release: upgrade the proxy and agents from 4.10.0 or earlier. It takes Netty 4.2.22.Final, which
fixes CVE-2026-147423, a denial of service in the HTTP/2 code every gRPC connection runs on, and CVE-2026-147407, both
rated high. It also fixes what reviews of the code and its tests found, and measures how far one proxy scales. It
closes gaps in the proxy's limits: a scrape counts against the identity its path was registered under, and its body
against the result budgets as it's unzipped. An agent that reconnects before the proxy
sees its old connection close keeps its paths, a target that cuts its body short fails the scrape rather than serving
part of it, and a metric filter matches a counter whichever format the target answers in. A config URL's user info is
now sent as Basic auth, and its fetch is bounded. The docs site's new Scaling & Sizing page gives what one proxy was
measured carrying, up to 1,000 agents and 99,000 paths, and how to size it.

### Before you upgrade

- **OpenSSL `TRUSTED CERTIFICATE` blocks are skipped.** The proxy and the agent read only `BEGIN CERTIFICATE` blocks
  from a certificate or trust collection, as Netty 4.2.22.Final does, and skip a `BEGIN TRUSTED CERTIFICATE` one with a
  WARN, since its trust restrictions were ignored (CVE-2026-147407). A file or PEM value that holds no other kind stops the startup:
  write it out as a plain certificate with `openssl x509 -in trusted.pem -out ca.pem`.
- **The result budgets count unzipped bodies.** A scrape's body counts against `proxy.internal.maxInFlightResultMBytes`
  and `maxInFlightResultMBytesPerIdentity` as it's unzipped, until the proxy has answered, where only the result as
  sent, most often gzipped, counted. A proxy with many large scrapes in flight can answer 503
  (`proxy_result_bytes_limit`) where it answered 200: raise the budgets, above all where they were set explicitly, or
  the heap, a quarter of which is the default. A consolidated path's agents' bodies are held to
  `maxUnzippedContentSizeMBytes` (10 MiB) together, so an agent whose body is past what the others leave answers 413 and
  is left out: raise it for a path whose agents serve more between them.
- **A config URL's user info reaches its server.** `https://user:pass@host/agent.conf` now sends the user and password
  as HTTP Basic auth, to that host and port alone. A server that refuses credentials it doesn't expect, as some do even
  for a file anyone may read, answers 401 and the agent or proxy doesn't start: take user info the server doesn't need
  out of the URL. A user name with a `:`, which Basic auth can't send, is refused, and so is a redirect to another
  scheme, which left the process on its built-in defaults.
- **Some settings 4.10.0 took now stop the proxy or the agent at startup.** The proxy refuses a `proxy.auth` path
  pattern that is blank, `""` or `"/"`, or has whitespace, a control or invisible formatting character, or `#`, which
  no path could match, and, with service discovery on, a `targetPrefix` whose port is outside 1-65535 or whose path
  has an encoded `/`. Both refuse a `-D` key that isn't a config path, such as `-D.agent.name`, and take a `-D` value
  as written: a backslash doubled to survive the escapes, as in `C:\\certs`, now stays doubled, so write each once.
- **An app's in-process registry keeps its UTF-8 names.** A `PrometheusRegistry` served in-process
  (`source(path, registry)`, the Ktor plugin, or the Spring Boot starter) to a Prometheus that allows UTF-8 names, as
  Prometheus 3 does, writes a name outside the legacy character set as it is, as the client's own HTTP handler does: a
  counter named `my.requests` is stored as `my.requests_total`, where earlier releases stored `my_requests_total`.
  Change the queries, rules, alerts, and dashboards that name such a series with underscores, or set the scrape job's
  `metric_name_escaping_scheme` to `underscores`.
- **Two changes for Kotlin code that embeds the agent.** Inside the Ktor plugin's `agent { }` block, `path`,
  `registry`, `labels`, `enabled`, and `required` no longer compile without a receiver: they set the install block's
  property after the plugin had read it, so did nothing. Name the receiver, as `this@install.required`, to read one.
  `BaseOptions.dynamicParams` is a read-only `Map`; code compiled against an earlier release runs unchanged.

### New Features

- **Tell a stopped agent from a reconnecting one.** `EmbeddedAgentInfo` gains `isRunning` and `failure`, so a health
  check can tell an agent that a JVM `Error`, such as an `OutOfMemoryError`, stopped for good from one reconnecting.
  The Spring Boot starter's `prometheusAgent` health component shows such an agent as UNKNOWN, with `proxy` `stopped`
  and the failure's class, where it showed `reconnecting`, and the Ktor Plugin page's health route uses them.
- **Load a config from a server that asks for a login.** A config URL's user info is sent as Basic auth. Its fetch
  takes at most 10 seconds to connect, 30 seconds a read, 16 MiB, and a minute in all, so a stalled server no longer
  holds the startup forever, and one that fails to load logs why, such as a refused connection, a TLS failure, a 401, or
  a timeout. Over plain `http://` the credentials go in the clear, which the startup warning says.
- **The path budgets' refusals are retried.** The proxy refuses a path past `proxy.internal.maxPathMBytes` or
  `maxPathMBytesPerIdentity` as `PATH_BUDGET_FULL` (`path_budget_full` in `proxy_path_rejections_total` and
  `agent_path_rejections_total`), in place of `PATH_LIMIT_REACHED`, and the agent retries it, registering the path
  once enough paths go to make room. An agent of an earlier release tries it again only when it reconnects.

### Security

- **Netty 4.2.22.Final fixes three advisories in what the JARs and images ship: upgrade promptly.** Embedders get it
  through the published POM.
  - **CVE-2026-147423 (high):** crafted HTTP/2 headers make Netty's header decoder spend CPU and memory far out of
    proportion to their size, enough to exhaust the heap: a denial of service. It's in the HTTP/2 code every proxy's
    and agent's gRPC connection runs on, so every deployment of 4.10.0 or earlier has it, and an embedded agent's
    out-of-memory error is its host app's.
  - **CVE-2026-147407 (high):** a trust collection in OpenSSL's `BEGIN TRUSTED CERTIFICATE` form had its restrictions
    ignored, so a root the bundle marks as rejected or distrusted was trusted anyway. It affects a proxy or agent whose
    `trustCertCollectionFilePath`, `trustCertCollectionPem`, or `PROMETHEUS_PROXY_CERT` names such a bundle, as RHEL's
    `ca-bundle.trust.crt` is. A plain `BEGIN CERTIFICATE` bundle, and the JVM's trust store, aren't affected. 4.11.0
    skips those blocks (see Before you upgrade).
  - **CVE-2026-147405 (medium):** a TLS 1.3 peer that keeps asking for key updates without reading their replies can
    make Netty queue the replies without a limit, growing its memory.

  netty-tcnative 2.0.87.Final hardens its TLS too, and the images' base takes a `libc6` that fixes CVE-2026-136270.
- **The proxy's limits count the right identity and the real size.** A scrape counts against the identity its path
  was registered under, for `maxInFlightScrapeRequestsPerIdentity` and `maxInFlightResultMBytesPerIdentity`, where an
  agent that never called `registerAgent` left it empty, so any valid token could take every slot and the whole budget.
  Bodies count as they're unzipped (see Before you upgrade), and a relayed agent dashboard's header counts at the memory
  it takes.
- **Logs and pages that can't be forged or flooded.** The agent refuses an agentId from the proxy that is blank, past
  64 characters, or holds a control character, and logs a scrape request's path and a discovery entry's path, url, and
  labels escaped and cut, as its `/debug` page now shows them. The proxy logs more of the lines any caller can repeat
  at most once a minute, with the repeats at DEBUG, among them a connect in the other `transportFilterDisabled` mode and
  an agent's result past its size limits, which were ERRORs, and its request log no longer looks up each client's host
  name in DNS.
- **A config URL's password stays masked** in the line logged for a setting the URL serves that the process refuses,
  and in an embedded agent's `ConfigLoadException`.

### Bug Fixes

- **Agents that reconnect keep their paths.** A consolidated agent that reconnects before the proxy sees its old
  connection close takes the old connection's place on each path, where it joined beside it and every scrape waited on
  the connection that never answered. An exclusive path stays on the new connection when the old connection's
  registration arrives late. An agent with `agent.discovery.enabled` stays connected, serving its discovered paths,
  when the proxy refuses every static path. With agent auth off, an agent that reconnects after a half-open drop gets
  its relayed dashboard within seconds of the old connection going.
- **Scrapes serve what the target sent.** A target that cuts its body short, by crashing or a reset, fails the scrape
  as a 503 where part of the body, often nothing, was served as a success. A metric filter matches a counter by both its
  names, with and without `_total`, and an OpenMetrics info family by its `_info` name, so a rule works whichever format
  the target answers in. A consolidated path whose agents answer in different formats is served in one, where
  Prometheus refused the mix. The scrape port finds a path Prometheus percent-encodes, such as `métriques`. A Java
  `MetricsSource` that returns null for its content type works. The scrape counters start each type at zero, so
  `rate()` and the dashboards see a single timeout or failure.
- **Agents embedded in one JVM no longer hold up each other's scrapes.** Each HTTP client has threads of its own, where
  they shared Kotlin's 64 `Dispatchers.IO` threads, and with 200 agents in one JVM most scrapes failed.
- **Configs that load.** A blank `PROXY_HOSTNAME` or `DASHBOARD_USERNAME`, as Compose gives with nothing exported, counts
  as unset, and the Spring Boot starter reads a blank dashboard username so too. A config file of any name loads, such
  as `agent.hocon` or a Secret mounted with no extension. A boolean option in an `@file` argument or in quotes takes
  effect. PEM text with lines before its first `-----BEGIN`, as `openssl pkcs12` writes, is read. The Ktor plugin takes
  `yes`, `on`, `no`, and `off` for a boolean. An embedded agent started on a thread whose context class loader can't see
  the agent, such as a `ForkJoinPool` thread in a Spring Boot fat JAR, starts.
- **`--log_level` reaches the agent's scraping logger** in the JAR and the image, whose Logback config held it at INFO.
  Remove the `<logger>` for `io.prometheus.agent.AgentHttpService` from a copy of `logback/docker-logback.xml`.
- **Quieter stops.** Stopping an agent with a call in flight no longer logs a WARN with a stack trace, counts a failure,
  or shows it on the dashboard, and `shutdown()` keeps an interrupted caller's interrupt status.
- **The screens page and the dashboards.** A link into a listed tool loads the link's own URL, and one to an agent that
  hasn't connected yet opens what it names once the agent appears. Split with one screen, and an agent leaving the All
  layout, no longer stop the page with a script error. Selecting a path keeps the Paths view's search, Left and Right
  scroll a focused region that scrolls sideways, and a page stays connected while the process can't collect what it
  shows. A relayed Activity view keeps to the agent's feed once it has filled, when both the agent and the proxy are on
  4.11.0. Uptimes and connection times are measured on the monotonic clock, so a clock set back no longer shows them
  negative, and an exception with no message reads as its class, not `EOFException: null`.
- **The proxy.** A `targetPrefix` whose host has an underscore, such as `prom_proxy:8080`, no longer fails startup, and
  a proxy started from the `Proxy` constructor's `initBlock` no longer answers 500 while the block runs.

### Documentation

- **Scaling & Sizing**, a new page, gives what one proxy carried on Linux, up to 1,000 agents and 99,000 paths, and how
  to size its heap and CPU, an agent's `maxConcurrentClients`, and the scrape of the proxy's own metrics.
- **Alternatives**, a new page, compares Prometheus Proxy with PushProx, tunnels, Prometheus in agent mode and vmagent,
  the Pushgateway, and scraping through a Kubernetes API server, and says when each fits.
- **The CLI Reference says how an empty variable is read**: as set, replacing the config's value, but for
  `PROXY_HOSTNAME` and `DASHBOARD_USERNAME`.
- **`llms.txt` and the coding-agent skill** give what 4.10.0 added, and `proxy_service.proto` says the proxy answers a
  call naming another identity's agent as `INVALID_AGENT`.

### Dependencies

- Ktor 3.6.3 and common-utils 6.1.0, which embedders get through the published POM. The Spring Boot starter compiles
  and tests against Spring Boot 4.2.1.

## 4.10.0

_Released 2026-12-09_

4.10.0 hardens the proxy, the agents, and their dashboards against hostile agents, clients, and targets, with fixes
from a security audit against the OWASP Top 10:2025. The proxy now bounds the memory one identity's agents can make it
hold, in their paths, their scrapes in flight, and their results, and limits the calls on each agent connection. The
dashboards send a script policy and answer only to the names they know, the logs escape what clients send and stop
repeating what any client can cause, and each GitHub release carries signed checksums of its JARs and images. It also
adds `agent.tls.enabled`, for a proxy whose certificate a public CA issued, `admin.host` and `metrics.host`, and a
NetworkPolicy in the Helm charts.

### Before you upgrade

- **A dashboard with no login answers only to the names it knows.** Without a login or `allowedHosts`, the proxy's
  dashboard and the agents' answer only to `localhost`, the machine's host name, the name they listen on, and IP
  addresses, so a page whose DNS name rebinds to them can't read them. A viewer who opens one by another name, such as
  a DNS name or a load balancer's, gets a 403: list the names viewers use in `proxy.dashboard.allowedHosts` or
  `agent.dashboard.allowedHosts`, or set a login. The startup log names the hosts each answers to.
- **Some settings 4.9.0 took now stop the proxy or the agent at startup.** A dashboard's `path` (`--dashboard_path`,
  `DASHBOARD_PATH`) must be letters, digits, `-`, `.`, `_`, and `~` between slashes, with no `.` or `..` segment,
  while the dashboard is on. An agent refuses a configured path of `.` or `..`, percent-encoded or not, one with a `\`
  or an encoded `/` or `\`, and one with an invisible formatting character such as U+202E; it skips such a discovered
  path, and the proxy refuses one at registration.
- **A discovery file can't include other files or read environment variables.** An `include` of any kind, or a
  `${...}` substitution of an environment variable, now fails the file's read, as a malformed file does, so whoever
  writes the file can't pull in the agent's config or its token. A substitution of one of the file's own values still
  works.
- **The proxy limits what one identity's agents can hold.** Past `proxy.internal.maxPathMBytes`, half the JVM's max
  heap by default, or `maxPathMBytesPerIdentity`, half that for one identity when two or more can connect, the proxy
  refuses a registration as `PATH_LIMIT_REACHED`. One identity's scrapes in flight are limited to
  `maxInFlightScrapeRequestsPerIdentity`, half of them by default with two identities or more, and the results in
  flight to `maxInFlightResultMBytes`, a quarter of the max heap, and `maxInFlightResultMBytesPerIdentity`, half that;
  past them a scrape gets a 503. A consolidated path takes at most `maxAgentsPerPath` agents, 100. A proxy with many
  paths or large results on a small heap can meet these where 4.9.0 met none: give it more heap, or raise a limit.
- **`--log_level debug` or `trace` no longer turns on the libraries' logs.** It sets the proxy's or the agent's own
  loggers, `io.prometheus`, since grpc-netty logs each agent's token at DEBUG and Ktor's client a target's credentials
  at TRACE. `info` or quieter still sets the libraries' too. Set a library's level in a Logback config.
- **An app that embeds the agent no longer gets every Ktor server plugin with it.** The agent depends on the Ktor
  server modules it uses rather than `io.ktor:ktor-server`, which brought every Ktor server plugin onto the classpath.
  An app that uses a Ktor server plugin it didn't declare, which came with the agent, the Ktor plugin, or the Spring
  Boot starter, must now declare it.

### New Features

- **Connect to a proxy with a public CA's certificate.** `agent.tls.enabled` (`--tls`, `TLS_ENABLED`) connects the
  agent over TLS with no certificate set, trusting the proxy's certificate by the JVM's trust store, as for a proxy
  behind a load balancer. An embedded agent sets it with the builder's `tls()`, or the Spring Boot starter's and the
  Ktor plugin's `tls`.
- **Keep the admin and metrics ports on the host.** `admin.host` and `metrics.host` (`--admin_host`, `ADMIN_HOST`,
  `--metrics_host`, `METRICS_HOST`) set the address the admin and metrics ports listen on, for the proxy and the
  agent: every interface by default, as before, or `127.0.0.1` to keep them on the host. Each logs a WARN at startup
  while it listens on every interface, and the dashboards' Settings show each port's address.
- **A NetworkPolicy in the Helm charts.** The charts' `networkPolicy` value admits each of the pod's ports only from
  the peers listed for it: the proxy's HTTP port from `prometheus`, its gRPC port from `agents`, and either chart's
  metrics and admin ports from `scrapers`.

### Security

- **A hostile agent can't exhaust the proxy.** The agent port takes messages of at most 4 MiB, and with the transport
  filter on, where each connection is one agent, at most 64 open calls and 200 stream resets in 30 seconds on a
  connection. The proxy refuses a dashboard relay stream it granted no relay before reading it, and a relay update past
  the 1 MiB an agent sends without parsing it, and it slows an agent sending relay updates in a loop. Service discovery
  builds its response again only once the paths change.
- **A hostile proxy or target can't misuse the agent.** The agent fails a scrape whose query parameters from the proxy
  hold a CR, an LF, or another character outside printable ASCII, which could have sent the target a second request.
  It stops scraping while the proxy doesn't read its results, and holds at most 16 Scrape nows waiting to be read. A
  metric filter drops a name longer than 1,024 characters without matching it, and stops at the scrape's timeout.
- **Hardened dashboards.** Every response carries a `Content-Security-Policy` that runs only the dashboard's own
  scripts, so markup slipped into a page, such as a relayed agent's text, can't run one, with
  `X-Content-Type-Options: nosniff` and `Referrer-Policy: same-origin`. A guesser with many addresses can no longer
  lock everyone out of the login, and the addresses of one IPv6 /64 share a limit. Sign-ins, Log outs, and relayed
  Scrape nows are logged at INFO with the client's address. A page that stops reading is closed, and a client sending
  messages in a loop no longer has the proxy render its page each time. On the screens page, a restarted agent takes
  over its old tab only with the same identity.
- **Identities see less of each other.** The proxy no longer tells an agent which identity serves a path it was
  refused, or how many paths the proxy holds. With `transportFilterDisabled`, a call naming another identity's agent is
  answered as one naming an unknown agent, and the proxy warns at startup when fewer than two `proxy.auth` identities
  are set, since agents sharing one can read one another's scrape requests.
- **Safer logs.** What the proxy, a target, or a client sent is logged with its control characters escaped, its URLs'
  credentials redacted, and cut, so it can't forge log lines. A WARN or ERROR any client can cause is logged at most
  once a minute for each path or caller, and the rest at DEBUG. A request that can't be read gets a 400 rather than a
  500 and a stack trace, and an admin port's `/healthcheck` no longer sends a failing check's exception to its client.
- **Warnings at startup.** The proxy and the agent warn when an admin or metrics port listens on every interface, when
  the proxy's agent port takes plaintext from other hosts or the agent connects to a remote proxy in plaintext, and
  when they read their config over plain `http://`.
- **Verify a release.** Each GitHub release has its Docker images' digests (`IMAGE_DIGESTS`) and a `SHA256SUMS` of
  them and its JARs, signed with the release key, and each image an SBOM and the provenance of its build. The security
  guide's Verifying a Release section shows how to check them, as the Quick Start's JAR tab does. The Quick Start's
  Docker commands publish the proxy's scrape port on `127.0.0.1`, and the nginx example's `run.sh` its plaintext port.
- **See attacks in your metrics.** `proxy_tls_handshake_failures_total` counts the agent port's failed TLS handshakes,
  by reason; `proxy_dashboard_refusals_total` and `agent_dashboard_refusals_total` the dashboard requests refused for
  their `Origin` or `Host`; and `proxy_agent_screens_refusals_total` the relay's refused launches and streams. The
  path limits have `proxy_identity_path_bytes`, `proxy_path_max_bytes`, and `proxy_identity_path_max_bytes`. The
  Grafana dashboards chart them, and `grafana/alerts.yml` adds alerts on them and on binding mismatches, refused agent
  connects, and wrong and blocked dashboard logins: import both again.
- **No `Server` header.** The proxy's scrape port and the dashboards no longer name Ktor and its version.

### Behavior Changes

- **`agent.http.clientTimeoutSecs` and `agent.internal.cioTimeoutSecs` are deprecated.** Neither has had an effect:
  each scrape's timeout is `agent.scrapeTimeoutSecs`, or Prometheus's scrape timeout when that's shorter. The agent
  still takes them, and warns when one is set; remove them. The agent dashboard's settings no longer show a client
  timeout.
- **A multi-segment path is refused as `Invalid path`**, as the other path refusals are, and logged at WARN the first
  time an agent is told, not at ERROR each time.

### Documentation

- **`agent.http.enableTrustAllX509Certificates` is described as it works.** It trusts any certificate chain, but the
  agent still checks that the certificate names the target's host; the docs said it turned off all verification. The
  Security page also says the agent limits each header line of a target's response, but not how many there are.
- **The Spring Boot Starter page masks the agent's secrets in Actuator**, with a `SanitizingFunction` for the `env` and
  `configprops` endpoints that covers keys ending in `pem`, which Spring Boot's likely-sensitive keys miss.
- **The December 4, 2026 security audit** is in `docs/archive/CODE_REVIEW_DECEMBER_4_2026.md`, with each finding's
  status.

## 4.9.0

_Released 2026-12-03_

4.9.0 helps a coding assistant build with the project: a Claude Code plugin with a skill for it, and the docs served
as Markdown, with `llms.txt` rewritten for app builders. It also shows trouble coming before a scrape fails. The proxy
and the agents report when their TLS certificates expire, how close each identity and agent comes to the proxy's
limits, which of an agent's paths it isn't serving and why, the discovery file's unusable entries, the dashboard
relay's state, and an embedded app's stuck metrics source, each on the Grafana dashboards, with alerts for the ones to
act on. A misspelled setting is now logged at startup instead of doing nothing, and the Grafana dashboards link to each
other.

### Before you upgrade

- **A Kotlin app that embeds the agent needs Kotlin 2.4 or later to compile.** 4.9.0 is built with Kotlin 2.5, and
  Kotlin 2.3 refuses its classes on the compile classpath, from the agent, the Ktor plugin, or the Spring Boot
  starter, even where the app's code names none of them: `module was compiled with an incompatible version of Kotlin.
  The binary version of its metadata is 2.5.0, expected version is 2.3.0`. 4.8.0 compiled with Kotlin 2.3. A Java app
  isn't affected.

### New Features

- **A skill for your coding assistant.** Claude Code installs it with
  `/plugin install prometheus-proxy --marketplace pambrose/prometheus-proxy`. It helps the assistant choose between a
  standalone and an embedded agent, embed the agent in a JVM, Ktor, or Spring Boot app, configure the proxy and its
  agents, write Prometheus's scrape config, and find why a scrape fails. Its examples are the documentation's, which
  the project's build compiles and tests. Another assistant that reads Agent Skills can use its directory,
  `plugins/prometheus-proxy/skills/prometheus-proxy`, as it is.
- **The documentation is served as Markdown for LLMs and coding assistants.** Add `index.md` to a page's URL for its
  Markdown, with its code examples in place, as in `https://prometheus-proxy.com/embedded-agent/index.md`;
  `https://prometheus-proxy.com/llms.txt` links to every page's, and `https://prometheus-proxy.com/llms-full.txt` holds
  every page but the demos' in one file. `llms.txt` now gives an assistant what it needs to write working code and
  config: which way to run the agent, the dependency versions an embedded agent needs, and the mistakes to avoid.
- **A misspelled setting is no longer silent.** At startup, the agent and the proxy log a WARN for each key of their
  config section that isn't a setting, naming the nearest one:
  `agent.scrapeTimeoutSec isn't a setting, so it has no effect; did you mean agent.scrapeTimeoutSecs?`. It covers
  config files, `-D` settings, and an embedded agent's settings in code, and the Ktor plugin warns about its own
  `prometheus-proxy.agent` names the same way. A config with such a key loads as before.
- **See how much memory the relayed agent dashboards take.** The proxy's `proxy_agent_screens_bytes` gauge reports
  its estimate of what the agents' dashboards on its screens page hold, and `proxy_agent_screens_max_bytes` the limit,
  `proxy.dashboard.agentScreensMaxMBytes`. The proxy's Grafana dashboard shows them in a new Relayed Agent Dashboard
  Memory panel. A total that stays at the limit means the proxy is letting go of gone agents' dashboards, or showing
  some in part: raise `agentScreensMaxMBytes`, with the heap.
- **See when your TLS certificates expire.** The proxy's `proxy_tls_cert_expiry_timestamp_seconds` and the agent's
  `agent_tls_cert_expiry_timestamp_seconds` report when the first certificate in each collection they were given
  expires, by `material`: `cert`, their own certificate chain, or `trust`, the certificates they trust. Both Grafana
  dashboards show the days left in their Overview rows, and the new `ProxyTlsCertExpiringSoon` and
  `AgentTlsCertExpiringSoon` alerts warn 14 days ahead.
- **See how close agents are to the proxy's limits, how long their connections last, and which consolidated paths
  lost their redundancy.** `proxy_identity_paths`, `proxy_identity_agents`, and `proxy_agent_paths_max` count what each
  identity's agents, and the busiest agent, hold, and `proxy_limit` gives each `proxy.internal` limit, so the new
  `ProxyIdentityNearPathLimit`, `ProxyAgentNearPathLimit`, and `ProxyIdentityNearAgentLimit` alerts warn past 80%,
  before the proxy refuses anything. `proxy_agent_connection_duration_seconds` records how long each agent the proxy
  removed was connected, by why, `proxy_consolidated_path_agents` how many agents serve each consolidated path, and
  `proxy_agent_screens_partial` the relayed agent dashboards shown in part. The proxy's Grafana dashboard shows them
  in a new Paths & Limits row and beside its disconnect and relayed dashboard panels.
- **See which of an agent's paths it isn't serving, and why.** `agent_paths_waiting` counts an agent's paths that
  aren't registered, by `reason`: `taken_over` by another agent, or `retrying` after a refusal or a failed call, and the
  new `AgentPathsWaiting` alert warns once one has waited 10 minutes. `agent_path_takeovers_total` counts each takeover,
  `agent_discovery_skipped_entries` the discovery file's unusable entries, which `AgentDiscoverySkippedEntries` warns
  of, `agent_dashboard_relay_up` and `agent_dashboard_relay_failures_total` report the relay that shows an agent's
  dashboard on the proxy's screens page, and `agent_stuck_sources` an embedded app's metrics source stuck past its
  scrape's timeout. The agents' Grafana dashboard shows each.
- **The Grafana dashboards link to each other.** The proxy's and the agents' dashboards have links at the top to
  every dashboard tagged `prometheus-proxy`, which both are, so each opens the other in a click; tag a dashboard of
  your own `prometheus-proxy` and both link to it. Each also names itself in a line at its top, which shows in
  Grafana's kiosk mode, where the dashboard's title doesn't. Import both again to pick them up.

### Documentation

- **Using a Coding Agent**, a new Reference page, gathers what the project gives a coding agent that builds your app:
  the skill, for Claude Code, Codex, and others that read Agent Skills; the docs as Markdown; and a short block of
  rules to paste into your app's `AGENTS.md` or `CLAUDE.md`, which sends the coding agent to the docs first and steers
  it away from the mistakes that make a setting do nothing or a scrape fail.
- **A shorter README**, a landing page that links each topic to its page on the docs site, which is where the
  configuration, deployment, monitoring, and security details it used to repeat are kept up to date.

### Bug Fixes

- **The proxy dashboard's Uptime and Version stats show one value per proxy.** After a restart they showed the proxy
  that had stopped beside the new one, for as long as it stayed in the dashboard's time range: three values after two
  restarts in an hour. They now show only the proxies running now.
- **Signing in after Log out opens the screens page again.** While the proxy serves the screens page, the dashboard
  port's root leads there, but Log out, and a bookmark of the login page, left you on a login page that opened the
  dashboard alone. A login with no page to return to now goes where the root does.
- **Relayed agent dashboards: Scrape now for each agent, and a clearer notice.** On the screens page, each agent's
  Scrape now runs up to four scrapes at once, so one agent's slow scrapes no longer refuse Scrape now on the others'.
  A page showing part of an agent's state now says why: the state is larger than the proxy keeps, the proxy's room for
  agents' states (`proxy.dashboard.agentScreensMaxMBytes`) is full, or the agent is sending its whole state again,
  which no longer reads as too large while the page fills in.
- **The screens page no longer fills the browser's console with errors.** A listed screen takes an optional `probe`,
  the path the page checks it answers at, appended to its `url`. Give a tool that refuses a `HEAD` of its `url` one it
  answers: Prometheus answers a `HEAD` of its pages with a 405, which the browser logged every 5 seconds, so set
  `probe = "/-/healthy"` on a Prometheus screen. The page also stopped messaging frames of another origin, such as
  Grafana's, which the browser logged as an error, and All's tiles no longer log a ResizeObserver loop error as they
  scale.
- **The screens page no longer piles up gone agents' tabs.** A gone agent's tab now goes 10 minutes after the agent
  left, or as soon as an agent of the same name has a tab of its own, so a restart no longer leaves two tabs of one
  name. A tab on screen stays until you leave it. Each pane's screen picker is filled as it opens, so a page of many
  agents stays quick.

## 4.8.0

_Released 2026-11-30_

4.8.0 is for apps that embed the agent, by hand, with the Ktor plugin, or with the Spring Boot starter: an app can now
be told why its agent couldn't start, to report it wherever someone will see it, and can cap how long the agent's stop
holds up its shutdown, to fit the window its platform gives it, such as Cloud Run's 10 seconds. It also lets a page of
your own, such as a portal, show the proxy's and the agents' dashboards in frames again, and gives the proxy a page of
its own that holds them all, with Prometheus and Grafana. That page can show every connected agent's dashboard through
the agent's own gRPC connection, so an agent behind a firewall needs no port open for it.

### Before you upgrade

- **Every agent now keeps its activity feed from startup, though its dashboard is off.** It serves a proxy's `/screens`
  page while `agent.dashboard.showOnProxy` is on, the default, and is bounded by `agent.dashboard.activityLogSize`. The
  per-path scrape history is kept, within `agent.dashboard.pathHistorySize`, only with the dashboard on or once a proxy
  asks for the agent's dashboard. Set `showOnProxy = false` to keep neither with the dashboard off.
- **An embedded agent shows on any proxy that asks, and a dashboard that is off still checks its sizes.** An embedded
  agent, built in code, with the Ktor plugin, or with the Spring Boot starter, appears on any proxy that turns
  `proxy.dashboard.agentScreens` on, unless it opts out: `setting("dashboard.showOnProxy", false)`, or the Ktor plugin's
  or the Spring Boot starter's `settings.dashboard.showOnProxy`. An agent with its dashboard off now refuses to start on
  a non-positive `agent.dashboard.refreshIntervalSecs`, `pathHistorySize`, or `activityLogSize` unless
  `agent.dashboard.showOnProxy = false`.
- **Dashboards can be framed again, by any site, unless you refuse it.** 4.7.0 refused framing on every dashboard
  response; 4.8.0 allows it by default. To keep 4.7.0's refusal, set `proxy.dashboard.framingEnabled = false`, and
  `agent.dashboard.framingEnabled = false` on an agent whose dashboard is on: an embedded agent's is
  `setting("dashboard.framingEnabled", false)`, or the Spring Boot starter's or the Ktor plugin's
  `settings.dashboard.framingEnabled`.
- **An agent with a path of more than one segment no longer starts.** A configured path such as `app/metrics` or
  `//metrics`, which no scrape can reach and the proxy refuses, now stops the agent at startup, naming it, where 4.7.0
  ran without it; a discovered one is skipped when the agent reads its discovery file. Use one segment, such as
  `app_metrics`.
- **An agent with a proxy endpoint it can't dial no longer starts.** A proxy endpoint with no host, such as `:50051` or
  `[]`, or with anything but `:port` after a bracketed IPv6 address, such as `[::1]50051`, now stops the agent at
  startup, naming it. As the only or first endpoint, one with no host already failed startup, with a less clear
  message; as a later failover entry, it let the agent start and failed each connect that reached it, and
  `[::1]50051` dialed `[::1]` on the default port. Write the endpoint in full, such as `[::1]:50051`.
- **A `proxy.auth` pattern no path can match, or an unusable service discovery path, now stops the proxy at startup.** A
  `proxy.auth` path pattern with a `/` after its leading one, such as `team_a/*`, and, with service discovery on, a
  `proxy.service.discovery.path` of whitespace, `/` alone, or two leading slashes, such as `//discovery`, now fail
  startup, naming the setting, where 4.7.0 started with them. Give a pattern one segment, such as `team_a_*`, and the
  discovery path one leading slash at most, such as `/discovery`. A pattern with one leading slash, such as `/team_a_*`,
  is fine, and now matches.
- **An origin in `allowedOrigins` now pins its scheme.** With `https://dash.example.com` listed, a page opened at
  `http://dash.example.com` is refused, where earlier releases let it in when the reverse proxy passed the browser's
  `Host` on. If viewers open the dashboard over both, list both origins.
- **A script that sends a browser's headers must use the login page.** A script that sends the dashboard login as
  Basic Auth along with `Accept: text/html`, `Upgrade-Insecure-Requests`, `Origin`, or `Referer` now gets the login page
  or a 401, as a browser does. Drop the header from the script.
- **The Helm charts' pods no longer get a Kubernetes API token.** Neither the proxy nor the agent uses one, so their
  pods now set `automountServiceAccountToken: false`. If something added to the pod needs the token, such as an injected
  sidecar that authenticates with it, set the chart's `automountServiceAccountToken` to `true`.
- **An embedded agent's stop that runs out of time throws `IllegalStateException`.** Without a `stopTimeout`,
  `shutdown()` and `close()` give up after 30 seconds, as before, but now throw an `IllegalStateException`, with the
  `TimeoutException` as its cause, which Java code can catch. Kotlin code that caught `TimeoutException` there should
  catch `IllegalStateException`.
- **A Ktor plugin or Spring Boot starter `paths` entry needs a `url`.** An entry without one, as an unset environment
  variable leaves it, now keeps the agent off, telling the `onFailure` handlers, or fails a `required` agent's app,
  where the agent skipped it with a warning. Give the entry its URL, or leave it out. The embedded builder's `path()`
  now refuses a blank URL, and `/` alone as a path, in the same way.

### New Features

- **An app can be told when its agent can't start.** `startIfConfigured()` logs a failed start and leaves the agent off,
  so the app runs on; the builder's new `onFailure(handler)` now hands the app the same reason too, to send wherever
  someone will see it, such as a chat channel. In Kotlin's `embeddedAgent { }` it reads `onFailure { reason, cause ->
  }`, and the Ktor plugin's `agent { }` blocks and the Spring Boot starter's customizers add one the same way, which
  is told, too, of a value in the app's config file or properties the agent can't take. Several can be added, and one
  that throws is logged without failing the start.
- **An agent's stop can be capped.** The builder's new `stopTimeout` caps how long the agent's `shutdown()` waits for
  it to stop; once it's up, `shutdown()` returns, with a warning, and the agent goes on stopping on its own. Set it
  inside the shutdown window the app's platform gives it, such as Cloud Run's 10 seconds after `SIGTERM`. Unset, the
  default, `shutdown()` waits up to 30 seconds, as before, and then throws. The Ktor plugin takes it from its
  `stop-timeout` key, and the Spring Boot starter from its new `prometheus-proxy.agent.stop-timeout` property, each as
  a number of seconds or a duration such as `10s`; both default to 30 seconds, which the plugin waited already, and
  after which the starter's stop now returns with a warning, where it threw.
- **A dashboard can be framed again.** `proxy.dashboard.framingEnabled` and `agent.dashboard.framingEnabled`, on by
  default, let any web page show the dashboard in a frame, such as a portal's; `false` refuses framing, as every
  dashboard did in 4.7.0. A login in a frame works only when the framing page is on the dashboard's own site.
- **One page for every screen.** List your screens, the agents' dashboards, Prometheus, Grafana, or any page that allows
  framing, in `proxy.dashboard.screens`, and the proxy serves `/screens` on its dashboard's port, where the port's root
  now leads, such as `http://proxy-host:8094/`: a tab per screen after its own dashboard, each with a dot that's green
  while the screen answers, in One, Split, or All layouts. Tabs that don't fit one row go into a More menu with a
  search, and All scrolls, loading each screen as it comes near the view. A link can open a screen, a view in it, or two
  side by side, such as `/screens#proxy/paths+grafana`, and a link opened while the page is open goes to that page.
  With screens listed, `framingEnabled = false` still lets the page show the proxy's dashboard, from its own origin.
  Behind a reverse proxy, pass `/screens` on as well as `/dashboard`. The basics, network, and Ktor demos' tours now
  run in it.
- **Agents' dashboards on the screens page, with no port on the agent.** Set `proxy.dashboard.agentScreens = true` with
  the proxy's dashboard on, and `/screens` gets a tab for each connected agent that allows it, showing the agent's
  dashboard through its gRPC connection: its Paths, Connection, Activity, and Settings views and Scrape now, behind the
  proxy's login, whether or not the agent's own dashboard is on. An agent opts out with
  `agent.dashboard.showOnProxy = false`. Everyone who can read the page sees every agent's names, targets, and recent
  scrapes, so set `proxy.dashboard.password`, or bind `proxy.dashboard.host` privately, first. In an active/standby pair,
  an agent shows only on the proxy it's connected to. A signal glyph beside such an agent's name tells its tab from a
  screen you listed yourself. A link names the tab by the agent's name, such as `/screens#agent-east/connection`, and
  still opens the agent after it restarts, when the agent takes its tab back. Every demo now shows its agents this way.
  The proxy keeps at most 64 MiB of each agent's dashboard, and `proxy.dashboard.agentScreensMaxMBytes`, 96 MiB by
  default, of all of them together; an agent with 20,000 paths takes about 50. Past either, a page shows the part that
  fits and says so, and the proxy lets go of disconnected agents' dashboards first. Raise the setting, and the proxy's
  heap with it, to show several very large agents whole at once.
- **Behind a reverse proxy, each dashboard user gets a login limit of their own.** List the reverse proxy's address in
  `proxy.dashboard.trustedProxies` (and `agent.dashboard.trustedProxies`), such as `["10.0.0.5"]`, and the dashboard
  takes each client's address from the `X-Forwarded-For` it sends, so one user's wrong passwords no longer lock out
  everyone behind it, and the log and the Activity view name the user's address rather than the reverse proxy's. A
  request from any other address keeps its own, so a client can't choose its address by sending the header. Empty, the
  default, nothing changes. The nginx demo's dashboard entrance now passes the header, and its proxy trusts nginx.
- **Links open in the screens page's tabs.** On the screens page, a Paths row's Grafana or Prometheus link opens in
  that tool's tab, beside the proxy's dashboard, when the page lists the tool, rather than in a new browser tab.
  Ctrl-click or Cmd-click still opens a new tab.

### Security

- **The Helm charts' pods no longer hold a Kubernetes API token.** Kubernetes mounted the namespace's default
  ServiceAccount token in every proxy and agent pod, though neither calls the Kubernetes API, so whoever took over the
  container had the token too. Each chart's new `automountServiceAccountToken` value, `false` by default, turns it back
  on (see Before you upgrade).
- **A password with an `@` in it stays hidden.** A target or config URL whose user name is an email address, or whose
  password holds an `@`, such as `https://admin:p@ss@host/metrics`, was masked only up to its first `@`, so the rest
  of it, often the password, showed in the logs, the dashboards, `/debug`, and the Spring Boot starter's logged
  properties. The whole user info is now masked.
- **A client can't forge lines in the proxy's request log.** The request log, at DEBUG, and the line logged when a
  client hangs up, on the scrape port or a dashboard's, showed the method and path a client sent raw, so a client could
  write terminal escapes or false lines into the log. Both are now escaped, as the scrape route's own line was. An
  agent's warning that a target's content type isn't text, which a metric filter logs, escapes it too.
- **A config file's syntax error no longer logs a URL's password.** The error quotes the text it stopped at, which can
  be a URL with credentials; it's now logged redacted, as a config URL's error already was.

### Bug Fixes

- **A proxy that keeps refusing an agent no longer floods its Activity view.** An agent whose proxy took its connects
  and refused it, or every one of its paths, added about three lines to its dashboard's Activity view every few
  seconds. The view now shows the refusal once, as `connect failed`, again only when the reason changes, and the
  connect once the proxy takes the agent. The agent's log warns once instead of on every retry, and its Connection
  view shows it failing, with the proxy's reason.
- **The Activity view counts a burst's paths right.** A line for more than three paths could count one of them again
  each time it came back, so the line said it concerned more paths than it did.
- **The Activity view says when discovery works again.** After a `discovery failed` line, the agent now adds a
  `discovery recovered` line once it reads the discovery file again, so the failure no longer looks current.
- **The dashboards' top bar no longer draws over its tabs.** In a window about 720 to 900 pixels wide, as a screens
  page's Split pane often is, the status's last line was drawn over the tabs. The status and the buttons after it now
  move to a row of their own above the tabs when they don't fit beside them.
- **A path with a second leading slash is refused, not lost.** A configured path such as `//metrics` registered, but
  every scrape of it got a 404; a discovered one was registered again on every reconcile, and could take over a
  configured path of the same name. The agent now refuses such a path (see Before you upgrade).
- **A one-second reclaim backoff no longer floods the proxy.** With `agent.internal.rejectedPathRetryMaxSecs = 1`, an
  agent whose path another agent took over asked for it back as fast as the proxy could refuse it. It now waits out
  each retry, and no longer tries one a second early.
- **An agent no longer stays connected to a proxy that serves none of its paths.** When the proxy refused for good to
  give back a path another agent had taken over, such as one the agent's identity is no longer allowed, an agent with
  no other static path and no discovery stayed connected, never reconnecting or moving to its next proxy. It now
  reconnects, and moves on to the next proxy in `agent.proxy.endpoints` when one refuses every path at connect.
- **One agent stream can't disturb another's large scrape result.** A second stream an agent opened could add to or
  finish a result the first was sending in chunks, which could corrupt it or let it past the proxy's size limit. The
  proxy now ignores such data.
- **The Helm charts upgrade from 4.6.0 with `--reuse-values`.** `helm upgrade --reuse-values` from a 4.6.0 release,
  as the agent chart's README shows for turning its dashboard on, failed with a nil pointer; the charts now take each
  dashboard value the old release lacks from its default.
- **A consolidated OpenMetrics scrape no longer gets blank lines.** An agent that answered `# EOF` alone, as one with
  an empty registry or a metric filter that drops every family does, added a blank line to the merged scrape, and
  Prometheus refused the whole scrape.
- **An agent can't break the scrape's response.** An agent could send a `Content-Type` megabytes long, or with a
  control character in a parameter's name, which reached Prometheus as the scrape's header or failed the scrape with a
  500, and could report a status HTTP doesn't allow. The proxy now keeps only the exposition formats' own content-type
  parameters, and fails a scrape whose status it can't serve, one outside 200–599 or a 204, 205, or 304, with a 502
  (`invalid_response`).
- **`maxUnzippedContentSizeMBytes` bounds every scrape body.** A body the agent sent without gzip, as it does a small
  one, passed `proxy.internal.maxUnzippedContentSizeMBytes`; it's now held to the limit too.
- **A `proxy.auth` pattern with a leading slash matches.** A pattern written as agent paths are, such as `/team_a_*`,
  matched no path, so its identity's agents could register none. It now matches as `team_a_*` does.
- **A consolidated path no longer keeps a departed agent's labels.** An agent that joined a consolidated path just as
  its last agent left kept that agent's labels, in service discovery and the dashboard, for good, another team's when
  the two had different identities, and scrapes still went to the departed agent until it was swept.
- **A reconnected agent's old connection goes at once.** When an agent reconnected before the proxy saw its old
  connection close, the old one stayed until that connection closed or it was evicted, up to about a minute later: a
  scrape sent to it waited until then or timed out, and an eviction showed in the Activity view as a problem. The proxy
  now removes it as the new connection takes its paths, its scrapes fail at once, and `proxy_agent_disconnects_total`
  counts it as `replaced`.
- **Connections that never authenticate no longer slow scrapes.** Each connection to the agent port that closed, a
  port scanner's or a bad token's among them, scanned every path under the lock scrapes need, which on a proxy with
  many paths held them up.
- **The eviction counts agree.** `proxy_eviction_count_total` and `proxy_agent_disconnects_total{reason="eviction"}`
  could drift apart when an agent's first call came just as it was evicted.
- **One part of the proxy that fails to stop no longer leaves the rest running.** The proxy stopped its parts one after
  another, so one that failed to stop, or had already failed, left every part after it up, such as its scrape port, its
  admin and metrics servers, and its Zipkin reporter. Every part is now stopped whatever another does. A proxy that
  failed to start just after an agent connected also no longer waits 2 seconds on the agent's connection before giving
  up.
- **A service discovery path with two leading slashes is refused, not shared.** With `sdPath = "//discovery"`, an
  agent could register `/discovery`, and every scrape of it got the discovery document. The proxy now refuses such a
  path at startup (see Before you upgrade).
- **The proxy's Activity view names a path once per line.** Clicking Scrape now on one path a few times showed
  `/orders, /orders, /orders`; the line now names `/orders` once and counts the clicks.
- **`allowedOrigins` can't be bypassed over plain http.** Behind a reverse proxy that passes the browser's `Host` on, a
  page at the dashboard's public name over `http` passed the Origin check with only the `https` origin listed, and,
  without a login, could read the dashboard. An origin listed in `allowedOrigins` now pins its scheme.
- **Log out signs out a browser that saved the login as Basic Auth, over plain http too.** The dashboard told a browser
  from a script by a header browsers send only over `https` or to `localhost`, so elsewhere such a browser skipped the
  login page and stayed signed in after Log out. It now knows a browser by its other headers too.
- **A flood of WebSocket messages can't keep a dashboard rendering.** Each message a page sent rendered and sent its
  whole view at once. A page's messages now update it only when they change what it shows, at most every 100
  milliseconds.
- **A signed-in browser that opens the login page goes on to its page.** Reloading a tab left on the login page after
  signing in from another went to the dashboard, not to the page the login was for, such as an agent's page.
- **Scrape now's panel always closes, and shows the scrape you asked for last.** A slow scrape's result could replace a
  later one's, or appear after you closed the panel; while a scrape ran, or after a refusal or no answer, the panel had
  no close button and stayed until a reload; and behind a reverse proxy, the proxy's HTML error page was drawn in it.
  Now only the latest scrape's result shows, the panel can always be closed, and any other answer is shown in words,
  with its status.
- **The theme follows you across a dashboard's tabs.** Picking a theme changed only the tab you picked it in, so two
  tabs of one dashboard could show different themes until reloaded. Every open page of the dashboard now changes with
  it.
- **A screen reader hears a search's count once.** Ticking Problems only just after typing in the search said the count
  of matching rows twice.
- **A dashboard you go Back or Forward to stays live.** A dashboard page the browser brought back on a Back or Forward,
  without reloading it, could show `reconnecting` and stop updating until reloaded. It now reconnects at once.
- **The agents dashboard's failover and discovery stats show the right colors.** Not on Primary was red while every
  agent was on its primary proxy and green once one failed over, and Since Last Discovery was red right after a
  successful read and green once discovery had been failing for hours. Not on Primary is now green at zero and yellow
  from one agent, and Since Last Discovery turns yellow at 2 minutes and red at 5. Import
  `grafana/prometheus-agents.json` again to pick them up.
- **The success-rate alert fires when no scrape has succeeded.** `ProxyScrapeSuccessRateLow` stayed quiet, and the proxy
  dashboard's Scrape Success Rate showed No data, for a proxy every one of whose scrapes since it started had failed,
  since there's no success series until a scrape succeeds. Both now show 0% then. Load `grafana/alerts.yml` and import
  `grafana/prometheus-proxy.json` again to pick them up.
- **A stuck `MetricsSource` isn't called again while another stuck call is out.** When overlapping scrapes of a path
  served in-process, two of Prometheus's or one and a Scrape now, both gave up on calls to its `MetricsSource` that
  ignored the timeout's interrupt, the agent called the source again as soon as one of those calls returned, though the
  other was still stuck, so stuck calls could pile up, each holding a thread. It now waits for all of them.
- **A failed response stream is counted and explained.** When a stream the agent sends results on failed before
  reading the results queued for it, `agent_scrape_result_count_total` counted them neither as sent nor as `dropped`;
  they now count as `dropped`. The agent dashboard's `disconnected` line now gives such a failure's reason, too.
- **The agent reconnects when the proxy ends a response stream.** A response stream the proxy ended without an error,
  as it ends one it can't read, left the agent connected until its next result for that stream, which was lost, so
  that scrape waited out the proxy's timeout. The agent now reconnects at once.
- **An agent stopping on a JVM error stops at once.** An agent stopping on an `OutOfMemoryError` or another JVM `Error`
  first waited out `agent.internal.reconnectPauseSecs`, 3 seconds by default, and logged that it had waited to
  reconnect, for a reconnect it would never make.
- **A TLS file that can't be read is an invalid setting.** A certificate, key, or trust collection file that exists but
  can't be read by the proxy or agent, such as one a container's user may not open, ended the process with a stack
  trace, and reached an embedded agent's app as a `FileNotFoundException`, not a `ConfigLoadException`. It now fails
  startup with `Invalid configuration`, naming the setting and the file.
- **Scrape now leaves a path's filter as it found it.** A Scrape now, from either dashboard, of a path whose filter
  couldn't read the answer, such as a protobuf or non-UTF-8 body, logged the filter's warning, added `not filtered` to
  the agent's Activity view, and marked the filter failed open for good, so when one of Prometheus's scrapes did the
  same later, nothing was logged.
- **A proxy endpoint with no host, or a bracketed IPv6 address with a stray port, is refused.** A failover entry such
  as `:50052` failed each connect that reached it, and `[::1]50051` dropped its `50051` and dialed the default port.
  The agent now refuses both at startup (see Before you upgrade).
- **A quoted metric name after a blank is filtered by its name.** A metric filter took a sample written as
  `{ "a.b", job="x" } 1`, with a blank before its quoted name, to have no name, so an allow list for `a.b` dropped it
  and a deny list for it kept it.
- **Java code can catch an embedded agent's slow stop.** `shutdown()` and `close()` threw a checked `TimeoutException`
  for an agent that took over 30 seconds to stop, without declaring it, so a Java `catch` of it didn't compile, and a
  catch of `RuntimeException` missed it. They now throw an `IllegalStateException`, with the `TimeoutException` as its
  cause.
- **A target without a URL, or a path of `/` alone, is refused, not dropped.** The embedded builder took them, and the
  agent then skipped the target at startup with only a warning, so a `required` agent's app started without it and no
  `onFailure` handler heard of it. They now fail the agent's start, as a target without a path did.
- **A `setting()` that replaces a `PROMETHEUS_` variable keeps a bad one from failing the start.** An embedded agent
  failed to start for a `PROMETHEUS_PROXY` or `PROMETHEUS_PROXY_CERT` it can't use even when a `setting()` of the same
  key, called before `fromEnvironment()`, replaced it, as the Ktor plugin's and the Spring Boot starter's `settings`
  keys do. Only a value the agent uses is checked now.
- **Labels the Ktor plugin can't read no longer stop the app.** A file `path` or `labels` the plugin couldn't read, such
  as `labels = "team=web"` where a section belongs, failed `install(PrometheusProxyAgent)` even with the agent off. It
  now fails only the agent's start, telling the `onFailure` handlers, as any other value in the file the plugin can't
  read does.
- **The Ktor plugin always waits for its agent's stop.** An interrupt of the thread disposing the app threw out of the
  app's stop without waiting for the agent; a disposal that came just as the server began to stop could miss the
  agent's stop; and an app that stopped while its agent was still starting left that agent running. The plugin now
  waits through an interrupt, always finds the stop under way, and stops an agent whose start ends after the app began
  to stop.
- **A Spring Boot app named with a space gets a path the proxy takes.** The starter's default path,
  `spring.application.name` followed by `_metrics`, kept a space, `?`, `#`, or `/` in the name, which the proxy refuses,
  so an app named `Order Service` started without its agent. It's now `Order_Service_metrics`: each run of such
  characters is one `_`.
- **gRPC's log lines go through Logback.** The standalone proxy and agent printed gRPC's own lines to stderr in
  java.util.logging's two-line format, past the Logback config, as with the stack trace a stray connection to the
  agent port logs. They now come out in Logback's format, at the levels its config sets, so
  `<logger name="io.grpc.netty" level="WARN"/>` in a config named with `-Dlogback.configurationFile` quiets that one.

### Behavior Changes

- **A failure handler that throws no longer escapes `startIfConfigured()`.** The `onFailure` it's given is guarded as
  the builder's handlers are: one that throws is logged, and the call still returns `null`.
- **The dashboards' theme is one button.** The three light, dark, and auto buttons in the top bar are now one, which
  shows the theme in force; each click moves to the next, so the bar gives the theme one button's room.
- **The dashboards' tabs have icons.** Each tab is a plain link with an icon before its name, in place of an outlined
  folder tab; hovering one lays a rounded ground under it, and the current one is underlined in orange.

### Documentation

- **The docs are easier to find your way through.** The Embedded Agent page is three pages now: Embedded Agent, the
  Embedded Agent API, and Debugging an Embedded Agent. Running in Production starts with its checklist. Version
  history and implementation details on the Embedded Agent and Security pages fold away until you open them, and the
  Architecture page's request-flow diagram and the Ktor, Spring Boot, and plain Kotlin demos' diagrams show where the
  firewall is. The home page's diagram says the agent's connection is outbound only, its benefits and use cases are
  one short list, and its Next Steps lead to Troubleshooting when a scrape fails.
- **The Quick Start gets you to a working scrape by any install method.** Its copyable commands no longer start a
  service and then stop it, Kubernetes and Docker users get their own agent config and steps through to Verify, and
  the page shows the ports of each hop across the firewall and ends when Prometheus shows the target up.
- **The examples serve the agent's metrics without a port.** `examples/simple.conf`, which the Quick Start runs, has
  the agent serve its own metrics at `/agent_metrics` with `agent.metrics.proxyPath`, so its metrics port stays off,
  as do the basics and network demos' agents, `examples/federate.conf`'s, and the Compose stack's
  (`etc/compose/proxy.yml`), which no longer publishes port 8083. `examples/prom-agent.conf`, for debugging, serves
  them at `/agent_metrics` too, and keeps the port on. It also fetches the proxy's metrics from `PROXY_HOSTNAME` when
  it's set, as `simple.conf` does, so `/proxy_metrics` works when it runs in its own container, as the README's local
  config example runs it.
- **The network demo's tour runs in one browser tab.** Its standby proxy serves the screens page, which holds both
  proxies' dashboards, both agents', Prometheus, Grafana, and Zipkin, and stays up while the tour stops the primary,
  when each agent that fails over gets a second tab, shown through the standby: `make up` prints its address,
  `make open` opens it, and the tour's links open in it.
- **The Ktor demo's tour runs in one browser tab.** The proxy's screens page holds the coffee shop, the agent's
  `/debug` page, Prometheus, Grafana, and each version's agent dashboard, shown through the proxy: `make up` prints its
  address, `make open` opens it, and the tour's links open in it, but for the part that stops the proxy.
- **The nginx demo's tour runs in one browser tab.** The proxy's screens page holds its dashboard, the same dashboard
  through nginx, Prometheus, and agent-current's dashboard, shown through the proxy over the agent's connection
  through nginx: `make up` prints its address, `make open` opens it, and the tour's links open in it.
- **The plain Kotlin demo's tour runs in one browser tab.** The proxy's screens page holds its dashboard, Grafana's
  Bakery dashboard, Prometheus, and each oven's agent's dashboard, shown through the proxy, though an oven serves no
  HTTP: `make up` prints its address, `make open` opens it, and the tour's links open in it.
- **The Spring Boot demo's tour runs in one browser tab.** The proxy's screens page holds its dashboard, the
  roastery's status page, Prometheus, and the agent's dashboard, shown through the proxy: `make up` prints its address,
  `make open` opens it, and the tour's links open in it, but for the part that stops the proxy.
- **The Kubernetes demo's tour runs in one browser tab.** The proxy's screens page holds its dashboard, Prometheus,
  and the agent's dashboard, shown through the proxy, so it needs no port-forward: `make up` prints its address,
  `make open` opens it, and the tour's links open in it.
- **The `docker run` examples keep their ports off the network.** The quick-start commands no longer publish the
  agents' port, 50051, which their agent reaches over the shared Docker network, and publish the scrape, admin, and
  metrics ports on `127.0.0.1` only. The Docker page's production example, for agents on other hosts, publishes 50051
  with TLS and a token. For a Prometheus on another host, publish the scrape port on a private address instead, such
  as `-p 10.0.0.5:8080:8080`.
- **The Agent Configuration page gives the agent's gRPC, admin, and internal settings.** Its new sections give each
  one's default, option, and variable, as the Proxy Configuration page does, such as `agent.grpc.unaryDeadlineSecs`
  (`--unary_deadline_secs`, `UNARY_DEADLINE_SECS`), which no configuration page gave.
- **Upgrading an Embedded Agent covers 4.8.0.** Its new Upgrading from 4.7.0 section lists each change an app that
  embeds the agent sees, by hand, with the Ktor plugin, or with the Spring Boot starter, and what to do about it.
- **Find a demo by feature.** The Demos page has a table of features, each with the demos' tour parts that show it,
  and the feature pages link to the demos that show them.
- **The demos show their setup.** The Ktor, Spring Boot, and Kubernetes tours each have a step that reads the code or
  configuration the demo teaches, and the Kubernetes demo's `make up` prints its two `helm upgrade --install` commands,
  which its page gives with both values files.
- **The Ktor demo's deploy shows the takeover and the reclaim.** `./demo.sh deploy` now leaves version 1.0 running
  beside 1.1, so its agent's dashboard shows the paths taken over; `./demo.sh finish-deploy` stops 1.0, and
  `./demo.sh rollback` during a deploy removes 1.1, and 1.0's agent takes the paths back.
- **The Kubernetes demo runs mutual TLS.** `make up` makes a CA and certificates for the proxy and the agent, and both
  charts use them, so the agent's token no longer crosses in plaintext. A new tour part shows the proxy refusing an
  agent that has the token but no client certificate.
- **The demo tours repeat less.** The basics and Ktor demos walk through the agent's dashboard in full, and the other
  demos' tours point to them rather than repeat it. The Ktor tour runs one rush in its Grafana part, in place of two
  parts about the coffee shop, and is down to seven parts.
- **The docs say who sees an agent on a shared proxy's screens page.** With `proxy.dashboard.agentScreens` on, every
  agent that allows it, the default, shows its paths, target URLs, scrapes, and activity to whoever can read
  `/screens`. The Screens Page, Agent Dashboard, Security, Spring Boot Starter, and Ktor Plugin pages now say so, and
  how an agent opts out with `showOnProxy = false`.
- **The Dashboard page is three pages.** Proxy Dashboard covers the four layouts, The Screens Page covers `/screens` and
  agents shown through the proxy, and Exposing the Proxy Dashboard covers the port, reverse proxies, an HA pair, and
  limits. Links to the old sections still land on the Proxy Dashboard page, which points to their new home.
- **Onboarding a team is a page of its own**, with a check before the shared proxy's restart, what to do if it doesn't
  come back, a Helm path, and ways to confirm the team's agents are in without the dashboard.
- **The docs read better on a phone.** Reference tables, such as the configuration pages' settings and the CLI
  Reference's options, stack each row instead of scrolling sideways.
- **A new page for upgrading the proxy and its agents.** Upgrading the Proxy and Agents covers which versions work
  together, what to upgrade first, what a restart interrupts, the steps and the logs to expect for each install method,
  how to go back, and what each release changes for a standalone deployment.
- **The Quick Start ends in the dashboard.** An optional last step turns the proxy's dashboard on, kept local, and shows
  your path in its Paths view.
- **Tabs keep your choice from page to page.** Every page labels its tabs the same way, Config file, Command line,
  Environment, and Helm, with Gradle before Maven, so picking one carries across the site.
- **Every section of the navigation opens an overview page,** the Demos section lists all seven demos, and the dashboard
  pages are grouped under Operate.
- **Onboarding a team works however you run the proxy.** Its steps have JAR, Homebrew, Docker, and Helm tabs, each with
  its own restart, checks, and rollback, and your Quick Start choice carries to them.
- **The upgrade commands paste cleanly,** and none stops the proxy before the new release has downloaded.
- **The pages for embedding the agent say where to get a proxy,** with a row for running one locally, in a container, or
  for an app on a cloud platform.
- **The proxy's service discovery is called Prometheus Service Discovery,** so it isn't confused with the agent's
  dynamic target discovery.
- **Troubleshooting starts from what the dashboards show,** with an index from each status, tag, and event to its fix,
  and first steps that don't restart a shared proxy.
- **The pages for embedding the agent end in a first scrape:** the agent's log, a `curl` through the proxy, and
  Prometheus's scrape job. Embedded Agent leads with serving the app's own registry in-process.
- **Upgrading's steps come first,** with what each release changes folded into step 1.
- **The dashboard screenshots read on a phone:** the Proxy Dashboard and Basics Demo pages show the rows they describe,
  and open the whole view when you select one.
- **Upgrading, onboarding a team, and sharing the dashboard start with the steps:** each page opens with what the
  change does, how to check it, and how to go back, and Upgrading shows this release's breaking changes up front.

## 4.7.0

_Released 2026-11-24_

### Before you upgrade

- **The proxy refuses a path with more than 64 labels.** The new `proxy.internal.maxLabelsPerPath` refuses such a path
  at registration, and the agent logs the rejection once without retrying it. If a path of yours has more, raise the
  limit, or set it to `0` for none, before you upgrade.
- **The agents of one identity may register at most 100,000 paths together.** The new
  `proxy.internal.maxPathsPerIdentity` counts the paths of every connection an identity's agents open, where
  `maxPathsPerAgent` counts one connection's. With agent auth off, or every agent on the legacy `proxy.agentToken`,
  all agents share one identity, so the limit counts your whole fleet. A path past it is refused, and the agent doesn't
  retry it until it reconnects. If your fleet could come near it, raise the limit, or set it to `0` for none, before
  you upgrade.
- **No page can frame a dashboard.** Every response from the proxy's dashboard and the agent's now tells the browser not
  to show it in a frame (`Content-Security-Policy: frame-ancestors 'none'` and `X-Frame-Options: DENY`), so a page on
  another site can't show a dashboard under content of its own and steer a viewer's clicks onto Scrape now or Log out.
  A portal or another page of your own that frames a dashboard stops showing it; no setting allows it. With a login
  set, the browser is also told to keep no page behind it, so none outlives Log out in its cache.
- **The Helm charts keep the dashboard on the pod.** The proxy chart's dashboard now listens only on the pod's loopback
  (the new `dashboard.host`, default `127.0.0.1`), as the agent chart's does, so `kubectl port-forward` reaches it and
  no other pod in the cluster can. Leaving its port off the Service didn't stop a pod from opening it at the pod's
  address. If you publish the proxy's dashboard through a Service or an Ingress of your own, set `dashboard.host` to
  `0.0.0.0` when you upgrade, and require a login.
- **The Docker Compose stack keeps its ports on your machine.** `etc/compose/proxy.yml` and the Docker page's Compose
  example publish their ports on `127.0.0.1` only, and no longer publish the agents' port, 50051, which their own agent
  reaches over the compose network. Before, anyone who could reach the host could register an agent without a token
  and read every path's metrics. To connect agents on other hosts, publish 50051 with a token and TLS, as the Cloud
  Platforms page's compose file does.
- **The agent reads the dashboard's variables, and `METRICS_PROXY_PATH`.** `DASHBOARD_ENABLED`, `DASHBOARD_PORT`,
  `DASHBOARD_PATH`, `DASHBOARD_HOST`, `DASHBOARD_USERNAME`, and `DASHBOARD_PASSWORD` were the proxy's alone through
  4.6.0, and nothing read `METRICS_PROXY_PATH`. An agent whose environment sets them, such as one that shares the
  proxy's env file, now opens its own dashboard, or serves its metrics at that path. The dashboard is on port 8095
  unless `DASHBOARD_PORT` names another, with no login unless `DASHBOARD_PASSWORD` is set too, and a value the agent
  can't parse, such as an empty `DASHBOARD_PORT`, or a dashboard port that's taken, stops it starting. Check an agent's
  environment before you upgrade it.
- **The agent no longer brings Logback into your app.** It came with the agent's Maven artifact, and pushed aside your
  app's own logging: a Spring Boot app on Log4j2 failed to start, or lost its Log4j2 configuration. The agent's logs
  now go wherever your app's do, through its own SLF4J provider, and `agent.logLevel` sets their level only when that
  provider is Logback. If your app logged only through the Logback the agent brought, add an SLF4J provider to it, such
  as `ch.qos.logback:logback-classic`, or SLF4J warns that it found none and nothing is logged. The standalone proxy
  and agent, and their images, still log with Logback.
- **An embedded agent on Spring Boot 4.0 or 4.1 needs two version properties.** Their dependency management sets
  kotlinx-coroutines and the Prometheus Java client below the versions the agent runs on, so set
  `kotlin-coroutines.version` to `1.11.0` and `prometheus-client.version` to `1.10.0` before you upgrade. The agent
  now checks both as it starts: with either too old, it refuses to start and names the property to set, rather than
  fail once it runs and leave your app running with an agent that never serves. Spring Boot 4.2 needs neither.
- **An embedded agent no longer keeps your app running.** An agent started with `startAsyncAgent()` or
  `EmbeddedAgentConfig` runs on a daemon thread, so an app that fails after starting one, without stopping it, now
  exits and can be restarted, where the agent's thread kept it running with the agent connected. A program whose
  `main()` only starts the agent and returns now exits at once too, unless the agent's admin or metrics port is on:
  keep `main()` running while you need the agent, as `startIfConfigured().use { … }` does around your app's work. The
  standalone agent, and `startSyncAgent()`, are unchanged.
- **An embedded agent stops when your app stops it.** An agent started with `startAsyncAgent()` or
  `EmbeddedAgentConfig` no longer registers a JVM shutdown hook, which on SIGTERM stopped it at the same time as the
  app's own shutdown, in no set order. Stop it with `shutdown()` or `close()` where your app stops its own services,
  as the Ktor plugin and the Spring Boot starter do; one your app never stops ends with the JVM, without a graceful
  stop.

### New Features

- **A dashboard on the agent.** Turn on `agent.dashboard.enabled` (or `--dashboard`, or `DASHBOARD_ENABLED=true` in
  the agent's environment) and open `http://<agent>:8095/dashboard`. It shows what the proxy's dashboard can't see from
  its side of the firewall: whether the agent is connected, and if not, the last error from each proxy endpoint; every
  path, with the proxy's reason for refusing one and when it's tried again; each path's metric filter and what it has
  dropped; the discovery file; and the agent's settings. It is off by default, and asks for a login once you set
  `agent.dashboard.password` (or `DASHBOARD_PASSWORD`). An embedded agent turns it on with `dashboard(port, host)`.
  If its port is taken, the agent doesn't start, as with a taken admin or metrics port.
- **Each path's scrapes, as the agent saw them.** The agent's dashboard shows a path's recent scrapes: the target's
  status, how long the fetch took, and how big the body was before and after the path's metric filter. Its Scrape now
  button fetches a target from the agent right away, even for a path the proxy refused, and shows the start of what
  Prometheus would get.
- **What happened to the agent.** The agent's dashboard has an Activity view: the agent connecting, losing its
  connection and why, failing over, and its paths registered or refused, in order, so you can see what happened while
  nobody was watching. The agent's Helm chart can turn the dashboard on (`dashboard.enabled`), and every demo but the
  plain Kotlin demo, whose ovens listen on no port, now shows its agents' dashboards.
- **Every setting, on both dashboards.** A new Settings view on the proxy's dashboard and the agent's shows every
  setting the process is running with, from its ports, authentication, and TLS to its limits and timeouts, so you can
  check them without reading the startup log. Tokens, passwords, and private keys show only as set or not set.
- **Metrics without an endpoint.** An app that embeds the agent can hand it its metrics registry with
  `source(path, registry)`, instead of serving its metrics at a URL for the agent to scrape: no `/metrics` endpoint,
  port, password, or extra dependency to set up. It takes the Prometheus Java client's registry, which Micrometer's
  uses too, and `source(path, source)` takes any other metrics as a `MetricsSource`.
- **An embedded agent in a few lines.** For an app with no framework, such as a worker or a daemon,
  `fromEnvironment()` reads the proxy, token, and certificate from `PROMETHEUS_PROXY`, `PROMETHEUS_AGENT_TOKEN`, and
  `PROMETHEUS_PROXY_CERT`, with the certificate's authority from `PROMETHEUS_PROXY_AUTHORITY` (default
  `prometheus-proxy`), and names the variable when its value can't be used; `startIfConfigured()` starts the
  agent only where a proxy is set, and keeps the app running when it can't start, logging why; and
  `agentMetricsAt(path)` serves the agent's own metrics through the proxy, with no port opened for them. The agent's
  handle is `AutoCloseable`, so `startIfConfigured().use { … }` stops the agent with the app. The Embedded Agent page
  shows a whole worker's agent, in Kotlin and Java.
- **An agent's own metrics without a port.** Set `agent.metrics.proxyPath` (or `--metrics_proxy_path`, or
  `METRICS_PROXY_PATH`) and the agent serves its own metrics through the proxy at that path, with no metrics port to
  open, and nothing to point at `localhost:8083`. A standalone agent serves its JVM metrics there too. An embedded
  agent sets it with `agentMetricsAt(path)`, and the Spring Boot starter and the Ktor plugin with
  `metrics-proxy-path`. The metrics port is still there for a scraper on the agent's own network, which can read an
  agent that can't reach the proxy; the Monitoring page says when each fits.
- **A demo of the agent in a program with no framework.** `demos/plain-kotlin` runs a bakery whose ovens are plain
  Kotlin programs, with no framework or HTTP server, each with the agent started in a few lines of its `main`. An oven
  listens on no port and is scraped all the same, more ovens become more Prometheus targets with no change to
  Prometheus's config, and an oven with no proxy, or with the agent's settings wrong, keeps baking.
- **A Spring Boot starter.** Add `prometheus-proxy-spring-boot-starter` to a Spring Boot 4.2 app and set the proxy's
  address, in a property, a customizer, or `PROXY_HOSTNAME`: the agent starts and stops with the app, serves its metrics
  to Prometheus without `/actuator/prometheus` or a web server, and shows its connection in `/actuator/health`. On
  Spring Boot 4.0 or 4.1, set two of its version properties, as the new Spring Boot Starter page says, which also lists
  its properties. The Spring Boot demo's roastery now runs its agent with it.
- **A Ktor plugin.** Add `prometheus-proxy-ktor` to a Ktor app and `install(PrometheusProxyAgent)` with the app's
  registry and a path: the agent starts and stops with the app and serves its metrics to Prometheus without a `/metrics`
  route. Set the proxy in code, in `application.conf`, or with `PROXY_HOSTNAME`. The new Ktor Plugin page lists its
  settings, and the Ktor demo's coffee shop now runs its agent with it.
- **Light or dark, your choice.** Both dashboards have a theme picker in the top bar: light, dark, or auto, which
  follows your system and is where it starts. Your browser remembers it.
- **The proxy counts what happens to its agents.** New metrics count agents disconnecting and why, connects and
  paths the proxy refused and why, calls with a bad agent token, results that arrive too late, dashboard logins, and how
  long a scrape waits for its agent, and `proxy_build_info` shows each proxy's version. The proxy's Grafana dashboard
  and the demos' dashboards chart them, and two new alerts catch an agent with a bad token and a path the proxy keeps
  refusing.
- **The agent counts what happens to its connection and paths.** New metrics show whether it's connected and through
  which proxy endpoint, count its disconnects, failovers, heartbeats, refused paths and why, retries, scrapes a filter
  let through unfiltered, discovery's reads, and dashboard logins, and record how long a scrape waits to start, and
  `agent_build_info` shows each agent's version. The agents' Grafana dashboard charts them, and new alerts catch an
  agent that's disconnected, one stuck on a backup proxy, and a discovery file that can't be read.
- **Each scrape, traced.** With Zipkin on, each scrape Prometheus makes is now a trace of its own, from the proxy
  through the agent to the target, showing which Prometheus asked, how long the scrape waited for its agent, even one
  that timed out, how long the target took and how often the agent retried it, and why a scrape failed. Set
  `sampleRate` under `proxy.internal.zipkin` and `agent.internal.zipkin` to keep a share of traces instead of all of
  them.
- **Nginx's default timeouts are enough.** A current agent and proxy keep their streams open with a keepalive every 30
  seconds, so nginx's default 60-second timeouts no longer cut off an agent every minute. For a reverse proxy with a
  shorter idle timeout, lower `proxy.internal.streamKeepAliveSecs`. Agents and proxies from 4.6.0 or earlier don't
  send them, so with one of those on either end, still raise nginx's timeouts.
- **An nginx demo.** A new demo puts nginx between the agents and the proxy, ending the agents' TLS, and in front of
  the dashboard. Its tour shows an agent from 4.6.0 cut off by nginx's timeouts every minute, a reload of nginx that
  doesn't reach a connected agent until `worker_shutdown_timeout` is set, a stream timeout shorter than the keepalive,
  and what nginx has to pass on for the dashboard's live updates.
- **A login for the dashboards.** Set `DASHBOARD_PASSWORD` (or `proxy.dashboard.password` on the proxy,
  `agent.dashboard.password` on the agent) and the dashboard shows a login page before anything else, styled after
  Grafana's. The username is `admin` unless you set `DASHBOARD_USERNAME`. A login lasts until **Log out**, an exit
  icon at the end of the top bar, 24 hours without use, or 7 days, and a restart signs everyone out; a page left open
  then goes to the login page. Scripts send the login as HTTP Basic Auth (`curl -u`); a browser always gets the login
  page. After 10 wrong logins from one address within a minute, or 100 in all, the dashboard refuses logins for up to
  a minute. Each dashboard serves plain HTTP, so put TLS in front of it, such as a reverse proxy, unless the network is
  trusted, and keep its port internal either way. Both Helm charts read the password from a Secret
  (`dashboard.login.existingSecret`).

### Bug Fixes

- **A path's labels take far less of the proxy's memory.** The proxy kept each path's labels twice, as the agent sent
  them and parsed, and parsed labels can take many times their size: 8 KiB of short labels took about 130 KiB a path,
  so a few thousand paths could exhaust a small proxy's heap. It now keeps them once, parsed, and with
  `maxLabelsPerPath` a path takes at most about 28 KiB. The dashboard shows a path's labels as the proxy keeps them,
  and no longer parses them on every refresh.
- **Limit warnings come once.** The proxy's warnings that an agent nears `maxPathsPerAgent`, or an identity
  `maxAgentsPerIdentity`, repeated each time the count climbed back to 80%, as an agent's discovery file churned or
  its fleet's agents reconnected. Each now comes once, and again only after the count falls below 70%.
- **Scrape now says why it refused a path.** Clicking Scrape now on a path that had just left the proxy showed only
  "404 Not Found" instead of the reason.
- **No secrets in an embedded agent's logged settings.** `EmbeddedAgentConfig.toString()` hid a token or a private
  key only when its setting's name had the usual case; one named in lowercase, as Spring Boot names one from an
  environment variable, was shown.
- **An agent knows when another agent takes its path, and takes it back once it's free.** A displaced agent showed the
  path as registered for as long as the other agent held it, and never registered it again after that agent left, so
  the path went unserved until it restarted. It now shows the path as taken over, and takes it back within seconds of
  the path being free, and not before, even if it reconnects meanwhile. Agents and proxies from earlier releases behave
  as before.
- **A refused agent token shows in the proxy's log.** The proxy logs it at WARN, naming the host and whether the token
  was unknown or missing, at most once a minute for each host. Before, only the dashboard's activity feed showed it.
  An agent that can't connect said why only on its first attempt; it now says so again every 10 minutes while it
  can't.
- **No exception for a connection that closes early.** A port probe, or a connection that fails its TLS handshake, no
  longer logs a `NullPointerException` at WARN on the proxy, as it did behind Railway's TCP proxy.
- **The docs site's address.** Its pages and sitemap name https://prometheus-proxy.com, and its 404 page loads its
  styles again.
- **Hovered rows stay readable.** In a dashboard's list of agents or paths, a hovered row's address line fell under
  the WCAG AA contrast floor; it now darkens on hover.
- **An agent finds its proxy again within seconds.** An agent with one proxy that lost it tried again every 3
  seconds, but each try failed at once while gRPC waited out its own backoff, so after a long outage the agent
  reconnected up to 2 minutes after the proxy was back. Each try now dials the proxy, so the agent is back within
  seconds of it.
- **An embedded agent that's slow to start stops.** When an embedded agent took over 30 seconds to start, the start
  failed as though the agent stayed off, but it went on starting and then connected, with nothing able to stop it, and
  kept your app from exiting. It now stops as soon as its startup ends, without connecting.
- **A dashboard lets go of a browser that stops reading.** A dashboard page whose browser had stopped reading stayed
  open, holding its place under `maxSessions`, and the dashboard went on preparing updates for it. It's now
  disconnected once 32 updates are waiting for it, and closing it never holds up the other pages' updates.
- **A dashboard keeps updating after a failure reading its state.** One failure stopped every page's updates until a
  restart, with the error printed only to stderr; it's now logged, and the next update goes out as usual.
- **A refused request can't flood the log.** A dashboard logged every request it refused for its `Origin` or `Host`
  header, with the header in full, so anyone who could reach its port could write control characters into the proxy's
  or agent's log as fast as they sent requests. It now logs one such line a minute for each address at INFO, and the
  rest at DEBUG, with the header cut and its control characters escaped.
- **The dashboards' search finds a path as it's shown.** Searching for `/payments_metrics`, as the table and
  Prometheus write it, found nothing; a path now matches with its slash or without, and on the proxy's dashboard an
  agent not yet registered matches the `(registering…)` its row shows.
- **A gone agent is named.** When the agent you're looking at on the proxy's dashboard disconnects, its panel names it
  as the other views did, rather than by an internal number no view shows.
- **No eviction countdown without evictions.** With the stale-agent check off (`proxy.internal.staleAgentCheckEnabled`
  false and the transport filter on), an agent's panel on the proxy's dashboard no longer counts down to an eviction
  that never comes.

### Behavior Changes

- **A dashboard's Scrape now no longer counts in the agent's filter metrics.** `agent_filter_lines_dropped_total` and
  `agent_filter_bytes_saved_total` now count only Prometheus's scrapes, as the `agent_scrape_*` metrics already did.
- **The proxy's connect, heartbeat, and eviction counts mean what they say.** `proxy_connect_count_total` and
  `proxy_heartbeat_count_total` no longer count connects and heartbeats the proxy refused, and an eviction is counted
  only when it removed the agent.
- **The agent's connect and result counts mean what they say.** `agent_connect_count_total` counts a connect as a
  success once the proxy has registered the agent, and as `rejected` when the proxy refuses it.
  `agent_scrape_result_count_total` counts a result as sent only once it's on its way, and as `dropped` every result
  lost when the connection ends, as on a proxy restart, where some counted as neither; the agent no longer logs an
  ERROR with a stack trace for such a disconnect.
- **An agent that runs out of memory stops.** An `OutOfMemoryError`, or another JVM `Error`, in the agent's
  connection to the proxy ended only that connection, and the agent reconnected and ran on. It now stops, as it
  already did for one in a scrape, so whatever supervises it can restart it; an embedded agent's app runs on without
  it, with `isConnected` false.
- **Heartbeats are no longer traced.** An idle agent's heartbeat every few seconds no longer fills Zipkin, and no
  caller can have the proxy trace one, or more calls than its `sampleRate`, by marking its own trace sampled: the proxy
  decides each call it serves itself. The `grpcReportingEnabled` Zipkin setting, which never did anything, is gone; a
  config that sets it still loads.
- **The release date is the release commit's.** The version the proxy and agent print, and the dashboards' Settings,
  give the date of the commit a build is from rather than the day it was built.
- **Fewer ERROR lines on the proxy.** An unregister the proxy can't apply, for a path that's gone or that another
  agent now holds, is logged at INFO instead of ERROR.
- **A refused token is an ERROR, once.** When the proxy refuses an agent's token, the agent logs one ERROR line that
  says where the token is set, instead of a WARN with a stack trace, and a reminder every 10 minutes while it lasts.
- **Quieter starts and stops.** The proxy and agent log their services' setup steps, and their starting and stopping,
  at DEBUG instead of INFO, and the shutdown hook's lines go to the log instead of stderr.
- **The embedded demo is now the Ktor demo.** `demos/embedded` is `demos/ktor`, since the Spring Boot and plain
  Kotlin demos embed the agent too. Its page's old address still works, and its port variables are `KTOR_DEMO_*`.

### Documentation

- **Nginx's stream timeouts.** With nginx's defaults, an agent behind it is cut off and reconnects every minute, even
  while it's scraped, and a scrape can fail while its paths are gone. The nginx example now raises
  `grpc_read_timeout` and `client_body_timeout`, and the Advanced Topics page explains why both are needed.
- **Nginx's request body limit.** nginx counts all an agent sends on a stream as one request body, so behind its
  default `client_max_body_size`, 1 MB, every agent, of any version, is cut off each time its results add up to a
  megabyte. The nginx example and the nginx demo now set `client_max_body_size 0`, and the Advanced Topics,
  Troubleshooting, and Kubernetes pages say to (on NGINX Ingress, `proxy-body-size`).
- **Behind nginx: reloads, TLS, and the dashboard.** The Advanced Topics page explains why a reload of nginx doesn't
  reach a connected agent and how `worker_shutdown_timeout` fixes it, and what an agent needs to reach an nginx that
  ends its TLS; the Dashboard page, what nginx has to pass on for the dashboard's live updates.
- **Every embedded-agent setting, every way.** The Embedded Agent page shows the ways to run an embedded agent, and
  each setting's name in all of them: the builder, the config file, the Spring Boot starter and the Ktor plugin, and
  the environment, with which one wins when two are set.
- **Debugging an embedded agent.** The Embedded Agent page's new Debugging section turns on the agent's admin
  endpoints and `/debug` with `ADMIN_ENABLED` and `DEBUG_ENABLED`, says what each shows, and puts the agent's own
  metrics on the Agents dashboard with `agentMetricsAt`. The Ktor demo's tour walks through them.
- **Stopping an embedded agent on SIGTERM.** The Embedded Agent page shows, in Kotlin and Java, the shutdown hook a
  program that runs until it's stopped adds, so its work finishes first and `use` then stops the agent, with the hook
  waiting 25 seconds at most. Once it's added, don't call `exitProcess()` or `System.exit()` from `main`.
- **The demos say what they show.** A review that ran every demo corrected their tours, scenarios, and pages where
  they didn't match what happens, and the scenarios no longer print a false result or wait in silence when there's
  nothing to do.
- **The demos remember a moved port.** Set a demo's port variable once, for `make up`, and every later command
  uses it: `make up` saves it in the demo's `docker/.env`. Every tour ends with the other demos, in the order the
  docs site's Demos page gives them.
- **The dashboard's login in the basics demo.** The tour's new last part turns it on, with the password in the proxy's
  environment, signs in and out, and turns it off again (`./demo.sh login`, `./demo.sh login-off`).
- **The demos' tours.** Each demo opens its tour with a table of what each part shows and why, every step shows
  something, and `make up` points to the demo's README and its page on the docs site. A demo run from a checkout
  whose release isn't out yet builds the proxy and agent itself, rather than failing to pull them.
- **The docs site.** It takes the dashboard's look, its warning and danger colors included, follows your light or
  dark setting, loads no web font, and has no chat widget. Its sidebar is regrouped into seven sections, with a Demos
  page listing every demo; each heading has a link of its own; and the reference tables no longer break a flag or key
  in the middle. Its home page shows how the proxy works and ends with three ways on: install it, try a demo, or
  onboard a team. The configuration pages give each setting's key, option, variable, and default in one row, as the
  CLI Reference does, grouped by what it configures, and a link can open a setting's row by its key. The Security page
  walks through onboarding a team onto a shared proxy, start to finish.

## 4.6.0

_Released 2026-11-20_

An embedded agent can start from a config built in memory, and the proxy and the agent take their TLS certificates
and keys as environment variables, so an app on ECS, Cloud Run, or Azure Container Apps, and a proxy on AWS, GCP,
Azure, DigitalOcean, or Railway, need no secret files. Two new demos run the agent embedded in an app: a Ktor app, and
a Spring Boot app in Java. Also, fixes to the demos' setup: each checks for the tools it needs before it starts.

### New Features

- **Start an embedded agent from settings in code.** `embeddedAgent { }` (or `EmbeddedAgentConfig.builder()` from
  Java) builds the agent's settings with a typed method for each, and `Agent.startAsyncAgent(config)` takes a Typesafe
  `Config`, so the agent's token, the proxy's certificate, and credentials for your app's `/metrics` never sit in a
  config file.
- **An embedded agent's connection, for health checks.** `EmbeddedAgentInfo.isConnected` and `proxyEndpoint` tell a
  host app whether its agent is connected to a proxy, and to which. The Spring Boot demo puts them in Actuator's
  `/actuator/health`.
- **TLS certificates and keys as environment variables.** `CERT_CHAIN_PEM`, `PRIVATE_KEY_PEM`, and
  `TRUST_CERT_COLLECTION_PEM` (or the `tls.*Pem` settings) take PEM text, or its base64, in place of a file, so the
  Docker images run TLS on a platform that passes secrets as variables, with no wrapper image.
- **A demo of the agent embedded in an app.** `demos/embedded` runs a Ktor coffee shop with the agent inside it, its
  metrics in Grafana with no port opened for them, and the proxy taking its certificate and key from environment
  variables. `make up` and `make tour` walk through a rush, an alert, a deploy, the proxy going away, and where the
  secrets come from.
- **A demo of the agent in a Spring Boot app.** `demos/spring-boot` runs a Java roastery with the agent started and
  stopped with the app, scraping Actuator's metrics behind Spring Security, on the versions of its libraries Spring
  Boot picks. The Embedded Agent page's new "In Spring Boot" section covers the same.
- **A guide to cloud platforms.** The website's new Cloud Platforms page runs an embedded agent in an app on ECS on
  Fargate, Cloud Run, Azure Container Apps, or another platform, with the proxy on AWS, GCP, Azure, DigitalOcean, or
  Railway, and `examples/cloud-proxy` holds a proxy and Prometheus to start from.

### Bug Fixes

- **`java -jar` without a warning.** The proxy and agent JARs ask for native access in their manifest, so running one
  with `java -jar` on Java 24 or later no longer prints Java's restricted-method warning, with no flag to pass.
- **A demo names a missing tool before it starts.** `make up` checks for Docker, running, with Compose v2, or, for the
  Kubernetes demo, kind, `kubectl`, and Helm, and for `curl`; without `curl`, it waited two minutes and then blamed a
  service that was fine. `make up-local` also checks for a JDK 17 or later.

### Documentation

- The docs say the Kubernetes demo needs kind, `kubectl`, and Helm as well as Docker wherever they point to it.
- The website had configuration precedence wrong: a setting's environment variable overrides its `-D` value, which
  overrides the config file.
- TLS Setup shows how to create a private CA and the proxy's and agents' certificates with OpenSSL.
- The docs say consolidated mode gives redundancy only when each agent scrapes its own instance of a service: agents
  that scrape the same endpoint send each series twice.
- The docs describe failback as the agent does it: it returns to a recovered primary at its next reconnect.
- Troubleshooting lists the identity, takeover, and limit rejections a path registration can get.
- The Embedded Agent page documents `EmbeddedAgentInfo.shutdown()` and `Agent.startSyncAgent()`.
- The demos and the Helm charts are cloned at the latest release's tag rather than `master`, so a demo's scripts always
  match the images it pulls.
- The website's Basics Demo page is now at `basics-demo/`, next to the other two demo pages; links to the old `demo/`
  address still work.

---

## 4.5.0

_Released 2026-11-17_

A dashboard release, with three demos and the fixes from the November 2026 code review. The dashboard gains an Activity
view of what the proxy did with its agents and their paths, what it refused included; a History column of each path's
recent scrapes; a search box and a **Problems only** filter; a Scrape button that checks a path on demand; and links
from each path into Prometheus, Grafana, or a runbook. A path whose agent has gone stays listed for an hour. Three
demos, each started with `make up` and walked through by `make tour`, show the proxy and its agents with Prometheus and
Grafana, across a simulated WAN, and on two Kubernetes clusters.

The fixes keep one agent from running the proxy out of memory or forging lines in its log, and, behind nginx, from
reading another identity's scrape requests. An agent on a slow link stays connected, a build that embeds the agent no
longer has its logging configuration replaced, and Maven builds get the patched Jackson and TLS natives. Zipkin tracing
can be turned on, and the Docker quick start connects.

Read **Before you upgrade**: for embedders, the logging configuration, the exception a bad setting throws, and the
protobuf version have changed; for everyone, the proxy now cuts a path's target URL to 2048 characters, refuses a path
with whitespace, a control character, `?`, or `#`, and won't start with a scrape-port idle timeout of `0`, a service
discovery target that has a query or fragment, or a `proxy.auth` identity named `legacy-agent-token`; and behind nginx,
it allows at most 10,000 agents connected with one identity, which is every agent when agent auth is off. The dashboard
now ignores `proxy.dashboard.recentScrapesQueueSize`.

### Before you upgrade

- **An embedded agent no longer brings a logging configuration.** The library jar carried a `logback.xml`, which
  Logback, and Spring Boot ahead of your `logback-spring.xml`, used as your application's logging configuration. Your
  own configuration now applies. If your application has none, Logback falls back to its default, which logs everything
  at DEBUG: add a `logback.xml`, and consider setting the `io.grpc.internal` logger to WARN, as the standalone agent
  does. The website's Embedded Agent page shows how.
- **Maven builds get newer Jackson.** A Maven build that embeds the agent now resolves Jackson 2.23.0 through it, where
  it got 2.12.7. A Jackson version your build declares itself still wins.
- **Builds that embed the agent get protobuf 4.x.** The agent now needs protobuf-java 4.36.2 or later, which your build
  resolves through it, and your own code generated by protoc 3.x keeps working on it. A build that pins protobuf-java to
  3.x must move the pin to 4.36.2 or later, or the agent fails when it connects, with a `NoClassDefFoundError` for
  `com.google.protobuf.RuntimeVersion`.
- **An embedded agent throws `ConfigLoadException` for every setting it rejects.** A config that loaded but held a bad
  setting, such as a value of the wrong type, made `startAsyncAgent` and `startSyncAgent` throw an
  `IllegalArgumentException` or a Typesafe `ConfigException`, though the documentation promised a `ConfigLoadException`.
  They now throw a `ConfigLoadException`, with the original exception as its cause; catch it instead.
- **The proxy keeps at most 2048 characters of a path's target URL.** The new `proxy.internal.maxTargetUrlLength` cuts
  the URL the proxy shows, on the dashboard and `/debug`; the agent scrapes its own copy, so scrapes are unaffected. Set
  it to `0` to keep longer URLs whole.
- **A path with whitespace, a control character, `?`, or `#` is refused.** No scrape could reach such a path. The proxy
  now refuses one at registration, and the agent refuses a `pathConfigs` entry with one at startup, naming it. Every
  other character is still allowed.
- **Behind nginx, the proxy allows at most 10,000 agents connected with one identity.** With `transportFilterDisabled`,
  the new `proxy.internal.maxAgentsPerIdentity` refuses a connect once that many agents share an auth identity, and the
  refused agent retries until one leaves. With agent auth off, or every agent on the legacy `proxy.agentToken`, the
  limit counts your whole fleet, and an agent can count twice while it reconnects. If your fleet could come near it,
  raise the limit, or set it to `0` for none, before you upgrade. With the transport filter on, the default, nothing
  changes.
- **`proxy.http.idleTimeoutSecs` must be `-1` or positive.** `0` never turned the timeout off: it made the scrape port
  close every connection without answering. Such a value now fails startup; use `-1` for the default, 45 seconds, or a
  number of seconds.
- **A service discovery target with a query or fragment fails startup.** Remove the `?` or `#`, and what follows it,
  from `proxy.service.discovery.targetPrefix`.
- **A `proxy.auth` identity can't be named `legacy-agent-token`.** It's the name the proxy gives the legacy shared
  token, which the dashboard shows as *shared token*. Rename such an identity before you upgrade; its agents need no
  change.
- **`proxy.dashboard.recentScrapesQueueSize` is ignored.** An agent's panel on the dashboard now lists its latest 25
  scrapes from the per-path histories, so the queue and its setting are gone. A config that still sets it starts as
  before.

### New Features

- **Three demos.** From a clone of the repository, `make up` in `demos/basics`, `demos/network`, or `demos/kubernetes`
  starts a demo on your machine from the released images, and `make down` removes it; they can run side by side. The
  basics demo runs the proxy, its dashboard, three agents, simulated services, Prometheus, and Grafana, and shows a
  failing or hung target, a redundant pair of agents, services discovered without a restart, an evicted agent, several
  teams on one proxy, and an agent's config deployed twice. The network demo puts a simulated WAN between two agents and
  a proxy and its standby, with Zipkin: a far link, a thin one helped by filtering at the agent, proxy failover, a link
  that dies silently, and a flaky one. The Kubernetes demo installs the Helm charts on two kind clusters: the agent
  connects out from a cluster that exposes nothing, annotating a Service is all it takes for Prometheus to scrape it,
  and Kubernetes replaces a deleted agent within about a second.
- **Guided tours.** Each demo's `make tour` walks through its scenarios one step at a time: what to open, click, and
  watch, and how each step causes what you see. The website's Basics, Network, and Kubernetes Demo pages cover the same
  scenarios with screenshots. The demos need Docker, `git`, `make`, `curl`, and a browser, and the Kubernetes demo kind,
  `kubectl`, and Helm too; `make up-local` runs the proxy and agent built from your checkout instead.
- **An Activity view on the dashboard.** What the proxy did with its agents and their paths, newest first: connects,
  disconnects, and evictions; paths registered, taken over, and removed; and what it refused, such as a path an identity
  may not register, a connect over an identity's limit, or a bad agent token. A refusal used to reach only the proxy's
  log, so an agent whose paths never appeared looked like one that never started. The last 500 events are kept, in
  memory (`proxy.dashboard.activityLogSize`).
- **A History column.** Each path's last 20 scrapes (`proxy.dashboard.pathHistorySize`) show as a row of green and red
  dots with the share that succeeded, so a target that fails every scrape no longer looks like one that failed once.
- **Gone paths stay for an hour.** A path whose agent has gone stays on the Paths view for
  `proxy.dashboard.departedPathRetentionSecs` (default 3600), with its identity and target, even if Prometheus never
  scraped it. On a busy proxy, it used to vanish within a minute.
- **Search the Paths view.** A search box keeps the paths whose path, agent, target, or identity matches, and **Problems
  only** keeps those failing or gone. The search goes into the URL, so a filtered view is a link you can share, and the
  browser tab's title counts the problem paths.
- **Identities on the dashboard.** With agent authentication on, the Paths view shows the identity that registered each
  path, and each agent's row and detail panel the identity it connected as.
- **Scrape a path from the dashboard.** Each live path has a Scrape button: the proxy scrapes it at once, through its
  agent, and shows the status, timing, size, and the start of what came back, without waiting for Prometheus. It isn't
  counted as one of Prometheus's scrapes, by the proxy or in the path's History, and the Activity view records who
  asked; the agent counts it in a new counter, `agent_dashboard_scrapes_total`. Proxy and agent needn't be upgraded
  together. Anyone who can reach the dashboard can use it; `proxy.dashboard.scrapeNowEnabled = false` turns it off.
- **Links into Prometheus, Grafana, and runbooks.** List links in `proxy.dashboard.links`, each a name and a URL
  template, and the Paths view gets a Links column that opens each path in those tools. A template fills in the path,
  its agent, its identity, or a label such as `{label.job}`, and a path missing a value gets no link rather than a
  broken one. Add `icon = "prometheus"` or `icon = "grafana"` to a link to show the tool's icon in place of its name. A
  link the dashboard can't use stops the proxy at startup, naming it.
- **A guide to the columns.** A **Column guide** button on the Paths and Activity views explains each of the table's
  columns, and stays open as the table updates.
- **Copy buttons.** Each path in the Paths view has buttons that copy its URL on the proxy, the one to curl to check it
  through the proxy, and its target URL.
- **Scrape times in your time zone.** The dashboard shows times in your browser's time zone, as Grafana does; hover over
  one for its date and zone.

### Security

- **Requesting dashboard pages in a loop can no longer slow scrapes.** Pages reuse the most recent collection of the
  proxy's state, at most `proxy.dashboard.refreshIntervalSecs` old, as the dashboard's live updates already did.
- **Maven builds that embed the agent get the patched Jackson and TLS natives.** Maven ignored the agent's Jackson pin,
  so those builds got Jackson 2.12.7, with the vulnerabilities the 4.3.x pin fixed, and netty-tcnative natives without
  2.0.85's fix for an out-of-bounds read in ALPN protocol selection. The published POM now pins both. Gradle builds, the
  fat JARs, and the Docker images already had them.
- **One agent can no longer run the proxy out of memory.** Chunked transfers an agent never finished were kept as long
  as its connection stayed open, up to about 9 MiB a scrape, and long target URLs and path sources were kept whole, so
  about 100 registrations could exhaust the Helm chart's proxy. A transfer now ends with its scrape, an agent may have
  only so many under way, and what an agent reports is cut (see **Before you upgrade**).
- **An agent can no longer forge lines in the proxy's log.** Every value an agent supplies is logged with its control
  characters escaped, and a path with a line break is refused. A client of the scrape port can't write terminal escapes
  or very long text into the log with the path it asks for either.
- **Service discovery no longer re-logs bad labels on every request.** One request to the unauthenticated endpoint could
  write about 160 MiB of logs; the labels are now read once, when the path registers.
- **A config URL's credentials stay out of the error a bad setting causes**, and out of every message in its cause
  chain, as they already did when the config failed to load.
- **Behind nginx, an agent can no longer read or disconnect another identity's agent as it connects.** With the
  transport filter disabled, an agent could ask for the scrape requests of the next agent ID before any agent had it,
  then receive another identity's agent's requests, including any `Authorization` header Prometheus sent, or disconnect
  it. The proxy now streams and disconnects only the agent it found when the request arrived.
- **Behind nginx, one caller can no longer add agents without limit** by connecting in a loop: each identity has at most
  `proxy.internal.maxAgentsPerIdentity` agents (see **Before you upgrade**). Give each agent its own `proxy.auth`
  identity to keep one from using up another's.

### Bug Fixes

- **An agent on a slow link is no longer disconnected while it's sending.** When a link was too slow for Prometheus's
  scrape timeout, late answers didn't count as a sign the agent was alive, and an agent that is always sending sends no
  heartbeats, so the proxy evicted it every 60 seconds, again and again. Its scrapes still fail until the link keeps up.
- **Agents that connect while the proxy is starting stay connected**, rather than reconnecting every few seconds,
  failing their scrapes, until startup finishes.
- **Zipkin tracing works.** Turning it on made the agent or the proxy fail at startup. Both now start with it on, and
  trace the gRPC calls between them under their `serviceName` settings.
- **Java code that embeds the agent compiles** against the published artifact, and `Agent.startAsyncAgent("agent.conf",
  false)` works from Java, as it does from Kotlin.
- **A standalone agent or proxy with a bad setting exits cleanly**, logging `Invalid configuration:` and the reason,
  instead of ending with a stack trace.
- **`PROXY_HOSTNAME` overrides a malformed or blank proxy address in the config.** The agent failed at startup on such a
  value even when `PROXY_HOSTNAME`, which the Helm chart always sets, named the proxy to use.
- **Two agents that register the same path without consolidated mode no longer take it from each other every few
  seconds.** The later one serves the path, and the other stays connected without it; the Troubleshooting page says what
  to do.
- **A scrape URL with more than one slash before the path**, such as `http://proxy:8080//orders_metrics`, is served as
  `/orders_metrics` is; the agent answered 404, so the target looked down in Prometheus.
- **Quieter agent logs while the proxy can't be reached.** A proxy that accepts connections but never answers, or a
  registration, retry, or unregister that keeps timing out, logged a WARN with a stack trace on every attempt, since
  each time-out's message differs. Repeats are now recognized by their gRPC status and logged at DEBUG. A static path's
  failed retry also waits longer each time, up to `agent.internal.rejectedPathRetryMaxSecs`.
- **Quieter proxy logs.** An agent's answer that arrives after Prometheus's timeout logs at DEBUG, rather than a WARN
  for it and each of its chunks, and a connection that never authenticates no longer logs at INFO when it closes.
- **`proxy_chunked_transfers_abandoned_total` counts the transfers a disconnect cuts short**; it stayed near zero.
- **The dashboard can't keep running a cached htmx after an upgrade.** Its script URLs now carry the htmx version. That
  matters for this release, whose htmx 4 page wouldn't connect under a cached htmx 2.
- **Dashboard fixes.** A table scrolled sideways keeps its place across refreshes; selecting an agent sticks when a
  refresh crosses your click; the agent list keeps keyboard focus; the detail pane doesn't flash "Select an agent" as it
  reconnects; a screen reader hears about an outage once, not on every reconnect attempt; and a path several agents
  serve shows the target URL of the agent its row names.
- **Gradle builds that ask for a shadowed artifact no longer get an empty one.**

### Documentation

- **Click a screenshot to see it full size.** On the website's demo pages, a screenshot opens in a lightbox, and the
  arrows step through the page's other screenshots.
- **The Docker quick start works.** The agent's config pointed it at `localhost`, which in a container is the agent
  itself. The quick start now puts the proxy and the agent on a shared Docker network, gives the agent the proxy's name
  in `PROXY_HOSTNAME`, and turns on the proxy's metrics. The README's production Docker commands run too.
- The example configs' label values are strings, so they no longer log warnings at startup or lose labels in service
  discovery.
- The website's Embedded Agent page explains that the host application configures the agent's logging, lists the
  settings for which `startAsyncAgent` throws `ConfigLoadException`, and covers this release's changes for embedders.
- The website's Troubleshooting page explains the `Invalid configuration:` line a bad setting now ends with, and lists
  the settings this release refuses. The home page points to the demos.
- The website documents this release's new settings and refusals, and the notes on running behind nginx no longer say a
  disconnected agent stays listed until the inactivity timeout: one that disconnects is removed at once.
- The agent chart's README warns against running more than one replica, which gives Prometheus every series once per
  replica, and the Advanced Topics page warns that any two consolidated agents scraping the same endpoint do the same.
- The production guide explains what can slow an agent's switch between proxies, and the Zipkin section what a healthy
  agent sends and why Zipkin should start before the proxy and agents.
- The metrics guide and the website correct the agent's scrape latency buckets and what `launch_id` identifies, and the
  Production page no longer mentions `EmbeddedAgentInfo.close()`, which doesn't exist: stop an embedded agent with
  `shutdown()`.

### Build and tooling

- **The website changes only with a release**, so it always describes the release you can install, never features merged
  since.
- A new CI check builds a Maven project against the artifact about to be published, as an embedding application does, so
  the problems fixed above for Maven builds can't return unnoticed.

### Dependency updates

Runtime: kotlinx-serialization 1.12.0 → 1.13.0, Logback 1.6.6 → 1.6.7, neither of which changes how the proxy and agent
behave, and netty-tcnative 2.0.85.Final → 2.0.86.Final, BoringSSL hardening with no published advisory. The images take
the latest distroless Debian 13 base. Test only: Kotest 6.2.6 → 6.2.7. The documentation site's Python lock and the
workflows' pinned GitHub Actions are updated.

The dashboard moves from htmx 2.0.11 to 4.0.1. It looks and works as before, with one change: a tab gives up its
connection while it is hidden and reconnects when you return to it, so tabs left in the background no longer count
against `proxy.dashboard.maxSessions`. A dashboard page opened before the upgrade keeps working against the upgraded
proxy until you reload it.

protobuf moves from 3.25.9 to 4.36.2, ahead of the 3.x that grpc-java still depends on: see **Before you upgrade**.

---

## 4.4.2

_Released 2026-11-10_

A patch release that moves the Docker images to a smaller base, clear of an `apt` vulnerability, takes Netty's latest
security fixes, and updates dependencies. Nothing here changes metrics or the wire protocol, but the images no longer
have a shell, and the configuration library is stricter: a config value with text after a list or an object, which
loaded with that text dropped, no longer loads. Read **Before you upgrade** and check your config files first.

### Before you upgrade

- **Text after a list or an object in a config value is an error.** Typesafe Config 1.4.10 rejects it where earlier
  versions dropped it. `a = [1] suffix` loaded as `[1]`, and `a = [0, 1] | [2, 3]` loaded as `[0, 1, 2, 3]`; both
  now fail with `ConfigException.WrongType`, so a proxy or agent config file with such a value no longer loads.
  Whitespace between lists or objects still joins them: `[1] [2]` is `[1, 2]`.
- **The images have no shell.** Their new base has no shell or package manager, so `docker exec <container> sh` and
  `kubectl exec` into a pod fail; `kubectl debug` attaches a debugging container instead. An image built `FROM` the
  proxy or agent image can't `RUN` commands or install packages. The images still run as UID and GID 1001, in
  `/app`, with the same entry point.

### Security

- **The images are clear of an `apt` vulnerability and carry far less to patch.** They move from Ubuntu 24.04 to
  Google's distroless Debian 13, with the same Temurin Java 25.0.5 runtime. That drops `apt`, whose CVE-2026-109518
  the Ubuntu base still carried, and takes the images from 108 OS packages to 7, so fewer OS vulnerabilities reach
  them, and distroless picks up Debian's fixes without waiting for a new Temurin build. The images are also about
  150 MB smaller.
- **Netty has the fixes in 4.2.20.Final.** Among the advisories it fixes, those in parts of Netty the proxy and agent
  ship are three out-of-bounds reads in its buffers, unbounded memory use in HTTP/2, control characters passed through
  in HTTP, and a way to bypass mutual-TLS authentication by resuming a TLS session. Builds that embed the agent get
  4.2.20.Final through the published POM.

### Documentation

- Every page of the documentation site has a Context7 chat for questions about the API, answered from Context7's
  index of this repository.

### Dependency updates

Runtime: Typesafe Config 1.4.9 → 1.4.10 (see **Before you upgrade**), kotlin-logging 8.0.4 → 8.0.7, Jackson 2.22.4 →
2.23.0, Netty 4.2.19.Final → 4.2.20.Final (see **Security**), and netty-tcnative 2.0.84.Final → 2.0.85.Final, whose TLS
bindings fix an out-of-bounds read in ALPN protocol selection and native memory leaks. Build and test only: Gradle 9.8.2
→ 9.9.1, the protobuf Gradle plugin 0.10.0 → 0.10.1, the project's own Gradle plugins 1.1.8 → 1.1.9, MockK 1.14.11 →
1.14.12, and Dokka 2.2.0 → 2.3.0, which bundles patched FreeMarker, jsoup, and Jackson and changes the generated API
docs only cosmetically. The documentation site's Python lock picks up Zensical 0.0.72 → 0.0.74, python-dateutil 3.0.0 →
4.0.0, and watchdog 6.0.0 → 7.0.0, and the workflows' pinned GitHub Actions are updated (setup-gradle 6.4.1, setup-uv
10.3.3, claude-code-action 1.0.267, kind-action 1.15.2, CodeQL 4.39.2, and zizmor-action 0.8.1).

---

## 4.4.1

_Released 2026-11-01_

A patch release for the Docker images. They move to Java 25.0.5, the October 2026 Java security update, whose
trusted certificates drop the eMudhra roots removed after the eMudhra CA compromise, and they now carry their release
version, commit, and source repository as labels. Nothing here changes configuration, metrics, or the wire protocol,
and the library behaves as 4.4.0 did, so upgrading is a drop-in replacement.

### Security

- **The images' Java runtime has October's security update.** The proxy and agent images build on the current
  `eclipse-temurin:25-jre-noble` base, which moves Java from 25.0.4.1 to 25.0.5. Its trusted certificates drop three
  eMudhra roots, removed after the eMudhra CA compromise, so a connection that relies on Java's default trusted
  certificates, such as an agent scraping an HTTPS target without its own trust store, no longer accepts a
  certificate issued under them. The images' Ubuntu packages are unchanged.

### Build and tooling

- The images' `org.opencontainers.image.version` label gives the release version. It said `24.04`, inherited from
  the Ubuntu base, which tools that read image labels showed as the image's version. The images also name the commit
  they were built from and the repository.
- A Claude Code run started by an `@claude` comment on a pull request works on the commit the pull request had when
  the run started, and skips if the branch moved after the comment, so a later push can't change the code it reads.
  Mention `@claude` again to run on the new commit.

### Dependency updates

The documentation site's `mkdocs-material` goes 9.7.7 → 9.8.0, a security release that raises the minimum versions
of Jinja2, Markdown, Pygments, and PyMdown Extensions it accepts, and its lock picks up deepmerge 3.0.1 → 4.0.0. The
workflows' pinned GitHub Actions are updated (claude-code-action 1.0.262 and zizmor-action 0.8.0). Build only: the
Gradle versions plugin 0.66.0 → 0.67.0.

---

## 4.4.0

_Released 2026-10-29_

A security and reliability release. An authenticated agent can no longer complete another agent's scrape or stall
the proxy with a long path, the proxy bounds what agents report about themselves, and builds that embed the agent
now get the patched Netty. Service discovery gives Prometheus targets it accepts, the agent's response-size limit
now bounds its memory, and several agents can run in one JVM with metrics on. Among the new features, the Helm
charts can take their config from a Secret, the agent passes the scrape timeout on to exporters, and service
discovery works behind HTTPS or a path prefix. Some agent configs that start today will fail at startup, and the
proxy chart's readiness probe moves to `/ping`, so read **Before you upgrade** first.

### New Features

- **The Helm charts can keep the config in a Secret.** Per-agent `proxy.auth` tokens, and credentials in an agent's
  target URLs, could only go in a ConfigMap, which more people can often read than Secrets. The new
  `existingSecret` value takes the whole config from a Secret, with a `proxy.conf` or `agent.conf` key, and the
  chart then renders no ConfigMap. The proxy chart also shows how to read each token from an environment variable
  set from a Secret instead, and its example of `proxy.auth`, which didn't match the config format, is fixed.
- **Exporters see the scrape timeout.** The agent sends the target `X-Prometheus-Scrape-Timeout-Seconds`, as
  Prometheus does: the shorter of `agent.scrapeTimeoutSecs` and Prometheus's own timeout. Exporters that size their
  work by it, such as blackbox_exporter and snmp_exporter, now finish within it; a probe of a dead host reports
  `probe_success 0` instead of being cut off and failing the scrape.
- **Service discovery behind HTTPS or a path prefix.** `sdTargetPrefix` can be an `http` or `https` URL, such as
  `https://proxy.example.com/prometheus/`: each target is its host and port, its scheme goes in the `__scheme__`
  label, and its path in front of `__metrics_path__`, so Prometheus can reach the proxy through a TLS-terminating
  ingress or under a path without relabel rules.
- **Two new proxy settings bound what an agent reports about itself:** `proxy.internal.maxAgentFieldLength` (256
  characters) and `maxAgentProxyEndpoints` (16). See Security.

### Security

- **Builds that embed the agent get the patched Netty.** Since 4.2.0, the newer Netty that replaces the vulnerable
  one gRPC brings reached only the fat JARs and Docker images. A host that depended on
  `com.pambrose:prometheus-proxy` got gRPC's Netty instead, which in 4.3.0 was 4.2.16.Final, with the critical
  CVE-2026-75595. The published dependency list now pins Netty 4.2.19.Final.
- **Netty 4.2.19.Final.** A security release of the Netty that gRPC runs on, fixing 16 advisories, among them HTTP
  request smuggling and unbounded resource use in the HTTP/1.1 and HTTP/2 codecs.
- **A scrape result is checked against the scrape it completes.** 4.1.0 made the proxy accept a result only from
  the agent the scrape was sent to, but it checked one lookup and applied the result on another. An authenticated
  agent that sent a result for the next scrape ID before the proxy started tracking it could complete another
  agent's scrape with its own data. The check and the result now use the same lookup, and a result for a scrape the
  proxy isn't tracking is dropped.
- **A path can't stall the proxy on its way to authorization.** The proxy compared a registered path with the
  agent identity's path patterns before checking its length. A pattern with several `*`s could take seconds per
  path it didn't match, and a path could be millions of characters long, so one authenticated agent could tie up
  the proxy for every other agent. A path over `maxPathLength`, or with more than one segment, is now refused
  before the patterns see it, and matching a pattern takes time in proportion to the path's length. A denied path
  is logged with only its first characters.
- **Long agent names and host names are cut.** The proxy stored the name, host name, launch ID, and failover list
  an agent reports, at any size, and repeated them for every path the agent serves, in logs, service discovery,
  the dashboard, and `/debug`. It now keeps the first 256 characters of each and the first 16 failover endpoints,
  set by the new `proxy.internal.maxAgentFieldLength` and `maxAgentProxyEndpoints`, and warns when it cuts one.
  The log line for each registered path names the agent's ID instead.
- **Every authenticated connection appears as a connected agent.** A client that skipped the `connectAgent` call
  could register paths and serve scrapes while missing from the dashboard's agent list, the agent count, and the
  health checks. The first call that passes authentication now counts, whichever call it is.
- **The images' Brotli library is patched.** The proxy and agent images build on the current Ubuntu 24.04
  `eclipse-temurin` base, whose `libbrotli1` fixes CVE-2026-111497, a HIGH out-of-bounds write in the Brotli
  decoder. The JDK is unchanged.

### Before you upgrade

- **Service discovery targets change form.** Each target is now `host:port`, as Prometheus requires, with a
  URL `sdTargetPrefix` split into the target, a `__scheme__` label, and a `__metrics_path__` prefix. Prometheus
  dropped the old URL targets, so no existing series change, but if you added a relabel rule rewriting
  `__address__` to work around it, remove it. The `sdTargetPrefix` default is now `localhost:8080`, and a value
  that is neither `host:port` nor an `http`/`https` URL fails startup when service discovery is enabled.
- **The new checks on what agents send refuse no agent**, and the stock agent behaves as before. Two things can
  look different:
  - An agent whose name or host name is longer than 256 characters has it cut to 256, so its `agentName` or
    `hostName` service discovery label changes, and with it the labels on that target's series. Raise
    `proxy.internal.maxAgentFieldLength`, or set it to `0`, to keep such values whole.
  - A custom client that never called `connectAgent` now shows up on the dashboard and in
    `proxy_agent_map_size`.
- **Some agent configs that start today will fail at startup.** Two `pathConfigs` entries for the same path
  (`metrics` and `/metrics`) are now rejected; before, the second silently replaced the first's URL. And an
  `agent.http.trustStorePath` that can't be loaded, from a missing file or a wrong password, now fails startup
  instead of every scrape. Both errors name the setting to fix.
- **The proxy chart's readiness probe is now `/ping`, and the proxy's `/healthcheck` reports load later.**
  `/healthcheck` turned unhealthy at 25 scrapes or chunked transfers in flight; those thresholds now default to
  80% of `maxInFlightScrapeRequests` (800 by default). A `scrapeRequestMapUnhealthySize` or
  `chunkContextMapUnhealthySize` you set is kept, but one above `maxInFlightScrapeRequests` now fails startup. If
  you wrote your own manifests from the docs, point the proxy's readiness probe at `/ping` too, and alert on
  `/healthcheck` instead.

### Bug Fixes

- **Service discovery works.** Prometheus refused every target the proxy advertised, since each was a URL; they
  are now `host:port` (see New Features for a URL `sdTargetPrefix`), and a new end-to-end test has Prometheus
  scrape through `http_sd_configs`.
- **One agent's labels can't break service discovery for everyone.** A label value that isn't a string, or a
  name Prometheus doesn't accept, made Prometheus reject the whole discovery response. Such labels are left out,
  with a warning when the path registers.
- **A path the proxy serves itself can't be registered:** `favicon.ico`, and the discovery and blitz paths.
- **Metric filters match quoted metric names.** A target that writes a name such as `a.b` quoted, as
  Prometheus 3 allows, had that family dropped by an allow list that named it, and kept by a deny list.
- **Discovered targets survive a reconnect while the discovery file is bad.** The agent keeps the last list it
  read and registers it again after a reconnect; before, every discovered target returned 404 until the file
  was fixed.
- **A path of just `/` no longer fails every connect.** It is skipped with a warning, like a blank path.
- **The agent counts failed scrapes.** `agent_scrape_request_count_total` now counts a scrape that timed out
  (`timed_out`), one that failed without an answer (`failure`), and one for a path the agent doesn't serve
  (`invalid_path`). It used to count only scrapes whose target answered, so with a target down the agents
  dashboard's Unsuccessful Scrapes panel stayed empty.
- **The agent's latency histogram reaches 90s,** past its 15s scrape timeout, so slow scrapes and timeouts land
  in a bucket instead of `+Inf`.
- **More than one agent in a JVM works with metrics on.** A second embedded agent, or one started again after
  `shutdown()`, never connected. Now each one connects, its metrics carry its `launch_id`, and they go when it
  stops. A host metric with one of the agent metrics' names makes `startAsyncAgent()` throw, where the agent
  used to retry forever.
- **An embedded agent's log level leaves the host's logging alone.** It applies to the `io.prometheus` loggers
  only.
- **A stopped proxy no longer stays in memory** until the JVM exits.
- **The agent's response-size limit now limits memory.** A target that kept sending, such as a misrouted URL,
  was read into memory until the scrape timeout, which could exhaust the agent's heap and stop it, along with the
  application hosting an embedded agent. The agent now stops reading one byte past `maxContentLengthMBytes`, and
  rejects a response that announces a larger size without reading it.
- **Credentials in a target URL go with the first request.** A target that answers a request without them with
  403, or with a redirect to a login page, now gets them, and other protected targets answer in one round trip
  instead of two. An `Authorization` header from Prometheus's scrape config still takes precedence.
- **The agent's warnings about an oversized scrape say which target it was.** They now include the target's URL,
  with credentials and query values masked, and the scrape's ID, so an agent serving several paths shows which one
  sent too much data. The proxy's warnings about a scrape it no longer tracks write that ID as `scrapeId:`, as its
  other log lines do.
- **A large scrape result cut off by a disconnect is always cleaned up.** When an agent disconnected partway
  through sending a result in chunks, the proxy skipped the cleanup it runs when the stream ends, and could keep up
  to `maxZippedContentSizeMBytes` of buffered data for good. The cleanup now always runs, and the buffer belongs to
  the agent the scrape was sent to, not to whichever agent the result's first message names.
- **A busy proxy stays in its Service.** The chart's and the docs' readiness probe was `/healthcheck`, which
  reported unhealthy at 25 scrapes in flight, a fortieth of the 1000 the proxy admits, or when one agent had 25
  queued. Kubernetes then took the pod out of the Service, which failed the scrapes for its agents' targets until
  the load dropped, and the cycle repeated. The probe is now `/ping`, and the in-flight thresholds default to 80%
  of `maxInFlightScrapeRequests`.
- **Quieter logs.**
  - A connection to the agent port that never authenticates, such as a port scanner or a health probe, no longer
    writes INFO lines or counts in `proxy_eviction_count_total`, so the evictions alert fires only for agents.
  - During a proxy outage the agent logs a connect failure once at WARN, and again only when it changes, instead
    of an ERROR stack trace every 3 seconds. The same goes for a dead primary in a failover list, and a stream
    ended by the proxy going away is a one-line WARN.
  - An unknown agent ID or path in the proxy's logs is cut to its first 64 characters.
- **An agent whose gRPC shutdown fails still releases its ports.** The admin and metrics servers stopped only if
  every earlier shutdown step succeeded. Each step now runs regardless, and the first failure is reported.

### Documentation

- The embedded-agent examples pass `exitOnMissingConfig = false`. Copied with `true`, a config error, even one
  failed fetch of a config URL, exited the host application.
- The README's Kotlin badge follows the version the build uses, and its Docker stats badges link to the proxy's
  and agent's Docker Hub pages.
- The security docs say the scrape port has no authentication: anyone who can reach it can have the agents
  scrape their targets with their own query string and `Authorization` header, which an exporter that takes its
  target as a query parameter turns into a way to probe any host it can reach. Bind `proxy.http.host` to a
  private address and firewall the port so only Prometheus reaches it; see Scrape Port Access on the Security
  page.
- The website's tuning table named `agent.maxConcurrentClients`, which doesn't exist, so setting it did nothing;
  the key is `agent.http.maxConcurrentClients`. It also gave no default for
  `proxy.internal.maxUnzippedContentSizeMBytes`, which is 10, and Troubleshooting named a `proxy_connected_agents`
  gauge, which is `proxy_agent_map_size`. A test now checks the metric names, config keys, and defaults the
  website gives.
- The testing guide names every spec and helper, and a test keeps it that way.
- The scrape outcomes no longer list `no_agents`, which the proxy never reported. The agent's API docs no longer
  promise exponential reconnect backoff, or say that `startSyncAgent` blocks until the agent stops.

### Build and tooling

- The weekly cleanup workflow also deletes GitHub Actions runs older than 90 days, whose logs have already expired,
  and runs that were skipped, so the Actions page lists only recent runs.
- `make versions` lists only the dependencies with newer versions, and any it could not check, instead of a report
  that listed every up-to-date dependency first, and no longer offers a grpc-kotlin commit hash as an update.
  `make versions-all` prints the full report.
- `make release-check` fails until both changelogs give the release date, so a release can't go out still
  marked as unreleased. It also requires each CI job a release depends on to have run and passed for the release
  commit, and fails when a file the version bump updates still has the previous version, such as a chart's
  `appVersion`.
- The instructions for AI coding agents move from `CLAUDE.md` to `AGENTS.md`, which most agents read.
- `make ci` runs the CI workflow's checks locally: the TLA+ model checks, the alerting-rule and Helm chart checks,
  and the build with its tests and coverage floors. It runs every check even when one fails and lists the failures
  at the end.
- The Claude Code workflow starts a job only for an `@claude` mention written by the repository owner, an
  organization member, or a collaborator, and the workflows are audited with zizmor 1.31.1, which flags the
  comment trigger that workflow uses.
- The documentation site is built for every pull request, so a change that breaks it fails before it merges. It's
  deployed when a release is published rather than when its version bump merges, so it no longer gives a Docker tag
  and Maven coordinate that don't exist yet. Between releases, docs changes still deploy as they merge.
- `make upgrade-site` takes only docs-site dependency versions that are at least 7 days old, the cooldown Dependabot
  already applies.
- The JARs and images include every dependency's notices and licenses. Only one dependency's NOTICE file and a
  couple of license files were kept; all are now merged into `META-INF/NOTICE` and `META-INF/LICENSE`.
- The images' user is UID and GID 1001 by number, the IDs the charts already run as, so a base-image change
  can't move it, and Kubernetes' `runAsNonRoot` can check it on its own.
- Tests that couldn't fail now check what they claim: the scrape port's idle timeout, each gRPC keepalive and
  connection-age option, and the JVM buffer-pool and compilation metrics on a real `/metrics`. Tests that bound a
  port the OS had just handed out take fixed test ports instead.
- The test dependencies come only from the version catalog. A build plugin added its own copies of Kotest, Logback,
  and `kotlin-test`, so the test classpath could run versions the catalog didn't name.
- `make tla-checks` replaces a TLA+ tools jar that doesn't match the pinned checksum, so a TLA+ version bump takes
  effect locally as it does in CI.
- Every CI job has a time limit, and the tool images and schemas the checks use are pinned, so a re-pushed tag or a
  moved branch can't change what CI runs without a change in the repository.
- Code that only tests used, or that nothing used, is removed.

### Dependency updates

Runtime: common-utils 5.1.1 → 5.2.0, grpc 1.84.2 → 1.85.1, with every grpc module now held to the same version (the
agent and proxy previously ran grpc's Netty transport from 1.84.1, the version common-utils 5.1.1 brought), the
Prometheus Java client 1.9.0 → 1.10.0 (`prometheus-metrics-core`, which embedders also get, as they do
common-utils), Ktor 3.6.0 → 3.6.1, kotlinx-serialization 1.11.0 → 1.12.0, Jackson 2.22.3 → 2.22.4, and Logback 1.6.5
→ 1.6.6. Netty 4.2.18.Final → 4.2.19.Final (see Security), ahead of the 4.2.17.Final grpc 1.85.1 brings, which has
an HTTP/2 denial-of-service vulnerability (CVE-2026-93492). Build only: Gradle 9.8.1 → 9.8.2, Kotest 6.2.5 → 6.2.6,
and the project's own Gradle plugins 1.1.7 → 1.1.8. The documentation site's Python lock picks up Zensical 0.0.70 →
0.0.72, and the workflows' pinned GitHub Actions are updated (CodeQL 4.39.1, setup-java 6.1.0, setup-uv 10.3.2,
zizmor-action 0.7.1, and claude-code-action 1.0.259).

---

## 4.3.0

_Released 2026-10-12_

A smaller release that adds three opt-in JVM metric groups, fixes two bugs, and updates dependencies. The dashboard
now shows each agent's real address, and a proxy that fails to start now exits instead of hanging. The proxy and
agent images move to the Ubuntu 24.04 variant of their base image, which is clear of an OpenSSL vulnerability and
of a bundled binary that vulnerability scanners flag. Nothing needs to change to upgrade: the new metric groups are
off by default.

### More JVM metrics

Three more JVM metric groups can be turned on under `proxy.metrics` and `agent.metrics`, all off by default:

- `bufferPoolExportsEnabled`: memory in the JVM's direct and mapped buffer pools (`jvm_buffer_pool_*`).
- `compilationExportsEnabled`: time spent in JIT compilation (`jvm_compilation_time_seconds_total`).
- `nativeMemoryExportsEnabled`: the JVM's native memory by area (`jvm_native_memory_*`). It needs the JVM started
  with `-XX:NativeMemoryTracking=summary`; without it, nothing is exported.

### Bug Fixes

- **The dashboard shows each agent's real address.** It showed `Unknown` for every agent; it now shows the address
  and port the agent connected from. With the transport filter disabled, as behind an nginx reverse proxy, it still
  shows `Unknown`, since the connection there comes from the reverse proxy.
- **A proxy that fails to start now exits.** With a port already taken, it logged the error but kept running,
  holding its admin and metrics ports, so a service manager's restart policy never fired.

### Documentation

- **How to report a vulnerability is in the README and `llms.txt` too**, which now point to `SECURITY.md` and
  GitHub's private vulnerability reporting, as the website's Security page does.
- **The README and `llms.txt` describe the JVM metric groups**, including the three new ones.
- **The website explains both fixes**: what the dashboard's agent address shows, and that a proxy that can't start
  now exits for its supervisor to restart, with a Troubleshooting entry for the port conflict behind it.

### Build and tooling

- The nginx reverse-proxy example no longer logs a deprecation warning at startup: it enables HTTP/2 with
  `http2 on;` instead of the deprecated `listen ... http2`.
- The container tests no longer leave a ~591MB proxy and agent image behind on every run; each run now
  removes the images its rebuild replaced.
- The GitHub Actions workflows are audited with zizmor on every pull request, and `make zizmor` runs the same
  audit locally. Following its findings, checkouts no longer leave the job's token in the repository's git config,
  and Dependabot waits seven days after a release before proposing it.
- `make release` checks that a release is ready before publishing anything (a clean, up-to-date `master` with
  passing CI, the version bumped everywhere, and not already published), runs the full test suite, asks once,
  then publishes to Maven Central and Docker Hub and verifies the images.
- CI checks both coverage floors in one step, which saves a full test run per build now that Kover no longer mixes
  up the two coverage reports when they're built together.
- A weekly workflow deletes the GitHub Actions caches no run can use again (old Trivy vulnerability databases and
  the caches of closed pull requests), so the repository stays under GitHub's 10 GB cache limit without losing the
  Gradle caches CI builds from.
- The image scan uploads only HIGH and CRITICAL findings to the repository's code scanning alerts, as intended; it
  had been uploading every LOW and MEDIUM finding in the base image too.

### Dependency updates

Runtime: common-utils 5.0.0 → 5.1.1, grpc 1.84.0 → 1.84.2, netty-tcnative 2.0.81.Final → 2.0.84.Final (ahead
of the version grpc is tested with, for BoringSSL fixes), Kotlin 2.4.20 → 2.4.21, and Logback 1.6.4 → 1.6.5. The
proxy and agent images move from the `eclipse-temurin:25-jre` base to `25-jre-noble`, the same JDK on Ubuntu 24.04
LTS instead of 26.04: it's clear of an OpenSSL vulnerability (CVE-2026-84782), and it doesn't include the `pebble`
binary that Ubuntu 26.04 bundles, whose Go standard library vulnerability scanners flag. Build only: Gradle
9.8.0 → 9.8.1, the shared convention plugins 1.1.6 → 1.1.7, the BuildConfig plugin 6.1.1 → 6.1.2,
Kover 0.9.9 → 0.9.11, the taskinfo plugin 3.0.2 → 3.1.0, and the versions plugin 0.64.0 → 0.66.0. The
documentation site's Python lock picks up Zensical 0.0.65 → 0.0.70, and the workflows' pinned GitHub Actions are
updated (setup-gradle 6.4.0, upload-artifact 7.0.2, kind-action 1.15.1).

---

## 4.2.0

_Released 2026-09-26_

A release that moves the proxy and agent to the Prometheus Java client 1.x, replacing the unmaintained 0.x client,
and adds new ways to install and monitor them. Every `proxy_*` and `agent_*` metric keeps its name, labels and
buckets, but the `_created` series are gone and, with the JVM exports on, the JVM memory metrics are renamed: read
**Before you upgrade** first. The proxy and agent can now be installed with Homebrew or Helm, the alerting rules
ship as `grafana/alerts.yml`, and the bundled Grafana dashboards show data again in the panels that had none. It
also raises the Netty and Jackson that gRPC and the Dropwizard metrics servlets bring, to clear critical and high
CVEs, and quiets startup.

### New Feature — Homebrew

**The proxy and the agent can be installed with Homebrew**, on macOS and Linux:

```bash
brew install pambrose/tap/prometheus-proxy
brew install pambrose/tap/prometheus-agent
```

Each formula installs a `prometheus-proxy` or `prometheus-agent` command that runs the release JAR on
`openjdk@25`, the Java the Docker images use, which Homebrew installs as a dependency. `brew services start`
runs either one in the background with a starter config in `$(brew --prefix)/etc/`; an upgrade leaves a config
you have edited alone.

### New Feature — Helm charts

**The proxy and the agent can be installed with Helm**, from the charts in `charts/`:

```bash
# In the monitoring cluster, next to Prometheus
helm install prometheus-proxy ./charts/prometheus-proxy --namespace monitoring --create-namespace \
  --set agentService.enabled=true

# In each target cluster, with proxy.hostname and the agent's config in agent-values.yaml
helm install prometheus-agent ./charts/prometheus-agent -f agent-values.yaml
```

The charts run the proxy and agent as a non-root user with a read-only root filesystem and wire the health probes.
Optional values add a LoadBalancer Service for agents in other clusters, a Prometheus Operator ServiceMonitor, an agent
token or TLS certificates from Secrets, and, for the agent, a discovery ConfigMap it re-reads without restarting.
The website's Kubernetes page has the details, and each chart's README lists its values.

### Alerting rules as a file

The alerting rules on the Grafana page now ship as `grafana/alerts.yml`: add it to Prometheus' `rule_files` instead of
copying the rules out of the page. CI checks it with `promtool`, and checks that every series it queries is one the
proxy or agent exposes.

### Grafana dashboards

- **The proxy dashboard has Job and Instance pickers**, so a high-availability pair of proxies, or two environments in
  one Prometheus, no longer add up in every panel.
- **The agents dashboard tells agents apart by `job`**, so scrape each agent in its own job. The monitoring docs now
  show how: give the agent a path for its own `/metrics` and scrape it through the proxy, which works through the
  firewall, unlike the direct scrape of `agent-host:8083` they showed before. The dashboard also gains an Unsuccessful
  Scrapes by Agent panel, and its Agent Count, which was red for every count, is red only at zero.
- **`grafana/alerts.yml` adds `ProxyDown`**, which fires when Prometheus can't scrape the proxy's job
  (`prometheus-proxy`); the other rules need the proxy's metrics to fire at all.
- Both dashboards refresh every 30 seconds instead of every 5. Re-import them to pick up these changes.

### Security

- **Vulnerable dependencies in the JARs and images are updated.** The Netty that gRPC brings (4.2.16, with a critical
  CVE) is raised to 4.2.18, and the Jackson that the Dropwizard metrics servlets bring (2.12.7, with high CVEs) to
  2.22.3. A new security workflow scans both images on every pull request and weekly, and fails on a high or critical
  vulnerability that has a fix.
- **Reporting a vulnerability:** `SECURITY.md`, and a new section on the website's Security page, explain how to
  report one privately through GitHub.

### Before you upgrade

- **The Prometheus client underneath moved to 1.x.** The proxy and agent now use the Prometheus Java client
  1.9.0 instead of the unmaintained 0.16.0. Every `proxy_*` and `agent_*` metric keeps its name, labels and
  buckets. What changes on `/metrics`:
  - The `_created` series of every counter and histogram are gone. Set
    `IO_PROMETHEUS_EXPORTER_INCLUDE_CREATED_TIMESTAMPS=true` to bring them back.
  - With the JVM exports on, the memory metrics put the unit last: `jvm_memory_bytes_used` is now
    `jvm_memory_used_bytes`, `jvm_memory_pool_bytes_used` is `jvm_memory_pool_used_bytes`, and the same for
    `committed`, `max` and `init`. `jvm_info` is `jvm_runtime_info`. Update dashboards and alerts that use them.
- **Embedders:** the agent brings `io.prometheus:prometheus-metrics-core` 1.9.0 instead of
  `io.prometheus:simpleclient`, and registers its metrics in the 1.x default registry. A host that serves the 0.x
  registry no longer sees the agent's metrics.

### Bug Fixes

- **The proxy and agent no longer print logback's internal status at startup.** Every start printed about
  30 `|-INFO in ch.qos.logback...` lines before the application's own output, which ended up in Docker
  container logs and service logs. The bundled logging config asked logback to watch itself for changes,
  which it can't do from inside a JAR. It never reloaded anything, and the request is gone. To reload a
  logging config without a restart, pass a file on disk with `-Dlogback.configurationFile` and set
  `scan="true"` in it, as `logback/docker-logback.xml` does.
- **The `kotlin-logging: initializing...` line is gone from startup too.** The JARs now start through a
  small launcher that turns it off before the first logger is created. Set
  `-Dkotlin-logging.logStartupMessage=true` or `KOTLIN_LOGGING_STARTUP_MESSAGE=true` to see it again.
- **The bundled Grafana dashboards show connection, eviction, heartbeat and scrape counts again.** Their panels
  (and the alert rules on the Grafana page) queried counters without the `_total` suffix they are exposed with,
  so they showed no data. Re-import `grafana/prometheus-proxy.json` and `grafana/prometheus-agents.json`.
- **The `metrics.grpc` settings are gone from the docs and the config reference.** `metricsEnabled` and
  `allMetricsReported` were listed as optional gRPC metrics but never did anything. A config that still sets them
  keeps loading.
- **`-u` now prints the usage when run in a terminal on Java 17.** The usage text wasn't flushed, so the process
  exited before it appeared. `-u` and `-v` now print only the usage or the version, without the startup banner or
  any log lines ahead of it.
- **The proxy no longer warns at startup that its stale-agent cleanup "was added after Proxy was initialized".**
  The cleanup service now registers with the proxy's other services, so the admin `/healthcheck`'s
  `all_services_healthy` check covers it, and a failure in it is logged like any other service's.

### Documentation

- **Every way of running the proxy and agent now says how to run it in the background.** The Quick Start, the
  README, and `llms.txt` cover `nohup` for the JARs, `brew services` for Homebrew, and
  `docker run --detach --restart unless-stopped` for Docker. The Docker page has a Running in the Background
  section, and the production page's new Running as a service section recommends a supervisor and gives a
  systemd unit for the JARs.
- **The Docker page's production proxy example now runs.** It combined `--rm` with `--restart unless-stopped`,
  which Docker rejects.
- **The Quick Start's Build from Source tab builds the JARs.** It ran `./gradlew shadowJar`, a disabled task; it now
  runs `./gradlew agentJar proxyJar`. Its Docker tab also lists `ppc64le`, which the images are built for.
- **The embedded-agent page has an Upgrading from 4.1.x section.** It covers the move to the Prometheus Java
  client 1.x, including how a host still on the 0.x client can serve its metrics and the agent's from one
  endpoint with `prometheus-metrics-simpleclient-bridge`.

### Build and tooling

- A dashboard test that failed now and then in CI, when a TCP reset beat the WebSocket close frame to the client,
  now accepts either outcome and checks that the dashboard keeps serving.
- CI now model-checks the TLA+ specs on every pull request, and a manual **Lincheck** workflow runs the concurrency
  specs on demand. The TLA+ tools the checks download are now verified against a pinned SHA-256.
- The container tests, which run the fat JARs in Docker against a real Prometheus, now run on every pull request
  rather than only after a merge.
- CI lints the Helm charts and installs them into a kind cluster.
- The GitHub release includes the sources JAR as well as the two fat JARs.

### Dependency updates

Runtime: common-utils 4.1.0 → 5.0.0 and the Prometheus Java client `simpleclient` 0.16.0 →
`prometheus-metrics-core` 1.9.0 (see Before you upgrade), Netty 4.2.16.Final → 4.2.18.Final and Jackson 2.12.7 →
2.22.3 (see Security), Logback 1.6.3 → 1.6.4, and the dashboard's htmx 2.0.10 → 2.0.11. Build and test only:
Gradle 9.7.1 → 9.8.0, the shared convention plugins 1.1.5 → 1.1.6, and `kaml` 0.104.0, added to read
`grafana/alerts.yml` in a test. The documentation site's Python lock picks up Zensical 0.0.63 → 0.0.65, Markdown
3.10.3 → 3.11, and pymdown-extensions 12.0.1 → 12.1. The nginx reverse-proxy example image and the container
tests' nginx stub move from `nginx:1.29-alpine` to `nginx:1.31-alpine`.

---

## 4.1.0

_Released 2026-09-23_

A security and reliability release. It closes several ways an authenticated agent could interfere with
another agent on the same proxy, and fixes agent failover for a proxy that accepts connections but rejects
registration. It also bounds what clients and agents can ask of the proxy and hardens the dashboard, which adds
a few settings. The wire protocol gains two optional fields and a new enum, which older agents and proxies
ignore, and agents using failover or path authorization behave differently when a proxy rejects them. It also
changes some defaults, metric labels, and startup checks: read **Before you upgrade** first.

### Highlights

- **One agent can no longer answer another agent's scrapes.** The proxy matched an incoming scrape
  result to its waiting request by scrape ID alone, and scrape IDs come from one counter shared by every
  agent. An agent holding a valid token could therefore answer, fail, or break the chunked transfer of a
  scrape that was sent to someone else. Results are now accepted only from the agent the scrape went to.
- **Deployments behind a reverse proxy get the same protection, as far as their identities allow.** With
  `transportFilterDisabled`, the proxy had nothing to tie a call to a connection, so any authenticated
  agent could read another agent's scrape requests, unregister its paths, or remove it outright. Calls
  are now bound to the auth identity the agent connected with. Read the limit below before relying on it.
- **A rejected path no longer takes the whole agent offline, and a proxy that rejects an agent is now
  failed over.** Previously one unauthorized path disconnected the agent and it reconnected forever with
  every path down; and a proxy that accepted the connection but refused registration kept the agent
  pinned to it, never reaching the standby.

### Before you upgrade

- **gRPC reflection is off by default.** A `grpcurl` or other reflection client needs
  `proxy.reflectionDisabled = false`, and a token in the `agent-token` header when the proxy requires one.
- **Scrape outcome labels changed.** A scrape the proxy fails itself is no longer `upstream_error` with a 502: an
  agent that disconnects mid-scrape is `agent_disconnected` and a shutdown is `proxy_stopped`, both with a 503,
  and an unusable chunked response is the new `invalid_response` with a 502. `client_cancelled` (499) is new too.
  Update alerts and dashboards that count `upstream_error`.
- **Redirects to another origin are no longer followed.** A target that redirects to a different host or port,
  or from `http` to `https` on the same host, fails to scrape with its 3xx status; point its `url` at the final
  location.
- **Consolidated agents under different `proxy.auth` identities can no longer share a path.** Put them on one
  identity.
- **A consolidated/non-consolidated rejection now logs at WARN, not ERROR.** Check alerting that keys on those
  ERROR lines.
- **Some settings that were accepted now fail at startup:** `proxy.internal.scrapeRequestBacklogUnhealthySize`
  of 0, `proxy.dashboard.refreshIntervalSecs` of 0 with the dashboard on, two `agent.filters` entries for one
  path, or an `agent.chunkContentSizeKbs` above 4032 or `agent.minGzipSizeBytes` above 4128768.
- **TLS now uses BoringSSL** on the common platforms, so defaults such as cipher suites follow it, and each fat
  JAR is about 8 MB larger (41 MB to 49 MB).
- **Embedders:** `grpc-netty-shaded` is no longer brought in; `Agent.startAsyncAgent` now waits for startup and
  throws if it fails; and when a config URL's error needs redacting, the `ConfigLoadException`'s cause is a
  stand-in exception with the redacted message, not Typesafe's `ConfigException`.
- **Native histograms aren't available through the proxy.** The agent no longer asks targets for the protobuf
  format, which the proxy can't carry.

### Security

**Scrape results.** `writeResponsesToProxy` and `writeChunkedResponsesToProxy` now check a result, a
failure, and every chunked `HEADER`, `CHUNK`, and `SUMMARY` message against the agent that owns the
scrape. A message for someone else's scrape is dropped and logged at WARN; the rest of the stream is
still processed, so the sender's own results continue to arrive. With the transport filter enabled the
check compares the connection's transport-assigned `agentId`.

**Heartbeats.** `sendHeartBeat` was the one agent RPC with no binding at all, so any caller could send
heartbeats in another agent's name and keep a dead agent from ever being evicted. It now gets the same
connection check as the other RPCs, and a rejected heartbeat does not refresh the target agent's activity.

**Behind a reverse proxy (`transportFilterDisabled`).** The proxy now records the identity an agent
authenticated as when it connects, and rejects `registerAgent`, `registerPath`, `unregisterPath`,
`readRequestsFromProxy`, `sendHeartBeat`, and scrape results that name that agent under a different
identity. The exposure this closes was not small: the scrape requests another agent could read include
the auth header Prometheus sent with the scrape.

The binding is only as fine-grained as your identities:

- With no agent auth configured, calls are unbound, exactly as before.
- Agents that share an identity are indistinguishable from each other. That includes **every agent on
  the legacy `proxy.agentToken`**, which the proxy treats as a single allow-all identity.

So behind a reverse proxy, a distinct `proxy.auth` token per agent is what actually separates agents.
With the transport filter enabled, calls are bound by connection and this limit does not apply.

**Startup warnings.** The proxy's "agent gRPC port is unauthenticated" warning stayed silent when only a
trust store was configured, even though TLS was off and nothing checked client certificates. Mutual TLS
now counts only when TLS is actually enabled. The proxy and the agent also now warn at startup when agent
tokens are configured without TLS, because those tokens are sent in cleartext.

**Credentials in target and config URLs.** A scrape target such as `http://user:pass@host/metrics?api_key=…`
used to leave the agent in full: the proxy's dashboard and `/debug` page showed it, agent logs printed it at
INFO and on every scrape at DEBUG, and HTTP client error messages carried it into WARN logs and into the
failure reason sent to the proxy. Target URLs are now redacted everywhere they are sent, logged, or shown, and
the proxy also redacts URLs from older agents. The per-scrape DEBUG trace no longer dumps the request, which
included Prometheus's `Authorization` header, and a failed scrape no longer logs its stack trace, whose
exception message carried the unredacted URL. A config URL that fails to load is redacted in the startup error
and in the `ConfigLoadException` an embedded host catches, including its cause, which becomes a stand-in with
the redacted message when the original's message held the URL.

**gRPC reflection.** Reflection is now off by default. It let anyone who could reach the agent port list and
describe the proxy's API, and it ignored agent tokens. If you point `grpcurl` or another reflection client at the
proxy, set `proxy.reflectionDisabled = false`; when the proxy requires agent tokens, the client must now send one
in the `agent-token` header, or the call fails with `UNAUTHENTICATED`.

**Path takeover between identities.** With per-agent identities, an agent registering a path that a live agent
of *another* identity already serves is now rejected, instead of silently replacing it. A redeploy under the same
identity still reclaims its paths at once. With no agent auth, or only the shared `proxy.agentToken`, every agent
has the same identity and nothing changes. Consolidated paths follow the same rule: a consolidated path records the
identity that registered it, and another identity's agents join only once the agents serving it are gone. If you run
consolidated agents under different identities, move them onto one identity before upgrading.

If you are moving agents onto per-agent identities, or moving a path from one identity to another, stop the old
agent before starting its replacement where you can. While the old agent is connected, the new agent's registration
of its paths is rejected. The new agent keeps retrying those paths, on the backoff described under Agent
registration and failover, and registers them once the old agent is gone. Agents
from 4.0.1 or earlier instead treat any rejected path as a failed connection and retry with every path down until
the old agent disconnects, so for them stopping the old agent first matters.

**DNS rebinding and the dashboard.** The new, opt-in `proxy.dashboard.allowedHosts` makes the dashboard refuse a
request naming any host that isn't listed, an IP address, `localhost`, or an `allowedOrigins` host. That stops a
web page from reading the dashboard through an operator's browser by pointing its own DNS name at the dashboard's
address. It is off by default; set it if browsers you don't control can reach the dashboard.

**Scrape request limits.** Anything that could reach the scrape port could queue scrapes without limit,
each one making an agent fetch an internal target and the proxy buffer the response. Each agent's queue is
now capped at twice `proxy.internal.scrapeRequestBacklogUnhealthySize` (50 by default), and scrapes in flight
across all agents at the new `proxy.internal.maxInFlightScrapeRequests` (default 1000). A scrape beyond
either limit gets an immediate 503, recorded as `agent_backlog_full` or `proxy_in_flight_limit` so it shows up
in metrics. The scrape port's bind address is now configurable too, with the new `proxy.http.host` (default
`0.0.0.0`, unchanged).

**Dashboard hardening.** The dashboard has no authentication, and until now nothing limited what a client
could do with it. Its listen address is configurable with the new `proxy.dashboard.host` (default `0.0.0.0`,
unchanged), and the proxy warns at startup when the dashboard is enabled on all interfaces; set it to
`127.0.0.1` to keep the page on the proxy host. A page on another site can no longer read the dashboard
through an operator's browser: a WebSocket handshake from a foreign origin gets a 403. If you reach the
dashboard through a reverse proxy that rewrites the Host header, list its public origin in the new
`proxy.dashboard.allowedOrigins`. Sessions are capped at the new `proxy.dashboard.maxSessions` (default 50),
a client that stops reading or sends an oversized message is disconnected, and a browser message no longer
takes the lock the scrape path uses. The Origin check does not stop DNS rebinding; a private bind address does.

**Redirects from scrape targets.** The agent now follows a redirect only to the target's own scheme, host,
and port. Ktor's redirect handling followed any redirect and answered a basic-auth challenge from whichever
host sent it, so a target, or an open redirect reached through forwarded query parameters, could collect the
credentials configured for the target, or point the agent at an internal address whose response came back
through the proxy. A target that redirects to a different host or port, or from `http` to `https` on the same
host, now fails to scrape with its 3xx status; point the path's `url` at the final location.

**Service-discovery labels.** Agent labels starting with `__` are dropped from the service-discovery response,
since in HTTP service discovery they override how Prometheus scrapes the target. The new
`proxy.service.discovery.reserveJobAndInstanceLabels` (off by default) also drops `job` and `instance`; turn it
on when agents run under separate `proxy.auth` identities, so one team can't label its targets as another's.

**Scrape-port responses.** Only the Prometheus exposition content types pass through; anything else, such as
`text/html`, is served as `text/plain`, and every response carries `X-Content-Type-Options: nosniff` and
`Content-Security-Policy: sandbox`. A compromised target could otherwise serve a page that ran on the proxy's
origin in an operator's browser.

**Path limits.** One agent connection can now register at most 20,000 paths, each at most 512 characters with
at most 8 KiB of labels, set by `proxy.internal.maxPathsPerAgent`, `maxPathLength`, and `maxLabelsSizeBytes`
(`0` turns one off). They are safety nets set far above normal use; the proxy warns when an agent reaches 80% of
the path limit. A path over the count limit is rejected with the new `PATH_LIMIT_REACHED` cause, and one that is
too long or has too many labels with `INVALID_PATH`; agents log either once and don't retry it.

**Unauthenticated connections.** A connection to the agent port no longer shows up as a connected agent — in the
logs, the agent count, the dashboard, or the health checks — until its first authenticated call.

### Agent registration and failover

What the agent does next now depends on how far the previous attempt got:

| Previous attempt | Next attempt |
|------------------|--------------|
| Could not connect | Next endpoint |
| Connected, but the proxy rejected the agent's registration | Next endpoint |
| Connected, but the proxy rejected **every** static path, none for a cause that can clear | Next endpoint |
| Registered, with **some** static paths rejected, or every one with at least one rejection that can clear | Stays connected; each rejected path is logged at WARN, and retried if the rejection can clear |
| Registered, then the connection dropped | Back to the head of the list |

The last row is the failback that makes the endpoint list a priority order, and it still picks up a
recovered primary with nothing for you to do. What changed is that it now requires a *registered*
connection. 4.0.0 counted a connection as up once the proxy assigned an agent ID — which happens before
registration — so a primary that accepted connections but refused the agent sent it back to that same
primary on every retry.

An agent with no static paths (discovery-only) is not failed over for path rejections, and a
single-endpoint agent keeps retrying its one proxy. An agent kept connected for rejections that can clear ends
the connection, and reconnects or fails over, if a later retry finds none of them can clear after all and it
has no static path registered and no discovery. The "Disconnected from proxy … after invalid
response" log is now WARN rather than INFO, since it now means something needs attention.

A rejected static path is retried only when the rejection can clear, and on a backoff: the first retry comes one
`agent.internal.rejectedPathRetrySecs` (default 10s) after the rejection, and each further rejection doubles the
wait, up to the new `agent.internal.rejectedPathRetryMaxSecs` (default five minutes). A conflict that lasts an hour
now costs the proxy about a dozen round trips for the path instead of 360, at the price of registering up to the
cap after it clears; lower the cap to notice sooner, or set it at or below the retry interval to turn the backoff
off, which the agent then logs at startup. Discovered paths are paced the same way, from
`agent.discovery.reconcileIntervalSecs`. The proxy now says why it rejected a path, in a new `rejection_cause`
field of its registration response, and the agent retries only the causes that clear once a live agent holding
the path leaves: another identity's agent serving it, or a consolidated/non-consolidated mismatch. A rejection for any
other cause, such as a path the agent's identity isn't authorized for, is logged once and not retried, as is one
from an older proxy, which sends no cause. Discovered paths follow the same rule: discovery tries an entry
rejected for a cause that can't clear again only when its URL or labels change, when it leaves the file and
returns, or after a reconnect, where it used to retry and log it on every poll. Discovery doesn't register a
path from the discovery file that is also in `pathConfigs`, even while that static path is unregistered, so
the static entry keeps priority.

The proxy no longer repeats itself either. It logs the first rejection of a path for an agent connection
at WARN and an identical repeat at DEBUG, so a conflict that lasts is reported once rather than on every
retry. A consolidated/non-consolidated mismatch now logs at WARN rather than ERROR, matching the other
rejection that a conflict between agents causes, so check any alerting that keys on those ERROR lines.
The proxy forgets a path's rejection once it registers, so a conflict that re-forms is reported again.

A silently dropped connection is also noticed much sooner: about 16 seconds instead of about 90. A
heartbeat used to wait out the full 30-second unary deadline, three times over, so the agent learned of
the dead connection only after the proxy had already evicted it. Heartbeats now use the heartbeat
interval as their deadline, capped at the unary deadline.

### Bug Fixes

- **`--tf_disabled` was ignored by the agent** unless the config file also set it. The agent chose its
  connect RPC from the config-file value while the gRPC layer used the resolved option, so the proxy
  rejected the connection as a configuration mismatch. The same applied to `TRANSPORT_FILTER_DISABLED`.
- **A dashboard mounted at `/` emitted links like `//paths`,** which a browser reads as a URL on a host
  named `paths`.
- **An empty `agent_id` response header made the agent throw inside a gRPC callback** and carry an empty
  agent ID into every later call. It now cancels the call, the same as a missing header.
- **A connect timeout from Ktor's CIO engine was reported as 503** instead of 408, because its exception
  type is a `ConnectException` rather than one of the recognized timeout types.
- **A repeating failure to register a discovered path logged a full stack trace on every reconcile.** Only a
  proxy rejection was recorded, so a transport error printed a fresh trace every poll for as long as it lasted.
  The first is still logged in full, an identical repeat at DEBUG, and the path is still retried.
- **The agent's `/debug` page now shows what discovery did** -- the paths it registered and the entries it
  skipped. It listed only the static `pathConfigs`, so a discovery-only agent showed nothing at all.
- **A whitespace-only `path` or `url` was accepted where an empty one was refused.** A `path` of `"   "`
  registered on the proxy and could never be scraped, since the scrape route answers a blank path with a 404.
  The guards now require a non-blank value, and a blank `pathConfigs` entry is skipped at startup, with a
  warning naming it, so one config typo cannot fail every connect attempt.
- **A discovery entry with a blank `path` or `url` logged a stack trace on every reconcile.** It parses, but
  could never register, so it failed every poll for as long as the file kept it. It is now skipped where the
  file is read -- the file's other entries still apply -- and reported once rather than every 30 seconds.
- **A discovered path could get stuck forever** when the proxy rejected its unregister, for example after
  another agent took it over. The agent kept the stale entry, and a changed URL never applied.
- **`bin/docker-agent.sh` and `bin/docker-proxy.sh` ran Docker with an empty image tag**, because they read
  the version from a file that no longer has it.
- **The agent scraped targets for requests Prometheus had already abandoned.** When Prometheus timed
  out or disconnected, the request stayed queued for the agent. The proxy now skips requests it no
  longer tracks.
- **An embedded agent that failed to start leaked what it had opened and could not be shut down.** With an
  admin or metrics port already in use, the agent's gRPC channel, HTTP client cache, and any server that
  had already started stayed open, and `shutdown()` threw. A failed start now releases all of them, and
  `startAsyncAgent` waits for startup and throws the failure instead of returning a handle to a failed
  agent.
- **A path listed twice in an agent's config registered the agent twice.** Every scrape then hit the agent
  twice and Prometheus rejected the duplicate samples, or, on a non-consolidated path, the agent counted as
  displacing itself. A repeat registration now replaces the agent's own entry.
- **Scrapes Prometheus gave up on left no trace.** A target slower than Prometheus's timeout but faster than
  the proxy's, the most common real failure, was missing from the scrape metrics, `/debug`, and the
  dashboard. It now appears under the new outcome `client_cancelled`.
- **Discovery repeated the same warning every 30 seconds** for a discovered path colliding with a static one, a
  path listed twice in the discovery file, or an unreadable discovery file (with a stack trace each time). Each is
  now logged once when it appears or changes, and again when it clears.
- **A path registered with a leading slash was advertised but couldn't be scraped**: service discovery listed
  it and every scrape answered 404. Paths are now stored without the slash, and `/` alone, `//`, or a path with
  two leading slashes such as `//foo` is rejected. The in-tree agent already strips the slash, so only older or
  custom agents were affected.
- **A few settings now fail at startup instead of misbehaving**: a `scrapeRequestBacklogUnhealthySize` of 0
  refused every scrape, a dashboard `refreshIntervalSecs` of 0 spun a thread, and a second `agent.filters` entry
  for a path silently replaced the first.
- **Scrapes of a target that supports protobuf arrived corrupted.** With native histograms enabled, Prometheus
  asks for protobuf first, and the agent passed that request on, but the agent and proxy carry a scrape as text.
  The agent now asks targets only for the text formats, so those scrapes work; native histograms aren't available
  through the proxy.
- **A retired path's latency and size series stayed on `/metrics` forever.** Nothing removed them, so every path
  discovery ever retired accumulated, and once removal existed a scrape finishing after its path was removed
  re-created them. A path's series are now removed when its last registration goes away, recorded only while it
  is registered, and removed without scanning every path's series under the lock every scrape takes.
- **The scrape latency histogram stopped at 10s**, so every timeout landed in `+Inf`. It now has 15s, 30s, 60s, and
  90s buckets, reaching the proxy's default scrape timeout.
- **A scrape the proxy failed itself was reported as a target error.** When an agent disconnected mid-scrape,
  the proxy shut down, or a chunked response failed validation, the scrape was recorded as `upstream_error`
  with a 502, the same as a target returning 5xx, so alerts pointed at the target instead of the agent. These
  now record `agent_disconnected` or `proxy_stopped` with a 503, matching a scrape that finds the agent or
  proxy already gone, or the new `invalid_response` with a 502. Alerts on `upstream_error` no longer count
  them. The metrics docs also named labels that don't exist (`proxy_not_running` is `proxy_stopped`, and the
  latency histogram's `outcome` label was missing); both are corrected.
- **Every scrape Prometheus gave up on also logged a WARN with a stack trace.** The cancellation is now logged at
  DEBUG.
- **A client disconnecting while its response was being written logged a WARN with a stack trace**, from the
  failed write. It is now logged at DEBUG.
- **An agent could stay half-connected after a stream failed**, holding its connection open with its paths
  registered until a scrape request arrived or the proxy evicted it. It now reconnects immediately.
- **A host-only `--proxy` or `PROXY_HOSTNAME` ignored `agent.proxy.port`** and dialed 50051. It now uses the
  configured port.
- **A chunk size or gzip threshold above gRPC's 4 MiB message limit broke every scrape** on the connection.
  `agent.chunkContentSizeKbs` is now limited to 4032 and `agent.minGzipSizeBytes` to 4128768, checked at
  startup.

- **A scrape for an agent that had just disconnected could be counted as `agent_backlog_full`** in
  `proxy_scrape_requests` instead of `agent_disconnected`, pointing at a slow agent rather than a lost
  connection. It happened when several scrapes arrived as the agent disconnected. The response was a 503 either
  way; only the label was wrong.
- **The agent could leak an HTTP client when a scrape was cancelled** -- by its timeout or a dropped connection --
  while another scrape was using the client cache. The client stayed marked in use and was never closed, even at
  shutdown.

### Also in this release

- The agent now stops a scrape at Prometheus's own scrape timeout. The proxy forwards
  `X-Prometheus-Scrape-Timeout-Seconds` to the agent in a new optional request field, so an agent no longer
  finishes a slow target's scrape after Prometheus has given up. To scrape a slow target, raise `scrape_timeout` in
  Prometheus as well as the agent's `scrapeTimeoutSecs`. Older agents ignore the field and keep their own timeout.
- A scrape no longer does `/debug` or dashboard bookkeeping unless debug or the dashboard is on, and every
  hand-written class must now meet a per-class line coverage floor.
- The tests now run on Java 25, the JVM the Docker images use, while the published artifact still targets
  Java 17. Protobuf is aligned with grpc at 3.25.9, and the build no longer reports a Gradle 10 deprecation.
- The GitHub Actions workflows pin every action to a commit SHA. Dependabot now updates the actions, the Gradle
  version catalog, the documentation site's Python lock, and the Docker base images weekly; the proxy and agent
  Dockerfiles are renamed `etc/docker/{agent,proxy}.Dockerfile` so it recognizes them, and it stays on Java 25.
  CI runs on every pull request and push to `master`, and cancels a superseded pull-request run; the container
  tests run on each push to `master` and on demand, no longer on pull requests.
- Point-in-time reviews, proposals, and design plans moved to `docs/archive/`, and IDE state that was already
  meant to be ignored is no longer tracked.
- Several docs that had drifted from the build are corrected: the KDoc summary's Dokka details, the discovery
  backoff on the agent configuration page, the testing guide's spec list and coverage gates, and the README badge.
  The metric-filter counters are now in `docs/metrics-and-grafana.md`, `testing/start-prometheus.sh` pins the
  Prometheus version the container tests use, and the Makefile's build targets no longer regenerate protobuf
  stubs the build already generates.
- Several tests now check what their names say — one had asserted its own copy of the logic under test — and
  tests no longer leave HTTP servers or gRPC channels open after they finish or fail.
- The test suite relies less on timing and luck. Expiry and cleanup tests use a test clock or wait for a real
  signal instead of sleeping. Every port a test binds is in one checked list, kept off the ports a proxy, agent,
  or Prometheus already running on the machine uses and below the ephemeral port range. The TLS specs run over a
  real TLS channel, the container tests pin their Prometheus image, and a missing test config fails the run
  instead of being fetched from GitHub.
- `etc/compose/proxy.yml` is a working Compose file again: it starts a proxy, an agent, and a Prometheus
  server that scrapes through them. `.dockerignore` now admits only the two JARs the images copy, and the
  proxy image exposes the dashboard port instead of the nginx example's.
- The CLI reference (`docs/cli-args.md` and the website) now matches the real flags: a nonexistent
  environment variable is gone, the token, dashboard, and HTTPS truststore flags are documented, and the
  `--gzip` and `--proxy` defaults are corrected.
- The TLS example configs now say plainly that their certificates are committed test fixtures with public
  private keys, and the no-mutual-auth example no longer turns on `enableTrustAllX509Certificates`.
- The documentation site now builds in CI from the same lockfile as `make site`, so the published site
  matches a local preview.
- `DESIGN.md` and `PRODUCT.md` moved to `docs/`, and `prom-agent.conf` moved to `examples/` with a stale
  test path removed.
- The build now enforces coverage floors (line 95%, branch 87%) in CI, and coverage rose to 97.4% line
  and 90.4% branch.
- The container tests no longer strand a ~591MB Docker image on every run, and `make docker-clean`
  reclaims what they leave behind without touching unrelated images.
- The dashboard's htmx asset paths are now generated from the dependency catalog, so an htmx bump can no
  longer silently break `/dashboard/assets/htmx.min.js`.
- The agent and proxy JARs no longer carry an unused shaded copy of gRPC's Netty transport, which saved about
  10 MB. An application that used `grpc-netty-shaded` through the agent now needs to declare that dependency
  itself.
- The agent and proxy JARs now use OpenSSL (BoringSSL) for TLS instead of the JDK's implementation, on Linux and
  macOS (x86_64 and aarch64) and on Windows (x86_64), including in the Docker images; on any other platform they
  fall back to the JDK's TLS. The natives come with common-utils 4.1.0 and add about 6 MB to each JAR, which,
  with the modules Ktor 3.6.0's server now depends on, grows from 41 MB to 49 MB; an application that embeds
  the agent now gets them whether it is built with Gradle or Maven.
  Certificates and TLS settings are used as before, but anything that differs between the two providers, such
  as the default cipher suites, now follows BoringSSL.

- The proxy's and agent's concurrency now has formal checks alongside its tests. Lincheck tests explore the thread
  interleavings of how scrape requests are handed to an agent and taken back when it disconnects, the proxy's
  in-flight scrape tracking, path registration, and per-path metrics, and the agent's backlog count across a
  disconnect, its path registrations, and its HTTP client cache. They found the `agent_backlog_full` mislabel and the HTTP client leak above. They run with
  `make lincheck-tests` rather than in the default test run.
  TLA+ specs in `specs/tla/` model the proxy's agent and path registry and the agent's endpoint failover, and
  `make tla-checks` model-checks them in about 15 seconds.

### Dependency updates

Runtime: Kotlin 2.4.10 → 2.4.20, gRPC 1.83.1 → 1.84.0, Ktor 3.5.2 → 3.6.0, Logback 1.6.1 → 1.6.3,
SLF4J 2.0.18 → 2.0.20, Dropwizard metrics 4.2.39 → 4.2.40, common-utils 3.2.2 → 4.1.0, protobuf-java
3.25.3 → 3.25.9, and netty-tcnative-boringssl-static 2.0.75.Final → 2.0.81.Final; `grpc-netty-shaded` and an
unused Jetty 11 `jetty-servlet` are removed. Build and test only: Gradle 9.6.1 → 9.7.1, detekt 2.0.0-alpha.5 →
alpha.6, Kotest 6.2.3 → 6.2.5, the Gradle versions plugin 0.57.0 → 0.64.0, the BuildConfig plugin 6.0.10 →
6.1.1, and the shared convention plugins 1.1.1 → 1.1.5. The documentation site's Python lock picks up Zensical
0.0.52 → 0.0.63 and pymdown-extensions 11.0.1 → 12.0.1, and `mkdocs-material` 9.7.6 → 9.7.7, now pinned in the
site's `pyproject.toml` and held in the lock.

---

## 4.0.1

_Released 2026-07-31_

A patch release that fixes the operational dashboard shipped in 4.0.0. Nothing here changes
configuration, metrics, or the wire protocol — upgrading is a drop-in replacement.

### Highlights

- **The path layout now names the agent instead of showing an internal id.** The dashboard's two
  layouts are meant to be read against each other — find a failing path in the path view, look that
  agent up in the agent view — but the path table printed `1` where the agent list printed the agent's
  name. The correlation the two-layout design exists to support required a manual translation, and on
  a proxy with forty agents that is not a translation anyone is going to do at 3am.

- **The dashboard is now usable with a screen reader.** It previously had no `lang`, no `main`
  landmark, no column scopes or caption on the path table, and — most consequentially — no way to
  announce that the connection had dropped. The live indicator reports that with colour and a change
  of rhythm, neither of which reaches assistive technology, so the page could go stale while still
  reading as live.

- **29 contrast failures are fixed; the measured floor is 4.59:1.** These were found by measuring
  real renders rather than by reading the stylesheet, which is why the count was 29 rather than the
  handful an eyeball audit would have produced.

### What changed in the dashboard

**Agent identity.** `ScrapeRecord` and `PathView` now carry `agentName` alongside `agentId`, and both
layouts render through one shared `agentLabel()` so an agent that has not finished registering can
never appear under two different labels in two places. Ids are still used for grouping and routing;
only the displayed value changed.

**Contrast.** Three tokens were a step too light: `ink-3` (`#78828f` light / `#6f7986` dark), `ok`
(`#1f8a4c`), and `warn` (`#a8710a`). Every one of the 29 failures traced to the same mistake — the
colors were tuned against `--surface`, but each also lands on `--surface-2`, a full tonal step
tighter, underneath every table and section header. The `warn` token was failing in a state no test
fixture had ever rendered, so no amount of reviewing the existing screenshots would have caught it.
The rule that came out of this is recorded in `DESIGN.md`: check a color against the worst ground it
touches, not its most flattering one.

**Accessibility.** Added `lang`, a `main` landmark, `scope` on the path table's column headers, and a
caption. Connection loss and recovery are announced through a polite live region. That region sits
outside every out-of-band region on purpose — one the push loop rewrote would re-announce itself on
every frame, turning a status message into a metronome. There is a test pinning that placement,
because it is the kind of thing a later refactor breaks silently.

**Layout.** The main area sized itself with `calc(100vh - 44px)` against a status bar that actually
measures 48px, which is a latent 4px page scroll; it now uses column flex and derives the height.
Nav links reach a 44px touch target under `pointer: coarse` only, since target size should follow the
input device rather than the viewport — a narrow desktop window does not need finger-sized hit areas.
Status-bar stats no longer wrap mid-phrase at 390px, and a departed count now explains why the paths
counter can read `0` while three rows are visible.

All of this was verified by driving a live proxy and agent in headless Chrome across both themes,
both layouts, and both viewport widths, and re-measuring after each fix.

### Also in this release

- `PRODUCT.md` and `DESIGN.md` (with a `.impeccable/design.json` sidecar) now record the dashboard's
  product and visual systems — color tokens, typography roles, component inventory, and the reasoning
  behind them. `DESIGN.md` carries the measured contrast floor, so the next color change has
  something to be checked against.
- `MetricFilter` now uses `kotlin.concurrent.atomics.AtomicBoolean`, the last
  `java.util.concurrent.atomic` holdout in the codebase. No behavior change.
- Markdown link formatting fixed in the README's documentation section.

### Dependency updates

Patch-level bumps throughout, none of which change behavior: gRPC 1.83.0 → 1.83.1, Ktor 3.5.1 →
3.5.2, Logback 1.6.0 → 1.6.1, and common-utils 3.2.1 → 3.2.2. Build-only: the shared convention
plugins 1.1.0 → 1.1.1, and the Gradle versions plugin 0.54.0 → 0.57.0, which also moves coordinate
from `com.github.ben-manes.versions` to `io.github.ben-manes.versions`. The documentation site's
Python lock picks up Zensical 0.0.51 → 0.0.52 and Markdown 3.10.2 → 3.10.3.

If you consume the published artifact, none of this needs anything from you — the runtime bumps are
transitive and the rest is build tooling. If you build from source, the plugin coordinate change is
the only one that would announce itself, and it does so immediately: an unresolvable plugin id stops
Gradle configuration outright rather than failing later.

---

## 4.0.0

_Released 2026-07-25_

This release is a major-version bump for a reason worth stating: two metric/label values change on
upgrade (the `hostName` service-discovery label and the new `upstream_timed_out` scrape-outcome
label), so dashboards and alerts may need the one-time adjustments described in the upgrade notes
below. Everything else — the five new features included — is additive and off by default; configs
that worked with 3.x work unchanged.

### Highlights

- **The proxy has a dashboard.** Answering "why isn't this target scraping?" no longer means log-diving on two machines. Two layouts share one live-updating page: **Agents** (`/dashboard`) for drilling into one agent, and **Paths** (`/dashboard/paths`) for one row per target — its URL, the agent behind it, and how its last scrape went. The path view keeps showing a path whose agent has **gone**, marked as such, which is precisely the case that used to vanish from the screen at the moment you went looking for it. Off by default on its own port — see below.

- **You can now run two proxies and survive losing one.** The proxy was a single point of failure for the entire metrics plane — if it went down, every target behind every agent disappeared from Prometheus at once. Agents now take an ordered list of proxy endpoints and fail over between them, and fail *back* to the primary when it returns. One caveat worth reading before you deploy it: scrape the pair with `static_config`, not `http_sd_config`. See below.
- **Agents can now have their own identities, scoped to the paths they own.** A shared `agentToken` proves that *someone* authorized is connecting, not *who* — so any holder of it could register a path already served by another agent and silently take over its metrics, with nothing on either side reporting a problem. Named identities with path allowlists close that hole and make a single shared proxy safe for multiple teams. Additive: your existing shared token keeps working. See below.
- **Metrics can now be filtered at the agent, before they cross the network.** Until now the full payload always traversed the WAN and filtering happened in Prometheus afterward — the one place dropping data is most valuable was the one place it could not happen. Opt-in and per-path; see below.
- **Agents can pick up target changes without a restart.** `pathConfigs` was read once at startup, so onboarding one new target meant restarting the agent — which stops scraping for *every* path that agent serves, not just the one that changed. An agent can now reconcile its registered paths against a watched file, so routine target churn stops being a self-inflicted outage. Off by default; see below.
- **Agent-side scrape timeouts are now their own metric label.** `upstream_timed_out` separates "the agent told us the target was slow" from `timed_out`, "the agent never answered us." This is the one change here that needs operator attention — see the upgrade note below.
- **A path-registration race is closed.** An agent reconnecting at exactly the wrong moment could leave a scrape path pointing at a context that was already being torn down, inflating the disconnect counter for the life of the proxy.

### Upgrade Note — the `hostName` service-discovery label changes value

If you use `http_sd_config` and reference the `hostName` label, its value changes in this release.

It is documented as the hostname of the **agent** serving a path, and the proxy reserves it so agents cannot override it — but the agent was sending the *proxy* endpoint it had connected to. Every discovered target therefore carried the same value, and a label meant to identify which internal host serves a path identified nothing. It now reports the agent's own hostname, as documented.

Expect a **one-time series churn** for affected targets: Prometheus treats a changed label set as a new target. Nothing else needs to be done.

This was fixed now rather than later because proxy failover makes the old behavior actively harmful — a value that tracked the current proxy endpoint would change on every failover, churning the series each time.

### Upgrade Note — metric label change

`proxy_scrape_requests{type}` (and the `outcome` label on `proxy_scrape_request_latency_seconds`) gained a new value, `upstream_timed_out`.

Previously both timeout legs shared the `timed_out` label:

| Label | Meaning | What to do about it |
|-------|---------|---------------------|
| `timed_out` | The agent never answered within the proxy's `scrapeRequestTimeoutSecs` (default 90s) | Check the agent is alive and reachable |
| `upstream_timed_out` | The agent answered promptly to report that its own fetch of the target exceeded `agent.scrapeTimeoutSecs` (default 15s) | Fix the slow target, or raise the agent's timeout |

Because the agent's 15s timeout trips long before the proxy's 90s, **a slow scrape target almost always lands in `upstream_timed_out` now**. Any dashboard, recording rule, or alert matching `type="timed_out"` will stop seeing the majority of what it used to count. Match `type=~"timed_out|upstream_timed_out"` to preserve the old aggregate, or split the two panels — they point at different problems.

This finishes the taxonomy work started in 3.2.0, which pulled `upstream_error` and `content_too_large` out of the catch-all `path_not_found`. It also mirrors the existing `content_too_large` (agent's `maxContentLengthMBytes`) versus `payload_too_large` (proxy's unzip limit) pairing, so every proxy-side label now has a distinctly-named agent-side counterpart.

### New Feature — operational dashboard

When a target stops reporting, the question is always the same three-way split: is the agent gone, is the path unregistered, or is the target itself failing? Answering it meant reading proxy logs and agent logs on opposite sides of a firewall — the one boundary that makes correlating two log streams genuinely painful — and the debug servlet only ever showed what was connected *right now*. The state you most wanted to inspect, an agent that had dropped, was precisely the one that left nothing on screen to inspect.

The dashboard puts both sides on one live page and keeps showing a path whose agent has gone, marked as such, so the interesting failure survives long enough to be looked at. If you run a single agent with a couple of paths, a `grep` of the agent log is still faster; the value scales with how many agents you operate and how often you get paged about them.

Enable it with `--dashboard` (or `DASHBOARD_ENABLED=true`, or `proxy.dashboard.enabled = true`) and open `http://<proxy>:8094/dashboard`.

```hocon
proxy {
  dashboard {
    enabled = true
    port = 8094
  }
}
```

Agents are listed on the left; selecting one shows its identity, registered paths, backlog, eviction countdown, and the scrapes it served — with status and duration. The page updates live over a WebSocket, so a disconnect or a new registration appears without a refresh, and an agent that drops while you are looking at it says so explicitly rather than freezing.

**It is off by default and has no authentication or TLS**, exactly like the admin and metrics endpoints. It renders agent names, hostnames, target URLs and recent activity in one place, so treat the port as internal and do not expose it publicly.

It runs on **its own port**, not the admin port. That is partly necessity — the admin port is a servlet container that cannot host WebSockets — and partly design: Kubernetes probes live on the admin port, and you should be able to firewall the dashboard without taking your liveness checks down with it.

No CDN is involved. htmx ships inside the JAR and is served from the classpath, so the dashboard works in airgapped deployments, which are common for a product whose purpose is bridging restricted networks.

### New Feature — proxy high availability

The proxy was a single point of failure for the entire metrics plane — and not for one target, but for every target behind every agent, simultaneously. Losing the host, or simply restarting it to apply a config change, blinded Prometheus to everything on the far side of the firewall at once. Because the proxy exists precisely *because* that side is otherwise unreachable, there is no quick way to route around it while it is down: the monitoring you would use to diagnose the outage is the monitoring that went dark.

Running a pair removes that. It also makes proxy upgrades and config changes routine rather than scheduled, which in practice is the benefit you will notice most often — planned restarts vastly outnumber host failures.

Give the agent an ordered list of proxy endpoints instead of a single hostname:

```hocon
agent {
  proxy {
    endpoints = [ "proxy-a.example.com:50051", "proxy-b.example.com:50051" ]
  }
}
```

Or the same list comma-separated on the command line or in the environment:

```bash
--proxy proxy-a.example.com:50051,proxy-b.example.com:50051
PROXY_HOSTNAME=proxy-a.example.com:50051,proxy-b.example.com:50051
```

The agent connects to the first endpoint that answers. A **failed connect** moves it to the next; a connection that came up and then **dropped** sends it back to the head of the list. That asymmetry is deliberate — it makes the list a priority order rather than a ring, so a recovered primary is picked up on the next reconnect without a health prober, a timer, or anything for you to do.

A single value resolves to a one-element list and behaves exactly as it always has, so **existing configurations need no change**.

#### Scrape the pair with `static_config`, not `http_sd_config`

This is the one thing that will bite you if you skip it.

An agent holds one connection at a time, so a standby proxy has no agents and returns an **empty list** from its service-discovery endpoint. Under `http_sd_config`, Prometheus reads that as "these targets no longer exist" and **deletes** them — no `up=0`, no failed scrape, no alert. The series simply stop, which is precisely the failure an HA pair is supposed to make impossible.

With `static_config`, the standby returns `404` for a path it does not know, Prometheus records `up=0`, and your existing alerting works unchanged:

```yaml
scrape_configs:
  - job_name: proxied-metrics
    metrics_path: /my_app_metrics   # A path the agent registers
    static_configs:
      - targets: ["proxy-a.example.com:8080", "proxy-b.example.com:8080"]
```

#### Limits

All endpoints share one TLS context and one authority override, so a pair with different CAs or certificate SANs fails with an opaque handshake error rather than a clear configuration error. Simultaneous multi-homing — registering on several proxies at once so both can serve — and true proxy clustering are not part of this release.

### New Feature — per-agent identities and path authorization

`agentToken` was a single shared secret with no notion of *which* agent presented it, and `registerPath` performed no authorization at all. Any agent holding the token could therefore register **any** path — including one already served by another agent — and silently take over its metrics. Nothing fails, nothing alerts: your dashboard keeps drawing a line, it is just someone else's numbers now. This was the high-severity finding in the June 2026 security review, and it was unfixable while every agent looked identical on the wire.

The same root cause produced two operational limits. Rotating the secret meant reconfiguring every agent at once, so there was no way to revoke one decommissioned or misbehaving agent. And because a token mapped to a boolean rather than a name, the proxy could not report *who* registered a path in logs, the debug servlet, or the dashboard.

Named identities fix all three, and as a side effect make multi-tenancy safe: several teams can point agents at one shared proxy without being able to step on each other's paths — an arrangement that was not safe to run before this.

```hocon
proxy {
  auth = [
    { name = team-a, token = "team-a-token", paths = ["team_a_*"] }
    { name = team-b, token = "team-b-token", paths = ["team_b_*"] }
    { name = infra,  token = "infra-token",  paths = [] }   // empty = may register any path
  ]
}
```

**No agent-side change is needed.** Each agent presents its identity's token exactly the way it always presented the shared one (`--agent_token`, `AGENT_TOKEN`, or `agent.agentToken`). The proxy resolves the token to an identity and enforces the path allowlist on every `registerPath`.

Patterns are single-segment globs — `*` matches any run of characters, `?` matches one — which is all that is needed because the proxy already rejects multi-segment path registrations. An empty `paths` list authorizes everything. An unknown token is rejected with `UNAUTHENTICATED`; a path outside the identity's patterns fails registration with a "not authorized" reason, which the agent surfaces as a `RequestFailureException`. Consolidated mode still works, provided each participating agent's identity permits the shared path.

Because `proxy.auth` is a list of objects it is **config-file-only** — there is no CLI flag or environment variable, the same constraint that applies to `agent.pathConfigs`. Identity names must be unique and tokens non-empty; the proxy fails fast at startup otherwise.

#### Migrating from a shared token

Adding `proxy.auth` does **not** disable an existing `proxy.agentToken`. When both are set the shared token is honored as an additional **allow-all** identity, and the proxy logs a warning that it is active — so adoption is incremental rather than a flag day:

1. Add a `proxy.auth` entry per agent, leaving `proxy.agentToken` in place. Existing agents keep connecting on the shared token.
2. Move agents onto their own identity tokens one at a time.
3. Remove `proxy.agentToken` once every agent presents an identity token, closing the allow-all path.

Step 3 is the one that actually secures anything. Until the shared token is gone, an attacker holding it still has allow-all access — the per-agent entries constrain only the agents that use them.

#### Limits

Identities are read at startup, so **revoking one requires a proxy restart** — there is no hot reload. Identity is derived from the presented token, not from an mTLS client certificate. Tokens live in the config file; there is no env-var or file-based token source yet. And per-agent auth stays off unless you configure it, which keeps the upgrade non-breaking but does mean an untouched deployment is exactly as exposed as it was before.

### New Feature — metric filtering at the agent

The agent-to-proxy hop is usually the expensive one: a WAN link, a metered egress bill, or a constrained tunnel. Filtering with Prometheus `metric_relabel_configs` discards data only *after* it has crossed that link, so the single place where dropping metrics is worth the most was the one place you could not do it. A service exporting the full `go_*` and `process_*` families that nothing in your alerting ever queries can easily be the majority of a payload you are paying to move.

An optional per-path filter now drops whole metric families at the agent, before the bytes are sent:

```hocon
agent {
  pathConfigs: [
    { name: "app1", path: "app1_metrics", url: "http://app1:9090/metrics" }
  ]

  filters: [
    { path: "app1_metrics", metricNameAllow: [], metricNameDeny: [ "go_gc_.*" ] }
  ]
}
```

**Nothing changes unless you opt in.** The default is `filters: []`, and a config with no `filters` key loads exactly as before. There is no upgrade action for this feature.

Two things are worth knowing before writing a rule:

**Regexes are fully anchored**, the same as Prometheus `relabel_config`. `"go_"` matches nothing; you want `"go_.*"`. Rules copied from a Prometheus config behave identically here, which is the point.

**Matching is per metric family, not per series.** A `# HELP` / `# TYPE` line opens a family and the verdict is computed once, so a histogram's `_bucket`, `_sum`, and `_count` series are always kept or dropped together with their metadata. That is deliberate: it is what stops a filter from handing Prometheus a histogram with some of its series missing. The flip side is that a series-level rule like `metricNameDeny: [ "..._bucket" ]` is a silent no-op — those lines inherit the family's verdict rather than being matched themselves.

Filtering runs before gzip and chunking, so the saving compounds with `minGzipSizeBytes` and `chunkContentSizeKbs`. `maxContentLengthMBytes` still applies to the raw response, so a filter can't be used to slip past that limit.

The filter fails open by design: a non-text `Content-Type` or a body that isn't valid UTF-8 passes through unfiltered and byte-exact, warning once per path. Bandwidth not saved is an acceptable outcome; a corrupted payload is not.

Filters apply by path, so they cover dynamically discovered targets as well as static `pathConfigs` entries. Two new counters, `agent_filter_lines_dropped` and `agent_filter_bytes_saved` (labeled `launch_id` and `path`), report what each filter is removing — and only exist for paths that actually have one.

If your agent and proxy sit on the same LAN, there is nothing here for you — the bytes are effectively free and a filter is just another rule to keep in sync with what your alerts query. The feature pays off in proportion to what the link costs.

Not included: `dropLabels`, metric renaming/relabeling, and an agent-global filter. Every filter is per-path.

### New Feature — dynamic target discovery on the agent

An agent's target list was frozen at startup, so adding one service behind the firewall meant editing config and restarting the process — and a restart takes down scraping for **every path that agent serves**, not just the one that changed. If a single agent fronts twenty services in a network segment, onboarding the twenty-first punches a gap in all twenty: staleness, `up` flapping, alerts firing, and someone explaining that the outage was a config change. That cost is what made the product a poor fit for the environments it is otherwise ideal for — Kubernetes, Docker, autoscaling groups — where the target set churns continuously.

Point the agent at a file instead, and it reconciles its registered paths against that file on an interval. Paths that did not change keep scraping throughout:

```hocon
agent {
  discovery {
    enabled = true
    file.path = "/etc/prometheus-proxy/targets.conf"   // HOCON or JSON
    reconcileIntervalSecs = 30
  }
}
```

The file holds a `paths` list of the same `{ name, path, url, labels }` entries as `pathConfigs`, where `path` and `url` are required:

```hocon
paths = [
  { name = "app1", path = "app1_metrics", url = "http://app1:9090/metrics" }
  { name = "app2", path = "app2_metrics", url = "http://app2:9090/metrics" }
]
```

Every interval the agent registers newly-listed paths, unregisters removed ones, and re-registers any whose URL or labels changed.

The larger unlock is that the file is a plain list, so something else can generate it: a Kubernetes ConfigMap mounted into the agent pod, an Ansible template, a cron job querying a service registry, a sidecar. Your automation then needs permission only to **write a file** — not to restart processes — which is a considerably safer and more idempotent thing to grant. It also separates volatile targets from stable config, so whatever manages the target list cannot fat-finger your TLS or port settings.

#### Behavior worth knowing before you automate it

Once the file is machine-generated it *will* eventually be bad — a half-written write, an NFS hiccup, a ConfigMap caught mid-swap. The reconciler draws a deliberate line there:

| Situation | Behavior |
|-----------|----------|
| File missing / unreadable / malformed | Keeps the last-known-good set; nothing is unregistered |
| Valid but empty file | Removes all discovered paths |
| Path in both `pathConfigs` and the file | Static wins; the discovered entry is skipped and logged |
| Duplicate path within the file | Last entry wins, with the shadowing logged |
| Proxy rejects a registration | Logged and skipped; retried next interval, the loop continues |

The first two rows look similar and behave oppositely on purpose. An operator who empties the file gets the removal they asked for; a transient bad write does not silently blind your monitoring at the exact moment something is going wrong.

`pathConfigs` entries remain a baseline discovery never touches, so you can pin must-always-work targets in config where automation cannot clobber them and let the file handle the churn. Leaving `pathConfigs` empty gives you discovery-only operation. On the proxy dashboard each path is tagged `cfg` or `disc`, so when a target is unexpectedly present or absent you can immediately tell whether a human or the automation put it there.

Discovery **polls** rather than watching for filesystem events, because inotify is unreliable exactly where this matters most — ConfigMap symlink swaps and some bind mounts. The interval doubles as a periodic full resync that heals any drift.

#### Limits

There is no native Kubernetes or Docker source yet — the `PathDiscoverySource` interface exists so those can be added without touching anything else, but what shipped is the file source. Something still has to write the file, so if you have no config management and no generator, this trades "edit config and restart" for "edit a different file and wait," which is better but not transformative. Change latency is the poll interval (30s by default), not instant. Only the path set hot-reloads: ports, TLS, and auth still require a restart. And like `pathConfigs`, `discovery.file.path` points at a list, so the file itself has no CLI or environment equivalent — though the scalar `enabled`, `file.path`, and `reconcileIntervalSecs` can be set with `-D` overrides.

### Bug Fixes

- **A `registerPath` racing an agent disconnect could strand a dead path.** `Proxy.removeAgentContext` swept the path map before invalidating the agent context, so the in-lock validity re-check added in 3.2.0 was reading a flag the remover had not set yet, and the compensating sweep ran before the racing insert. Worse, a registration blocked on the path-map monitor *during* the sweep was released directly into the unguarded window, so the bad interleaving was sampled preferentially rather than rarely. Invalidating first closes it: a registration racing teardown is now either rejected by the re-check or undone by the sweep. Scrape results were never wrong — consolidated merging masked the dead leg — but the proxy kept a dead `AgentContext` and logged a spurious `agent_disconnected` outcome on every scrape of that path.
- **The `HttpClientCache` sweeper is now pinned against a throwing `close()`.** The 3.2.0 fix routed every `HttpClient.close()` through a swallowing helper, but its test called that helper directly — reverting the sweeper's own call site left the whole suite green. A regression test now drives a throwing close through the background loop and asserts a *subsequent* entry is still evicted, which only holds if the sweeper coroutine survived.

### Documentation

- **The metric label tables were stale.** Both `docs/metrics-and-grafana.md` and the Monitoring page still described `path_not_found` as "Agent returned a non-200 status for the target" — untrue for every status except 404 since 3.2.0 — and `upstream_error` and `content_too_large` appeared in no operator-facing documentation at all. Both tables now carry the full label set plus an explicit note on the proxy-side/agent-side pairs.
- The Troubleshooting timeout section is reorganized around *which* timeout fired, since that determines whether to look at the agent or the target. The example `ProxyPayloadTooLarge` alerting rule now matches `content_too_large` as well; its summary claimed to cover the size limit but it only ever matched the proxy-side half.

---

## 3.2.0

_Released 2026-06-13_

### Highlights

- **Testcontainers smoke test** — A new `ContainersSmokeTest` builds the proxy and agent Docker images from `etc/docker/*.df`, runs them alongside an nginx metrics stub and a real Prometheus container, and verifies the full `Prometheus → proxy → agent → endpoint` scrape path end-to-end. Surfaces packaging/image regressions that the in-JVM harness can't catch.
- **Shadow JAR fix** — Re-register grpc-core's `DnsNameResolverProvider` and `PickFirstLoadBalancerProvider` in the agent and proxy fat JARs. Shadow 9.4.2's `mergeServiceFiles()` was silently dropping them when grpc-netty-shaded provided same-named service files, which made the gRPC client default to the `unix` scheme on any non-IP hostname (`Address types of NameResolver 'unix' for 'unix:///host:port' not supported by transport`). Anyone running the published agent/proxy JAR against a hostname-addressed proxy could have hit this.
- **Live `BUILD_TIME` / `APP_RELEASE_DATE`** — Switched these `BuildConfig` fields to `ValueSource`-backed providers so they refresh each build instead of being frozen by Gradle's configuration cache. The 3.1.1 `-PreleaseDate` / `-PbuildTime` overrides have been removed; release artifacts are no longer byte-for-byte reproducible.
- **Optional pre-shared agent token** — Authenticate agent gRPC connections with a shared secret (`--agent_token` / `AGENT_TOKEN`; config `proxy.agentToken` / `agent.agentToken`) without standing up mutual TLS. The agent attaches the token as an `agent-token` metadata header on every call and the proxy rejects a missing or mismatched token with `UNAUTHENTICATED` (constant-time comparison). Empty (the default) preserves today's open behavior and logs a startup warning unless mutual TLS is already configured. Closes item 1 of the [agent-authentication security note](docs/security-agent-authentication.md).
- **Per-CA HTTPS trust store for the agent** — The agent can now verify HTTPS scrape targets signed by a custom or private CA (e.g. an internal corporate CA) via `--https_truststore` / `--https_truststore_password`, without resorting to the all-or-nothing `--trust_all_x509`. This wires the previously-unused `SslSettings` into the scrape client. `--trust_all_x509` still takes precedence, and an empty path uses the JDK default trust store.
- **Code-review hardening pass** — A full code review drove a batch of security, reliability, and observability fixes: query-string secrets are now redacted in logs, embedded agents throw a catchable `ConfigLoadException` instead of killing the host JVM on a bad config, embedded shutdown stops cleanly instead of spinning up a zombie reconnect loop, `ProxyOptions` (plus `adminPort` / `metricsPort` / the agent scrape timeout) are validated at startup, multi-segment scrape paths are rejected at registration, agent-supplied service-discovery labels can no longer override the proxy's reserved keys, and the proxy scrape-latency histogram gained an `outcome` label. See the sections below.

### Security

- **Optional application-level agent authentication.** The proxy has never authenticated agents at the application layer — any process that could reach the agent gRPC port could register as an agent and hijack a path (`docs/security-agent-authentication.md`). A new optional pre-shared token (`--agent_token` / `AGENT_TOKEN`; config `proxy.agentToken` / `agent.agentToken`) closes that gap: the proxy's `AgentTokenServerInterceptor` rejects any RPC whose `agent-token` header is missing or wrong with `UNAUTHENTICATED`, comparing equal-length SHA-256 digests so neither the token nor its length leaks through timing. When unset, behavior is unchanged and the proxy warns at startup that the agent port is unauthenticated (suppressed when mutual TLS is configured). The token complements — it does not replace — mutual TLS and network segmentation.
- **Query-string secrets no longer leak into logs.** `sanitizeUrl` now blanket-redacts query-parameter *values* (`?token=secret&job=x` → `?token=***&job=***`) in addition to the `user:pass@` userinfo, at every site where a scrape URL is logged or echoed back to Prometheus (including `srUrl` / `srFailureReason` when debug is enabled). Previously a token on an authed endpoint leaked at WARN whenever that endpoint was merely slow.
- **Basic-auth credentials are kept out of the HTTP-client cache key.** The agent's `HttpClientCache` no longer uses the plaintext `username:password` as the live `ConcurrentHashMap` key; it derives the key from a per-process salted HMAC-SHA256 digest, so the password no longer sits on the heap as the key for the cache's lifetime.
- **Agent service-discovery labels can no longer hijack reserved keys.** When building the discovery JSON, the proxy now skips any agent-supplied label whose key collides with a proxy-computed reserved key (`__metrics_path__`, `agentName`, `hostName`) and logs a warning, so a malicious or misconfigured agent can't redirect Prometheus to a different scrape target or spoof another agent's identity through a label name.
- **The agent's scrape response-body read is bounded, closing a memory-exhaustion vector.** `buildScrapeResults()` previously called `bodyAsText()`, which buffered the entire response into the heap *before* the size check — so a scrape target with no `Content-Length` (chunked transfer encoding) or an understated one could drive the agent toward OOM regardless of `maxContentLengthMBytes`. It now reads at most `maxContentLength + 1` bytes via `bodyAsChannel().readRemaining()`, so the size guard runs against a bounded buffer. The text path also decodes UTF-8 via `decodeToString()`, consistent with the gzip path.

### Reliability & Behavior

- **Embedded agents no longer terminate the host JVM on a config-load failure.** When `exitOnMissingConfig` is false (the `startAsyncAgent` / embedded path), a config parse or fetch failure now throws the new public `io.prometheus.common.ConfigLoadException` for the host application to catch, instead of calling `exitProcess(1)`. Standalone agents and the proxy still exit on a missing or unreadable config.
- **Fatal JVM errors are no longer swallowed and retried forever.** `connectAgent()` now rethrows `Error`s (e.g. `OutOfMemoryError`, `StackOverflowError`) so the agent terminates instead of looping on corrupted state, and connection failures now log a full stack trace rather than a message-only line.
- **Embedded agent shutdown no longer leaves a zombie reconnect thread.** `Agent.stop()` (called by `EmbeddedAgentInfo.shutdown()` / `close()`) drove the Guava `shutDown()` hook directly, which tore down the gRPC channel, servlets, and metrics but never flipped Guava's `isRunning` flag — so the agent's `run()` loop kept waiting `reconnectPauseSecs` and rebuilding a fresh channel to re-register with the proxy forever, also violating `shutdown()`'s "blocks until terminated" contract. It now routes through `stopSync()` (the same path the standalone JVM hook and the test harness use): the service transitions to STOPPING so the loop exits, the cleanup hook runs exactly once, and the call blocks until TERMINATED. Standalone and harness paths are unchanged.
- **Fail-fast configuration validation in `ProxyOptions`.** `proxyPort` / `proxyAgentPort` must be in `1..65535`; each gRPC timeout must be `-1` (use the gRPC default) or `> 0`; `internal.scrapeRequestTimeoutSecs`, `staleAgentCheckPauseSecs`, and `maxAgentInactivitySecs` must be `> 0` (a `0` would busy-loop the cleanup service or evict agents immediately); and `internal.maxUnzippedContentSizeMBytes` must be `>= 0` (`0` stays a valid "reject all" limit). Invalid values now produce a clear startup error instead of an opaque Ktor/gRPC builder exception or every scrape instantly returning "timed_out".
- **Fail-fast validation extended to `adminPort` / `metricsPort` and the agent scrape timeout.** `BaseOptions` now requires `adminPort` and `metricsPort` to be in `1..65535` (matching the existing `proxyPort` / `proxyAgentPort` checks), and `AgentOptions` requires `scrapeTimeoutSecs > 0` — a non-positive value previously made `withTimeout()` cancel every scrape immediately. Both now fail fast at startup with a clear message rather than an opaque bind error or instant scrape cancellation.
- **Per-request call logging dropped from INFO to DEBUG.** With `requestLoggingEnabled = true` (still the default), routine per-scrape logging no longer floods INFO on a busy proxy; WARN/ERROR stay visible and operators can re-enable it by lowering the root log level.
- **No `HttpClient` leak when an embedded agent is stopped mid-scrape.** `HttpClientCache.close()` now sets a terminal flag so a scrape racing shutdown can't create and cache a fresh client into the already-closed cache.
- **Removed the deprecated `all` log level.** `ALL` is vestigial from log4j 1.x; in logback the `Level` class is final, so all levels are enabled simply by setting a logger to `TRACE`, and logback marks `Level.ALL` as deprecated. Accordingly, `logLevel = "all"` (config, `--log_level`, or env) now throws a clear startup error instead of mapping to the deprecated level — use `"trace"` for the most verbose output.

### Observability

- **`proxy_scrape_request_latency_seconds` gained an `outcome` label** and now records latency for *every* request outcome — including the timeout and agent-disconnected paths that previously recorded none. The `outcome` values share the taxonomy already used by the `proxy_scrape_requests` `type` label (`success`, `timed_out`, `agent_disconnected`, `path_not_found`, …).
- **`proxy_start_time_seconds` is now labeled with a per-process `launch_id`** (mirroring the agent metrics) so proxy restarts are distinguishable on a Prometheus target.
- **Dropped scrape results are now counted.** A fully-computed result discarded because the agent connection closed mid-scrape increments `agent_scrape_result_count{type="dropped"}` instead of silently relying on the proxy-side timeout.
- A malformed `Content-Type` from a scrape target is now logged at WARN (was DEBUG), so the silent fallback to `text/plain` is visible in production.

### Bug Fixes

- Fix gRPC `NameResolverProvider` and `LoadBalancerProvider` services dropped from the shaded `agentJar`/`proxyJar`; static service files under `src/shadow/resources/META-INF/services/` re-register `DnsNameResolverProvider` (so `forAddress(host, port)` resolves via DNS) and `PickFirstLoadBalancerProvider` (the default load balancer)
- Fix flaky `ProxyHttpRoutesTest > handleClientRequests should return ServiceUnavailable when proxy is not running` — the TCP-connect probe in `startServerAndGetPort` only confirmed the kernel's SYN/ACK handshake, not Ktor's user-space accept loop. Replaced with an HTTP-level readiness probe that retries on `IOException`/`ClosedByteChannelException` for up to 5 s
- Fix `appendQueryParams` mangling Prometheus query params: the already-encoded query string is now appended verbatim instead of being URL-decoded as a whole and re-concatenated, which could let an encoded `&` or `#` inside one value expand into extra parameters or a fragment
- Fix `writeResponsesToProxy` blocking the HTTP handler until `scrapeRequestTimeoutSecs` (a slow, misleading 503) when a single response failed to process — it now fails that scrape request immediately, matching the chunked-response path
- Fix `ProxyPathManager` registering multi-segment paths that could never be scraped: a `pathConfig` `path` containing an embedded `/` (e.g. `app/metrics`) was advertised in service discovery but returned 404 at scrape time, since the scrape route (`get("/*")`) matches exactly one segment. Such a path is now rejected at registration — the agent receives `valid = false` with a clear reason instead of silently serving a dead target (and without triggering a reconnect loop)

### New Features

- New `--https_truststore` / `--https_truststore_password` agent options (env `HTTPS_TRUST_STORE_PATH` / `HTTPS_TRUST_STORE_PASSWORD`; config `agent.http.trustStorePath` / `agent.http.trustStorePassword`) — verify HTTPS scrape targets against a custom/private CA without disabling validation. Resolved CLI > env > config; the password is never logged. `--trust_all_x509` takes precedence, and an empty path uses the JDK default trust store
- New `ContainersSmokeTest` (`io.prometheus.containers`) — Testcontainers-based end-to-end test, gated on `RUN_CONTAINER_TESTS=true`. Default `./gradlew test` runs see a single SKIPPED placeholder
- Expanded container-test suite (`io.prometheus.containers`) — beyond the smoke test, seven Testcontainers specs now exercise the full stack over real Netty/Docker: `ContainersProxyHttpTest` (404s, upstream-status passthrough, admin `ping`/`version`/`healthcheck`/`threaddump`, proxy & agent `/metrics`, service discovery), `ContainersAgentTokenAuthTest` (token match + mismatch), `ContainersConsolidatedTest` (two-agent path merge), `ContainersLargePayloadTest` (chunk + gzip reassembly), `ContainersReconnectTest` (agent reconnect after proxy replacement), `ContainersTlsTest` (server-only and mutual gRPC TLS), and `ContainersHttpsTargetTest` (trust-all positive/negative). All share a new `support/ContainerTestSupport.kt` (image/network/container factories, HTTP and PromQL helpers) and stay gated on `RUN_CONTAINER_TESTS=true`
- New `ContainersScalingTest` — a single parameter-driven spec that scales the system along its real load axes (agents × endpoints per agent, series per endpoint, consolidated fan-out, and scrape concurrency), verifies every path is scrapable end-to-end, and asserts the proxy's own `proxy_agent_map_size` / `proxy_path_map_size` gauges match the expected counts. A CI-safe default table runs under `make container-tests`; setting any `SCALE_*` env var collapses the run to one tuned scenario so the load can be dialed up without recompiling
- New `make container-tests` target — auto-detects Docker Desktop's active context (`docker context inspect`) and exports `DOCKER_HOST` so Testcontainers finds non-default sockets on macOS
- New `.github/workflows/container-tests.yml` — runs the smoke test on push to master, on `workflow_dispatch`, and on PRs that touch packaging-relevant paths (`etc/docker/**`, `build.gradle.kts`, `gradle/libs.versions.toml`, `src/shadow/**`, the test sources/resources, and the workflow file)
- New `make help` target with auto-extracted descriptions from `## …` annotations on each target

### Code Quality

- Full code-review cleanup pass with no behavior change: extracted the shared common-option assignment between `AgentOptions` and `ProxyOptions`, decomposed `Agent.run()`'s four connection tasks behind one `launchConnectionTask` helper, collapsed the six duplicated `ConfigWrappers` overloads onto shared builders, modeled basic-auth credentials as a `Credentials` value object, split the agent chunk-size field into a KB input plus a derived bytes value, replaced the stringly-typed `PathConfig` map with a typed data class, and unified the gRPC-default log formatting behind a single `grpcDefaultLabel` helper
- Added a negative-path mutual-TLS rejection test plus unit coverage for timeout-override resolution, the chunked unknown-`scrapeId` header drop, wrapped-timeout detection, the chunk-size boundary, `AgentHttpService` `PayloadTooLarge` branches, `SslSettings` success paths, and `BaseOptions` URL/HTTP config loading; encode the gzipped response body only once (was twice); deleted the dead `SslSettings` scaffolding (now wired into the new HTTPS trust store) and stale commented-out blocks
- Closed a test-coverage gap on `EnvVars`: the `getEnv(Int)` / `getEnv(Long)` invalid-value error paths were unreachable from tests because `System.getenv()` can't be set in-process. Extracted `parseIntStrict` / `parseLongStrict` companion helpers (matching the existing `parseBooleanStrict` seam) and tested them directly for boundaries, signs, `Int`-overflow rejection, and non-numeric/whitespace input; removed a redundant default-fallback test
- Hardened `ProxyPathManager` against shared-mutable-state bugs: `AgentContextInfo.agentContexts` is now an immutable `List`, with each mutation replacing the `pathMap` entry via `copy()` instead of mutating a list a data-class `copy()` might still share; the read accessors drop their now-redundant defensive `.toList()` copies
- Further agent-layer and test tidy (no behavior change): dropped `Agent.startTimer`'s redundant self-passed parameter, simplified `AgentHttpService.isTimeoutException`, and folded the three writer coroutines' identical failure handling in `writeResponsesToProxyUntilDisconnected` behind one helper; extracted `ProxyHttpRoutes.mergeResponseResults` as a unit-testable seam covering the consolidated status / content-type selection, and added `InProcessReconnectTest` driving a real agent through a disconnect → reconnect → re-register cycle without Docker; replaced the fixed `Thread.sleep` in the agent-eviction tests with `eventually`, and made the `HttpClientCache` concurrency test genuinely contend (multi-threaded dispatcher + start latch)

### Build & Tooling

- Remove three dead config keys: `proxy.http.maxThreads` / `proxy.http.minThreads` (orphaned since the 1.4.0 Ktor-server migration dropped the `threadPool(...)` call) and `proxy.internal.scrapeRequestCheckMillis` (orphaned since 3.0.0 replaced the timeout polling loop with `awaitCompleted`). No production code read them — setting them had no effect — so the keys and their generated `ConfigVals` fields have been removed
- Annotate the three unimplemented `config.conf` knobs — `metrics.grpc.metricsEnabled`, `metrics.grpc.allMetricsReported`, and `internal.zipkin.grpcReportingEnabled` — as `(not yet implemented)` so operators aren't misled into thinking they do something. No production code reads them; they're left in place (with the note) to avoid regenerating `ConfigVals`
- Replace the `-PreleaseDate` / `-PbuildTime` Gradle property overrides with `ValueSource`-backed providers so `BuildConfig.APP_RELEASE_DATE` and `BuildConfig.BUILD_TIME` are read fresh on each build rather than being frozen by Gradle's configuration cache. The override flags introduced in 3.1.1 are removed; release artifacts are no longer byte-for-byte reproducible
- Move detekt configuration from `etc/detekt/` to `config/detekt/` (the standard detekt convention); `build.gradle.kts` and `CLAUDE.md` updated accordingly
- Add `detekt` to the `lint` Makefile target so `make lint` now runs `lintKotlinMain`, `lintKotlinTest`, and `detekt` together
- Add `detekt-baseline` Makefile target (`./gradlew detektBaseline`) for grandfathering existing findings when tightening rules
- DRY the agent/proxy ShadowJar registrations behind a `ShadowJar.configureFatJar(archiveName, mainClass)` helper; switch `configurations = listOf(runtimeClasspath.get())` to `configurations.add(runtimeClasspath)` so the configuration stays a provider until shadow resolves it
- Refuse `make docker-push` when `VERSION` matches `*SNAPSHOT*` / `*-rc*` / `*-beta*` / `*-alpha*` so a pre-release can't clobber the public `:latest` tag
- Validate `VERSION` and `GRADLE_VERSION` are detected at the top of the Makefile (fail fast with a clear `$(error)` instead of silently issuing commands with empty version arguments)
- Add `TSCFG_VERSION` variable so the tscfg jar version isn't duplicated inline; centralize `PLATFORMS` and `IMAGE_PREFIX` next to the existing `VERSION` block
- Standardize on `$(VAR)` everywhere in the Makefile (was a mix of `$(VAR)` and `${VAR}`)
- Replace `distro: build $(MAKE) jars` with a plain `distro: build jars` prerequisite list (no recursive sub-make)
- Externalize the inline coverage-packages python script to `scripts/coverage_packages.py` (typed, error-on-missing-report)
- Annotate every Make target with a `## description` and add a `make help` target that awk-extracts them
- Add a `make all-tests` target that runs the full suite — the in-JVM tests plus the Docker-backed `container-tests`
- Add `make scaling-tests` (forwarding `SCALE_*` and `TEST_MAX_HEAP_SIZE`) and six curated scaling presets — `scaling-paths`, `scaling-agents`, `scaling-payload`, `scaling-consolidated`, `scaling-concurrency`, and `scaling-soak`, each hammering a different subsystem — wired together under `all-scaling`. These are dev/stress aids only and are not run by `all-tests` or CI
- Honor `-PtestMaxHeapSize` / `TEST_MAX_HEAP_SIZE` to size the forked test JVM heap, overriding the harness-load-based default so large `make scaling-tests` runs (which can hold thousands of scrape bodies at once) don't OOM
- Add `make regen-certs` to rebuild the `testing/certs` TLS fixtures (CA + server + client) from scratch at 2048-bit with 100-year validity, preserving the `*.test.google.fr` SAN the TLS harness relies on; the committed fixtures were regenerated and the container TLS/HTTPS specs mount them directly (no runtime openssl)
- Centralize the test suite's scattered port literals into a single `io.prometheus.common.TestPorts` object (test source set), so unit/harness/container specs reference named constants instead of duplicating magic numbers and unit tests no longer pull in the Testcontainers support harness just for a port value
- Document the double `./gradlew wrapper` invocation in `upgrade-wrapper` as Gradle's documented two-run upgrade procedure
- Fill in missing `.PHONY` entries for `mini-tests` and the `coverage-*` family
- Move the Testcontainers smoke test out of `io.prometheus.harness` into a dedicated `io.prometheus.containers` package so the make target is a clean wildcard rather than a `Containers*` prefix match
- Switch the proxy/agent Docker images to the prebuilt `eclipse-temurin:25-jre` (Java 25 LTS) base instead of `alpine` + `apk add openjdk17-jre`. Builds no longer download the JRE from the Alpine mirror at build time (faster and not subject to intermittent mirror stalls), and the fat JAR — still Java 17 bytecode — runs unchanged on the newer JRE. The Ubuntu-based Temurin image is genuinely multi-arch: it publishes amd64, arm64, s390x, and ppc64le manifests, so the full `make docker-push` platform set builds and the images run on Apple Silicon (Alpine JRE images cover only amd64/arm64). The Debian-style `adduser --disabled-password --gecos ''` step works unchanged on the Ubuntu base
- Pin the proxy/agent `eclipse-temurin:25-jre` base image by its manifest-list digest in `etc/docker/{agent,proxy}.df` for reproducible builds (the tag is kept inline for readability). Drop the no-op `-XX:+UnlockExperimentalVMOptions` / `-XX:+UseG1GC` flags from the container ENTRYPOINT — G1 is the JDK 25 default GC and `MaxGCPauseMillis` / `UseStringDeduplication` are non-experimental, so the unlock flag did nothing. Add `--enable-native-access=ALL-UNNAMED` and `--sun-misc-unsafe-memory-access=allow` to silence the JDK 25 startup warnings from jansi's restricted `System.load` and netty's terminally-deprecated `sun.misc.Unsafe` memory access (drop the latter once netty no longer uses Unsafe)
- Pin the docs toolchain to `zensical==0.0.45` and `mkdocs-material==9.7.6` in `.github/workflows/docs.yml` so the published site builds reproducibly; bump deliberately when upgrading the toolchain
- Harden the nginx reverse-proxy example image (`nginx/docker/Dockerfile`): the base image moved from the Debian-based `nginx` to `nginx:1.29-alpine` (clearing a Snyk OS-package CVE while retaining the gRPC module), and a `RUN apk upgrade --no-cache` step pulls the patched Alpine package revisions Snyk flagged — libxml2 `2.13.9-r1`, xz-libs `5.8.3-r0`, and libssl3/libcrypto3 `3.5.7-r0` — from the same Alpine branch at build time
- Run the test suite in CI and upload kover coverage to Codecov on each push and pull request
- Run `detekt` in CI: the lint job now runs `./gradlew lintKotlinMain lintKotlinTest detekt`, so a detekt regression fails the build, matching `make lint` (detekt was a configured quality gate that no CI workflow actually invoked)
- Scope `netty-tcnative` and `jul-to-slf4j` as `runtimeOnly` (neither is referenced at compile time; the native TLS provider and the JUL→SLF4J bridge are still bundled into the fat JARs via `runtimeClasspath`)
- Drop the unused `kotlinx-datetime` dependency (catalog entry, library, and a commented-out usage) — the code never referenced it

### Documentation

- **Kubernetes deployment guide.** A new [Kubernetes page](website/prometheus-proxy/docs/kubernetes.md) on the documentation site explains how to run Prometheus Proxy on Kubernetes, grouped with Docker under a new **Deployment** section in the nav. The guide leads with the deployment topology — the agent runs *inside* each firewalled cluster and opens an outbound gRPC connection to a centrally-reachable proxy, so target clusters never expose an inbound port, while Prometheus scrapes the proxy on its HTTP port. It then walks through `Deployment` / `Service` / `ConfigMap` manifests for both components, the standalone-Deployment and sidecar agent patterns, exposing the gRPC port to remote agents via a `LoadBalancer` (with an HTTP/2-ingress caveat), Prometheus integration through both a plain `scrape_config` and a Prometheus Operator `ServiceMonitor`, mounting TLS certificates from a `Secret`, and wiring Kubernetes liveness/readiness probes to the `/ping` and `/healthcheck` admin endpoints. The manifests are kept in a `check_paths`-validated snippet file so they can't silently drift from the build.
- **Operator-facing documentation expansion.** Five new pages round out the site for day-2 operations: a [Troubleshooting](website/prometheus-proxy/docs/troubleshooting.md) guide that maps the failures the system actually emits (the `unix`-scheme gRPC DNS error, `404`/`503`/`413` scrape outcomes, `timed_out`, `UNAUTHENTICATED: Missing or invalid agent token`, consolidated-mode rejections, and TLS handshake errors) to their cause and fix, grounded in the real log strings and `proxy_scrape_requests` `type` labels; a [Running in Production](website/prometheus-proxy/docs/production.md) page that gathers the security, high-availability, sizing/tuning, logging, and shutdown guidance into one pre-flight checklist; a [Grafana & Alerting](website/prometheus-proxy/docs/grafana.md) page with import steps for the shipped dashboards plus ready-to-use Prometheus alerting rules; an [Example Configs](website/prometheus-proxy/docs/examples.md) page that walks through every `examples/*.conf` (imported as whole-file snippets so they stay in sync); and a [Glossary](website/prometheus-proxy/docs/glossary.md) of the core terms. The new pages are organized under a new **Operations** nav section plus additions to **Overview**, **Configuration**, and **Features**.

### Dependency Updates

| Dependency             | Old           | New              |
|------------------------|---------------|------------------|
| Kotlin                 | 2.3.21        | 2.4.0            |
| Gradle wrapper         | 9.5.0         | 9.5.1            |
| Ktor                   | 3.4.3         | 3.5.0            |
| gRPC                   | 1.80.0        | 1.82.0           |
| Shadow plugin          | 8.3.7         | 9.4.2            |
| detekt                 | 1.23.8        | 2.0.0-alpha.3    |
| Typesafe Config        | 1.4.6         | 1.4.9            |
| BuildConfig plugin     | 6.0.9         | 6.0.10           |
| common-utils           | 2.8.1         | 2.9.1            |
| gradle-plugins         | 1.0.14        | 1.0.15           |
| Logback                | 1.5.32        | 1.5.34           |
| SLF4J                  | 2.0.17        | 2.0.18           |
| kotlin-logging         | 8.0.01        | 8.0.4            |
| Dropwizard metrics     | 4.2.38        | 4.2.39           |
| MockK                  | 1.14.9        | 1.14.11          |
| Testcontainers         | —             | 2.0.5            |

`protobuf` / `protoc` (4.34.1 → 3.25.3) and `netty-tcnative` (2.0.77.Final → 2.0.75.Final) are pinned
**down** to the versions the gRPC 1.82.0 artifacts ship — not the newer releases `make versions` flags —
so the generated protobuf stubs and the native TLS provider stay binary-compatible with grpc-netty-shaded.

---

## 3.1.1

_Released 2026-04-30_

### Highlights

- **Documented public API** — Every `@Parameter` field on `BaseOptions` / `AgentOptions` / `ProxyOptions`, every value of `EnvVars`, the `Agent` and `Proxy` companion entry points, and `EmbeddedAgentInfo` now ship with full KDoc covering resolution precedence (CLI → env → config → default), sentinel values, and validation rules.
- **Reproducible builds** — `BuildConfig.APP_RELEASE_DATE` and `BuildConfig.BUILD_TIME` accept `-PoverrideReleaseDate` / `-PoverrideBuildTime` Gradle properties so CI can produce bit-identical artifacts.
- **Flaky test fixes** — Replaced timing-based probes in `AgentTest` and `AgentHttpServiceTest` with deterministic
  readiness gates, eliminating two long-standing CI flakes.
- **Cleaner build script** — Centralized repositories in `settings.gradle.kts`, dropped the redundant fat-jar rewrap, removed the redundant `java` plugin alias, and aligned `dependsOn` calls on `tasks.named()`.

### New Features

- `-PoverrideReleaseDate` and `-PoverrideBuildTime` properties for reproducible builds

### Bug Fixes

- Fix flaky `AgentTest` "Bug #1" coroutine backpressure test — sample point could land between batches and observe 0
  active coroutines. Replaced the timing-based probe with a deterministic `CompletableDeferred` gate that pins the
  active count at exactly `maxConcurrency`, with Kotest `eventually()` to absorb scheduler jitter on busy CI hosts
- Fix flaky `AgentHttpServiceTest` — the fixed 100 ms post-`server.start` delay was insufficient on busy machines,
  causing "connection refused" failures with `expected:<true> but was:<false>`. Replaced with an active TCP-connect
  probe (20 ms poll, 5 s deadline)

### Build & Tooling

- Centralize repository declarations in `settings.gradle.kts` via `dependencyResolutionManagement(FAIL_ON_PROJECT_REPOS)`; `mavenLocal()` is opt-in with `-PuseMavenLocal=true`
- Replace the `agentJar`/`proxyJar` zipTree-rewrap with two `ShadowJar` tasks (configuration-cache safe; one fewer redundant fat jar on disk)
- Drop the redundant `java` plugin (applied transitively by `kotlin.jvm`)
- Switch `compileKotlin.dependsOn(":generateProto")` to `tasks.named("generateProto")` for type-safe task references
- Mark the internal `Utils` object as `internal`
- Hoist `formatter`, `releaseDate`, and `buildTime` out of the `buildConfig {}` block to top-level `val`s for reuse
  elsewhere in the script
- Centralize test server readiness in a shared `startServerAndGetPort` helper
- Add `check-gpg-env` Makefile target for GPG signing validation
- Fix the date format passed by the `build` and `local-build` Makefile targets to match the `MM/dd/yyyy` pattern parsed
  by `build.gradle.kts`
- Add Claude Code GitHub workflow

### Documentation

- Full KDoc on the public API surface — `BaseOptions`, `AgentOptions`, `ProxyOptions`, `EnvVars`, `Agent.Companion`, `Proxy.Companion`, `EmbeddedAgentInfo` — with resolution precedence, sentinel-value, and validation notes
- Trim `docs/packages.md` to the genuinely-public types so Dokka has no dangling cross-references; internal plumbing (HTTP routing, gRPC services, agent registries, etc.) is documented in source but intentionally omitted from the published site
- Refresh metrics-and-grafana reference and the Zensical website docs

### Dependency Updates

| Dependency     | Old          | New          |
|----------------|--------------|--------------|
| Kotlin         | 2.3.20       | 2.3.21       |
| Gradle wrapper | 9.4.1        | 9.5.0        |
| Ktor           | 3.4.2        | 3.4.3        |
| serialization  | 1.10.0       | 1.11.0       |
| tcnative       | 2.0.74.Final | 2.0.77.Final |
| utils          | 2.7.1        | 2.8.1        |
| gradle-plugins | 1.0.12       | 1.0.14       |
| protobuf       | 0.9.6        | 0.10.0       |
| taskinfo       | 3.0.1        | 3.0.2        |

---

## 3.1.0

### Highlights

- **Maven Central publishing** — Now published as `com.pambrose:prometheus-proxy` on Maven Central. JitPack is no longer used.
- **Documentation site** — Full Zensical-powered documentation site deployed to GitHub Pages with guides, code examples, and architecture diagrams.
- **Metrics overhaul** — New proxy and agent metrics, latency converted from summaries to histograms, rebuilt Grafana dashboards.

### Breaking Changes

- **Maven coordinates changed** from JitPack (`com.github.pambrose.prometheus-proxy`) to Maven Central (`com.pambrose:prometheus-proxy`). Update your `build.gradle.kts` or `pom.xml`.

### New Features

- Zensical documentation site with 13 pages covering architecture, getting started, configuration, security/TLS, Docker, embedded agent, service discovery, monitoring, CLI reference, and advanced topics
- Extract Java/Kotlin code examples into compilable source files so API changes are caught by the compiler
- Add mkdocs-material theme support with grid card layouts, material icons, admonitions, and collapsible details
- Add KDocs nav entry linking to Dokka API docs, plus API Reference section on index page
- Documentation automatically built and deployed to GitHub Pages via CI

### Metrics & Observability

- New proxy counters: `proxy_chunk_validation_failures_total`, `proxy_chunked_transfers_abandoned_total`, `proxy_agent_displacement_total`
- New proxy histogram: `proxy_scrape_response_bytes` (with `path` and `encoding` labels)
- New agent gauges: `agent_client_cache_size`, `agent_scrape_backlog_size`
- Converted proxy and agent latency metrics from summaries to histograms (enables `histogram_quantile` aggregation)
- Rebuilt Grafana dashboards for new metric schema
- Added complete metrics reference with PromQL examples (`docs/metrics-and-grafana.md`)

### Bug Fixes

- Fix flaky `HttpClientCacheTest` by ensuring deterministic LRU eviction order
- Fix scrape response bytes metric to observe correct unzipped size

### Build & Tooling

- Migrate publishing from JitPack to Maven Central using vanniktech maven-publish plugin
- Replace manual `maven-publish` + sources/javadoc JAR tasks with `mavenPublishing` DSL
- Remove JitPack plugin resolution strategy from `settings.gradle.kts`
- Remove `jitpack.yml`
- Add GPG signing for Maven Central (skipped when no key is provided)
- Add `overrideVersion` property support for snapshot publishing
- Use portable bash shebang (`#!/usr/bin/env bash`) in `bin/` scripts
- Extract Docker image version from `build.gradle.kts` in `bin/` scripts
- Remove `.superset` config files and legacy files

### Dependency Updates

| Dependency     | Old    | New    |
|----------------|--------|--------|
| utils          | 2.6.3  | 2.7.1  |
| Kotest         | 6.1.7  | 6.1.10 |
| Ktor           | 3.4.0  | 3.4.2  |
| Logback        | 1.5.31 | 1.5.32 |
| Protoc         | 4.34.0 | 4.34.1 |
| Dropwizard     | 4.2.38 | 4.2.38 |
| gradle-plugins | 1.0.10 | 1.0.12 |
| Dokka          | (new)  | 2.2.0  |
| maven-publish  | (new)  | 0.36.0 |
| Kover          | 0.9.7  | 0.9.8  |

---

## 3.0.3

### Dependency Updates

| Dependency     | Old    | New    |
|----------------|--------|--------|
| Kotlin         | 2.3.10 | 2.3.20 |
| Gradle wrapper | 9.2.0  | 9.4.0  |
| gRPC           | 1.79.0 | 1.80.0 |
| Kotest         | 6.1.3  | 6.1.7  |
| Protoc         | 4.33.5 | 4.34.0 |
| utils          | 2.5.3  | 2.6.3  |
| gradle-plugins | 1.0.8  | 1.0.10 |
| config plugin  | 6.0.7  | 6.0.9  |

### Build & Tooling

- Extract JitPack URLs into reusable Makefile variables (`JITPACK_BUILD_URL`, `JITPACK_API_URL`)
- Enable Gradle configuration caching and daemon
- Use `forEach` instead of `map` in coroutine launches for clarity in `AgentConnectionContextTest`

### Documentation & Cleanup

- Remove outdated GEMINI.md, AGENTS.md, and OpenSpec instructions
- Remove legacy documentation and workflows
- Clean up CLAUDE.md

---

## 3.0.1

### Build & Tooling

- Add homepage link to plugins configuration in build.gradle.kts
- Update dependency management and plugin versions in build.gradle.kts and settings.gradle.kts
- Update .gitignore to include test configuration files

### Documentation

- Add GitHub workflow commands and API documentation section to README

---

## 3.0.0

**Version bump: 2.4.0 → 3.0.0**

---

## Bug Fixes

### Data Integrity & Correctness

- Fix integer overflow in `ChunkedContext.totalByteCount` (Int → Long) that could silently bypass size limits on large
  payloads
- Fix chunk checksum calculation to use actual byte count instead of full buffer size
- Fix `toScrapeResponseHeader` to propagate the actual `srZipped` value (was hardcoded to `true`)
- Fix `applySummary` to propagate the `headerZipped` value from chunked response headers
- Fix `IOException` error code from `NotFound` (404) to `ServiceUnavailable` (503) — semantically correct for
  unreachable targets
- Fix catch-all HTTP exception handler from `NotFound` (404) to `InternalServerError` (500)
- Fix `errorCode()` to walk the exception cause chain for wrapped timeout exceptions
- Fix OpenMetrics `# EOF` marker handling in consolidated responses — intermediate `# EOF` markers are now stripped
- Fix `parseHostPort` to strip brackets from IPv6 addresses in `HostPort` — `[::1]:50051` now yields host `::1` instead
  of `[::1]`

### Concurrency & Resource Management

- Fix TOCTOU race in `AgentContextCleanupService` — agents are now re-checked for staleness before eviction
- Fix negative `scrapeRequestBacklogSize` with atomic CAS-loop decrement clamped at zero
- Fix `ConcurrentModificationException` in `ProxyPathManager.removePathsForAgentId` and `recentReqs` access
- Fix `HttpClientCache.close()` deadlock — coroutine scope cancelled before acquiring mutex
- Fix HTTP client close calls moved outside mutex to avoid blocking cache operations during slow I/O
- Fix idle HTTP clients now closed on eviction (previously only marked for close)
- Fix `AgentHttpService` now properly closed during agent shutdown (resource leak)
- Fix path registration concurrency by moving gRPC calls outside the mutex
- Fix `AgentClientInterceptor` to use the `next` channel parameter instead of bypassing the interceptor chain
- Fix synchronized `agentId` assignment in `AgentClientInterceptor` to prevent race condition
- Fix `ScrapeRequestWrapper.markComplete()` is now idempotent via `AtomicBoolean.compareAndSet`
- Fix `runCatching` replaced with `runCatchingCancellable` throughout to avoid swallowing `CancellationException`
- Fix agent context added after ID validation to prevent orphaned contexts

### Error Handling & Cleanup

- Fix orphaned `ChunkedContext` cleanup on stream failure — associated scrape requests are now explicitly failed
- Fix chunk validation errors now throw `ChunkValidationException` instead of crashing the gRPC stream
- Fix `readRequestsFromProxy` throws `StatusException(NOT_FOUND)` when agent context is missing (was silently no-op)
- Fix `connectAgent`/`connectAgentWithTransportFilterDisabled` throw `StatusException(FAILED_PRECONDITION)` instead of
  `RequestFailureException`
- Fix `sendHeartBeat` re-throws `NOT_FOUND` status to trigger agent reconnection (was zombie state)
- Fix agent invalidation now drains pending scrape requests and unblocks HTTP handlers immediately
- Fix `handleConnectionFailure` re-throws JVM `Error` subclasses instead of retrying in a corrupted state
- Fix stream cleanup for `transportFilterDisabled` mode in `readRequestsFromProxy` finally block

### Security

- Fix credential leak in `HttpClientCache` logs — `ClientKey.toString()` now masks credentials
- Fix password `CharArray` zeroed after use in `SslSettings.getKeyStore`
- Fix `FileInputStream` resource leak in `SslSettings` — now uses try-with-resources
- Fix URL sanitization in agent logs to strip credentials before logging

### Misc

- Fix gzip compression for small responses — enforced `minimumSize(1024)` in `ProxyHttpConfig`
- Fix redundant `response.status()` call in `ProxyUtils.respondWith`
- Fix service discovery and metrics paths now ensure leading `/`
- Fix dynamic parameter handling to correctly set system properties
- Fix `registerPath`/`registerAgent`/`sendHeartBeat` responses only set `reason` field when `valid` is false
- Fix typo: "Overide" → "Override" in config and ConfigVals

---

## New Features

- **Content size limits** — New configurable limits to prevent zip bombs and unbounded memory:
  - `proxy.internal.maxZippedContentSizeMBytes` (default 5 MB)
  - `proxy.internal.maxUnzippedContentSizeMBytes` (default 10 MB)
  - `agent.http.maxContentLengthMBytes` / `AGENT_MAX_CONTENT_LENGTH_MBYTES` (default 10 MB)
- **Unary RPC deadline** — `agent.grpc.unaryDeadlineSecs` / `UNARY_DEADLINE_SECS` (default 30s) prevents unary gRPC
  calls from hanging indefinitely
- **Graceful scrape request failure** — Orphaned scrape requests are failed with proper status on agent disconnect,
  stream termination, chunk validation failure, and proxy shutdown
- **Consolidated/non-consolidated mismatch rejection** — `addPath` now rejects mismatched agent types on the same path
  with a descriptive error
- **Authorization header TLS warning** — One-time warning logged when auth headers are sent over non-TLS connections
- **HTTP request lifecycle** — `cancelCallOnClose = true` cancels HTTP requests when clients disconnect
- **Bounded scrape request channel** — Agent-side channel now has configurable backpressure instead of unlimited
  capacity
- **Outer scrape timeout** — `withTimeout` wrapper in `fetchContent()` as safety net beyond Ktor client timeout
- **Strict env var parsing** — Boolean env vars only accept `"true"`/`"false"`; integer/long env vars throw descriptive
  errors on invalid values
- **"all" log level** — `setLogLevel` now accepts "all" as a valid level
- **Input validation** — `parseHostPort` validates blank strings; `parsePort` validates port ranges
- **TLS config validation** — Requires both certificate and key for TLS; warns on disabled X.509 verification

---

## Refactoring

- `ScrapeResults` fields changed from `var` to `val` (fully immutable construction)
- `ResponseResults` and `ScrapeRequestResponse` converted to immutable data classes
- `updateMsg: String` → `updateMsgs: List<String>` in `ResponseResults`
- `ProxyUtils` response functions now return values instead of mutating a passed-in object
- `AgentContextManager` maps made private with accessor methods and read-only views
- `ScrapeRequestManager.scrapeRequestMap` made private with read-only view
- `ProxyPathManager` changed from `ConcurrentMap` to `HashMap` with explicit `synchronized` blocks
- `AgentPathManager` uses `ConcurrentHashMap` and `Mutex` for thread-safe registration
- `AgentGrpcService` uses `ReentrantLock` for thread-safe shutdown and stub creation
- gRPC metadata constants consolidated into `GrpcConstants`
- Config file moved: `etc/config/config.conf` → `config/config.conf`
- Detekt config moved: `config/detekt/` → `etc/detekt/`
- `SslSettings` return types changed from nullable to non-nullable
- Scrape request queue changed from `Channel` to `ConcurrentLinkedQueue` with notifier
- Scrape request polling loop replaced with event-driven `awaitCompleted()` suspension
- Proto: reserved field 5 in `RegisterAgentRequest`; added `header_zipped` field 8 to `HeaderData`

---

## Dependency Updates

| Dependency     | Old    | New    |
|----------------|--------|--------|
| Kotlin         | 2.2.20 | 2.3.10 |
| Gradle wrapper | 8.x    | 9.2.0  |
| Ktor           | 3.2.3  | 3.4.0  |
| gRPC           | 1.75.0 | 1.79.0 |
| Protoc         | 4.32.0 | 4.33.5 |
| JCommander     | 2.0    | 3.0    |
| Kotest         | 6.0.3  | 6.1.3  |
| Logback        | 1.5.18 | 1.5.31 |
| MockK          | (new)  | 1.14.9 |
| tcnative       | 2.0.73 | 2.0.74 |
| utils          | 2.4.5  | 2.5.3  |
| config plugin  | 5.6.8  | 6.0.7  |
| kotlinter      | 5.2.0  | 5.4.2  |
| kover          | 0.9.1  | 0.9.7  |
| dropwizard     | 4.2.36 | 4.2.38 |
| gengrpc        | 1.4.3  | 1.5.0  |
| serialization  | 1.9.0  | 1.10.0 |
| slf4j          | 2.0.13 | 2.0.17 |
| typesafe       | 1.4.4  | 1.4.5  |

---

## CI/CD

- Added GitHub Actions CI workflow for building the project on push/PR to `master`
- Added GitHub Actions workflow for deploying Dokka API documentation to GitHub Pages
- Removed Travis CI configuration (`.travis.yml`)

---

## Documentation

- Integrated Dokka for HTML API documentation generation (`./gradlew dokkaHtml`)
- Added KDoc documentation across agent, proxy, and common packages
- Added module and package documentation (`docs/packages.md`)
- Added improvements roadmap document (`docs/improvements.md`)

---

## Testing

- ~26,000+ lines of new unit tests added
- Tests reorganized into `io.prometheus.agent/`, `io.prometheus.proxy/`, `io.prometheus.common/`, `io.prometheus.misc/`
- Added MockK for mocking support
- Compiler option `-Xreturn-value-checker=check` enabled

---

## Breaking Changes

### High Impact — Will affect most users monitoring scrape responses

| # | Change                                       | Detail                                                                                                                                                                                                                           |
|---|----------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 1 | **Default scrape failure status: 404 → 503** | `ScrapeResults.srStatusCode` default changed from `NotFound` (404) to `ServiceUnavailable` (503). Any monitoring/alerting keyed on status codes from failed scrapes will see different codes.                                    |
| 2 | **IOException scrape error: 404 → 503**      | When the agent can't reach the scrape target (connection refused, DNS failure, etc.), the status returned to Prometheus changed from 404 to 503.                                                                                 |
| 3 | **Catch-all exception: 404 → 500**           | Unexpected server errors in the proxy now return `InternalServerError` (500) instead of `NotFound` (404).                                                                                                                        |
| 4 | **New HTTP status codes**                    | New responses that didn't exist before: `413 Payload Too Large` (zip bomb), `502 Bad Gateway` (invalid gzip / chunk validation), `503 ServiceUnavailable` (agent disconnected mid-scrape, no agents available, missing results). |

### Medium Impact — Affects users with specific configurations

| #  | Change                                              | Detail                                                                                                                                                                                                                                              |
|----|-----------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 5  | **Content size limits enforced by default**         | Scrape responses >10 MB (agent-side), zipped chunks >5 MB, or unzipped content >10 MB will now be rejected. Users with large metric endpoints must raise `maxContentLengthMBytes`, `maxZippedContentSizeMBytes`, or `maxUnzippedContentSizeMBytes`. |
| 6  | **Unary RPC deadline enforced (30s)**               | gRPC unary calls (register, heartbeat, etc.) now fail after 30 seconds. May affect users with very slow/distant proxy connections. Configurable via `agent.grpc.unaryDeadlineSecs`.                                                                 |
| 7  | **Retry policy: only 5xx**                          | Agent retries now only on server errors (500-599). Previously retried on any non-success status except 404. Users relying on retries for specific 4xx errors will no longer get retries.                                                            |
| 8  | **Strict boolean env vars**                         | `EnvVars.getEnv(Boolean)` now only accepts `"true"` or `"false"` (case-insensitive). Values like `"1"`, `"yes"`, `"TRUE "` (with whitespace) will throw `IllegalArgumentException`.                                                                 |
| 9  | **Consolidated/non-consolidated mismatch rejected** | `addPath` now returns an error when agent types conflict on the same path. Previously silently accepted.                                                                                                                                            |
| 10 | **Compression preference: Deflate → Gzip**          | Gzip priority raised from 1.0 to 10.0. Clients that previously received Deflate-compressed responses will now receive Gzip.                                                                                                                         |
| 11 | **JCommander 2.0 → 3.0**                            | May have CLI parsing behavior changes.                                                                                                                                                                                                              |

### Low Impact — Affects developers / embedded API users

| #  | Change                                                                      | Detail                                                                                                                                                                                                            |
|----|-----------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 12 | **Config file path moved**                                                  | `etc/config/config.conf` → `config/config.conf`. Docker volumes or scripts referencing the old path need updating.                                                                                                |
| 13 | **`GrpcConstants` consolidation**                                           | `META_AGENT_ID_KEY` and `AGENT_ID` moved from `ProxyServerInterceptor`/`ProxyServerTransportFilter` companions to `io.prometheus.common.GrpcConstants`. Compile-time break for code importing from old locations. |
| 14 | **`SslSettings` non-nullable returns**                                      | `getTrustManagerFactory()` and `getSslContext()` now return non-nullable types. Callers that null-checked will get compile errors.                                                                                |
| 15 | **`HttpClientCache.getCacheStats()` is now `suspend`**                      | Requires coroutine context to call.                                                                                                                                                                               |
| 16 | **`AgentConnectionContext.close()` returns `Int`**                          | No longer implements `Closeable`. Returns drained request count.                                                                                                                                                  |
| 17 | **`ScrapeRequestWrapper.scrapeResults` is now nullable**                    | Changed from `nonNullableReference()` delegate to `@Volatile var scrapeResults: ScrapeResults? = null`.                                                                                                           |
| 18 | **`ProxyOptions.proxyHttpPort` renamed to `proxyPort`**                     | CLI flags unchanged, but programmatic access needs updating.                                                                                                                                                      |
| 19 | **`AgentOptions.chunkContentSizeKbs` renamed to `chunkContentSizeBytes`**   | CLI flag (`--chunk`) and config key (`agent.chunkContentSizeKbs`) unchanged, but the internal Kotlin field name changed. Affects embedded agent API users.                                                        |
| 20 | **`ScrapeResults` fields are now immutable (`val`)**                        | All fields changed from `var` to `val`. The `setDebugInfo()` method was removed. `scrapeCounterMsg` changed from `AtomicReference<String>` to plain `val String`.                                                 |
| 21 | **`PathManager.addPath()` return type changed**                             | Returns `String?` (null on success, failure reason on failure) instead of `Unit`.                                                                                                                                 |
| 22 | **`AgentContextManager` and `ScrapeRequestManager` maps made private**      | Access through getter methods and read-only views only.                                                                                                                                                           |
| 23 | **`ScrapeRequestWrapper.suspendUntilComplete` renamed to `awaitCompleted`** | Polling loop replaced with single event-driven suspension.                                                                                                                                                        |
| 24 | **Kotlin 2.3.10 / Gradle 9.2.0**                                            | Users building from source need compatible toolchains.                                                                                                                                                            |
| 25 | **Strict integer/long env var parsing**                                     | `EnvVars.getEnv(Int)` and `getEnv(Long)` now throw `IllegalArgumentException` with descriptive messages for invalid values (previously threw raw `NumberFormatException`).                                        |

