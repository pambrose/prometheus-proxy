---
icon: lucide/network
description: >-
  A demo that puts a simulated WAN between two agents and a proxy and its standby, and shows what a far, thin, dead,
  flaky, or missing link does, and how the proxy and agents cope.
---

# Network Demo

The [Basics Demo](basics-demo.md) shows the proxy, its dashboard, and Grafana with a perfect network between the agents
and the proxy. This second demo puts a simulated WAN there, the link through the firewall that the product exists to
cross, and shows what a far, thin, dead, flaky, or missing link does, and how the proxy and agents cope. Every
screenshot on this page comes from it.

The WAN is [Toxiproxy](https://github.com/Shopify/toxiproxy), with four links: one from each agent to each proxy. Each
agent lists its link to the primary proxy first and its link to the standby second, so the dashboards name the link an
agent connected through. Each agent serves a [direct agent
dashboard](agent-dashboard.md#direct-and-relayed-agent-dashboards) too, on a separate port, which shows the agent's side
of each failure: the endpoint it's trying, the error it got from each, and what happened, in order.

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: The Network Demo's containers
  accDescr {
    Outside the firewall, Grafana on port 3100 reads Prometheus on 9190, which discovers and scrapes paths through
    the primary proxy, dashboard 8194, and the standby proxy, dashboard 8195. Inside the firewall, agent-hq and
    agent-branch, dashboards 8196 and 8197, connect over gRPC through a simulated WAN, Toxiproxy, whose primary
    links reach the primary proxy and whose standby links reach the standby, and they fetch metrics over HTTP from
    network-app's simulated services.
  }
  G[Grafana :3100] --> P[Prometheus :9190]
  P -->|discovery and scrapes| Proxy[Proxy, dashboard :8194]
  P -->|discovery and scrapes| Standby[Standby proxy, dashboard :8195]
  %% Each agent connects out, through the WAN, so its edges' arrowheads point toward the proxies. Each is written from
  %% the upper end, which keeps the lower end below it, as a two-way edge whose other arrowhead linkStyle takes off.
  %% Written from the lower end, an edge needed an invisible link to keep that order, and the layout bent it around the
  %% link.
  Proxy <-->|primary links| WAN[WAN: Toxiproxy]
  Standby <-.->|standby links| WAN
  WAN <-->|gRPC| HQ[agent-hq, dashboard :8196]
  WAN <-->|gRPC| Branch[agent-branch, dashboard :8197]
  HQ -->|HTTP fetch| App[network-app: simulated services]
  Branch -->|HTTP fetch| App
  linkStyle 3,4,5,6 marker-end:none

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge. Mermaid's subGraphTitleMargin moved the titles down without growing the zones, and moved the
  %% edges' labels onto their arrowheads.
  subgraph Outside ["<br>Outside Firewall"]
    G
    P
    Proxy
    Standby
  end

  %% The firewall class draws this zone's edge, the firewall, in the accent, and product the proxies' and the agents'
  %% boxes, as on the home page (javascripts/diagrams.js).
  subgraph Inside ["<br>Inside Firewall"]
    HQ
    Branch
    App
  end
  class Inside firewall
  class Proxy,Standby,HQ,Branch product
```

## Running It

On macOS or Linux, the demo needs [Docker](https://docs.docker.com/get-started/get-docker/) with Compose v2, `git`, GNU
`make`, and `curl`, as the [Demos](demos/index.md) page says.

`make up` runs the latest release's proxy and agent images, from Docker Hub. Until a release with everything the demo
shows is on Docker Hub, it builds them from the checkout instead, which needs a JDK 17 or later, as `make up-local`
always does.

Clone the repository at the latest release, then run the demo's commands from its directory, where `make help` lists its
targets:

```bash
git clone -c advice.detachedHead=false --depth 1 --branch 4.11.0 https://github.com/pambrose/prometheus-proxy.git
cd prometheus-proxy/demos/network
make up      # pulls the images, starts everything, prints the screens page's URL
make tour    # walks through the guided tour, pausing before each step
make down    # stops it and removes its containers and network
```

The first `make up` pulls the proxy, agent, Prometheus, Grafana, Zipkin, Toxiproxy, and Python images, which takes a few
minutes. After that it starts in under a minute, and runs without a network connection.

Then open the standby proxy's [screens page](screens-page.md#screens), <http://localhost:8195/>, one browser tab that
holds every screen in the demo, each in a separate tab: both proxies' dashboards, each agent's direct agent dashboard,
Prometheus, Grafana, and Zipkin. The standby serves it, since no part of the tour stops the standby, while the primary
stops in [a scenario below](#the-primary-proxy-stops-and-the-agents-fail-over-to-the-standby); `./demo.sh proxy-down
proxy-standby` takes the page down with it. An agent also gets a relayed agent dashboard, a tab marked with a signal,
which the standby shows through the agent's connection ([relayed agent dashboards](screens-page.md#agent-screens)) once
the agent connects to it, as it does when the primary stops. `make open` opens it, and the tour's links open in it.

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8195/> | `NETWORK_DEMO_STANDBY_DASHBOARD_PORT` |
| Proxy dashboard | <http://localhost:8194/dashboard> | `NETWORK_DEMO_DASHBOARD_PORT` |
| Standby proxy's dashboard | <http://localhost:8195/dashboard> | `NETWORK_DEMO_STANDBY_DASHBOARD_PORT` |
| agent-hq's direct dashboard | <http://localhost:8196/dashboard> | `NETWORK_DEMO_HQ_DASHBOARD_PORT` |
| agent-branch's direct dashboard | <http://localhost:8197/dashboard> (its connection at `/connection`, its history at `/activity`) | `NETWORK_DEMO_BRANCH_DASHBOARD_PORT` |
| Grafana (no sign-in needed; admin / admin to edit) | <http://localhost:3100> | `NETWORK_DEMO_GRAFANA_PORT` |
| Prometheus | <http://localhost:9190> (alerts at `/alerts`) | `NETWORK_DEMO_PROMETHEUS_PORT` |
| The proxy's service discovery | <http://localhost:8180/discovery> | `NETWORK_DEMO_PROXY_PORT` |
| Zipkin | <http://localhost:9511/zipkin/> | `NETWORK_DEMO_ZIPKIN_PORT` |

Each port is the [Basics Demo](basics-demo.md)'s plus 100, so the demos can run side by side. If a port is already
taken, set its variable from the table for `make up`, for example `NETWORK_DEMO_GRAFANA_PORT=3101 make up`. `make up`
saves it in `docker/.env`, which every later command and docker compose read, so you set it once; delete its line there
to go back to the default. The proxy dashboard's links into Prometheus and Grafana keep the default ports
(`config/proxy.conf`), so they open a new tab there rather than the tool's tab.

Every port binds to `127.0.0.1` only. The dashboards run without their login, and Grafana uses its default admin
password, so this setup is for a laptop, not for anything shared.

## What's Running

| Service | Role |
|---|---|
| `proxy` | The proxy, outside the firewall, with its dashboard and [service discovery](service-discovery.md) on. |
| `proxy-standby` | The standby: the same config, with a separate dashboard. It serves nothing until an agent can't connect to the primary. |
| `wan` | Toxiproxy: the four links, `hq-to-proxy`, `hq-to-standby`, `branch-to-proxy`, and `branch-to-standby`. The proxies see every agent at the WAN's address, as they would behind a NAT. |
| `agent-hq` | The agent at headquarters: two small services and its own metrics. The scenarios that degrade one agent's links leave its links alone, so it is the steady reference. Its [direct dashboard](agent-dashboard.md) is on, on port 8196. |
| `agent-branch` | The agent at a branch office: a small shipping service, its own metrics, and an inventory service whose payload is about 496,000 characters, about 56 KB gzipped, so the agent sends it in chunks. Its [direct dashboard](agent-dashboard.md) is on, on port 8197, and shows the agent's side of each scenario. |
| `network-app` | The simulated services. Their traffic follows a 5-minute "day", so the graphs move. |
| `prometheus` | Scrapes every agent's paths through whichever proxy advertises them, every 5 seconds with a 4-second timeout, and both proxies' own metrics directly, from its side of the WAN. It loads a few fast demo alerts. |
| `grafana` | Opens on the demo's dashboard: scrape time per agent, target health, payload size, connects, connected agents per proxy, evictions, bytes a filter saved, and firing alerts. |
| `zipkin` | Receives a span from every proxy and agent for each gRPC call between them but heartbeats and the stream of path notices, and each scrape's spans. |

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to where this page covers it.

| Part | What it shows | Why it matters |
|---|---|---|
| 1. Two agents reach the proxy over a simulated WAN | Two agents, each with a link to a primary and a standby proxy, and the agent's dashboard listing them in failover order | The healthy baseline, and the agent's side of its connection |
| 2. [A high-latency link](#a-high-latency-link-slows-scrapes-but-nothing-fails) | 250 ms each way adds about half a second to each scrape, and every scrape succeeds | The connection is already open, so a far site costs one round trip |
| 3. [A low-bandwidth link and a filter](#a-low-bandwidth-link-fails-scrapes-filtering-at-the-agent-fixes-it) | A thin link makes a large payload miss Prometheus's timeout, until the agent drops a metric family no one uses | Filtering at the agent saves bandwidth, storage, and query cost |
| 4. [Failover to the standby](#the-primary-proxy-stops-and-the-agents-fail-over-to-the-standby) | Both agents move to the standby within seconds, and an alert says they're off their primary | Failover needs no operator |
| 5. [A link goes silent](#a-link-goes-silent-the-agent-detects-it-and-fails-over) | A link that drops traffic without closing: the agent gives up on it, and fails over, while the proxy evicts it | A NAT or firewall that silently drops a connection is caught by timeouts alone |
| 6. [A flaky link, traced in Zipkin](#a-link-that-keeps-dropping-the-agent-reconnects-traced-in-zipkin) | A link that closes every 15 seconds; the agent reconnects in milliseconds, and Zipkin shows each reconnect | A flapping link costs one scrape per drop, and tracing shows where |
| 7. [The whole WAN goes down](#the-whole-wan-goes-down-an-alert-fires-and-the-agents-reconnect) | Both agents lose both proxies; their targets leave discovery, one alert fires, and they reconnect when it's back | An outage raises one clear alert, not a wall of red targets |

## Scenarios

The scenarios that change one agent's links change agent-branch's unless they're given `agent-hq`, and `./demo.sh heal`
ends each scenario: it removes every change to the WAN, brings back every link and proxy, and returns any agent on the
standby to the primary. The proxies' dashboards show each scenario as the proxies see it, and agent-branch's direct
dashboard shows the agent's side.

### A High-Latency Link { #a-high-latency-link-slows-scrapes-but-nothing-fails }

```bash
./demo.sh far         # agent-branch's links add 250 ms, give or take 50 ms, each way
```

<figure markdown="span">
  ![Grafana, with agent-branch's scrape time stepping up](images/network-demo/far.webp#only-dark){ loading=lazy }
  ![Grafana, with agent-branch's scrape time stepping up](images/network-demo/far-light.webp#only-light){ loading=lazy }
  <figcaption>agent-branch's scrape time steps up by a round trip; agent-hq's stays flat</figcaption>
</figure>

agent-branch's scrapes take about half a second, one round trip more, while agent-hq's stay well under a tenth of a
second. Nothing fails: the agent's connection is already open, so a scrape needs no new handshake through the firewall,
and costs the round trip and nothing more.

### A Low-Bandwidth Link and a Filter { #a-low-bandwidth-link-fails-scrapes-filtering-at-the-agent-fixes-it }

```bash
./demo.sh thin        # agent-branch's links carry 8 KB/s toward the proxies
```

The inventory payload, about 56 KB gzipped, takes 7 seconds on this link, and Prometheus gives up at 4. Every path
shares the link, so it backs up behind the inventory, and within about 15 seconds the shipping service and the agent's
own metrics fail too. agent-hq, on separate links, is untouched.

<figure markdown="span">
  ![agent-branch on the thin link, every scrape too late but its idle time near zero](images/network-demo/thin.webp#only-dark){ loading=lazy }
  ![agent-branch on the thin link, every scrape too late but its idle time near zero](images/network-demo/thin-light.webp#only-light){ loading=lazy }
  <figcaption>Most of a minute on the thin link: every scrape too late for Prometheus, and agent-branch still connected</figcaption>
</figure>

agent-branch stays connected all the while. Its answers keep arriving, too late for Prometheus, and each one tells the
proxy the agent is alive, so its idle time stays near zero and the proxy never evicts it: a saturated link is slow, not
dead. [A link that goes silent](#a-link-goes-silent-the-agent-detects-it-and-fails-over) shows one that is.
agent-branch's direct dashboard shows the other side: every path's last scrape is a success, fetched from its target in
a fraction of a second. The targets are fine; the time goes on the link.

```bash
./demo.sh filter      # restarts agent-branch with a metric filter for the inventory
```

<figure markdown="span">
  ![agent-branch's recent scrapes, with the inventory filtered](images/network-demo/filtered.webp#only-dark){ loading=lazy }
  ![agent-branch's recent scrapes, with the inventory filtered](images/network-demo/filtered-light.webp#only-light){ loading=lazy }
  <figcaption>The filtered inventory, about 199,000 characters, crossing the thin link in about 3 seconds</figcaption>
</figure>

Most of the inventory's payload is a per-item price list no dashboard uses. The
[filter](configuration/agent.md#metric-filtering) drops that family at the agent, before the payload is compressed and
chunked, so the inventory falls from about 496,000 characters to about 199,000, 21 KB gzipped. Each scrape takes about 3
seconds on the thin link, inside Prometheus's 4, and every path is green again within about 5 seconds. Grafana's
**Filter bytes saved at the agent**, from `agent_filter_bytes_saved_total`, climbs to about 60 KB a second: what never
crosses the WAN costs nothing to send, store, or query. The restarted agent connects at once; its old connection stays
on the agent list, with no paths, for about 10 seconds more, until what it had queued drains through the thin link. On
agent-branch's direct dashboard, which reconnects to the restarted agent by itself, the inventory path's page shows the
filter's rules and how many lines and bytes it has dropped, and its recent scrapes give each body's size before and
after the filter. `./demo.sh heal` and then `./demo.sh unfilter` restore the link and the full payload. `heal` alone,
without the filter, brings every path back within a second or two, since what the thin link had queued drains at full
speed.

### Failover to the Standby { #the-primary-proxy-stops-and-the-agents-fail-over-to-the-standby }

Open agent-branch's Connection view beside the standby's dashboard,
<http://localhost:8195/screens#agent-branch/connection+proxy>, then stop the primary. The page stays up, since the
standby serves it, and the primary's tab turns red.

```bash
./demo.sh proxy-down  # stops the primary proxy
```

<figure markdown="span">
  ![agent-branch on the standby, after failing over](images/network-demo/failover.webp#only-dark){ loading=lazy }
  ![agent-branch on the standby, after failing over](images/network-demo/failover-light.webp#only-light){ loading=lazy }
  <figcaption>The standby's dashboard: agent-branch via its link to the standby, marked failed over</figcaption>
</figure>

The primary's connections close, so both agents know at once, and within about 4 seconds they're on the standby, with
no manual step: its dashboard shows each one via its link to the standby, **(2 of 2)**, marked **failed over**, from
the agent's [ordered endpoints](configuration/agent.md#proxy-failover). Prometheus discovers through both proxies, so
within about 15 seconds every service is up again in Grafana, scraped through the standby; only `prometheus-proxy`, the
primary's own metrics, stays down, and **NetworkTargetDown** fires for it alone. Grafana's **Agents off their primary**
shows each agent at 1, the second endpoint in its list, from `agent_proxy_endpoint_index`, which each agent reports,
and about 20 seconds later **NetworkAgentNotOnPrimary** fires for both.

agent-branch's direct dashboard shows the failover from the agent's side, which no proxy can. Its [Connection
view](agent-dashboard.md#the-connection-view), <http://localhost:8195/screens#agent-branch/connection>, reads
**connecting**, then **failing**, as its connect through `branch-to-proxy:50053` fails, then **connected** through
`branch-to-standby:50054`, marked **failed over**. Under **Proxy endpoints**, `branch-to-proxy:50053` keeps the error
its connect got, so a proxy that's down shows there, not only in the agent's log. Its [Activity
view](agent-dashboard.md#the-activity-view), <http://localhost:8195/screens#agent-branch/activity>, lists what the agent
went through, newest first: **disconnected**, **connect failed** on `branch-to-proxy:50053`, **failed over** to
`branch-to-standby:50054`, **connected**, and **registered**, one line for its three paths.

<figure markdown="span">
  ![agent-branch's Connection view beside the standby, with the primary stopped](images/network-demo/screens.webp#only-dark){ loading=lazy }
  ![agent-branch's Connection view beside the standby, with the primary stopped](images/network-demo/screens-light.webp#only-light){ loading=lazy }
  <figcaption>The standby's screens page: agent-branch's Connection view beside the standby, the primary's tab red</figcaption>
</figure>

`./demo.sh proxy-up` brings the primary back, but the agents stay on the standby: an agent returns to the head of its
list only when its connection drops. **NetworkAgentNotOnPrimary** keeps firing, agent-branch's Connection view
doesn't change, and `branch-to-proxy:50053` keeps its error until a connect through it succeeds. `./demo.sh heal`
closes each agent's connection through its standby link once, and they return to the primary within seconds, which
resolves the alert: agent-branch's Activity view adds **disconnected**, **back to primary**, and **connected**, and
its Connection view drops the **failed over** tag.

### A Link Goes Silent { #a-link-goes-silent-the-agent-detects-it-and-fails-over }

```bash
./demo.sh cut         # agent-branch's link to the primary goes silent, both ways
```

Here the connection doesn't close. The link stops passing anything, the agent's goodbye included, which is what a
stateful firewall or NAT that drops a connection does, and nothing tells either end.

<figure markdown="span">
  ![The primary's dashboard, hearing nothing from agent-branch](images/network-demo/cut.webp#only-dark){ loading=lazy }
  ![The primary's dashboard, hearing nothing from agent-branch](images/network-demo/cut-light.webp#only-light){ loading=lazy }
  <figcaption>The primary hears nothing from agent-branch: its idle time climbs toward the eviction</figcaption>
</figure>

Within about 10 seconds agent-branch's scrapes time out, and **NetworkTargetDown** goes pending for inventory,
shipping, and agent-branch, which Prometheus can't scrape through either proxy; it fires at about 25 seconds. The
agent's heartbeat fails three times, with a 5-second deadline each, so at about 20 seconds the agent gives up on the
connection and dials the head of its list again: the same dead link, where the connect waits out its 30-second
deadline (`agent.grpc.unaryDeadlineSecs`). Meanwhile the primary, which has heard nothing, evicts the agent after 30
seconds of silence ([`proxy.internal.maxAgentInactivitySecs`](configuration/proxy.md#internal-settings), which the
demo sets to 30), and **NetworkAgentEvicted** fires. At about 50 seconds agent-branch connects through its link to the
standby, failed over, while the primary is still up, and about then **NetworkTargetDown** clears. Grafana's **Agents
off their primary** shows it at 1. About 20 seconds later **NetworkAgentNotOnPrimary** fires for agent-branch alone,
until `./demo.sh heal` brings it back. agent-hq is untouched throughout.

agent-branch's Connection view, <http://localhost:8195/screens#agent-branch/connection>, shows the agent's side of the
wait: from about 20 seconds it reads **connecting**, with `branch-to-proxy:50053` tagged **trying**, until the connect's
deadline passes, and then that endpoint gets its error, `DEADLINE_EXCEEDED`, and the agent fails over. Its Activity view
keeps the whole sequence, **disconnected**, **connect failed**, **failed over**, **connected**, and **registered**,
where the proxies saw only an eviction and a new connection.

### A Flaky Link, Traced in Zipkin { #a-link-that-keeps-dropping-the-agent-reconnects-traced-in-zipkin }

```bash
./demo.sh flaky       # agent-branch's link to the primary drops its connection about every 15 seconds
```

The link closes each connection once it has carried 170 KB toward the proxy, about 15 seconds of agent-branch's traffic.
Each time, the agent reconnects within milliseconds and stays on the primary, since a connection that registered and
then dropped retries from the head of the list. Grafana's **Agent connects, by agent**, from
`agent_connect_count_total`, climbs, and most scrapes succeed; the one in flight as a connection drops fails as
`agent_disconnected`. **Connection age at removal, p50 by proxy and reason**, from
`proxy_agent_connection_duration_seconds`, shows how long those connections lasted: under half a minute each, as long as
the link lets one carry, where a steady connection lasts until something ends it. Connections that end young, by the
dozen, are the mark of a flaky link or an agent that keeps restarting. On agent-branch's Connection view, the count of
connects climbs by one with each drop, and the agent stays on `branch-to-proxy:50053`, with no **failed over** tag; its
Activity view shows each drop as **disconnected**, then **connected** and **registered**.

Every proxy and agent reports a [Zipkin](advanced.md#zipkin-tracing) span for each gRPC call between them but heartbeats
and the stream of path notices, under its service name. In Zipkin, the search is `serviceName` = `agent-branch` and
`spanName` = `proxyservice/connectagent`. Open
<http://localhost:8195/screens#zipkin/zipkin/?serviceName=agent-branch&spanName=proxyservice%2Fconnectagent>, which
fills that search in, and click **Run Query**.

<figure markdown="span">
  ![A reconnect's connectagent call, traced from agent-branch to the proxy](images/network-demo/tracing.webp#only-dark){ loading=lazy }
  ![A reconnect's connectagent call, traced from agent-branch to the proxy](images/network-demo/tracing-light.webp#only-light){ loading=lazy }
  <figcaption>One reconnect's connectagent call, from agent-branch to the proxy</figcaption>
</figure>

Each reconnect is a `connectagent` trace, then `registeragent` and a `registerpath` for each path. Zipkin joins the
agent's client side and the proxy's server side of each call into one span, so a trace names both services, and its
annotations mark when the agent sent the call and the proxy answered it. A connection's scrape streams are traced too,
and appear as the connection closes, each about 15 seconds long: as long as the connection lasted.

Each scrape is a separate trace: the proxy's `scrape` span, a `forward` span for the agent it went to, and under that
agent-branch's `fetch` of the target, which joins the trace the proxy sent with the request. Open
<http://localhost:8195/screens#zipkin/zipkin/?serviceName=agent-branch&spanName=fetch> and click **Run Query**. A failed
scrape's spans are red: the one in flight as a connection drops ends its `forward` span as `agent_disconnected`.

### The Whole WAN Goes Down { #the-whole-wan-goes-down-an-alert-fires-and-the-agents-reconnect }

```bash
./demo.sh wan-down    # every link goes down
```

<figure markdown="span">
  ![Grafana with every link down](images/network-demo/wan-down.webp#only-dark){ loading=lazy }
  ![Grafana with every link down](images/network-demo/wan-down-light.webp#only-light){ loading=lazy }
  <figcaption>Every link down: no agents connected, and NetworkNoAgentsConnected firing</figcaption>
</figure>

Both agents leave both proxies' dashboards at once, and retry every 3 seconds, alternating between their two links. A
proxy's `/discovery` lists only the paths of the agents connected to it, so within about 15 seconds their targets vanish
from Prometheus rather than staying red: on **Target health** their rows go red for a scrape or two, then stop.
Prometheus scrapes the proxies directly, on its side of the WAN, so it still sees them: at about 20 seconds
**NetworkNoAgentsConnected**, built on `proxy_agent_map_size`, fires. The [alerting rules](grafana.md#alerting-rules)
the project ships have one like it for production, `ProxyNoAgentsConnected`, which waits 5 minutes.

The proxies can't show an agent that can't reach them, but its direct dashboard can. agent-branch's Connection view
reads **failing**, and the endpoint it's trying alternates between its two links, each with the error from its last
connect. Its Activity view records **connect failed** once for each link, since a repeat of the same failure isn't
listed again, and **failed over**, counted on one line as it repeats with each pass back through the link to the
primary.

`./demo.sh wan-up` brings the links back. Within a few seconds each agent reconnects, through whichever of its links it
tries next, so one may land on the standby, and the alert resolves, leaving a gap in the graphs where nothing could be
scraped. An agent that lands on the standby shows at 1 on **Agents off their primary**, and about 20 seconds later
**NetworkAgentNotOnPrimary** fires for it. On agent-branch's Connection view, only the endpoint it connected through
loses its error; the other keeps its error until a connect through it succeeds. `./demo.sh heal` returns any agent on
the standby to the primary.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh far [agent]` | Adds 250 ms of latency, give or take 50 ms, each way on both of the agent's links | A Toxiproxy `latency` toxic each way on both links |
| `demo.sh thin [agent]` | Caps both of the agent's links at 8 KB/s toward the proxies | A Toxiproxy `bandwidth` toxic toward the proxies on both links |
| `demo.sh filter` / `unfilter` | Restarts agent-branch with or without the inventory filter | Recreates agent-branch's container with `config/agent-branch-filtered.conf`, whose `agent.filters` drops `inventory_item_price_dollars`, or with `config/agent-branch.conf` |
| `demo.sh proxy-down` / `proxy-up [proxy]` | Stops or starts a proxy (default `proxy`, the primary; or `proxy-standby`) | `docker compose stop` / `start`; an agent whose connection closes dials its next endpoint |
| `demo.sh cut [agent]` | Silences the agent's link to the primary, both ways, closes included | Two `timeout` toxics with a timeout of 0, which drop all data, and two `slow_close` toxics, which hold the closes |
| `demo.sh flaky [agent]` | Closes each connection through the agent's link to the primary after about 15 seconds of its traffic | A `limit_data` toxic, which closes each connection after a set number of bytes |
| `demo.sh wan-down` / `wan-up` | Takes every link down, or brings every link back | Disables or enables all four Toxiproxy links; a disabled link closes its connections and refuses new ones |
| `demo.sh heal` | Removes every change to the WAN, brings back every link and proxy, and returns any agent on the standby to the primary | Removes the toxics, enables the links, starts the proxies, and disables an agent's link to the standby for a second, so it reconnects to the primary |
| `make tour [PART=n]` | Walks through the guided tour, from part 1 or the one given, pausing before each step | First runs `heal`, and `unfilter` if agent-branch has the filter, so a part starts from the demo as `make up` starts it |
| `make status` | The containers, each link's state and changes, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the standby's screens page, which holds every dashboard, Prometheus, Grafana, and Zipkin, in the browser |  |

The optional `[agent]` is `agent-branch`, the default, or `agent-hq`. `heal` and `unfilter` undo every scenario. For a
clean slate, `make down && make up`.

## Next Steps { #going-further }

- The demo's [README](https://github.com/pambrose/prometheus-proxy/tree/master/demos/network) has these scenarios as
  a guided tour, explaining how each one works, and lists the files that set the demo up,
  including which Toxiproxy toxic each scenario uses.
- [Agent Dashboard](agent-dashboard.md) covers the agent's dashboard, direct and relayed: its Paths, Connection,
  Activity, and Settings views, and Scrape now.
- [Running in Production](production.md#high-availability) covers a standby proxy and the agent's ordered endpoints.
- [Advanced Topics](advanced.md#stale-agent-cleanup) covers how the proxy evicts a silent agent.
- The other demos, in the order the [Demos](demos/index.md) page gives them:
    - [Basics Demo](basics-demo.md): the whole system on one machine, the proxy and its dashboard, three agents behind
      a simulated firewall, Prometheus, and Grafana
    - [nginx Demo](nginx-demo.md): nginx between the agents and the proxy, its stream timeouts, its reloads, and TLS
      ended on one port
    - [Kubernetes Demo](kubernetes-demo.md): the Helm charts on two kind clusters, with Kubernetes doing the operating
      and the target cluster exposing nothing
    - [Ktor Demo](ktor-demo.md): a coffee shop, a Ktor app that runs the agent in its JVM through the Ktor plugin
    - [Spring Boot Demo](spring-boot-demo.md): a roastery, a Spring Boot app in Java whose agent the starter starts
      from properties
    - [Plain Kotlin Demo](plain-kotlin-demo.md): a bakery's ovens, workers with no framework or HTTP server, each
      reading its metrics in-process
    - [Go Demo](go-demo.md): three food trucks, Go programs whose only way out is an HTTP proxy, each with the agent in
      a few lines of its `main`
    - [Rust Demo](rust-demo.md): three vending machines, Rust programs in other people's buildings, which prove who
      they are and move to a standby proxy by themselves
