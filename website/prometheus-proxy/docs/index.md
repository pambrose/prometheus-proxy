---
icon: lucide/house
# The page has three short sections, which a scroll finds, so it has no table of contents
hide:
  - toc
---

# Prometheus Proxy

Enable Prometheus to scrape metrics endpoints behind firewalls.
{ .pp-lede }

[Prometheus](https://prometheus.io) uses a pull model for collecting metrics. This is problematic when a firewall
separates the Prometheus server from its metrics endpoints. **Prometheus Proxy** solves this by using a persistent
gRPC connection initiated from inside the firewall, preserving Prometheus's native pull-based architecture.

## How It Works

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: How Prometheus Proxy works
  accDescr {
    Outside the firewall, Prometheus scrapes the proxy over HTTP. Inside the firewall, the agent connects out to the
    proxy over a gRPC stream, outbound only, so the firewall opens no inbound port, and fetches metrics over HTTP from
    three apps, each at :9100/metrics.
  }
  P[Prometheus] -->|HTTP scrape| Proxy
  %% The agent opens the gRPC stream, so its arrow points up, into the proxy, and its label says the connection is
  %% outbound only, as the demos' diagrams do, so the arrow doesn't read as the agent pushing metrics. Mermaid has no
  %% reverse arrow, and an Agent --> Proxy edge pinned under the proxy by an invisible link drew a second edge beside
  %% it, which bent this one and set it off the boxes' centers. A two-headed edge keeps the proxy above the agent on one
  %% straight line, and the linkStyle below (this is edge 1, counting from 0) drops its arrowhead at the agent's end.
  %% The label breaks after the comma, where Mermaid's own wrap left "only" alone on the second line.
  Proxy <-->|"gRPC stream,<br>outbound only"| Agent
  %% Mermaid draws the first of these edges in the middle, the second to its right, and the third to its left, so
  %% App 2's comes first and the apps read 1, 2, 3.
  Agent -->|HTTP fetch| E2[App 2 :9100/metrics]
  Agent -->|HTTP fetch| E3[App 3 :9100/metrics]
  Agent -->|HTTP fetch| E1[App 1 :9100/metrics]

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge. Mermaid's subGraphTitleMargin moved the titles down without growing the zones, and moved the
  %% edges' labels onto their arrowheads.
  subgraph Outside ["<br>Outside Firewall"]
    P
    Proxy
  end

  %% The gRPC edge runs up the middle, where Mermaid centers a zone's title, so trailing em spaces set this title
  %% to the left of the edge rather than under it.
  subgraph Inside ["<br>Inside Firewall#8195;#8195;#8195;#8195;#8195;#8195;#8195;#8195;#8195;#8195;"]
    Agent
    E1
    E2
    E3
  end

  linkStyle 1 marker-end:none
```

The system comprises two components:

- **Proxy** — runs outside the firewall alongside Prometheus. Accepts scrape requests from Prometheus
  on HTTP (port 8080) and communicates with agents via gRPC (port 50051).
- **Agent** — runs inside the firewall with monitored services. Initiates an *outbound* gRPC
  connection to the proxy and responds to scrape requests by fetching metrics from local endpoints.

## Why Prometheus Proxy

- **No inbound ports.** The agent dials out to the proxy, and nothing outside can reach in. It works across a
  corporate firewall, between clouds or VPCs, and out of a Kubernetes cluster.
- **Prometheus still pulls.** Prometheus scrapes the proxy like any other target, on its own intervals and timeouts:
  no push gateway, no VPN. You point a scrape job at the proxy, and an inner Prometheus's `/federate` can be scraped
  the same way.
- **One proxy for every team.** One proxy serves many agents, each with many paths.
  [Per-agent identities](security/index.md#per-agent-identities-and-path-authorization) limit each team to its own
  paths, with optional TLS and mutual auth, and a [live dashboard](web-dashboard.md) shows whose agent serves what.
- **Targets change without restarts.** Agents reread a
  [watched file](configuration/agent.md#dynamic-target-discovery), so a generated target list for a changing fleet
  takes effect at runtime.
- **Built for the WAN link.** Agents [drop unwanted metric families](configuration/agent.md#metric-filtering) before
  they cross it. They also [fail over](production.md#high-availability) across an ordered list of proxies, and go back
  to a recovered primary when they next reconnect.
- **Inside your app, if you want.** The agent can [run inside a JVM app](embedded-agent.md), by hand or through the
  [Ktor plugin](ktor-plugin.md) or the [Spring Boot starter](spring-boot-starter.md), with its settings in code, so an
  app on a [cloud platform](cloud-platforms.md) needs no secret files.

## Next Steps

<div class="pp-ways" markdown>

- [Install it](getting-started.md)

    Run the proxy beside Prometheus and an agent beside your services, from the JAR, Homebrew, Docker, or Helm, and
    point Prometheus at the proxy.

- [Try a demo](basics-demo.md)

    With Docker and git, one `make up` runs the proxy, three agents behind a simulated firewall, Prometheus, and
    Grafana, with a guided tour. Six more are under Demos and Embed in the navigation.

- [Onboard a team](security/index.md#onboarding-a-team)

    Give each team's agents an identity of their own, scoped to the paths they may register, so one proxy serves every
    team.

- [Fix a failing scrape](troubleshooting.md)

    When Prometheus gets a 404, 502, or 503 from the proxy, or an agent won't connect or register, start from the
    symptom and find what to check.

</div>
