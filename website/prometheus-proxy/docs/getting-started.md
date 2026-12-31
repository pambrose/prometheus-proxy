---
icon: lucide/play
---

# Quick Start

Run a proxy beside Prometheus and an agent beside your services, and Prometheus scrapes them through the firewall,
still by pull.
{ .pp-lede }

<!-- The social card's flow line, with the ports each hop uses, the firewall drawn as the accent's wall between the two
     zones; stylesheets/extra.css stacks the zones, the wall between them, where the line doesn't fit across. -->
<div class="pp-flow">
  <div class="pp-flow__diagram" role="img" aria-label="Outside the firewall, Prometheus scrapes the proxy on port 8080. Inside the firewall, the agent connects out to the proxy's port 50051 and fetches your app's metrics on port 9100.">
    <div class="pp-flow__side">
      <span class="pp-flow__zone">outside the firewall</span>
      <span class="pp-flow__line"><b>Prometheus</b> ─:8080─▶ <b>proxy</b> ◀─:50051─</span>
    </div>
    <div class="pp-flow__wall"></div>
    <div class="pp-flow__side">
      <span class="pp-flow__zone">inside the firewall</span>
      <span class="pp-flow__line">─ <b>agent</b> ─▶ <b>app</b> :9100</span>
    </div>
  </div>
</div>

The agent listens on nothing: it connects out to the proxy, so the firewall needs no inbound rule. You need:

