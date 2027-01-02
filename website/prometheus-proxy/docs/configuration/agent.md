---
icon: lucide/cable
---

# Agent Configuration

The agent runs inside the firewall and scrapes local metrics endpoints on behalf of the proxy.

The settings below are keys in the agent's config file. Each section's table gives a key over its command-line option
and environment variable, where it has them, and links the key to its row in the
[CLI Reference](../cli-reference.md#agent-options). A key with neither is set in the config file, or with `-D`.

| Section                                                          | Covers                                                    |
|:-----------------------------------------------------------------|:----------------------------------------------------------|
| [Path Configs](#path-configs)                                    | `agent.pathConfigs`: each path and the URL it scrapes     |
| [Dynamic Target Discovery](#dynamic-target-discovery)            | `agent.discovery`: paths from a watched file, no restart  |
| [Proxy Connection](#proxy-connection)                            | `agent.proxy`: the proxies, and an HTTP proxy on the way  |
| [Agent Authentication](#agent-authentication)                    | `agent.agentToken`: the token the proxy requires          |
| [gRPC Settings](#grpc-settings)                                  | `agent.grpc`: keepalive PINGs and call deadlines          |
| [Transport Filter](#transport-filter)                            | `agent.transportFilterDisabled`, behind a reverse proxy   |
| [HTTP Client Settings](#http-client-settings)                    | `agent.http`: how the agent fetches its targets           |
| [Scraping HTTPS Endpoints](#scraping-https-endpoints)            | A trust store for targets a private CA signed             |
| [Scrape Settings](#scrape-settings)                              | Timeout, retries, chunking, and gzip                      |
| [Metric Filtering](#metric-filtering)                            | `agent.filters`: metric families dropped at the agent     |
| [Consolidated Mode](#consolidated-mode)                          | `agent.consolidated`: several agents serving one path     |
| [Agent Naming](#agent-naming)                                    | `agent.name`, as logs and metrics show the agent          |
| [Admin Endpoints](#admin-endpoints)                              | `agent.admin`: ping, health check, and debug endpoints    |
| [Dashboard](#dashboard)                                          | `agent.dashboard`: its direct and relayed dashboards      |
| [Metrics](#metrics)                                              | `agent.metrics`: the agent's own metrics                  |
| [Internal Settings](#internal-settings)                          | `agent.internal`: reconnects, retries, and heartbeats     |
| [Log Level](#log-level)                                          | `agent.logLevel`                                          |
| [Full Example](#full-example), [Full Reference](#full-reference) | A starting point, and every setting with its default      |

## Path Configs

The `pathConfigs` array defines which metrics endpoints the agent exposes through the proxy. Two entries for the
same path, with or without a leading `/`, fail the agent's startup, since the second would replace the first's URL.
[Path rules](#path-rules) below covers what else a path may and may not be.

### Basic Configuration

```hocon
--8<-- "ConfigExamples.txt:path-config-basic"
```

### Multiple Endpoints

Each endpoint gets a separate path on the proxy:

```hocon
--8<-- "ConfigExamples.txt:path-config-multi"
```

Prometheus scrapes each path as a separate job:

```yaml
--8<-- "PrometheusConfigs.txt:multi-target-scrape"
```

### With Labels

Labels are included in service discovery responses and can be used for filtering:

```hocon
--8<-- "ConfigExamples.txt:path-config-with-labels"
```

Each path config entry has these fields:

| Field    | Required | Description                                                   |
|:---------|:---------|:--------------------------------------------------------------|
| `name`   | Yes      | Human-readable endpoint name (for logs and debugging)         |
| `path`   | Yes      | Single URL segment on the proxy that Prometheus scrapes (no embedded `/`, not blank; no whitespace, control characters, `?`, or `#`) |
| `url`    | Yes      | Actual metrics endpoint the agent fetches from                |
| `labels` | No       | JSON string of labels for service discovery (default: `"{}"`); keys starting with `__` are dropped |

A `url` can hold a login, as `http://user:password@host/metrics`, each part
[percent-encoded](../security/index.md#credentials-in-urls).

### Path Rules

A path is one segment of plain characters:

- **One URL segment.** A `path` must not contain an embedded `/`, nor a second leading one, as `//app_metrics` has.
  The proxy serves each registered path at `/<path>` (a one-segment route), so a multi-segment value like
  `app/metrics` could never be scraped: the agent refuses a `pathConfigs` entry with one at startup, naming it, and
  skips a discovery entry with one, and the proxy refuses such a path at registration. Use `app_metrics` instead. A
  `\`, and a `/` or `\` percent-encoded (`%2f`, `%5c`), are refused the same way, since a server that decodes or
  normalizes the path takes each as a slash.
- **No whitespace, control character, `?`, or `#`.** No scrape's request path can carry one, so Prometheus could never
  reach such a path. The agent refuses a `pathConfigs` entry with one at startup, naming it, and the proxy refuses such
  a path at registration.
- **No invisible formatting character.** One such as U+202E, which shows the text after it reversed, could make a path
  read as another in the logs and on the dashboards, so it's refused as whitespace is. Every other character is
  allowed, including `.`, `-`, `~`, and `:`.
- **Not `.` or `..`.** With a `proxy.service.discovery.targetPrefix` URL that has a path, such as `https://host/prom`,
  service discovery advertises each path after it, and a server or reverse proxy on the way resolves `/prom/..` to
  another path of that host, which Prometheus would scrape, with the job's credentials. So the agent and the proxy
  refuse a dot segment, its dots percent-encoded (`%2e`) or not, as they refuse a multi-segment path, and one followed
  by `;` parameters, as `..;x` is, which a server such as Tomcat drops before it resolves the segment.
- **Not a path the proxy answers itself.** The proxy refuses `favicon.ico`, and `proxy.service.discovery.path` or
  `proxy.internal.blitz.path` while that feature is on.
- **Not blank.** An entry whose `path` is blank or just `/`, or whose `url` is blank, is skipped at startup, with a
  warning naming it, and the agent's other paths still register: the proxy answers a blank path with a 404, so such an
  entry could only ever be a dead registration.

!!! note "A path a client percent-encodes"

    Prometheus percent-encodes some characters of a scrape's path, such as a non-ASCII letter, `%`,
    `!`, and `*`, so the proxy looks a scrape's path up as the client sends it and, when no path has
    that spelling, with its percent-escapes decoded once: a `path` of `métriques` is scraped at
    `/m%C3%A9triques`. Service discovery advertises each path as it registered, and Prometheus
    encodes it as it scrapes. A `path` and its own encoded spelling, such as `métriques` and
    `m%C3%A9triques`, collide: Prometheus asks for the first at `/m%C3%A9triques`, the second's own
    spelling, so the second answers both and the first is never scraped. Give a path one spelling. A
    `path` of ASCII letters, digits, `_`, `.`, `-`, and `~` is never encoded by anyone.

## Dynamic Target Discovery

Dynamic target discovery is the agent's side of discovery: the *agent* picks up changes to the targets it scrapes,
behind the firewall. The proxy's side is [Prometheus Service Discovery](../service-discovery.md), an endpoint where
*Prometheus* finds the paths the agents register.

By default `pathConfigs` is read once at startup, so adding or removing a target means editing the
config and restarting the agent. Enable dynamic discovery to have the agent reconcile its registered
paths against a **watched file** at runtime, with no restart, while paths that didn't change keep scraping:

```hocon
agent {
  discovery {
    enabled = true
    file.path = "/etc/prometheus-proxy/targets.conf"  // A list of paths
    reconcileIntervalSecs = 30                        // Poll, and resync
  }
}
```

The discovery file holds a `paths` list of the same `{ name, path, url, labels }` entries as
`pathConfigs`:

```hocon
paths = [
  { name = "app1", path = "app1_metrics", url = "http://app1:9090/metrics" }
  { name = "app2", path = "app2_metrics", url = "http://app2:9090/metrics" }
]
```

Every interval the agent registers newly-listed paths, unregisters removed ones, and re-registers a
path whose URL or labels changed.

Because the file is a plain list, it can be **generated** rather than hand-maintained: by a Kubernetes
`ConfigMap` mounted into the agent pod, as a directory, since Kubernetes never updates a `subPath` mount in a
running pod (see [the Kubernetes walkthrough](../kubernetes.md#updating-targets-without-restarting-the-agent)), an
Ansible template, or a cron job querying a service registry. Automation then needs permission only to
write a file, never to restart the agent, and the churning target list stays separate from the stable
config holding ports, TLS, and the proxy address. The file gives its writer nothing more of the agent: an `include`
fails the read, and a `${...}` substitution resolves only against the file's own values, never an environment
variable, so the file can't pull in the agent's config or its token.

Have a script write another file beside this one and then rename it, so the agent never reads a file that's only
partly written:

```bash
list-targets > /etc/prometheus-proxy/targets.conf.new &&  # Your script
  mv /etc/prometheus-proxy/targets.conf.new /etc/prometheus-proxy/targets.conf
```

In a container, mount the file's directory for that, since a mount of the file alone keeps the one it had. To remove
every discovered path, write `paths = []`: an empty file counts as a failed read, and removes none. Write a `"` in a
URL's password as `\"`: left as it is, it ends the URL early, so the file can't be parsed, and the agent's warning can
quote a part of the password.

A fully annotated version of this file ships as
[`examples/discovery-targets.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/examples/discovery-targets.conf),
shown whole on the [Example Configs](../examples.md) page. Its comments cover which fields are required and which have
defaults, the single-segment `path` rule, HOCON substitutions, and how `paths = []` differs from an empty file.

| Situation                                        | Behavior                                                                                                                                                                                                                                                                                                  |
|:-------------------------------------------------|:----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Path in both `pathConfigs` and the file          | Static wins; the discovered entry is skipped (logged)                                                                                                                                                                                                                                                     |
| File missing / unreadable / malformed            | Keeps the last-known-good set (a read failure drops nothing), and registers it again after a reconnect                                                                                                                                                                                                    |
| An `include`, or an environment `${VAR}`         | Fails the read, as a malformed file does, naming the include's kind but never what it names                                                                                                                                                                                                               |
| No `paths` key, as in an empty file              | Fails the read, as a malformed file does, so a file that's being written, or whose key is mistyped, drops nothing                                                                                                                                                                                         |
| `paths = []`                                     | Removes all discovered paths                                                                                                                                                                                                                                                                              |
| A read that takes over 10 seconds                | Counts as a failed read, without keeping the agent from reconnecting or stopping, as when a network mount doesn't answer. Its paths are used once it ends, and the next read gets twice the time it took, up to a minute                                                                                  |
| Entry with a blank `path` (or just `/`) or `url` | Skipped when the file is read, reported once until the set of skipped entries changes; the file's other entries still apply                                                                                                                                                                               |
| Entry whose `path` has more than one segment     | Skipped the same way, whether `app/metrics` or `//app_metrics`, whose first segment is empty                                                                                                                                                                                                              |
| Seeing what discovery did                        | The agent's `/debug` page lists the discovered paths it registered and the entries it skipped                                                                                                                                                                                                             |
| `pathConfigs` empty                              | Every path comes from the file                                                                                                                                                                                                                                                                            |
| Proxy rejects a discovered path                  | Logged once. A rejection that can clear is retried with a backoff: on the next poll, then after one `reconcileIntervalSecs`, then after waits that double up to `agent.internal.rejectedPathRetryMaxSecs` (5 min), or at once when the proxy says no agent holds the path. Any other rejection is tried again only when the entry changes or the agent reconnects |

The agent's `agent_discovery_skipped_entries` gauge counts the entries the last read skipped
([Agent Metrics](../monitoring.md#agent-metrics)), and the `AgentDiscoverySkippedEntries` alert in the project's
[alerting rules](../grafana.md#alerting-rules) warns once one has stayed 5 minutes.

??? info "Polling, not file-watching"

    Discovery polls the file on the interval rather than relying on OS file-change events, which are
    unreliable under Kubernetes ConfigMap updates (symlink swaps) and some bind mounts. The interval
    doubles as a full-resync safety net.

!!! note "Config-file only"

    `discovery.file.path` points at a list, so, like `pathConfigs`, it has no command-line option or
    environment variable. The scalar `enabled`, `file.path`, and `reconcileIntervalSecs` can also be set
    with `-D` overrides.

On the proxy's [dashboard](../web-dashboard.md#the-paths-layout), each path is tagged `cfg` (static)
or `disc` (discovered), so when a target is unexpectedly present or absent you can tell at a glance
whether a human or the automation registered it.

The [Basics Demo](../basics-demo.md#new-services-appear-without-a-restart) adds services to an agent's discovery file
and takes them out again, and the [Kubernetes Demo](../kubernetes-demo.md#annotate-a-service-and-prometheus-scrapes-it)
writes the file from annotated Services.

## Proxy Connection

```hocon
agent {
  proxy {
    hostname = "proxy-host.example.com"   // Proxy hostname
    port = 50051                          // Proxy gRPC port
  }
}
```

| Setting / CLI Option / Env Var                                                                          | Default     | Description                                                            |
|:--------------------------------------------------------------------------------------------------------|:------------|:-----------------------------------------------------------------------|
| [`agent.proxy.hostname`](../cli-reference.md#agent.proxy.hostname)<br>`--proxy, -p`<br>`PROXY_HOSTNAME` | "localhost" | The proxy's host, or `host:port`, used when `endpoints` is empty. `--proxy` and `PROXY_HOSTNAME` also take a comma-separated list, and replace `endpoints` ([below](#proxy-failover)) |
| `agent.proxy.port`                                                                                      | 50051       | The proxy's port, and the port of an `endpoints` entry that names none |
| `agent.proxy.endpoints`                                                                                 | []          | Proxies to fail over between, in order ([below](#proxy-failover))      |
| `agent.proxy.httpProxy`                                                                                 | ""          | An HTTP proxy to go out through, as `http://[user:password@]host:port`; empty uses `HTTPS_PROXY` ([below](#going-out-through-an-http-proxy)) |

Or on the command line:

```bash
java -jar prometheus-agent.jar \
  --proxy proxy-host.example.com:50051 --config agent.conf
```

Write the proxy's address as its host, or its host and port. The agent refuses to start with anything after those, such
as a `/`. It drops an `http://` or `https://` in front, which turns no TLS on, and a login, which it warns of. The host
can be a name with an underscore, such as `prom_proxy`, as a Compose service or a container can have, but for TLS the
agent then needs [another name to check the certificate for](../security/tls.md#override-authority).

### Going Out through an HTTP Proxy

On a network whose only way out is an HTTP proxy, such as Squid, the agent asks it for a tunnel to the Prometheus Proxy
(HTTP `CONNECT`) and runs its connection, TLS included, through that. It follows `HTTPS_PROXY` and `NO_PROXY`, the
variables other programs on the machine use, so an agent where they're set needs nothing more:

```bash
export HTTPS_PROXY=http://squid.corp.example:3128
java -jar prometheus-agent.jar --proxy proxy-host.example.com:443 --config agent.conf
```

To name the HTTP proxy for the agent alone, set it in the agent's config. It takes precedence over `HTTPS_PROXY`, and
applies to every endpoint, whatever `NO_PROXY` says:

```hocon
agent {
  proxy {
    hostname = "proxy-host.example.com"
    port = 443
    httpProxy = "http://squid.corp.example:3128"
  }
}
```

- **Login.** Put it in the URL, `http://user:password@squid.corp.example:3128`, percent-encoding any `%`, `:`, or `@`
  in it (`p@ss` is `p%40ss`). It's sent as Basic auth, the only kind the agent has, and never logged. A `-D` argument
  shows in the machine's process list, so give it in the variable or the config file.
- **The proxy's port.** Many HTTP proxies tunnel to port 443 alone, as Squid's own config does, and refuse 50051 with a
  403. Serve the agent port on 443 (`--agent_port 443` on the proxy), or have the HTTP proxy allow 50051.
- **Several addresses.** When the HTTP proxy's name has more than one, the agent tries each in turn until one gets it
  through, as it does the addresses of a proxy it dials directly.
- **`HTTPS_PROXY`** is read in capitals or lower case, for plaintext and TLS connections alike. `HTTP_PROXY` and
  `ALL_PROXY` aren't read. In a container, [Docker may set it](../docker.md#dockers-http-proxy).
- **`NO_PROXY`** lists what to reach directly, separated by commas, spaces, or line breaks: `example.com` with its
  subdomains, `.example.com` for the subdomains alone, an IP address, a CIDR range, or `*`, each with a `:port` or
  without. `localhost` and the loopback addresses are always reached directly.
- **Only the agent's connection to the proxy** goes through it. The agent scrapes its targets directly.
- **It must be an `http://` URL.** The agent can't reach an HTTP proxy over TLS, or use a SOCKS one: it refuses to start
  with one in `httpProxy`, and ignores one in `HTTPS_PROXY`, with a warning.

As it starts, the agent logs the HTTP proxy it uses and which setting named it, as
`httpProxy: squid.corp.example:3128 (HTTPS_PROXY)`, or `(none)`. When it can't connect,
[Troubleshooting](../troubleshooting.md#through-an-http-proxy) says what each error means.

??? note "The JVM's own proxy options, and agents through 4.11.0"

    `-Dhttps.proxyHost` and `-Dhttps.proxyPort`, given to `java` or in `JAVA_TOOL_OPTIONS`, work in every release, and
    are the only way through 4.11.0, which reads neither `HTTPS_PROXY` nor `httpProxy`:

    ```bash
    java -Dhttps.proxyHost=squid.corp.example -Dhttps.proxyPort=3128 \
      -jar prometheus-agent.jar --proxy proxy-host.example.com:443 --config agent.conf
    ```

    They apply to the agent's scrapes of its HTTPS targets too, but for the hosts `-Dhttp.nonProxyHosts` lists. For such
    a target given by its IP address, each scrape waits for the address's reverse DNS lookup, so give it a host name if
    your DNS server doesn't answer those.

    They can't give a login, and only the first address of the HTTP proxy's name is tried. With them set, the agent
    leaves `HTTPS_PROXY` alone, and `httpProxy` still takes precedence. The agent doesn't log them. gRPC no longer reads
    `GRPC_PROXY_EXP`, which older agents took.

### Proxy Failover

For redundancy, give the agent an ordered list of proxy endpoints instead of a single hostname. It
uses the first that accepts it, and moves to the next on a failed connect or when a proxy rejects its
registration (or, with `agent.discovery.enabled` off, every one of its static paths, for a cause that
can't clear); when a registered connection drops it returns to the head of the list, so a recovered
primary is picked up on the next reconnect. Only one connection is active at a time. With discovery
on, a proxy that refuses every static path keeps the agent, which registers its discovered paths there.

```hocon
agent {
  proxy {
    port = 50051                    // For an entry that names no port
    endpoints = [
      "proxy-a.example.com:50051",  // Tried first
      "proxy-b.example.com:50051"   // Used when proxy-a is unreachable
    ]
  }
}
```

`--proxy` and `PROXY_HOSTNAME` accept the same list as a comma-separated value, and either one
**replaces** `endpoints` entirely rather than adding to it:

```bash
java -jar prometheus-agent.jar \
  --proxy proxy-a.example.com:50051,proxy-b.example.com:50051
```

A single value behaves exactly as it always has, so existing configurations need no change. `hostname`
is used only when `endpoints` is empty; the two are never merged. An unparseable entry fails at
startup rather than surfacing later as a connection error.

!!! warning "All endpoints share one TLS configuration"

    The agent builds one TLS context and one authority override for the whole list, so its trust
    collection must hold every proxy's CA, and an `overrideAuthority` must be a name every proxy's
    certificate carries. Otherwise the agent starts, and its handshake with that proxy fails
    ([TLS Handshake Failures](../troubleshooting.md#tls-handshake-failures)).

See [High Availability](../production.md#high-availability) for the Prometheus side: in particular, scrape an HA pair
with `static_config`, never `http_sd_config`.

The [Network Demo](../network-demo.md#the-primary-proxy-stops-and-the-agents-fail-over-to-the-standby) fails two agents
over to a standby proxy when the primary stops, and again
[when a link goes silent](../network-demo.md#a-link-goes-silent-the-agent-detects-it-and-fails-over). The
[Rust Demo](../rust-demo.md#the-proxy-goes-down) shows it with agents embedded in programs, and how they go back.

## Agent Authentication

If the proxy requires a [pre-shared agent token](../security/index.md#agent-authentication-pre-shared-token), set the
matching value on the agent. It is presented as a gRPC metadata header on every call, which the agent's own log lines
never show, but gRPC's do at DEBUG ([Logging](../production.md#logging)). `--agent_token` overrides `AGENT_TOKEN`, which
overrides `agent.agentToken`; empty, the default, sends no token. A line break at its end, as a token read from a file
has, is dropped, and a character a gRPC header can't carry fails startup
([What a Token Can Hold](../security/index.md#what-a-token-can-hold)).

```hocon
agent {
  agentToken = "shared-secret"   // Must match the proxy's proxy.agentToken
}
```

## gRPC Settings

Configure the agent's gRPC connection to the proxy:

```hocon
agent {
  grpc {
    keepAliveTimeSecs = -1        // -1 leaves gRPC's default: no PINGs
    keepAliveTimeoutSecs = 20
    keepAliveWithoutCalls = false
    unaryDeadlineSecs = 30
  }
}
```

| Setting / CLI Option / Env Var                                                                                                                         | Default | Description                                                                                                 |
|:-------------------------------------------------------------------------------------------------------------------------------------------------------|:--------|:------------------------------------------------------------------------------------------------------------|
| [`agent.grpc.keepAliveTimeSecs`](../cli-reference.md#agent.grpc.keepAliveTimeSecs)<br>`--keepalive_time_secs`<br>`KEEPALIVE_TIME_SECS`                 | INT_MAX | Seconds the connection goes quiet before the agent sends a PING                                             |
| [`agent.grpc.keepAliveTimeoutSecs`](../cli-reference.md#agent.grpc.keepAliveTimeoutSecs)<br>`--keepalive_timeout_secs`<br>`KEEPALIVE_TIMEOUT_SECS`     | 20      | Seconds the agent waits for a PING's acknowledgment before closing the connection                           |
| [`agent.grpc.keepAliveWithoutCalls`](../cli-reference.md#agent.grpc.keepAliveWithoutCalls)<br>`--keepalive_without_calls`<br>`KEEPALIVE_WITHOUT_CALLS` | false   | Send PINGs while no call is open                                                                            |
| [`agent.grpc.unaryDeadlineSecs`](../cli-reference.md#agent.grpc.unaryDeadlineSecs)<br>`--unary_deadline_secs`<br>`UNARY_DEADLINE_SECS`                 | 30      | Seconds a single call to the proxy, such as a connect or a path's registration, may take; streams have none |

A keepalive setting of `-1`, which the config file has unless you set it, leaves gRPC's default, the one the table
gives. `INT_MAX` means the agent sends no PINGs. The proxy closes a connection whose PINGs come more often than its
`proxy.grpc.permitKeepAliveTimeSecs`, 300 seconds by default, or that sends one while no call is open, unless its
`proxy.grpc.permitKeepAliveWithoutCalls` is on, so set the agent's to match (see [gRPC Service](proxy.md#grpc-service)
and [gRPC Keepalive Tuning](../advanced.md#grpc-keepalive-tuning)).

`unaryDeadlineSecs` also sets how long the agent waits for a proxy whose host is gone, rather than refusing connections,
before it tries again, or tries its next endpoint ([Proxy Failover](#proxy-failover)): a third of it for each address of
the host's name, 10 seconds at most and 1 at least. A host that takes the connection and then says nothing holds a
plaintext agent for all of it, and one with no other endpoint for two tries, or for as long as two take, a minute at
most, if its earlier tries failed at once. Then it makes a new connection. If the name has another address where a proxy
answers, a standalone agent connects there instead: it tries the next address after 250 ms (gRPC's Happy Eyeballs). An
app that embeds an agent has that off; `GRPC_PF_USE_HAPPY_EYEBALLS`, in the environment or as a system property, sets it
either way.

A heartbeat's deadline is the shorter of `unaryDeadlineSecs` and `agent.internal.heartbeatMaxInactivitySecs`
([Internal Settings](#internal-settings)).

## Transport Filter

Behind a reverse proxy that handles HTTP/2 itself, such as nginx, Envoy, or a service mesh's sidecars, disable the
transport filter on each agent and on the proxy, since the proxy refuses an agent whose setting doesn't match the
proxy's (see [Transport Filter](proxy.md#transport-filter) and
[nginx Reverse Proxy](../advanced.md#nginx-reverse-proxy)):

```hocon
agent.transportFilterDisabled = true
```

| Setting / CLI Option / Env Var                                                                                                                       | Default | Description                                         |
|:-----------------------------------------------------------------------------------------------------------------------------------------------------|:--------|:----------------------------------------------------|
| [`agent.transportFilterDisabled`](../cli-reference.md#agent.transportFilterDisabled)<br>`--tf-disabled, --tf_disabled`<br>`TRANSPORT_FILTER_DISABLED` | false   | Disable the transport filter, as the proxy has done |

## HTTP Client Settings

Configure how the agent makes HTTP requests to scrape endpoints:

```hocon
--8<-- "ConfigExamples.txt:agent-http-config"
```

| Setting / CLI Option / Env Var                                                                                                                                      | Default | Description                                                                             |
|:--------------------------------------------------------------------------------------------------------------------------------------------------------------------|:--------|:----------------------------------------------------------------------------------------|
| [`agent.http.maxConcurrentClients`](../cli-reference.md#agent.http.maxConcurrentClients)<br>`--max_concurrent_clients`<br>`MAX_CONCURRENT_CLIENTS`                  | 1       | Scrapes the agent runs at once                                                          |
| [`agent.http.clientTimeoutSecs`](../cli-reference.md#agent.http.clientTimeoutSecs)<br>`--client_timeout_secs`<br>`CLIENT_TIMEOUT_SECS`                              | 90      | Deprecated, has no effect: a scrape's timeout is `agent.scrapeTimeoutSecs`              |
| [`agent.http.maxContentLengthMBytes`](../cli-reference.md#agent.http.maxContentLengthMBytes)<br>`--max_content_length_mbytes`                                       | 10      | Largest scrape response, in megabytes                                                   |
| [`agent.http.enableTrustAllX509Certificates`](../cli-reference.md#agent.http.enableTrustAllX509Certificates)<br>`--trust_all_x509`<br>`TRUST_ALL_X509_CERTIFICATES` | false   | Trust any certificate chain on HTTPS targets, for development only                      |
| [`agent.http.trustStorePath`](../cli-reference.md#agent.http.trustStorePath)<br>`--https_truststore`<br>`HTTPS_TRUST_STORE_PATH`                                    | ""      | A JKS or PKCS12 trust store for HTTPS targets a private CA signed; empty uses the JDK's |
| [`agent.http.trustStorePassword`](../cli-reference.md#agent.http.trustStorePassword)<br>`--https_truststore_password`<br>`HTTPS_TRUST_STORE_PASSWORD`               | ""      | The trust store's password                                                              |

When a target's name has several addresses, the agent tries the next one when one takes no connection, as Prometheus
does. So `http://localhost:8000` reaches an app that listens on `::1` alone. Together, the addresses have 5 seconds to
connect, as a name's only address does. Once an address has taken the connection, a failure there fails the scrape.

Each scrape starts with the first address. Once that one's host is gone, so that it never answers, the next scrapes
start with the address that did, until it fails, or until its HTTP client is replaced (`maxAgeMins`, below).

### HTTP Client Cache

The agent caches HTTP clients, one for each login in its targets' URLs, if any, with separate ones for HTTPS targets
given by an IPv4 address, and for each given by an IPv6 address, or by an IPv4 address behind an HTTP proxy of the
JVM's. Configure cache behavior:

```hocon
--8<-- "ConfigExamples.txt:agent-cache-config"
```

| Setting / CLI Option / Env Var                                                                                                                                                            | Default | Description                      |
|:------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|:--------|:---------------------------------|
| [`agent.http.clientCache.maxSize`](../cli-reference.md#agent.http.clientCache.maxSize)<br>`--max_cache_size`<br>`MAX_CLIENT_CACHE_SIZE`                                                   | 100     | HTTP clients kept                |
| [`agent.http.clientCache.maxAgeMins`](../cli-reference.md#agent.http.clientCache.maxAgeMins)<br>`--max_cache_age_mins`<br>`MAX_CLIENT_CACHE_AGE_MINS`                                     | 30      | Minutes a client is kept         |
| [`agent.http.clientCache.maxIdleMins`](../cli-reference.md#agent.http.clientCache.maxIdleMins)<br>`--max_cache_idle_mins`<br>`MAX_CLIENT_CACHE_IDLE_MINS`                                 | 10      | Minutes an unused client is kept |
| [`agent.http.clientCache.cleanupIntervalMins`](../cli-reference.md#agent.http.clientCache.cleanupIntervalMins)<br>`--cache_cleanup_interval_mins`<br>`CLIENT_CACHE_CLEANUP_INTERVAL_MINS` | 5       | Minutes between cleanups         |

## Scraping HTTPS Endpoints

For HTTPS scrape targets signed by a private or internal CA, point the agent at a trust store that
contains that CA (`--https_truststore` / `HTTPS_TRUST_STORE_PATH` / `agent.http.trustStorePath`, with
the matching `*_password`) so certificates are still validated. An empty path uses the JDK default
trust store, and `--trust_all_x509`, which trusts any certificate chain, takes precedence. The trust store is
loaded as the agent starts, so a missing file or a wrong password fails the agent's startup with an error naming
`agent.http.trustStorePath`, rather than every scrape.

A target's certificate must name the host in its URL, a host name or an IP address, in its `subjectAltName`:
[What a Target's Certificate Must Name](../security/index.md#what-a-targets-certificate-must-name) has the `openssl` and
`keytool` commands. The agent has no client certificate to show a target that asks for one, and of a Prometheus job's
login and `http_headers`, only `Authorization` reaches the target. See
[Targets That Ask for a Client Certificate](../security/index.md#targets-that-ask-for-a-client-certificate) and
[Auth Header Forwarding](../security/index.md#auth-header-forwarding) for what to do instead.

## Scrape Settings

```hocon
--8<-- "ConfigExamples.txt:agent-scrape-config"
```

| Setting / CLI Option / Env Var                                                                                        | Default | Description                                                                                                                                                                               |
|:----------------------------------------------------------------------------------------------------------------------|:--------|:------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| [`agent.scrapeTimeoutSecs`](../cli-reference.md#agent.scrapeTimeoutSecs)<br>`--timeout`<br>`SCRAPE_TIMEOUT_SECS`      | 15      | Total time allowed for a scrape including retries; a shorter Prometheus scrape timeout wins, less the scrape's wait for its turn, and up to half a second on a [consolidated](../advanced.md#consolidated-mode) path. The agent sends whichever applies to the target in `X-Prometheus-Scrape-Timeout-Seconds` |
| [`agent.scrapeMaxRetries`](../cli-reference.md#agent.scrapeMaxRetries)<br>`--max_retries`<br>`SCRAPE_MAX_RETRIES`     | 0       | Maximum retries; 0 disables retries                                                                                                                                                       |
| [`agent.chunkContentSizeKbs`](../cli-reference.md#agent.chunkContentSizeKbs)<br>`--chunk`<br>`CHUNK_CONTENT_SIZE_KBS` | 32      | Gzipped result chunked at this size; at most 4032                                                                                                                                         |
| [`agent.minGzipSizeBytes`](../cli-reference.md#agent.minGzipSizeBytes)<br>`--gzip`<br>`MIN_GZIP_SIZE_BYTES`           | 512     | Gzip-compressed above this; at most 4128768                                                                                                                                               |

### Native Histograms

Prometheus reads native histograms only in its protobuf format. The agent and the proxy carry that format from releases
after 4.11.0, with nothing to set on either, so a scrape job that asks for protobuf gets what it would from the target
directly. From Prometheus 3.8, `scrape_native_histograms: true` has a job ask for it:

```yaml
scrape_configs:
  - job_name: "api"
    metrics_path: "/api_metrics"
    scrape_native_histograms: true
    # Keeps the classic _bucket series of a histogram that has both forms
    always_scrape_classic_histograms: true
    static_configs:
      - targets: ["proxy.example.org:8080"]
```

Other settings have Prometheus ask for protobuf too. When a histogram has both forms, as the Prometheus Java client's do
by default, the setting and the release decide which of them Prometheus stores:

| Prometheus setting                                                 | Prometheus 3.8 and later    | Earlier releases                       |
|:-------------------------------------------------------------------|:----------------------------|:---------------------------------------|
| `scrape_native_histograms: true`, on the job or under `global`     | Native                      | No such setting                        |
| `--enable-feature=native-histograms`, for every job                | Native in 3.8, then ignored | Native                                 |
| `PrometheusProto` in `scrape_protocols`                            | Classic                     | Neither; before 2.53, the scrape fails |
| `--enable-feature=created-timestamp-zero-ingestion`, for every job | Classic                     | Neither; before 2.53, the scrape fails |
| `--enable-feature=st-storage`, for every job                       | Classic                     | No such setting                        |

To check a job on Prometheus 2.49 or later, find it on its Status → Configuration page: the job asks for protobuf if its
`scrape_protocols` there names `PrometheusProto`.

**To store the classic form as well,** its `_bucket`, `_sum`, and `_count` series, set
`always_scrape_classic_histograms: true` on the job, or, on Prometheus 2.x, from 2.45,
`scrape_classic_histograms: true`. Leave it out once no query, rule, alert, or dashboard reads those series.

**That setting does nothing for a histogram with only a native form,** as Go's client makes when it's given a
`NativeHistogramBucketFactor` and no `Buckets`, and the Java client with `nativeOnly()`. Such a histogram has `_sum` and
`_count` series in text, but not where the table says Native or Neither, so
[keep the job on text](#keep-a-job-on-text) while anything reads them.

**Some names and labels come another way in protobuf.** Prometheus 3.4 and later ask for it without saying how to write
names, so a Go target writes underscores for the dots in them: `http.server.duration` becomes `http_server_duration`,
in every kind of metric and in label names. The Prometheus Java client keeps the dots. On Prometheus 2.x, whole numbers
in `le` and `quantile` labels change if the target doesn't serve OpenMetrics, as Go's `promhttp.Handler()` doesn't:
`le="1"` becomes `le="1.0"`, and `go_gc_duration_seconds{quantile="1"}` becomes `{quantile="1.0"}`. The `_created`
series a target can give in OpenMetrics aren't stored.

<span id="keep-a-job-on-text"></span>**To leave native histograms off a job,** name only text formats in its
`scrape_protocols`. It then asks for text, whatever else is set, and stores what it did through 4.11.0:

```yaml
# On Prometheus 2.x, from 2.49, leave out PrometheusText1.0.0
scrape_protocols: [OpenMetricsText1.0.0, OpenMetricsText0.0.1, PrometheusText1.0.0, PrometheusText0.0.4]
```

- If the job has a `scrape_protocols` list already, or takes one from `global`, give it that list without
  `PrometheusProto` instead, or `[PrometheusText0.0.4]` if that leaves nothing. Another list can change the format the
  target answers in, and with it some names and labels.
- Before Prometheus 2.49, which has no `scrape_protocols`, run Prometheus without `--enable-feature=native-histograms`,
  which leaves native histograms off every job.

The agent asks a target for text, whatever the job asks for, so Prometheus gets classic histograms, when:

- The path is [consolidated](../advanced.md#consolidated-mode), since its agents have to answer in one format.
- The agent or the proxy is 4.11.0 or older.

A path with a [metric filter](#metric-filtering) gives the native histograms its filter keeps, and a path the agent
serves in-process, from a [`PrometheusRegistry`](../embedded-agent.md), those the app records in it.

## Metric Filtering

The agent-to-proxy hop is usually the expensive one, over a WAN link, metered egress, or a constrained
tunnel, yet filtering with Prometheus `metric_relabel_configs` discards data only *after* it has
crossed it. Filtering at the agent drops unwanted metric families before they are sent, and it runs
before the payload is gzipped and chunked, so the saving composes with `chunkContentSizeKbs` and
`minGzipSizeBytes` above. Filters are declared in a top-level `agent.filters` list, keyed by `path`
rather than nested inside `pathConfigs`:

```hocon
--8<-- "examples/agent-filters.conf"
```

| Field                | Required | Description                                                                         |
|:---------------------|:---------|:------------------------------------------------------------------------------------|
| `path`               | Yes      | The `pathConfigs` (or discovered) path this filter applies to                       |
| `metricNameAllow`    | Yes      | Fully-anchored regexes; an empty list allows every family                           |
| `metricNameDeny`     | Yes      | Fully-anchored regexes; evaluated after `metricNameAllow`                           |
| `allowedQueryParams` | No       | The only [query parameters](#filter-query-params) a scrape may send; empty for none |

Both regex lists must be present on every element, so a filter that only denies writes `metricNameAllow: []`. The
default is `filters: []`, no filtering, so an existing config with no `filters` key loads unchanged.

**Regexes are fully anchored** (`Regex.matches()`), as Prometheus's `relabel_config` and
`metric_relabel_configs` match: `deny: [ "go_" ]` matches nothing, and it takes `deny: [ "go_.*" ]` to match
`go_goroutines`.

**Matching is against the metric family, not each series.** A histogram's `_bucket`, `_sum`, and `_count` series
are always kept or dropped together, along with the family's metadata lines. One consequence worth knowing: once a
family is open, a series-level rule such as `metricNameDeny: [ "http_req_duration_seconds_bucket" ]` is a silent
no-op, since the `_bucket` lines take the family's decision rather than being matched themselves.

**A counter is matched by both of its names, with and without `_total`.** The Prometheus text format names a counter's
family `http_requests_total`, and OpenMetrics, which Prometheus asks a target for first, names it `http_requests`,
with samples named `http_requests_total`. So a rule naming the counter either way, `http_requests_total` or
`http_requests`, keeps it in `metricNameAllow` and drops it in `metricNameDeny`, whichever format the target answers
Prometheus in, and the agent's and the proxy's Scrape now, which ask for the text format, show what Prometheus gets.
An info metric is the same in OpenMetrics, whose `# TYPE build info` is matched by `build` and `build_info`; the text
format and protobuf write it as a gauge named `build_info`. So name an info metric in a rule with its `_info`, which
matches in every format, where `build` alone matches only in OpenMetrics.

**A filter reads protobuf too,** which a target answers in for a job that scrapes
[native histograms](#native-histograms). Protobuf names each family as the Prometheus text format does, so the same
rules keep the same families in both, with one difference. The text format gives some series families of their own,
which a rule can drop alone: a counter's, a histogram's, or a summary's `_created`, and a gauge histogram's `_gcount`
and `_gsum`. In protobuf they're part of the metric, and go with it.

**A name with a dot has two spellings, and a rule for it has to cover both.** A target writes a name with a character
outside the legacy set, such as `billing.secret.total`, as it is for a scrape that allows UTF-8 names, as Prometheus 3's
do by default, and as `billing_secret_total` for one that doesn't. A rule is matched against the spelling the scrape
asked for, and any client that reaches the proxy's scrape port can ask for either, so deny such a name with
`billing[._]secret.*`, which matches both.

A scrape can ask for two more spellings, with `dots` or `values` escaping, and `dots` changes even an ordinary name:
`http_requests` can come as `http__requests`. The agent never asks a filtered path's target for either, so a Prometheus
whose `metric_name_escaping_scheme` is `dots` or `values` gets that path's names with underscores.

It also asks such a target only for UTF-8, the one character set a filter reads, since a Spring app, for one, can answer
in the `charset` a scrape asks for.

<span id="filter-query-params"></span>**A scrape's query parameters can get around a filter, so limit them where that
matters.** Any client of the scrape port can add one, and a target can answer it in another format, or with other names.
The agent never sends a filtered path's target these from a scrape:

- `debug`, since the Prometheus Java client answers `debug=prometheus-protobuf` in a format a filter can't read. A
  `debug` in the path's `url` stays.
- A parameter the path's `url` sets. With Netdata's `/api/v1/allmetrics?format=prometheus`, a scrape's `format=json`
  would get JSON, which a filter lets through whole.

That covers the other ways Netdata and PHP are known to read such a name, such as `format[x]`, but another target may
have its own. Any other parameter reaches the target, such as Netdata's `prefix`, which gives its metrics names the rules
don't match. **So for a filter that has to hold, name the only parameters your scrape job needs** in the filter's
`allowedQueryParams`, or give it an empty list if the job sends none:

```hocon
{ path: "netdata", metricNameAllow: [], metricNameDeny: [ "netdata_secret.*" ], allowedQueryParams: [] }
```

The names aren't regexes: write each one whole, in its own case and not URL-encoded, as in `[ "name[]", "collect[]" ]`.

A target such as Netdata reads an encoded `&` in a value as the start of another parameter, so the agent does too, and
leaves out a parameter that holds one a scrape can't send. If a job sends a value with an `&` in it, such as a `target`
of `http://app/?a=1&b=2`, list the name after the `&` as well: `[ "target", "b" ]`.

**The list works on a path with no metric name rules too,** such as an exporter's that takes the host to probe as a
parameter. With blackbox_exporter, for example, give the path a `url` that names the module and the target,
`http://blackbox:9115/probe?module=http_2xx&target=https://app.example.org`, and an empty list:

```hocon
{ path: "app_probe", metricNameAllow: [], metricNameDeny: [], allowedQueryParams: [] }
```

A scrape then gets that probe and no other. Without the list, it could add `hostname`, which changes the probe's `Host`
header, or `debug`, which shows the probe's log and settings. The path's metrics aren't filtered, and a `debug` on its
list is sent.

The list limits the query alone: see [Scrape Port Access](../security/index.md#scrape-port-access) for what else a client
of that port can do.

??? info "How each line is matched"

    A `# HELP` or `# TYPE` line, or `# UNIT` in OpenMetrics, opens a family, and whether it's allowed or denied is
    decided once, against the family's name, or a counter's or an info family's two names, which its `# TYPE` line
    tells; the family's `# HELP` and `# UNIT` lines that come before its `# TYPE` line take the decision it makes.
    Every sample line that belongs to the family, by the exact name or the name plus a histogram's, a summary's, or an
    OpenMetrics suffix (`_bucket`, `_sum`, `_count`, `_created`, `_total`, `_gsum`, `_gcount`, `_info`), takes that
    decision instead of being matched again. A sample line with no open family, as in a payload with no `TYPE` lines
    at all, is matched on its full name. A name outside the legacy character set, which Prometheus 3 targets write
    quoted (`# TYPE "http.requests" counter`, and `{"http.requests",method="GET"} 3`), is matched without its quotes
    or escapes, so `metricNameAllow: [ "http[._]requests" ]` matches it. A name longer than 1,024 characters, which no
    real metric's is, is dropped without being matched, since matching it could take longer than the scrape's timeout.

**An empty `metricNameAllow` allows everything.** `metricNameDeny` is applied *after* allow, so deny
wins on overlap.

To make family scoping concrete, given this filter:

```hocon
{ path: "app1_metrics", metricNameAllow: [], metricNameDeny: [ "go_.*" ] }
```

a scraped payload is transformed like this:

=== "Scraped from the target"

    ```
    # HELP go_goroutines Number of goroutines
    # TYPE go_goroutines gauge
    go_goroutines 12
    # HELP http_req_duration_seconds Request duration
    # TYPE http_req_duration_seconds histogram
    http_req_duration_seconds_bucket{le="0.1"} 5
    http_req_duration_seconds_bucket{le="+Inf"} 9
    http_req_duration_seconds_sum 3.2
    http_req_duration_seconds_count 9
    ```

=== "Sent to the proxy"

    ```
    # HELP http_req_duration_seconds Request duration
    # TYPE http_req_duration_seconds histogram
    http_req_duration_seconds_bucket{le="0.1"} 5
    http_req_duration_seconds_bucket{le="+Inf"} 9
    http_req_duration_seconds_sum 3.2
    http_req_duration_seconds_count 9
    ```

The `go_goroutines` family goes entirely, `# HELP` and `# TYPE` lines included. The histogram is
untouched: `deny` never matched it, and its `_bucket`, `_sum`, and `_count` series are evaluated as one
family rather than one by one, which is what keeps a filter from delivering a histogram with some
of its series missing.

!!! note "Fails open on payloads it can't safely filter"

    A body with a `Content-Type` that is neither text nor protobuf, such as an HTML error page, passes through
    unfiltered, and the agent logs a warning once per path.

    A protobuf body the filter can't read, one that's cut short or in protobuf's text encoding, fails the scrape with a
    503 instead: Prometheus couldn't read it either. So does a gzipped body that the target serves as text, with no
    `Content-Encoding`.

!!! note "Text that isn't UTF-8 is filtered too"

    A metrics format is always UTF-8, but a target can put another encoding in a label value, such as a name in
    Latin-1. The proxy serves such a body with the character U+FFFD in place of each part that isn't UTF-8, and a
    filter reads it the same way, so its rules hold. The agent logs a warning once per path. Prometheus refuses such a
    body when it scrapes the target directly.

Filters apply by path to both statically configured paths and paths added by
[dynamic discovery](#dynamic-target-discovery); a filter's `path` is matched the same way regardless
of which route registered it. An invalid regex fails agent startup rather than surfacing later at
scrape time.

!!! tip "Confirming a filter attached"

    A filter whose `path` matches no registered path says nothing: it never runs. The agent's
    registration log line for each path reports whether a filter attached, and whether its entry has
    `allowedQueryParams`:

    ```text
    Registered http://app1:9090/metrics as /app1_metrics with labels {} (static) with a metric filter
    Registered http://app2:9090/metrics as /app2_metrics with labels {} (static) with allowedQueryParams
    ```

    If the line for your path has neither at its end, the `path` in your `filters`
    entry does not match the registered path. The `agent_filter_*` counters below are the other way to
    tell: they are only ever created for paths whose filter actually ran.

Three counters, each labeled by `launch_id` and `path`, track filtering and are only created for paths
that actually have a filter configured:

| Metric                             | Labels                        | Description                                  |
|:-----------------------------------|:------------------------------|:---------------------------------------------|
| `agent_filter_lines_dropped_total` | `launch_id`, `path`           | Lines dropped from text payloads             |
| `agent_filter_bytes_saved_total`   | `launch_id`, `path`           | Bytes removed from the payload by the filter |
| `agent_filter_fail_open_total`     | `launch_id`, `path`, `reason` | Scrapes let through unfiltered (`non_text`)  |

A protobuf payload has no lines, so for a path whose job scrapes native histograms, watch
`agent_filter_bytes_saved_total`, which counts both formats.

A filter can't drop labels (there's no `dropLabels`), rename or relabel metrics, or apply to every path at once: each
filter belongs to one path.

The [Network Demo](../network-demo.md#a-low-bandwidth-link-fails-scrapes-filtering-at-the-agent-fixes-it) drops a
metric family no one uses, so a large payload fits a thin link inside Prometheus's timeout.

## Consolidated Mode

By default, each path is owned by a single agent. Enable consolidated mode to allow multiple
agents to register the same path:

```hocon
--8<-- "ConfigExamples.txt:consolidated-mode"
```

Also set with [`--consolidated`](../cli-reference.md#agent.consolidated) or `CONSOLIDATED=true`.

Give each agent a separate instance of the service to scrape. [Consolidated Mode](../advanced.md#consolidated-mode)
explains how the proxy merges their answers, and why agents that scrape the same endpoint send each series twice.

## Agent Naming

Give agents descriptive names for easier identification in logs and metrics:

```bash
java -jar prometheus-agent.jar --name production-agent-01 --config agent.conf
```

Or with `AGENT_NAME`, or in the config file:

```hocon
agent.name = "production-agent-01"
```

If no name is provided, the agent uses `Unnamed-<hostname>`.

## Admin Endpoints

Enable admin endpoints for health checks and debugging:

```hocon
agent {
  admin {
    enabled = true
    port = 8093
    pingPath = "ping"
    versionPath = "version"
    healthCheckPath = "healthcheck"
    threadDumpPath = "threaddump"
    debugEnabled = false
  }
}
```

| Setting / CLI Option / Env Var                                                                                 | Default       | Description                                                              |
|:---------------------------------------------------------------------------------------------------------------|:--------------|:-------------------------------------------------------------------------|
| [`agent.admin.enabled`](../cli-reference.md#agent.admin.enabled)<br>`--admin, -r`<br>`ADMIN_ENABLED`           | false         | Serve the endpoints below                                                |
| [`agent.admin.port`](../cli-reference.md#agent.admin.port)<br>`--admin_port, -i`<br>`ADMIN_PORT`               | 8093          | Their port                                                               |
| [`agent.admin.host`](../cli-reference.md#agent.admin.host)<br>`--admin_host`<br>`ADMIN_HOST`                   | "0.0.0.0"     | The address they listen on; `"127.0.0.1"` keeps them on the agent's host |
| `agent.admin.pingPath`                                                                                         | "ping"        | The ping endpoint's path                                                 |
| `agent.admin.versionPath`                                                                                      | "version"     | The version endpoint's path                                              |
| `agent.admin.healthCheckPath`                                                                                  | "healthcheck" | The health check endpoint's path                                         |
| `agent.admin.threadDumpPath`                                                                                   | "threaddump"  | The thread dump endpoint's path                                          |
| [`agent.admin.debugEnabled`](../cli-reference.md#agent.admin.debugEnabled)<br>`--debug, -b`<br>`DEBUG_ENABLED` | false         | Serve `/debug`, the agent's state as text                                |

When enabled, the following endpoints are available:

| Endpoint           | Description                                       |
|:-------------------|:--------------------------------------------------|
| `GET /ping`        | Returns "pong" (liveness check)                   |
| `GET /healthcheck` | Returns health status JSON                        |
| `GET /version`     | Returns version information                       |
| `GET /threaddump`  | Returns JVM thread dump                           |
| `GET /debug`       | Agent debug info (requires `debugEnabled = true`) |

`/healthcheck` reports the agent's state, not its connection: it stays healthy while the agent can't reach a proxy,
and turns unhealthy once `agent.internal.scrapeRequestBacklogUnhealthySize` scrape requests wait for one of
`agent.http.maxConcurrentClients`, not counting the scrapes that run ([Internal Settings](#internal-settings)). The
admin port answers on every interface without authentication, so keep it on an internal network.
[Admin and Debug Endpoints](../embedded-debugging.md#admin-and-debug-endpoints) says what each endpoint shows, and the
[Ktor Demo](../ktor-demo.md#debugging-the-agent) calls each one.

## Dashboard

The agent can serve a direct agent dashboard, on a separate port, off unless turned on: its connection to the proxy,
each path and why the proxy refused one, each path's recent scrapes and a Scrape now button, its filters, discovery,
settings, and what has happened to it. A proxy can also show it as a relayed agent dashboard, through the agent's
connection, unless `showOnProxy` is `false`. See [Agent Dashboard](../agent-dashboard.md).

```hocon
agent {
  dashboard {
    enabled = true
    port = 8095
    host = "127.0.0.1"   // Keeps it on the agent's host
    password = ""        // Requires a login; better set as DASHBOARD_PASSWORD
  }
}
```

| Setting / CLI Option / Env Var                                                                                   | Default     | Description                                                                                                                  |
|:-----------------------------------------------------------------------------------------------------------------|:------------|:-----------------------------------------------------------------------------------------------------------------------------|
| [`agent.dashboard.enabled`](../cli-reference.md#agent.dashboard.enabled)<br>`--dashboard`<br>`DASHBOARD_ENABLED` | false       | Serve the agent's direct dashboard                                                                                           |
| [`agent.dashboard.port`](../cli-reference.md#agent.dashboard.port)<br>`--dashboard_port`<br>`DASHBOARD_PORT`     | 8095        | Its port                                                                                                                     |
| [`agent.dashboard.path`](../cli-reference.md#agent.dashboard.path)<br>`--dashboard_path`<br>`DASHBOARD_PATH`     | "dashboard" | Its base path: letters, digits, `-`, `.`, `_`, and `~` between slashes, with no `.` or `..` segment                          |
| [`agent.dashboard.host`](../cli-reference.md#agent.dashboard.host)<br>`--dashboard_host`<br>`DASHBOARD_HOST`     | "0.0.0.0"   | The address it listens on; `"127.0.0.1"` keeps it on the agent's host                                                        |
| [`agent.dashboard.username`](../cli-reference.md#agent.dashboard.username)<br>`DASHBOARD_USERNAME`               | "admin"     | The login's username, once a password is set                                                                                 |
| [`agent.dashboard.password`](../cli-reference.md#agent.dashboard.password)<br>`DASHBOARD_PASSWORD`               |             | Requires a login, from the login page or as Basic Auth; empty leaves it open                                                 |
| `agent.dashboard.refreshIntervalSecs`                                                                            | 2           | Seconds between pushes of values that drift rather than change, such as uptime                                               |
| `agent.dashboard.pathHistorySize`                                                                                | 20          | Scrapes kept per path, for its history strip and Recent scrapes                                                              |
| `agent.dashboard.scrapeNowEnabled`                                                                               | true        | A Scrape now button on each path, which scrapes its target from the agent at once                                            |
| `agent.dashboard.activityLogSize`                                                                                | 500         | Lines kept in the Activity view                                                                                              |
| `agent.dashboard.maxSessions`                                                                                    | 50          | Pages open at once; the next is refused until one closes, with a warning in the log                                          |
| `agent.dashboard.allowedOrigins`                                                                                 | []          | Browser origins allowed besides the dashboard's host                                                                         |
| `agent.dashboard.allowedHosts`                                                                                   | []          | Host names the dashboard answers to; empty, this machine's own without a login, any with one                                 |
| `agent.dashboard.trustedProxies`                                                                                 | []          | Reverse proxies whose `X-Forwarded-For` gives the client's address                                                           |
| `agent.dashboard.framingEnabled`                                                                                 | true        | Lets any web page show the dashboard in a frame; false refuses framing                                                       |
| `agent.dashboard.showOnProxy`                                                                                    | true        | Lets a proxy with `proxy.dashboard.agentScreens` on show this agent's relayed dashboard, whether or not its direct one is on |

## Metrics

<span id="the-agents-own-metrics"></span>The agent's own metrics, the `agent_*` series the [Agents
dashboard](../grafana.md#dashboards) reads, are off unless turned on, on a separate metrics port, at a path of the
proxy's, or both:

```hocon
agent {
  metrics {
    enabled = true
    port = 8083

    // Since 4.7.0: served through the proxy at /east_agent_metrics
    proxyPath = east_agent_metrics
    proxyPathLabels = "{\"region\": \"east\"}"
  }
}
```

| Setting / CLI Option / Env Var                                                                                             | Default   | Description                                                                      |
|:---------------------------------------------------------------------------------------------------------------------------|:----------|:---------------------------------------------------------------------------------|
| [`agent.metrics.enabled`](../cli-reference.md#agent.metrics.enabled)<br>`--metrics, -e`<br>`METRICS_ENABLED`               | false     | Serve the agent's metrics on a separate port                                     |
| [`agent.metrics.port`](../cli-reference.md#agent.metrics.port)<br>`--metrics_port, -m`<br>`METRICS_PORT`                   | 8083      | Their port                                                                       |
| [`agent.metrics.host`](../cli-reference.md#agent.metrics.host)<br>`--metrics_host`<br>`METRICS_HOST`                       | "0.0.0.0" | The address it listens on; `"127.0.0.1"` keeps it on the agent's host            |
| `agent.metrics.path`                                                                                                       | "metrics" | Their path on that port                                                          |
| [`agent.metrics.proxyPath`](../cli-reference.md#agent.metrics.proxyPath)<br>`--metrics_proxy_path`<br>`METRICS_PROXY_PATH` | ""        | A proxy path the agent serves its metrics at, read in-process; empty serves none |
| `agent.metrics.proxyPathLabels`                                                                                            | "{}"      | The proxy path's service discovery labels, as JSON                               |

Prometheus, outside the firewall, reaches the agent's metrics only through the proxy, so the proxy path is all most
agents need. The port suits a scraper on the agent's network, which can read the agent while it can't reach the
proxy. A standalone agent serves the same metrics at either, its JVM metrics included (`standardExportsEnabled` and
the rest). See [Monitoring](../monitoring.md#port-or-proxy-path) for when each fits. Agents that share a config file
each need a separate path (see [Scraping Internal Metrics](../monitoring.md#scraping-internal-metrics)).

## Internal Settings

Configure reconnects, retries, heartbeats, and the health check's threshold. These settings have no command-line
option or environment variable: set them in the config file, or with `-D`, as
`-Dagent.internal.reconnectPauseSecs=5`.

```hocon
agent {
  internal {
    reconnectPauseSecs = 3            // Seconds between connect attempts
    rejectedPathRetrySecs = 10        // First wait before retrying a refused path
    rejectedPathRetryMaxSecs = 300    // Longest wait between retries
    heartbeatMaxInactivitySecs = 5    // Quiet seconds before a heartbeat
  }
}
```

| Setting                                            | Default | Description                                                                                                                                                     |
|:---------------------------------------------------|:--------|:----------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `agent.internal.reconnectPauseSecs`                | 3       | Seconds between attempts to connect to the proxy                                                                                                                |
| `agent.internal.rejectedPathRetrySecs`             | 10      | Seconds before the agent retries a static path the proxy refused for a cause that can clear, or reclaims one another agent took over; doubles with each refusal |
| `agent.internal.rejectedPathRetryMaxSecs`          | 300     | Longest wait between those retries, and a discovered path's. A retry comes sooner once the proxy says no agent holds the path                                   |
| `agent.internal.heartbeatEnabled`                  | true    | Send a heartbeat when the connection goes quiet                                                                                                                 |
| `agent.internal.heartbeatMaxInactivitySecs`        | 5       | Seconds the connection goes quiet before a heartbeat                                                                                                            |
| `agent.internal.heartbeatCheckPauseMillis`         | 500     | Milliseconds between checks for a quiet connection                                                                                                              |
| `agent.internal.scrapeRequestBacklogUnhealthySize` | 25      | Scrape requests waiting for one of `agent.http.maxConcurrentClients` that mark the agent unhealthy; its queue holds 1,000, or twice this if that's more          |
| `agent.internal.cioTimeoutSecs`                    | 90      | Deprecated, has no effect: a scrape's timeout is `agent.scrapeTimeoutSecs`                                                                                      |

A heartbeat keeps the proxy from evicting a quiet agent as inactive (`proxy.internal.maxAgentInactivitySecs`, 60 seconds
by default), and finds a connection that died: after three failed heartbeats in a row, with no part of a scrape's result
sent meanwhile, the agent drops the connection and reconnects. Behind a reverse proxy, the heartbeats can go over a
newer connection than the agent's streams, so the agent also reconnects once a stream from the proxy has been quiet a
minute longer than the proxy's keepalives are apart (`proxy.internal.streamKeepAliveSecs`). `reconnectPauseSecs`,
`rejectedPathRetrySecs`, `rejectedPathRetryMaxSecs`, `heartbeatCheckPauseMillis`, and
`scrapeRequestBacklogUnhealthySize` must be more than zero, or the agent fails at startup. `agent.internal.zipkin` sends
traces of the agent's scrapes and gRPC calls to Zipkin, off by default; see [Zipkin
Tracing](../advanced.md#zipkin-tracing).

## Log Level

```hocon
--8<-- "ConfigExamples.txt:log-level-config"
```

Unset, a standalone agent logs at `info`; an embedded agent's loggers follow its application's logging (see
[Logging](../embedded-debugging.md#logging)). It sets the level of the agent's own loggers, and, for a standalone agent
at `info` or quieter, its libraries' too; a library's DEBUG or TRACE comes only from a Logback config (see
[Logging](../production.md#logging)).

## Full Example

[`examples/agent.conf`](../examples.md#production-agent-agentconf) is a starting point for an agent's config file: the
Quick Start's proxy and endpoint, and the settings the [Pre-Flight Checklist](../production.md#pre-flight-checklist)
asks for, each with the section that explains it:

```hocon
--8<-- "examples/agent.conf"
```

The same directory has more:

- [`examples/simple.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/examples/simple.conf) has the
  proxy and the agent monitor themselves, the agent serving the proxy's metrics and its own through the proxy.
- [`examples/myapps.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/examples/myapps.conf) scrapes
  several endpoints.
- [`examples/federate.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/examples/federate.conf) scrapes
  a Prometheus server's federation endpoint.
- [`examples/discovery-targets.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/examples/discovery-targets.conf)
  is a [dynamic discovery](#dynamic-target-discovery) targets file, which the agent watches rather than reads with
  `--config`.

## Full Reference

See the complete configuration schema:
[`config/config.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/config/config.conf)
