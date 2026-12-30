---
icon: lucide/house
# The page's title, which names it in a browser tab, a link's preview, and search, is the product's name; its H1
# says what the product does, where it repeated the header's name just above it
title: Prometheus Proxy
# The page has four short sections, which a scroll finds, so it has no table of contents
hide:
  - toc
---

# Scrape Behind the Firewall

Prometheus Proxy lets Prometheus scrape metrics endpoints behind a firewall.
{ .pp-lede .pp-home }

[Prometheus](https://prometheus.io) pulls metrics, so it has to reach every endpoint it scrapes. Prometheus Proxy
starts the connection from inside the firewall instead. An agent there connects out to a proxy beside Prometheus and
holds that gRPC connection open. Prometheus scrapes the proxy, which sends each scrape down the connection for the
agent to fetch.

[Watch the five-minute video][video] to see it work, with the agent beside an app in any language, or inside a Java or
Kotlin one.

[![Watch the video on YouTube: See behind the firewall](images/video-thumbnail.webp){ width=1280 height=720 style="width: 27rem" }][video]

[video]: https://youtu.be/jYlvJiahM5w

## How It Works

``` mermaid
---
config:
  flowchart:
    curve: linear
    minNodeWidth: 60
    nodeSpacing: 30
---
graph TB
  accTitle: How Prometheus Proxy works
  accDescr {
    Outside the firewall, Prometheus scrapes the proxy over HTTP. Inside the firewall, the agent connects out to the
    proxy over a gRPC stream, outbound only, so the firewall opens no inbound port, and fetches metrics over HTTP from
    three apps, each at :9100/metrics.
  }
  P[Prometheus] -->|HTTP scrape, :8080| Proxy
  %% The agent opens the gRPC stream, so its arrow points up, into the proxy, and its label says the connection is
  %% outbound only, as the demos' diagrams do, so the arrow doesn't read as the agent pushing metrics. Mermaid has no
  %% reverse arrow, and an Agent --> Proxy edge pinned under the proxy by an invisible link drew a second edge beside
  %% it, which bent this one and set it off the boxes' centers. A two-headed edge keeps the proxy above the agent on one
  %% straight line, and the linkStyle below (this is edge 1, counting from 0) drops its arrowhead at the agent's end.
  %% The label breaks after the comma, where Mermaid's own wrap left "only" alone on the second line.
  Proxy <-->|"gRPC to :50051,<br>outbound only"| Agent
  %% Mermaid draws the first of these edges in the middle, the second to its right, and the third to its left, so
  %% App 2's comes first and the apps read 1, 2, 3.
  Agent -->|fetch :9100| E2[App 2]
  Agent -->|fetch :9100| E3[App 3]
  Agent -->|fetch :9100| E1[App 1]

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge. Mermaid's subGraphTitleMargin moved the titles down without growing the zones, and moved the
  %% edges' labels onto their arrowheads.
  subgraph Outside ["<br>Outside Firewall"]
    P
    Proxy
  end

  %% The gRPC edge runs up the middle, where Mermaid centers a zone's title, so the title-start class below sets this
  %% title in the gap beside the edge (javascripts/diagrams.js). The firewall class draws this zone's edge, the
  %% firewall, in the accent, and product the proxy's and the agent's boxes; every other box is neutral.
  subgraph Inside ["<br>Inside Firewall"]
    Agent
    E1
    E2
    E3
  end

  linkStyle 1 marker-end:none
  class Inside title-start
  class Inside firewall
  class Proxy,Agent product
```

Prometheus Proxy has two parts:

- **The proxy** runs outside the firewall, beside Prometheus. Prometheus scrapes it over HTTP, on port 8080, and
  agents connect to it over gRPC, on port 50051.
- **The agent** runs inside the firewall, beside your services, and connects out to the proxy. It gives each service
  a path on the proxy, such as `/app1_metrics`. When Prometheus scrapes `proxy:8080/app1_metrics`, the agent fetches
  that service's metrics.

## When a Scrape Fails

The proxy's [dashboard](web-dashboard.md) shows why on one page. It lists each path beside the agent that serves it,
its target URL, and how its recent scrapes went.

<figure class="pp-shot-excerpt" markdown="span">
  ![Four rows of the proxy's Paths view, each a path with its last scrape's status and its history: catalog_metrics and orders_metrics scraped with a 200 and 100% of their recent scrapes, inventory_metrics' last scrape a 408 and 76%, and payments_metrics' a 500 and 72%](images/demo/outage-rows.webp#only-dark){ loading=lazy data-src="images/demo/outage.webp#only-dark" data-title="The Paths view in the Basics Demo during an outage" }
  ![Four rows of the proxy's Paths view, each a path with its last scrape's status and its history: catalog_metrics and orders_metrics scraped with a 200 and 100% of their recent scrapes, inventory_metrics' last scrape a 408 and 76%, and payments_metrics' a 500 and 72%](images/demo/outage-rows-light.webp#only-light){ loading=lazy data-src="images/demo/outage-light.webp#only-light" data-title="The Paths view in the Basics Demo during an outage" }
  <figcaption>The Path, Status, and History columns of four paths in the Basics Demo's Paths view: inventory's scrapes
  timing out with a 408, and payments' failing with a 500</figcaption>
</figure>

## Why Prometheus Proxy

- **No inbound firewall ports.** The agent initiates a gRPC connection to the proxy, and nothing outside can reach in.
  It works across a corporate firewall, between clouds or VPCs, and out of a Kubernetes cluster.
- **Prometheus still pulls.** Prometheus scrapes the proxy like any other target, on its own intervals and timeouts:
  no push gateway, no VPN. You point a scrape job at the proxy, and an inner Prometheus's `/federate` can be scraped
  the same way.
- **One proxy for every team.** One proxy serves many agents, each with many paths.
  [Per-agent identities](security/index.md#per-agent-identities-and-path-authorization) limit each team to its
  paths, with optional TLS and mutual auth. A [live dashboard](web-dashboard.md) shows whose agent serves what.
- **Targets change without restarts.** Agents reread a
  [watched file](configuration/agent.md#dynamic-target-discovery), so a generated target list for a changing fleet
  takes effect at runtime.
- **Built for the WAN link.** Agents [drop unwanted metric families](configuration/agent.md#metric-filtering) before
  they cross it. They also [fail over](production.md#high-availability) across an ordered list of proxies, and go back
  to a recovered primary when they next reconnect.
- **Inside your app, if you want.** The agent can [run inside a JVM app](embedded-agent.md), by hand or through the
  [Ktor plugin](ktor-plugin.md) or the [Spring Boot starter](spring-boot-starter.md), or inside a
  [Go](go-agent.md) or [Rust](rust-agent.md) program. It reads the app's metrics registry
  [in-process](embedded-agent.md#metrics-served-in-process), so the app needs no `/metrics` endpoint, and takes its
  settings in code, so an app on a [cloud platform](cloud-platforms.md) needs no secret files.

## Next Steps

<div class="pp-ways" markdown>

- [Run the Quick Start](getting-started.md)

    Install the proxy beside Prometheus and an agent beside your services, from the JAR, Homebrew, Docker, or Helm,
    and watch Prometheus scrape through them.

- [Try a demo](demos/index.md)

    One `make up` runs the proxy, its agents, and Prometheus on your laptop, in Docker, with a guided tour. Start with
    the Basics Demo; the Demos page lists eight more: a simulated WAN, nginx, Kubernetes, and five apps that embed the
    agent.

- [Embed the agent in a JVM, Go, or Rust app](embed/index.md)

    Run the agent inside your app, set up in code or by the Ktor plugin or the Spring Boot starter. It reads the
    app's metrics registry in-process, so the app needs no `/metrics` endpoint.

- [Onboard a team](onboarding.md)

    Give each team's agents a separate identity, scoped to the paths they may register, so one proxy serves every
    team.

- [Fix a failing scrape](troubleshooting.md)

    Find what to check from what you see: a 404, 408, or 503 from the proxy, or an agent that won't connect or
    register.

</div>
