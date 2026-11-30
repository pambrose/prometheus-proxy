# Configuration Overview

The proxy and the agent each take their settings from command-line options, environment variables, `-D` properties, a
config file, and built-in defaults. This page covers where a config file can come from, how it's written, and which
setting wins when two places set it: read it before you write a first config, or when a value you set doesn't take.
[Agent Configuration](agent.md) and [Proxy Configuration](proxy.md) list each setting.

Both use the [Typesafe Config](https://github.com/lightbend/config) library, and take a setting from the first of
these that sets it:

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

### Dynamic Properties

Set any scalar configuration value with a `-D` flag. It overrides the config file, but a CLI option or environment
variable for the same setting overrides it:

```bash
java -jar prometheus-proxy.jar -Dproxy.http.port=9090 -Dproxy.admin.enabled=true
java -jar prometheus-agent.jar -Dagent.proxy.hostname=myproxy.com --config agent.conf
```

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
- `include "other.conf"` reads another file into this one. An object set twice is merged, and a value set twice
  takes the later one.

## Configuration Reference

The reference file, [`config/config.conf`](https://github.com/pambrose/prometheus-proxy/blob/master/config/config.conf),
declares every setting, with its default.

## Next Steps

<div class="pp-ways" markdown>

- [Agent Configuration](agent.md)

    Path configs, HTTP client, and scrape settings

- [Proxy Configuration](proxy.md)

    HTTP service, gRPC, and service discovery settings

- [CLI Reference](../cli-reference.md)

    All CLI options and environment variables

</div>
