# Running the Proxy and a Standalone Agent

The proxy and the standalone agent each run from a fat JAR (`prometheus-proxy.jar`, `prometheus-agent.jar`, on the
GitHub release), a Docker image (`pambrose/prometheus-proxy:4.11.0`, `pambrose/prometheus-agent:4.11.0`), Homebrew
(`brew install pambrose/tap/prometheus-proxy`), or the Helm charts in the repository's `charts/`. Each takes its
settings from command-line options, environment variables, `-D` settings after the JAR, a HOCON config file
(`--config`, a path or a URL), and built-in defaults, in that order of precedence. The pages are
[Quick Start](https://prometheus-proxy.com/getting-started/), [Docker](https://prometheus-proxy.com/docker/),
[Kubernetes](https://prometheus-proxy.com/kubernetes/),
[Agent Configuration](https://prometheus-proxy.com/configuration/agent/),
[Proxy Configuration](https://prometheus-proxy.com/configuration/proxy/), and
[CLI Reference](https://prometheus-proxy.com/cli-reference/).

## The Proxy

It listens for Prometheus's scrapes on port 8080 (`--port`, `PROXY_PORT`) and for agents on port 50051
(`--agent_port`, `AGENT_PORT`):

<!-- snippet: DockerExamples.txt:docker-proxy-basic -->
```bash
# Create a network for the proxy and agent containers:
docker network create prometheus-proxy-net

# Start a proxy container on it, with its metrics enabled. The agent reaches the proxy over the network, so only the
# scrape port is published, on this host's loopback:
docker run --rm --name prometheus-proxy --network prometheus-proxy-net \
  -p 127.0.0.1:8080:8080 \
  --env METRICS_ENABLED=true \
  pambrose/prometheus-proxy:4.11.0
```

Out of the box it authenticates neither agents nor Prometheus. Before it's reachable from other hosts, give it:

- **a token,** `AGENT_TOKEN` (`--agent_token`) on the proxy and on every agent, or per-agent identities in `proxy.auth`,
  each with its own token and the paths it may register
  ([Security](https://prometheus-proxy.com/security/#per-agent-identities-and-path-authorization));
- **TLS on the agents' port,** its certificate and key from files or from PEM variables:

<!-- snippet: DockerExamples.txt:docker-tls-pem -->
```bash
# Proxy with TLS, its certificate and key given as environment variables, no file mounted:
docker run --rm \
  -p 127.0.0.1:8080:8080 \
  -p 50051:50051 \
  --env CERT_CHAIN_PEM="$(base64 < server.crt | tr -d '\n')" \
  --env PRIVATE_KEY_PEM="$(base64 < server.key | tr -d '\n')" \
  pambrose/prometheus-proxy:4.11.0

# Agent trusting the CA that signed the proxy's certificate, given as an environment variable:
docker run --rm \
  --mount type=bind,source="$(pwd)"/agent.conf,target=/app/agent.conf \
  --env AGENT_CONFIG=agent.conf \
  --env PROXY_HOSTNAME=proxy-host:50051 \
  --env TRUST_CERT_COLLECTION_PEM="$(cat ca.crt)" \
  pambrose/prometheus-agent:4.11.0
```

A file and a PEM for the same piece are refused. For a proxy certificate a public CA issued, as behind a cloud load
balancer, the agent needs no CA file: `agent.tls.enabled = true` (`--tls`, `TLS_ENABLED`) trusts it by the JVM's trust
store. [TLS Setup](https://prometheus-proxy.com/security/tls/) covers mutual TLS and creating certificates.

The admin and metrics ports, when on, listen on every interface. To keep one on the host, set `proxy.admin.host` or
`proxy.metrics.host` (`ADMIN_HOST`, `METRICS_HOST`) to `127.0.0.1`; the agent's are `agent.admin.host` and
`agent.metrics.host`. [Running in Production](https://prometheus-proxy.com/production/) has the rest of a
production setup, and the repository's `examples/proxy.conf` and `examples/agent.conf` are starting points with its
settings.

## A Standalone Agent

Its config file lists the targets it scrapes, each at a path of the proxy, with labels as a JSON object in a string:

<!-- snippet: ConfigExamples.txt:path-config-with-labels -->
```hocon
agent {
  pathConfigs: [
    {
      name: "Production API"
      path: prod_api_metrics
      labels: "{\"env\": \"production\", \"team\": \"backend\"}"
      url: "http://api.internal:9100/metrics"
    },
    {
      name: "Staging API"
      path: staging_api_metrics
      labels: "{\"env\": \"staging\", \"team\": \"backend\"}"
      url: "http://api.staging:9100/metrics"
    }
  ]
}
```

Start it with the proxy's host (`--proxy`, `PROXY_HOSTNAME`, or `agent.proxy.hostname`) and the config file:

<!-- snippet: GettingStarted.txt:cli-agent-with-proxy-flag -->
```bash
# Or use the --proxy shorthand:
java -jar prometheus-agent.jar \
  --proxy proxy-host.example.com \
  --config https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.11.0/examples/myapps.conf
```

- **Failover:** a comma-separated `--proxy` or `PROXY_HOSTNAME`, or the `agent.proxy.endpoints` list, names proxies in
  order; the agent moves to the next when it can't connect, and starts from the first again after a connection drops,
  so it returns to a recovered primary. Have Prometheus scrape each proxy with `static_configs`, since a standby
  proxy's empty discovery list would make Prometheus delete the targets.
- **An HTTP proxy** as the only way out: the agent follows `HTTPS_PROXY` and `NO_PROXY`, or
  `agent.proxy.httpProxy = "http://user:password@host:port"`. Many tunnel only to port 443, so serve the agent port
  there. Docker sets `HTTPS_PROXY` in a container when its own config names an HTTP proxy, which can't find a container
  by its name, so give an agent on the proxy's Docker network `NO_PROXY` too, with the host in its `PROXY_HOSTNAME`
  ([Docker's HTTP Proxy](https://prometheus-proxy.com/docker/#dockers-http-proxy)).
- **Its own metrics** through the proxy, with no port: `agent.metrics.proxyPath` (`--metrics_proxy_path`).
- **Targets that change at runtime:** `agent.discovery` watches a file of paths, with no restart.
- **Metric filtering:** a path's `agent.filters` drop whole metric families at the agent, before they cross the network.
- **Several agents on one path,** for redundancy: `agent.consolidated = true` on each, each scraping a separate
  instance whose series carry a label that tells it apart.

## Kubernetes

The repository's Helm charts, `charts/prometheus-proxy` and `charts/prometheus-agent`, install from a clone. The proxy's
chart goes in the cluster with Prometheus, and the agent's in each cluster with targets, its config's `pathConfigs` in
its values. A config that holds secrets, such as tokens, can come from a Secret (`existingSecret`) rather than the
ConfigMap the chart renders. Either chart's `networkPolicy.enabled` adds a NetworkPolicy that admits each of the pod's
ports only from the peers listed for it under `networkPolicy`. [Kubernetes](https://prometheus-proxy.com/kubernetes/)
covers both.

## Prometheus

Each path is a job, scraping the proxy's port at `metrics_path` (SKILL.md has one). With the proxy's service discovery
on (`--sd_enabled`), one job finds every path:

<!-- snippet: PrometheusConfigs.txt:sd-scrape-config -->
```yaml
scrape_configs:
  - job_name: 'prometheus-proxy-sd'
    http_sd_configs:
      - url: 'http://proxy-host.example.com:8080/discovery'
        refresh_interval: 30s
    relabel_configs:
      # Keeps the path as a label, so that two paths' series stay apart
      - source_labels: [__metrics_path__]
        target_label: metrics_path
```

Keep the relabeling: Prometheus drops the path otherwise, and two paths of one agent whose labels are the same write to
one series, `up` included. A path leaves the list with its last agent, so alert on
`absent(up{metrics_path="/my_app_metrics"} == 1)`, not on `up == 0`.

The proxy gives each target as `--sd_target_prefix` (`localhost:8080` unless set), which must be the address
Prometheus reaches it at. [Prometheus Service Discovery](https://prometheus-proxy.com/service-discovery/) has the
details.

Check a path, and the targets discovery gives:

<!-- snippet: GettingStarted.txt:verify-curl -->
```bash
# Verify metrics are flowing through the proxy:
curl -s http://proxy-host.example.com:8080/app1_metrics | head
```

<!-- snippet: GettingStarted.txt:verify-sd -->
```bash
# If service discovery is enabled, check registered targets:
curl -s http://proxy-host.example.com:8080/discovery | jq '.'
```