- **A Prometheus** whose config you can edit and reload.
- **Metrics to fetch** beside the agent, at `http://localhost:9100/metrics` in this page's example. Prometheus's
  [node_exporter](https://github.com/prometheus/node_exporter) serves its host's metrics there: install it with
  `brew install node_exporter`, or from its [releases](https://github.com/prometheus/node_exporter/releases), and run
  `node_exporter`. Any app's metrics endpoint works the same way, with its URL in place of this one.
- **A host for the proxy** that both the agent and Prometheus can reach. The commands below call it
  `proxy-host.example.com`, so put yours in its place. To try it all on one machine, use `localhost`, with one
  terminal for the proxy and one for the agent.

## 1. Install { #installation }

Choose how to run the proxy and the agent. Each step has a tab for each way, and the tab you pick opens in every step.

- **JAR**: anywhere with Java 17 or newer.
- **Homebrew**: on macOS or Linux.
- **Docker**: on any host with Docker.
- **Helm**: when Prometheus and your services run in Kubernetes.

=== "JAR"

    Needs Java 17 or newer. Download the proxy's and the agent's JARs from the
    [4.11.0 release](https://github.com/pambrose/prometheus-proxy/releases/tag/4.11.0):

    ```bash
    BASE=https://github.com/pambrose/prometheus-proxy/releases/download/4.11.0
    curl -fLO "$BASE/prometheus-proxy.jar"
    curl -fLO "$BASE/prometheus-agent.jar"
    ```

    ??? info "Check that they're the release's JARs"

        Download the release's checksums and their signature beside the JARs, check that the release key signed
        them, and then check the JARs:

        ```bash
        curl -fLO "$BASE/SHA256SUMS"
        curl -fLO "$BASE/SHA256SUMS.asc"
        gpg --keyserver keyserver.ubuntu.com --recv-keys D2785BD75B11AC5F2C3CE3A4B91796202183BA57
        gpg --verify SHA256SUMS.asc SHA256SUMS
        sha256sum --ignore-missing --check SHA256SUMS
        ```

        `gpg --verify` must report a good signature by the key with the fingerprint the `--recv-keys` names; its
        warning that the key isn't certified is expected. The last command, `shasum -a 256 --ignore-missing --check
        SHA256SUMS` on macOS, must print `OK` for both JARs.
        [Verifying a Release](security/index.md#verifying-a-release) checks the Docker images the same way.

    Or build them from source, into `build/libs/prometheus-proxy.jar` and `build/libs/prometheus-agent.jar`:

    ```bash
    git clone https://github.com/pambrose/prometheus-proxy.git
    cd prometheus-proxy
    ./gradlew agentJar proxyJar
    ```

=== "Homebrew"

    Each formula installs the Java it runs on (`openjdk@25`) and puts its command on your `PATH`:

    ```bash
    brew install pambrose/tap/prometheus-proxy
    brew install pambrose/tap/prometheus-agent
    ```

=== "Docker"

    Multi-platform images (amd64, arm64, s390x, ppc64le) are on Docker Hub:

    ```bash
    docker pull pambrose/prometheus-proxy:4.11.0
    docker pull pambrose/prometheus-agent:4.11.0
    ```

=== "Helm"

    Install the proxy and the agent with the Helm charts in the repository's
    [`charts/`](https://github.com/pambrose/prometheus-proxy/tree/master/charts) directory. They run the
    Docker Hub images; clone the repository at the release whose images they run to use them:

    ```bash
    git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 \
      https://github.com/pambrose/prometheus-proxy.git
    cd prometheus-proxy
    ```

## 2. Start the Proxy { #start-the-proxy }

The proxy runs outside the firewall, beside Prometheus. As started here, it accepts any agent and answers any scrape,
with no TLS, token, or login. Try it on a network you trust. Before either port is open to a network you don't, add
TLS and a token, as in [Security](security/index.md).

=== "JAR"

    It runs in your terminal, and logs there, until you stop it with Ctrl+C:

    ```bash
    java -jar prometheus-proxy.jar
    ```

    ??? info "Keep it running"

        `nohup` keeps the proxy running after you close the terminal. Send its output to a log file, and save its
        process ID so you can stop it later:

        ```bash
        nohup java -jar prometheus-proxy.jar > proxy.log 2>&1 &
        echo $! > proxy.pid
        ```

        | To | Run |
        |---|---|
        | Follow its log | `tail -f proxy.log` |
        | Stop it | `kill "$(cat proxy.pid)"` |

        Nothing restarts it if it exits or the machine reboots. For that, use the Homebrew or Docker tab, or run it
        under your system's service manager, as in [Running as a service](production.md#running-as-a-service).

=== "Homebrew"

    It runs in your terminal, and logs there, until you stop it with Ctrl+C:

    ```bash
    prometheus-proxy
    ```

    ??? info "Keep it running"

        `brew services` runs the proxy with `$(brew --prefix)/etc/prometheus-proxy.conf`, which the formula installs
        as a starting point, and starts it again at login. Set the ports and agent authentication there first; to try
        that config in your terminal, run `prometheus-proxy --config "$(brew --prefix)/etc/prometheus-proxy.conf"`.

        ```bash
        # Start it now and at every login, then check that it's running:
        brew services start prometheus-proxy
        brew services info prometheus-proxy
        ```

        | To | Run |
        |---|---|
        | Follow its log | `tail -f "$(brew --prefix)/var/log/prometheus-proxy.log"` |
        | Pick up an edited config | `brew services restart prometheus-proxy` |
        | Stop it, and no longer start it at login | `brew services stop prometheus-proxy` |
        | Remove it | `brew uninstall prometheus-proxy` |

=== "Docker"

    Docker publishes a port past a host firewall such as ufw, so the scrape port, which has no authentication, is
    published on your host's `127.0.0.1` only, for a Prometheus on the same host, and the agents' port on every
    interface, for agents on other hosts. The container runs attached to your terminal, and logs there, until you stop
    it with Ctrl+C; `--rm` then removes it:

    ```bash
    docker run --rm -p 127.0.0.1:8080:8080 -p 50051:50051 \
      pambrose/prometheus-proxy:4.11.0
    ```

    For a Prometheus on another host, publish the scrape port on a private address it can reach instead
    (`-p 10.0.0.5:8080:8080`), as the Docker page's [Production Setup](docker.md#production-setup) does.

    ??? info "Keep it running"

        `--detach` starts the container and returns, and `--restart unless-stopped` starts it again if it exits or
        Docker restarts, until you stop it. Docker doesn't allow `--rm` with `--restart`, so the stopped container
        stays until you remove it:

        ```bash
        docker run --detach --name prometheus-proxy --restart unless-stopped \
          -p 127.0.0.1:8080:8080 -p 50051:50051 \
          pambrose/prometheus-proxy:4.11.0
        # Check that it started:
        docker logs prometheus-proxy
        ```

        | To | Run |
        |---|---|
        | Follow its log | `docker logs --follow prometheus-proxy` |
        | Restart it | `docker restart prometheus-proxy` |
        | Stop it, and no longer restart it | `docker stop prometheus-proxy` |
        | Remove the stopped container | `docker rm prometheus-proxy` |

=== "Helm"

    Install the proxy in the cluster where Prometheus runs; Kubernetes keeps it running:

    ```bash
    helm install prometheus-proxy ./charts/prometheus-proxy \
      --namespace monitoring --create-namespace
    # Wait until it's up:
    kubectl --namespace monitoring rollout status deployment/prometheus-proxy
    ```

    Prometheus scrapes it at `prometheus-proxy.monitoring.svc:8080`, and agents in the same cluster
    connect to `prometheus-proxy.monitoring.svc:50051`. For agents in other clusters, add
    `--set agentService.enabled=true`. It exposes the gRPC port through a LoadBalancer Service,
    `prometheus-proxy-agents`.

    | To | Run |
    |---|---|
    | Follow its log | `kubectl --namespace monitoring logs --follow deployment/prometheus-proxy` |
    | Remove it | `helm uninstall prometheus-proxy --namespace monitoring` |

Its log says when it's up:

``` { .text .pp-output .pp-output--ok title="The proxy's log" }
Listening for gRPC traffic on port 50051 using plaintext
Responding at http://0.0.0.0:8080
All Proxy services healthy
```

Embedding the agent in your app? The proxy is all you need from this page: go back to your [Embed](embed/index.md)
guide, whose agent takes the place of step 3's.

## 3. Start the Agent { #start-the-agent }

The agent runs inside the firewall, beside your services. A config file says which of their metrics endpoints it
serves, and at which path on the proxy.

### Create an Agent Config

[HOCON](glossary.md#hocon) is the format of the proxy's and the agent's config files: JSON that also allows comments,
unquoted strings, and dotted keys such as `proxy.hostname`.

Create a file called `./agent.conf`. Each entry in its `pathConfigs` serves one endpoint: Prometheus scrapes the entry's
`path` on the proxy, and the agent fetches its `url`:

=== "JAR"

    ```hocon
    --8<-- "GettingStarted.txt:quick-start-agent"
    ```

    Or download [`examples/agent.conf`](examples.md#production-agent-agentconf), which sets the same proxy and
    endpoint, with the agent's production settings ready to turn on:

    ```bash
    curl -fL -o agent.conf https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.11.0/examples/agent.conf
    ```

=== "Homebrew"

    ```hocon
    --8<-- "GettingStarted.txt:quick-start-agent"
    ```

    Or download [`examples/agent.conf`](examples.md#production-agent-agentconf), which sets the same proxy and
    endpoint, with the agent's production settings ready to turn on:

    ```bash
    curl -fL -o agent.conf https://raw.githubusercontent.com/pambrose/prometheus-proxy/4.11.0/examples/agent.conf
    ```

=== "Docker"

    In a container, `localhost` is the container itself. So the `url` names the machine Docker runs on,
    `host.docker.internal`, which the `docker run` below defines on Linux too. To try it all on one machine, use it
    for `proxy.hostname` as well:

    ```hocon
    agent {
      proxy.hostname = "proxy-host.example.com"

      pathConfigs: [
        {
          name: "My App metrics"
          path: my_app_metrics
          url: "http://host.docker.internal:9100/metrics"
        }
      ]
    }
    ```

=== "Helm"

    In a pod, `localhost` is the agent itself, so the `url` names the app's Service. The chart sets the proxy, below:

    ```hocon
    agent {
      pathConfigs: [
        {
          name: "My App metrics"
          path: my_app_metrics
          url: "http://my-app.default.svc.cluster.local:9100/metrics"
        }
      ]
    }
    ```

    A Service sends each scrape to any one of its pods, so name one only for an app with one pod. For more, see
    [Scraping an App with Several Pods](kubernetes.md#scraping-an-app-with-several-pods).

### Run the Agent { #start-it }

=== "JAR"

    Run it in a second terminal, where it logs until you stop it with Ctrl+C:

    ```bash
    java -jar prometheus-agent.jar --config agent.conf
    ```

    `--proxy proxy-host.example.com` names the proxy on the command line instead, and overrides the file's
    `agent.proxy.hostname`.

    ??? info "Keep it running"

        `nohup` keeps the agent running after you close the terminal. Send its output to a log file, and save its
        process ID so you can stop it later:

        ```bash
        nohup java -jar prometheus-agent.jar --config agent.conf > agent.log 2>&1 &
        echo $! > agent.pid
        ```

        | To | Run |
        |---|---|
        | Follow its log | `tail -f agent.log` |
        | Stop it | `kill "$(cat agent.pid)"` |

        To pick up an edited `./agent.conf`, stop the agent and start it again. Nothing restarts it if it exits or the
        machine reboots. For that, use the Homebrew or Docker tab, or run it under your system's service manager, as
        in [Running as a service](production.md#running-as-a-service).

=== "Homebrew"

    Run it in a second terminal, where it logs until you stop it with Ctrl+C:

    ```bash
    prometheus-agent --config agent.conf
    ```

    `--proxy proxy-host.example.com` names the proxy on the command line instead, and overrides the file's
    `agent.proxy.hostname`.

    ??? info "Keep it running"

        `brew services` runs the agent with `$(brew --prefix)/etc/prometheus-agent.conf` and starts it again at
        login. The formula installs a starting point there with no paths, so copy your `./agent.conf` over it first.
        The service passes no `--proxy`, so the file's `agent.proxy.hostname` decides which proxy the agent connects
        to:

        ```bash
        cp agent.conf "$(brew --prefix)/etc/prometheus-agent.conf"
        # Start it now and at every login, then check that it's running:
        brew services start prometheus-agent
        brew services info prometheus-agent
        ```

        | To | Run |
        |---|---|
        | Follow its log | `tail -f "$(brew --prefix)/var/log/prometheus-agent.log"` |
        | Pick up an edited config | `brew services restart prometheus-agent` |
        | Stop it, and no longer start it at login | `brew services stop prometheus-agent` |
        | Remove it | `brew uninstall prometheus-agent` |

=== "Docker"

    Run it in a second terminal, where it logs until you stop it with Ctrl+C; `--rm` then removes the container.
    `--add-host` defines `host.docker.internal` on Linux; Docker Desktop has it already:

    ```bash
    docker run --rm \
      --add-host=host.docker.internal:host-gateway \
      --mount type=bind,source="$(pwd)"/agent.conf,target=/app/agent.conf \
      --env AGENT_CONFIG=agent.conf \
      pambrose/prometheus-agent:4.11.0
    ```

    If Docker's config names an HTTP proxy, the agent goes out through it. For a proxy on the same machine, add
    `--env NO_PROXY=host.docker.internal`; see [Docker's HTTP Proxy](docker.md#dockers-http-proxy).

    ??? info "Keep it running"

        `--detach` starts the container and returns, and `--restart unless-stopped` starts it again if it exits or
        Docker restarts, until you stop it. Docker doesn't allow `--rm` with `--restart`, so the stopped container
        stays until you remove it:

        ```bash
        docker run --detach --name prometheus-agent --restart unless-stopped \
          --add-host=host.docker.internal:host-gateway \
          --mount type=bind,source="$(pwd)"/agent.conf,target=/app/agent.conf \
          --env AGENT_CONFIG=agent.conf \
          pambrose/prometheus-agent:4.11.0
        # Check that it connected:
        docker logs prometheus-agent
        ```

        | To | Run |
        |---|---|
        | Follow its log | `docker logs --follow prometheus-agent` |
        | Pick up an edited `./agent.conf` | `docker restart prometheus-agent` |
        | Stop it, and no longer restart it | `docker stop prometheus-agent` |
        | Remove the stopped container | `docker rm prometheus-agent` |

=== "Helm"

    Install the agent with the `./agent.conf` above; Kubernetes keeps it running. The chart's `proxy.hostname` is the
    proxy's gRPC address, as `host:port`. In the proxy's cluster, that's the proxy's Service:

    ```bash
    helm install prometheus-agent ./charts/prometheus-agent \
      --set proxy.hostname=prometheus-proxy.monitoring.svc:50051 \
      --set-file config=agent.conf
    # Wait until it's up:
    kubectl rollout status deployment/prometheus-agent
    ```

    From another cluster, set `proxy.hostname` to the external address of the proxy's LoadBalancer Service, with
    `:50051`. The proxy's chart creates that Service, `prometheus-proxy-agents`, when installed with
    `--set agentService.enabled=true`. In the proxy's cluster, its `EXTERNAL-IP` column shows the address:

    ```bash
    kubectl --namespace monitoring get service prometheus-proxy-agents
    ```

    | To | Run |
    |---|---|
    | Follow its log | `kubectl logs --follow deployment/prometheus-agent` |
    | Remove it | `helm uninstall prometheus-agent` |

    See [Kubernetes](kubernetes.md#installing-with-helm) for TLS, agent tokens, and discovery.

Its log says when it has connected and registered each path:

``` { .text .pp-output .pp-output--ok title="The agent's log" }
Connected to proxy at proxy-host.example.com:50051 using plaintext
Registered http://localhost:9100/metrics as /my_app_metrics with labels {} (static)
```

If it logs `Cannot connect to proxy at …` instead, it can't reach the proxy's port 50051. Check the proxy's address
the agent was given, and that the agent's host may connect out to that port; the agent keeps trying every 3 seconds.
See [Agent Can't Connect to the Proxy](troubleshooting.md#agent-cant-connect-to-the-proxy).

## 4. Configure Prometheus { #configure-prometheus }

Add a job that scrapes the agent's path on the proxy. The `metrics_path` is the `path` in the agent's `pathConfigs`:

```yaml
scrape_configs:
  - job_name: 'my-app'
    metrics_path: '/my_app_metrics'
    static_configs:
      - targets: ['proxy-host.example.com:8080']
```

With the Docker tab's proxy, whose scrape port is on its host's `127.0.0.1`, the target is `localhost:8080`, scraped
by a Prometheus on that host. On Kubernetes, the target is the proxy's Service, `prometheus-proxy.monitoring.svc:8080`;
with the Prometheus Operator, add a `ServiceMonitor` instead, as in
[Prometheus Integration](kubernetes.md#prometheus-integration).

Then have Prometheus read the job: send it a `SIGHUP`, or `POST` to its `/-/reload` endpoint when it runs with
`--web.enable-lifecycle`.

## 5. Verify { #verify }

Scrape the path through the proxy, as Prometheus will:

=== "JAR"

    ```bash
    curl -i http://proxy-host.example.com:8080/my_app_metrics
    ```

=== "Homebrew"

    ```bash
    curl -i http://proxy-host.example.com:8080/my_app_metrics
    ```

=== "Docker"

    On the proxy's host, where the scrape port is published:

    ```bash
    curl -i http://localhost:8080/my_app_metrics
    ```

=== "Helm"

    The proxy's scrape port is inside the cluster. From your workstation, forward it, scrape through it, and stop the
    forward:

    ```bash
    kubectl --namespace monitoring port-forward service/prometheus-proxy 8080:8080 &
    sleep 2     # give the forward a moment to start
    curl -i http://localhost:8080/my_app_metrics
    kill "$!"   # stop the forward
    ```

<span class="pp-status pp-status--ok">HTTP/1.1 200 OK</span>, followed by the metrics the app serves at
`:9100/metrics`, means every hop works. The proxy answers scrapes, the agent is connected and has registered the path,
and the agent can reach the target.

!!! success "You're done when Prometheus shows `my-app` up"

    After Prometheus's next scrape, open its target page (Status → Target health). It shows `my-app` as up:
    Prometheus is scraping a service behind the firewall, by pull, through the proxy.

If you get anything else, it says which hop failed:

- **`curl` can't connect**: nothing answers on the proxy's port 8080. Check that the proxy is running, and that the
  port is open to you.
- <span class="pp-status pp-status--crit">404 Not Found</span>: no agent has registered the path, or the target itself
  answered 404. Check the agent's log for the `Registered` line ([step 3](#start-it)), and that the path matches the
  agent's `path`. If both are right, check the `url` with `curl` from the agent's host. See
  [404 Not Found](troubleshooting.md#404-not-found).
- <span class="pp-status pp-status--crit">503 Service Unavailable</span>: the agent has the path, but it couldn't
  reach the target, or it was disconnected. Check the `url` with `curl` from the agent's host. See
  [503 Service Unavailable](troubleshooting.md#503-service-unavailable).
- <span class="pp-status pp-status--crit">408 Request Timeout</span>: the target didn't answer within the agent's
  scrape timeout, `agent.scrapeTimeoutSecs`, 15 seconds by default. Prometheus gives up sooner by default, at its
  10-second `scrape_timeout`, and shows `context deadline exceeded` for the target instead. Time the `url` with `curl`
  from the agent's host. If the target is slow but working, raise the timeouts, as in
  [408 Request Timeout and Other Timeouts](troubleshooting.md#scrape-hangs-then-times-out).

[Troubleshooting](troubleshooting.md#prometheus-scrape-returns-an-error) covers every status.

## 6. See It in the Dashboard { #dashboard }

This step is optional: you're done once Prometheus shows `my-app` up. The proxy's [dashboard](web-dashboard.md) puts
every path on one page, beside the agent serving it, its target URL, and its recent scrapes. When a scrape fails, it
shows why.

The dashboard is off by default, so this step restarts the proxy with it on. Nothing else changes, and nothing else
needs restarting:

- **The agent reconnects by itself.** While the proxy is down, it logs `Cannot connect to proxy at …` and tries again
  every 3 seconds. Once the proxy is back, it connects and registers its path again.
- **Prometheus may miss a scrape** during the restart. Then it scrapes as before, with the same job.

The dashboard has no TLS, and no [login](web-dashboard.md#login) until you set a password. So the commands below keep
it local: on the proxy's host, or, with Helm, behind a port-forward.

=== "JAR"

    Stop the proxy with Ctrl+C, and start it again with the dashboard on, listening on the proxy's host only:

    ```bash
    java -jar prometheus-proxy.jar --dashboard --dashboard_host 127.0.0.1
    ```

    If you started it with `nohup`, stop it with `kill "$(cat proxy.pid)"` instead, and start it again the same way,
    with the two flags.

=== "Homebrew"

    Stop the proxy with Ctrl+C, and start it again with the dashboard on, listening on the proxy's host only:

    ```bash
    prometheus-proxy --dashboard --dashboard_host 127.0.0.1
    ```

    If `brew services` runs it, add `dashboard.enabled = true` and `dashboard.host = "127.0.0.1"` to the `proxy` block
    of `$(brew --prefix)/etc/prometheus-proxy.conf` instead, and run `brew services restart prometheus-proxy`.

=== "Docker"

    Stop the container with Ctrl+C, and run it again with the dashboard on, its port published on your host's
    `127.0.0.1` only:

    ```bash
    docker run --rm -p 127.0.0.1:8080:8080 -p 50051:50051 \
      -p 127.0.0.1:8094:8094 --env DASHBOARD_ENABLED=true \
      pambrose/prometheus-proxy:4.11.0
    ```

    The proxy warns that the dashboard has no login and listens on all interfaces. Inside the container it has to, for
    Docker to reach it; the `127.0.0.1:` before the published port is what keeps it on your host. If the container
    runs detached, remove it with `docker rm --force prometheus-proxy`, and run it again with the same two additions.

=== "Helm"

    Upgrade the release with the dashboard on. The chart has the dashboard listen on the pod's loopback
    (`dashboard.host`, `127.0.0.1`) and leaves it off the Service, so only `kubectl port-forward` reaches it:

    ```bash
    helm upgrade prometheus-proxy ./charts/prometheus-proxy \
      --namespace monitoring --reuse-values --set dashboard.enabled=true
    kubectl --namespace monitoring rollout status deployment/prometheus-proxy
    # Forward the dashboard's port until you stop it with Ctrl+C:
    kubectl --namespace monitoring port-forward deployment/prometheus-proxy 8094:8094
    ```

Open `http://localhost:8094/dashboard/paths`. If your browser runs on another host than the proxy, outside Kubernetes,
first forward the port over SSH. Then open the same address:

```bash
ssh -N -L 8094:127.0.0.1:8094 proxy-host.example.com
```

The **Paths** view lists `/my_app_metrics`, beside the agent serving it and its target URL, the `url` in `./agent.conf`.
The restarted proxy has no scrapes of the path yet, so run [step 5](#verify)'s `curl` again, or wait for Prometheus's
next scrape. The row shows the scrape as it lands, with no reload: its time, its status,
<span class="pp-status pp-status--ok">200</span>, and a green dot in **History**, which keeps the path's last 20
scrapes. A scrape that fails shows its status in red. **Problems only**, above the table, keeps just the paths whose
last scrape failed or whose agent has gone.

<figure markdown="span">
  ![The Basics Demo's Paths view: nine paths, each beside its agent and target URL, every last scrape a 200, and each path's history a row of green dots](images/demo/layout-paths-top.webp#only-dark){ loading=lazy }
  ![The Basics Demo's Paths view: nine paths, each beside its agent and target URL, every last scrape a 200, and each path's history a row of green dots](images/demo/layout-paths-top-light.webp#only-light){ loading=lazy }
  <figcaption>The Basics Demo's Paths view, with nine paths; yours lists one</figcaption>
</figure>

The [Proxy Dashboard](web-dashboard.md) page covers the rest: the **Agents**, **Activity**, and **Settings** views,
Scrape now, and links from each path into other tools, such as Grafana.

## Next Steps

<div class="pp-ways" markdown>

- [Try a demo](demos/index.md)

    One `make up` runs the proxy, its agents, and Prometheus on your laptop, in Docker, with a guided tour. Start with
    the Basics Demo; the Demos page lists the rest: a simulated WAN, nginx, Kubernetes, and apps that embed the agent.

- [Share the dashboard](dashboard-exposure.md)

    Before your team opens it: a login, a reverse proxy in front of it, the ports to firewall, and running it on an HA
    pair.

- [Configure the agent](configuration/agent.md)

    Several endpoints from one agent, labels, filters, discovery, failover, a config served from a URL, and every
    other setting.

- [Secure it](security/index.md)

    TLS between the proxy and its agents, agent tokens, an identity for each team's agents, and forwarding a target's
    credentials.

- [Run it in production](production.md)

    A checklist for running it for real, with the Docker and Kubernetes pages for each.

- [Embed the agent](embed/index.md)

    Run the agent inside a JVM app, by hand or through the Ktor plugin or the Spring Boot starter, or inside a Go
    or Rust program.

</div>
