# Configure

The proxy and the agent each take their settings from command-line options, environment variables, `-D` properties, a
config file, and built-in defaults. Below the list of pages, this page covers which setting wins and how a config file
is written: read it before you write a first config, or when a value you set doesn't take.

<div class="pp-ways" markdown>

- [Agent Configuration](agent.md)

    Each setting of the agent: the paths it serves and their targets, its connection to the proxy and failover,
    dynamic target discovery, metric filters, scraping, and its dashboard and metrics.

- [Proxy Configuration](proxy.md)

    Each setting of the proxy: its scrape and agent ports, agent tokens and per-agent identities, service discovery,
    its dashboard and screens page, its metrics, and the limits on what agents may register.

- [Security](../security/index.md)

    Who may connect as an agent, which paths each may register, who can reach the scrape port and the dashboard, and
    how credentials are protected, with TLS between the proxy and its agents in TLS Setup.

- [Prometheus Service Discovery](../service-discovery.md)

    The proxy's endpoint for Prometheus's HTTP service discovery, from which Prometheus finds each path the agents
    register, with no change to its config.

- [Example Configs](../examples.md)

    Ready-to-run config files from the repository: self-monitoring, several endpoints, metric filters, a discovery
    file, federation, and TLS.

</div>

## Which Setting Wins

The proxy and the agent both use the [Typesafe Config](https://github.com/lightbend/config) library, and take a setting
from the first of these that sets it:

```text
--8<-- "ConfigExamples.txt:precedence-example"
```

## Configuration Formats

Typesafe Config supports three formats:

| Format         | Extension     | Description                                |
|:---------------|:--------------|:-------------------------------------------|
| **HOCON**      | `.conf`       | Human-friendly JSON superset (recommended) |
| **JSON**       | `.json`       | Standard JSON format                       |
| **Properties** | `.properties` | Java properties format                     |

A config file's extension picks its format: `.json` or `.jsn` is JSON, `.properties` or `.props` is properties, and
any other, or none, is HOCON, so a file such as `/etc/prometheus-proxy/agent.hocon`, or a Kubernetes Secret mounted as
`/config/agent`, is read as HOCON. A path that names no file is a basename, with `.conf`, `.json`, and `.properties`
tried after it: `--config /etc/prometheus-proxy/agent` reads whichever of those three files are there.

## Loading Configuration

### From a Local File

```bash
java -jar prometheus-agent.jar --config /etc/prometheus-proxy/agent.conf
java -jar prometheus-proxy.jar --config /etc/prometheus-proxy/proxy.conf
```

### From a URL

```bash
--8<-- "ConfigExamples.txt:config-from-url"
```

Serve it over `https`. Anyone on a plain `http://` fetch's network path can change any setting, such as the proxy an
agent connects to and so where its token goes, so the agent or proxy warns at startup when it reads one. An
`include url("http://…")` inside a config is fetched the same way with no warning, so give it an `https` URL too.

A URL's user info, as in `https://ops:secret@config.example/agent.conf`, is sent as HTTP Basic auth, its user name and
password each percent-decoded, so percent-encode a character a URL reserves or refuses in them: an `@` as `%40`, a `/`
as `%2F`, a `?` as `%3F`, a `#` as `%23`, a `\` as `%5C`, a space as `%20`, or a `%` as `%25`. Left as it is, such a
character makes the URL invalid, or ends the user info early and names another host, and the agent or proxy doesn't
start; a `%` followed by two hex digits is read as the character they encode. The user name ends at the first `:`, and
Basic auth can't send one in it, so the agent or proxy refuses a URL whose user name holds a `%3A`; a password can hold
a `:`. Over plain `http://`, the credentials go in the clear, and the startup warning says so. The agent's or proxy's
messages mask the URL up to its last `@`, so a URL with an `@` in its path or query, as in
`https://config.example/agent.conf?owner=ops@example.com`, is shown masked to that `@`, as `https://***@example.com`,
and the host shown isn't the one fetched.

A redirect takes the credentials only to the same host and port. A redirect to another scheme, as from `http` to
`https`, isn't followed and fails the load, so give the URL it redirects to. The agent or proxy waits at most 10
seconds to connect and 30 seconds for each read, and reads at most 16 MiB of the config. It stops waiting for a fetch
that hasn't finished a minute after it began, however the server sends it, and fails startup with an error, so a server
that stalls, or keeps sending, can't hold startup; the fetch, left behind, ends when the server stops sending or a read
times out. The error says why the fetch failed: a refused connection, an unknown host, a TLS failure, an HTTP status
such as 401, a redirect, or a timeout. An `include` inside the config is fetched without the URL's credentials or these
limits.

### Dynamic Properties

Set any scalar configuration value with a `-D` flag. It overrides the config file, but a CLI option or environment
variable for the same setting overrides it:

```bash
java -jar prometheus-proxy.jar -Dproxy.http.port=9090 -Dproxy.admin.enabled=true
java -jar prometheus-agent.jar -Dagent.proxy.hostname=myproxy.com --config agent.conf
```

A value is taken as written, a backslash in a Windows path or a password included, but for double quotes around it,
which are dropped. It's a string, which a number or boolean setting converts as it reads it, so a list or an object
goes in the config file.

## Environment Variables

Each everyday setting has an environment variable, which a container or a systemd unit can set without a config file.
A few of each side's:

```text
--8<-- "ConfigExamples.txt:env-var-reference"
```

See the [CLI Reference](../cli-reference.md) for the complete list.

## HOCON Basics

HOCON (Human-Optimized Config Object Notation) is a superset of JSON, with comments, unquoted strings, and
substitutions:

```hocon
// Comments start with // or #
agent {
  // Nested keys with dot notation
  proxy.hostname = "proxy-host.example.com"
  proxy.port = 50051

  // Arrays use brackets
  pathConfigs: [
    {
      name: "My App"
      path: my_app_metrics
      url: "http://localhost:9100/metrics"
    }
  ]

  // Reference environment variables
  name = ${?AGENT_NAME}
}
```

What the example uses, and two features it doesn't:

- A comment starts with `#` or `//`.
- A simple value needs no quotes.
- `${?VAR_NAME}` substitutes an environment variable, and leaves the setting alone when the variable isn't set.
- A dotted key, such as `agent.proxy.hostname`, sets a nested setting.
- `include "other.conf"` reads another file, from beside this one, into it. An object set twice is merged, and a value
  set twice takes the later one. The file has to end in `.conf`, `.json`, or `.properties`: any other is skipped, with a
  WARN in the log.

An included file that isn't there is skipped, with an INFO line in the log, and one that can't be read, such as one the
process's user has no access to, is skipped with a WARN. To have the proxy or agent refuse to start without the file, as
for one with tokens in it, write `include required("other.conf")`.

??? note "Through 4.11.0"

    A config given by its name alone, as in `--config proxy.conf`, had its includes skipped: give it as `./proxy.conf`.
    So did a file included as `include file("other.conf")`: write `include file("./other.conf")`. Nothing was logged of
    any include that was skipped.

## Configuration Reference

The reference file, [`config/config.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/config/config.conf),
declares every setting, with its default. The [CLI Reference](../cli-reference.md) gives the command-line option and
environment variable of each setting that has them.

A key the reference file doesn't declare, misspelled or made up, has no effect. The proxy and the agent each log a
WARN at startup for every such key in their own section, `proxy` or `agent`, naming the nearest setting when one is
near, and leave a file's other sections alone, so one file can hold both:

```text
agent.scrapeTimeoutSec isn't a setting, so it has no effect; did you mean agent.scrapeTimeoutSecs?
```
