---
icon: lucide/monitor-play
---

# Basics Demo

The repository ships a demo that runs the whole system on one machine: the proxy with its
[dashboard](web-dashboard.md), three agents with [theirs](agent-dashboard.md) behind a simulated firewall, a set of
simulated services, and Prometheus and Grafana in front. It is the quickest way to watch the proxy work, and every
screenshot on this page comes from it.

``` mermaid
%%{init: {'flowchart': {'curve': 'linear'}}}%%
graph TB
  accTitle: The Basics Demo's containers
  accDescr {
    Outside the firewall, Grafana on port 3000 reads Prometheus on 9090, which discovers and scrapes paths through
    the proxy, whose dashboard is on 8094. Inside the firewall, three agents, agent-east, agent-west-1, and
    agent-west-2, with dashboards on 8095 to 8097, each connect out to the proxy over gRPC and fetch metrics over HTTP
    from demo-app's simulated services.
  }
  G[Grafana :3000] --> P[Prometheus :9090]
  P -->|discovery and scrapes| Proxy[Proxy, dashboard :8094]
  %% Each agent connects out to the proxy, so its edge's one arrowhead is at the proxy. Each is written from the upper
  %% end, which keeps the lower end below it, as a two-way edge whose other arrowhead linkStyle takes off. Written from
  %% the lower end, an edge needed an invisible link to keep that order, and the layout bent it around the link.
  Proxy <-->|gRPC| East[agent-east, dashboard :8095]
  Proxy <-->|gRPC| West1[agent-west-1, dashboard :8096]
  Proxy <-->|gRPC| West2[agent-west-2, dashboard :8097]
  East -->|HTTP fetch| App[demo-app: simulated services]
  West1 -->|HTTP fetch| App
  West2 -->|HTTP fetch| App
  linkStyle 2,3,4 marker-end:none

  %% Each zone's title starts with a line break, which grows the zone to fit it, so the title stands clear of the
  %% zone's top edge. Mermaid's subGraphTitleMargin moved the titles down without growing the zones, and moved the
  %% edges' labels onto their arrowheads.
  subgraph Outside ["<br>Outside Firewall"]
    G
    P
    Proxy
  end

  %% agent-west-1's gRPC edge runs up the middle, where Mermaid centers a zone's title, so the title-start class
  %% sets this title in the gap beside the edge (javascripts/diagrams.js). The firewall class draws this zone's edge,
  %% the firewall, in the accent, and product the proxy's and the agents' boxes, as on the home page.
  subgraph Inside ["<br>Inside Firewall"]
    East
    West1
    West2
    App
  end
  class Inside title-start
  class Inside firewall
  class Proxy,East,West1,West2 product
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
cd prometheus-proxy/demos/basics
make up      # pulls the images, starts everything, prints the screens page's URL
make tour    # walks through the guided tour, pausing before each step
make down    # stops it and removes its containers, network, and volume
```

The first `make up` pulls the proxy, agent, Prometheus, Grafana, and Python images, which takes a few minutes. After
that it starts in under a minute, and runs without a network connection.

Then open the proxy's [screens page](screens-page.md#screens), <http://localhost:8094/>, one browser tab that holds
every screen in the demo, each in a separate tab: the proxy's dashboard, Prometheus, Grafana, and each agent's relayed
agent dashboard, marked with a signal, which the proxy shows through the agent's connection ([relayed agent
dashboards](screens-page.md#agent-screens)), so the browser needs no way through the firewall. `make open` opens it. A
link can name what the page shows, as the tour's links do:
<http://localhost:8094/screens#proxy/paths?problems=1+grafana> puts the proxy's Paths view, filtered to problems, beside
Grafana.

<figure markdown="span">
  ![The screens page in Split, the proxy's failing paths beside Grafana](images/demo/screens.webp#only-dark){ loading=lazy }
  ![The screens page in Split, the proxy's failing paths beside Grafana](images/demo/screens-light.webp#only-light){ loading=lazy }
  <figcaption>The screens page in Split, the proxy's failing paths beside Grafana during an outage</figcaption>
</figure>

Each screen also has a separate address, which the table gives with the variable that moves its port:

| What | URL | Port variable |
|---|---|---|
| The screens page, every screen in one tab | <http://localhost:8094/> | `DEMO_DASHBOARD_PORT` |
| Proxy dashboard | <http://localhost:8094/dashboard> | `DEMO_DASHBOARD_PORT` |
| agent-east's direct dashboard | <http://localhost:8095/dashboard> | `DEMO_AGENT_EAST_DASHBOARD_PORT` |
| agent-west-1's direct dashboard | <http://localhost:8096/dashboard> | `DEMO_AGENT_WEST_1_DASHBOARD_PORT` |
| agent-west-2's direct dashboard | <http://localhost:8097/dashboard> | `DEMO_AGENT_WEST_2_DASHBOARD_PORT` |
| agent-rogue's direct dashboard, while its scenario runs | <http://localhost:8098/dashboard> | `DEMO_AGENT_ROGUE_DASHBOARD_PORT` |
| agent-east-copy's direct dashboard, while its scenario runs | <http://localhost:8099/dashboard> | `DEMO_AGENT_EAST_COPY_DASHBOARD_PORT` |
| Grafana (no sign-in needed; admin / admin to edit) | <http://localhost:3000> | `DEMO_GRAFANA_PORT` |
| Prometheus | <http://localhost:9090> (alerts at `/alerts`) | `DEMO_PROMETHEUS_PORT` |
| The proxy's service discovery | <http://localhost:8080/discovery> | `DEMO_PROXY_PORT` |

If a port is already taken, set its variable from the table for `make up`, for example `DEMO_GRAFANA_PORT=3001 make up`.
`make up` saves it in `docker/.env`, which every later command and docker compose read, so you set it once; delete its
line there to go back to the default. The screens page follows a moved port, while the proxy dashboard's links into
Prometheus and Grafana keep the default ports (`config/proxy.conf`), so they open a new tab there rather than the tool's
tab.

Every port binds to `127.0.0.1` only. The dashboards run without a login, but for the proxy's in [the login
scenario](#a-login-for-the-dashboard), and Grafana uses its default admin password, so this setup is for a laptop, not
for anything shared.

## What's Running

| Service | Role |
|---|---|
| `proxy` | The proxy, outside the firewall. Its dashboard is on, and its service discovery tells Prometheus about every path the agents register. |
| `agent-east` | Scrapes the orders, payments, inventory, and catalog services, the proxy's own metrics, its own, and whatever its discovery file lists. Its direct dashboard is on port 8095. |
| `agent-west-1`, `agent-west-2` | A redundant pair. Both run [consolidated](glossary.md#consolidated-mode) and serve `/shipping_metrics`, and the proxy merges their two replicas. Their dashboards are on ports 8096 and 8097. |
| `agent-rogue` | Started only by `demo.sh rogue-agent`: a contractor's agent whose identity may register only `contractor_*` paths. Its dashboard is on port 8098. |
| `agent-east-copy` | Started only by `demo.sh duplicate-agent`: agent-east's config, deployed a second time. Its dashboard is on port 8099. |
| `demo-app` | The simulated services. Their traffic follows a 5-minute "day", so the graphs move. It also writes agent-east's discovery file. |
| `prometheus` | Scrapes every path through the proxy every 5 seconds, with no targets in its config, and loads the project's alerting rules and a few fast demo ones. |
| `grafana` | Opens on the demo's dashboard, which links to the two dashboards the project ships. |

## What This Demo Shows

Each part of the guided tour, `make tour`, makes one point. A part's name links to where this page covers it.

| Part | What it shows | Why it matters |
|---|---|---|
| 1. How Prometheus scrapes services behind a firewall | Agents initiate gRPC connections to the proxy, and Prometheus scrapes the proxy as if it were each service | A firewall that allows no inbound connections stays closed |
| 2. [Agents, paths, and live scrapes on the proxy dashboard](#the-dashboard) | Every agent, the paths it registered, and each scrape as it happens, the proxy's own metrics included | One place to see who's connected and what's flowing, without reading logs |
| 3. Target health and business metrics in Grafana | Target health, scrape outcomes, and the services' metrics, which Prometheus finds through the proxy's discovery | Metrics arrive unchanged, and adding a service never touches Prometheus's config |
| 4. [An outage and a timeout](#one-service-fails-another-hangs-and-the-rest-keep-working) | A service that answers 500 and one that hangs, each reported on its path while the rest keep answering | A failing target is named, and a hung one gets a timeout rather than stalling Prometheus |
| 5. [Two agents, one path](#a-second-agent-keeps-a-path-up-when-one-stops) | One agent of a consolidated pair stops, and the other keeps their path up | Consolidated mode gives a path redundancy |
| 6. [New services, no restart](#new-services-appear-without-a-restart) | Services added to an agent's discovery file are scraped within seconds, and leave as cleanly | Services come and go with no restart and no change to Prometheus |
| 7. [A silent agent is evicted](#the-proxy-evicts-an-agent-that-goes-silent) | A frozen agent keeps its connection but goes quiet; the proxy evicts it after 30 seconds | A hung agent is found, and doesn't hold its paths |
| 8. [Per-team tokens](#per-team-tokens-restrict-which-paths-an-agent-can-register) | A contractor's agent is refused a path its identity doesn't allow, with the proxy's reason | One team's agent can't take over another team's metrics |
| 9. [A refused path, a lost proxy](#an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy) | The agent's dashboard shows a refused path and a lost proxy, and Scrape now checks a target directly | When something's wrong, the agent's side says what, even while the proxy is down |
| 10. [A duplicate agent](#a-duplicate-agent-takes-over-the-paths-and-the-proxy-logs-the-fix) | A copy of an agent without consolidated mode takes its paths, the two settle, and the proxy logs the fix | A misdeployment is reported with its fix, not left to flap |
| 11. [A login for the dashboard](#a-login-for-the-dashboard) | A dashboard password from the proxy's environment, with signing in and out | The dashboard can be locked without a password in a file |

## The Dashboard

The proxy's dashboard has four views: one organized by agent, one by path, one of what has happened, newest first,
and one of its settings. Select any screenshot on this page to see the whole view full size.

<figure markdown="span">
  ![The Agents view, with agent-east selected](images/demo/agents.webp#only-dark){ loading=lazy }
  ![The Agents view, with agent-east selected](images/demo/agents-light.webp#only-light){ loading=lazy }
  <figcaption>The Agents view, with agent-east selected</figcaption>
</figure>

Selecting an agent shows its address, host, uptime, idle time, and eviction countdown; the paths it registered, with
their labels; and its scrapes as they happen, with status, time, and size. The catalog payload is about 469 KB, large
enough that the agent sends it to the proxy in chunks.

`/proxy_metrics` is the proxy's own metrics. They leave the proxy, pass through agent-east, and come back through the
proxy to Prometheus, so the proxy monitors itself the same way it serves everything else.

<figure class="pp-shot-excerpt" style="--pp-shot-px: 1234" markdown="span">
  ![Nine rows of the Paths view, each a path, the agent serving it, and its last scrape's status, all 200: agent-east serves its own path and the catalog, inventory, orders, payments, and proxy paths, agent-west-1 and agent-west-2 serve their own, and shipping_metrics is served by agent-west-2 and one more agent](images/demo/paths-rows.webp#only-dark){ loading=lazy data-src="images/demo/paths.webp#only-dark" data-title="The Paths view: nine paths, each beside its agent, identity, target URL, last scrape, and history" }
  ![Nine rows of the Paths view, each a path, the agent serving it, and its last scrape's status, all 200: agent-east serves its own path and the catalog, inventory, orders, payments, and proxy paths, agent-west-1 and agent-west-2 serve their own, and shipping_metrics is served by agent-west-2 and one more agent](images/demo/paths-rows-light.webp#only-light){ loading=lazy data-src="images/demo/paths-light.webp#only-light" data-title="The Paths view: nine paths, each beside its agent, identity, target URL, last scrape, and history" }
  <figcaption>The Paths view's Path, Agent(s), and Status columns: two agents serve /shipping_metrics, so it shows
  one of them and +1</figcaption>
</figure>

The Paths view lists every path with the agent serving it, its target, and how its last scrape went. `/shipping_metrics`
shows one of the west agents, followed by `+1`, since two agents serve it. The button after a path copies its URL on
the proxy, the one to curl, and the one after a target copies the target's URL.

### Each Agent's Dashboard { #each-agents-own-dashboard }

The proxy's dashboard shows what reaches the proxy. Each agent in the demo also has a [dashboard](agent-dashboard.md),
reached two ways: a relayed agent dashboard, which the screens page shows through the proxy, in a tab that comes when
the agent connects, and a direct agent dashboard, which the agent serves on a separate port ([Direct and Relayed Agent
Dashboards](agent-dashboard.md#direct-and-relayed-agent-dashboards)). It shows what only the agent knows: every path it
has, configured or discovered, with where it stands with the proxy and why; each path's recent scrapes as the agent made
them, and a **Scrape now** that fetches a target from the agent; its connection to the proxy; and what has happened to
it. [A scenario below](#an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy) shows a refused path and a lost
proxy on it.

## Scenarios

Leave about a minute between scenarios, so the graphs catch up.

### An Outage and a Timeout { #one-service-fails-another-hangs-and-the-rest-keep-working }

```bash
./demo.sh outage      # payments answers 500
./demo.sh slow        # inventory hangs past the agent's timeout
```

<figure class="pp-shot-excerpt" style="--pp-shot-px: 1294" markdown="span">
  ![Four rows of the proxy's Paths view during the outage, each a path with its last scrape's status and its history: catalog_metrics and orders_metrics scraped with a 200 and 100% of their recent scrapes, inventory_metrics' last scrape a 408 and 76%, and payments_metrics' a 500 and 72%](images/demo/outage-rows.webp#only-dark){ loading=lazy data-src="images/demo/outage.webp#only-dark" data-title="The Paths view during an outage" }
  ![Four rows of the proxy's Paths view during the outage, each a path with its last scrape's status and its history: catalog_metrics and orders_metrics scraped with a 200 and 100% of their recent scrapes, inventory_metrics' last scrape a 408 and 76%, and payments_metrics' a 500 and 72%](images/demo/outage-rows-light.webp#only-light){ loading=lazy data-src="images/demo/outage-light.webp#only-light" data-title="The Paths view during an outage" }
  <figcaption>The Path, Status, and History columns during the outage: payments failing with 500, and inventory timing
  out</figcaption>
</figure>

Payments' scrapes fail with a 500. Inventory's hang until the agent gives up after its 3-second scrape timeout and
reports a 408 (`upstream_timed_out`), so Prometheus gets a clear answer instead of waiting. Every other path keeps
working: one failing target never affects the rest.

<figure class="pp-shot-excerpt" style="--pp-shot-px: 852" markdown="span">
  ![Grafana's Target health panel, its last minute and a half, a row for each job: inventory's and payments' rows turn from green to red as the outage starts, and every other job that's scraped stays green](images/demo/grafana-rows.webp#only-dark){ loading=lazy data-src="images/demo/grafana.webp#only-dark" data-title="The demo's Grafana dashboard during the outage" }
  ![Grafana's Target health panel, its last minute and a half, a row for each job: inventory's and payments' rows turn from green to red as the outage starts, and every other job that's scraped stays green](images/demo/grafana-rows-light.webp#only-light){ loading=lazy data-src="images/demo/grafana-light.webp#only-light" data-title="The demo's Grafana dashboard during the outage" }
  <figcaption>The same outage on Grafana's Target health: inventory and payments turn red</figcaption>
</figure>

In Grafana, both targets turn red on **Target health**, **Scrape latency** spikes for inventory alone, and
**Scrape outcomes** shows the errors and timeouts at the proxy. After 15 seconds, **DemoTargetDown** fires for each:
the **Alerts** stat counts them, and so does Prometheus's `/alerts` page.

`./demo.sh recover` returns every service to normal, and the red rows turn green within a scrape or two.

### Two Agents, One Path { #a-second-agent-keeps-a-path-up-when-one-stops }

agent-west-1 and agent-west-2 both serve `/shipping_metrics` in
[consolidated mode](configuration/agent.md#consolidated-mode), so the proxy merges their answers.

```bash
./demo.sh agent-stop      # stops agent-west-2
./demo.sh agent-start     # it reconnects and rejoins in seconds
```

A stopped agent leaves the dashboard at once, and `/shipping_metrics` drops from `+1` to agent-west-1 alone. In
Grafana, **Shipping by replica** keeps west-1 flowing, and shipping stays green on **Target health**.

### New Services, No Restart { #new-services-appear-without-a-restart }

```bash
./demo.sh discover
```

<figure class="pp-shot-excerpt" style="--pp-shot-px: 1043" markdown="span">
  ![Twelve rows of the proxy's Paths view, each a path with its source and its last scrape's status: notifications_metrics, recommendations_metrics, and search_metrics tagged disc, the other nine cfg, and every one answering 200](images/demo/discovered-rows.webp#only-dark){ loading=lazy data-src="images/demo/discovered.webp#only-dark" data-title="The Paths view with three discovered services" }
  ![Twelve rows of the proxy's Paths view, each a path with its source and its last scrape's status: notifications_metrics, recommendations_metrics, and search_metrics tagged disc, the other nine cfg, and every one answering 200](images/demo/discovered-rows-light.webp#only-light){ loading=lazy data-src="images/demo/discovered-light.webp#only-light" data-title="The Paths view with three discovered services" }
  <figcaption>The Path, Src, and Status columns: three services added through dynamic discovery</figcaption>
</figure>

Within about 5 seconds, `/search_metrics`, `/recommendations_metrics`, and `/notifications_metrics` appear with the
source `disc` ([discovered](configuration/agent.md#dynamic-target-discovery)), beside the `cfg` (configured) paths.
Prometheus finds them through the proxy's [service discovery](service-discovery.md), with no restart and no change to
its config, and Grafana's **Discovered services** panel fills. `./demo.sh undiscover` removes them just as quietly.

### A Silent Agent Is Evicted { #the-proxy-evicts-an-agent-that-goes-silent }

```bash
./demo.sh agent-freeze    # agent-west-2: connected, but silent
```

<figure class="pp-shot-excerpt" style="--pp-shot-px: 905" markdown="span">
  ![agent-west-2's idle time, about 18 seconds, and its eviction countdown, about 12 seconds to go, over its recent scrapes: its last scrapes of agent_west_2_metrics and shipping_metrics failed with a 499, and the ones before them answered 200](images/demo/evicting-rows.webp#only-dark){ loading=lazy data-src="images/demo/evicting.webp#only-dark" data-title="agent-west-2 frozen, counting down to its eviction" }
  ![agent-west-2's idle time, about 18 seconds, and its eviction countdown, about 12 seconds to go, over its recent scrapes: its last scrapes of agent_west_2_metrics and shipping_metrics failed with a 499, and the ones before them answered 200](images/demo/evicting-rows-light.webp#only-light){ loading=lazy data-src="images/demo/evicting-light.webp#only-light" data-title="agent-west-2 frozen, counting down to its eviction" }
  <figcaption>A frozen agent, counting down to its eviction, its scrapes failing</figcaption>
</figure>

The frozen agent's idle time climbs and its eviction countdown runs; the demo evicts an agent after 30 seconds of
silence ([`proxy.internal.maxAgentInactivitySecs`](configuration/proxy.md#internal-settings), 60 by default).
Prometheus's scrapes of `/agent_west_2_metrics` give up at its 4-second timeout, recorded as 499 (`client_cancelled`).
A consolidated path waits for every agent that serves it, so `/shipping_metrics` is slow too, but the proxy gives up on
agent-west-2 just before that timeout, recorded as 503 (`timed_out`), and answers with agent-west-1's series.

<figure class="pp-shot-excerpt" style="--pp-shot-px: 1187" markdown="span">
  ![Twelve rows of the proxy's Paths view after the eviction, each a path with the agents serving it: agent_west_2_metrics in red, its agent, agent-west-2, tagged gone, and shipping_metrics served by agent-west-1 alone](images/demo/evicted-rows.webp#only-dark){ loading=lazy data-src="images/demo/evicted.webp#only-dark" data-title="The Paths view after the eviction" }
  ![Twelve rows of the proxy's Paths view after the eviction, each a path with the agents serving it: agent_west_2_metrics in red, its agent, agent-west-2, tagged gone, and shipping_metrics served by agent-west-1 alone](images/demo/evicted-rows-light.webp#only-light){ loading=lazy data-src="images/demo/evicted-light.webp#only-light" data-title="The Paths view after the eviction" }
  <figcaption>After the eviction: a departed path, marked gone, and shipping served by agent-west-1 alone</figcaption>
</figure>

Once the proxy evicts it, agent-west-2's own `/agent_west_2_metrics` stays in the Paths view marked `gone`, the status
bar counts it as departed, and agent-west-1 carries `/shipping_metrics` alone, which now shows agent-west-1's target.
The Activity view lists the eviction as a problem, with how long the proxy waited and how many paths it released.
`./demo.sh agent-thaw` unfreezes the agent, and it reconnects and registers again.

### Per-Team Tokens { #per-team-tokens-restrict-which-paths-an-agent-can-register }

The proxy has [per-agent identities](security/index.md#per-agent-identities-and-path-authorization): each data center's
agents connect with a different token, and an identity may register only the paths its patterns allow.

```bash
./demo.sh rogue-agent     # a contractor's agent tries to register payments_metrics
```

The contractor's agent appears on the dashboard with the one path its identity allows, `/contractor_metrics`. Its
`/payments_metrics` is refused, which no list of agents or paths can show, since nothing was added. The Activity view
shows it, searched here for the contractor's agent:

<figure class="pp-shot-excerpt" style="--pp-shot-px: 1027" markdown="span">
  ![agent-rogue's three events in the Activity view, each with its identity and path: registered, contractor, /contractor_metrics; rejected, contractor, /payments_metrics; and connected, contractor](images/demo/activity-rows.webp#only-dark){ loading=lazy data-src="images/demo/activity.webp#only-dark" data-title="The Activity view, searched for agent-rogue" }
  ![agent-rogue's three events in the Activity view, each with its identity and path: registered, contractor, /contractor_metrics; rejected, contractor, /payments_metrics; and connected, contractor](images/demo/activity-rows-light.webp#only-light){ loading=lazy data-src="images/demo/activity-light.webp#only-light" data-title="The Activity view, searched for agent-rogue" }
  <figcaption>The Activity view, searched for agent-rogue: the refused path among its events</figcaption>
</figure>

The command also prints the proxy's log line:

```
WARN - Agent identity 'contractor' denied registration of path /payments_metrics
```

Payments keeps coming from agent-east, untouched. With a shared token, the newer agent would have taken the path over.
The project's `ProxyPathNotRetried` [alert](grafana.md#alerting-rules) fires for the refused path, for an hour, since
the agent doesn't ask for it again until it reconnects.
In Grafana, **Paths at the proxy, by identity** gains a `contractor` line at 1, beside `east`'s and `west`'s, from
`proxy_identity_paths`: the paths each identity's agents serve together, which
[`proxy.internal.maxPathsPerIdentity`](configuration/proxy.md#internal-settings) limits, so one team can't fill the
proxy with paths. **Path memory at the proxy, by identity** gains a `contractor` line too, from
`proxy_identity_path_bytes`: what each identity's paths hold, as the proxy estimates their memory, which
[`proxy.internal.maxPathMBytesPerIdentity`](configuration/proxy.md#internal-settings) limits, so one team can't fill
the proxy's memory with large labels either. The next scenario reads the same refusal on the contractor's agent's relayed dashboard.

### A Refused Path, a Lost Proxy { #an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy }

The proxy's dashboard shows only what reaches the proxy. A path the proxy refused, or a proxy an agent can't reach,
shows on the agent's side, on its [dashboard](agent-dashboard.md). With the contractor's agent from the previous
scenario still running, open its relayed dashboard, <http://localhost:8094/screens#agent-rogue>, and select
`/payments_metrics`:

<figure class="pp-shot-excerpt" style="--pp-shot-px: 783" markdown="span">
  ![agent-rogue's two paths on its relayed dashboard: /contractor_metrics with a green light, scraped with a 200, and /payments_metrics with a red light, tagged refused](images/demo/agent-paths.webp#only-dark){ loading=lazy data-src="images/demo/agent.webp#only-dark" data-title="agent-rogue's dashboard, with /payments_metrics refused" }
  ![agent-rogue's two paths on its relayed dashboard: /contractor_metrics with a green light, scraped with a 200, and /payments_metrics with a red light, tagged refused](images/demo/agent-paths-light.webp#only-light){ loading=lazy data-src="images/demo/agent-light.webp#only-light" data-title="agent-rogue's dashboard, with /payments_metrics refused" }
  <figcaption>agent-rogue's relayed dashboard, with the path the proxy refused</figcaption>
</figure>

The path's light is red and its tag `refused`, and under **Refused by the proxy** is the proxy's reason: *Agent identity
'contractor' is not authorized to register path /payments_metrics*. Asking again wouldn't change the answer, so the
agent doesn't try the path again until it reconnects. The **Activity** view lists the refusal beside the agent's
connection and its `/contractor_metrics` registration. `./demo.sh rogue-agent-stop` removes the agent.

An agent's direct dashboard runs on the agent, so it keeps answering when the proxy is gone, while its relayed
dashboard, which comes through the proxy, can't:

```bash
./demo.sh proxy-down      # stops the proxy
./demo.sh proxy-up        # starts it again
```

With the proxy stopped, the **Connection** view of agent-east's direct dashboard,
<http://localhost:8095/dashboard/connection>, turns `failing`, and its one endpoint, `proxy:50051`, shows the error from
the agent's last try; the agent tries again every 3 seconds. Its **Activity** view lists `disconnected`, then
`connect failed`, once rather than for each retry, and its paths turn red, tagged `pending`. **Scrape now** on
`/orders_metrics` still fetches the orders service and shows a 200: the target is fine, and what's lost is the way to
the proxy. Prometheus can't reach the proxy either, so every target turns DOWN in Grafana. Once the proxy is back,
agent-east connects and registers its paths again within a few seconds. A new proxy holds nothing from the old one, so
the proxy's dashboard starts its histories over. The screens page stays open through it, since the browser already has
it: its proxy tab turns red, and the relayed agent dashboards come back as the agents connect again.

### A Duplicate Agent { #a-duplicate-agent-takes-over-the-paths-and-the-proxy-logs-the-fix }

```bash
./demo.sh duplicate-agent    # a second copy of agent-east, without consolidated mode
```

<figure class="pp-shot-excerpt" style="--pp-shot-px: 783" markdown="span">
  ![Two rows of the proxy's agent list: agent-east, selected, with 0 paths, and agent-east-copy with 6](images/demo/duplicate-agents.webp#only-dark){ loading=lazy data-src="images/demo/duplicate.webp#only-dark" data-title="agent-east with no paths, beside its copy" }
  ![Two rows of the proxy's agent list: agent-east, selected, with 0 paths, and agent-east-copy with 6](images/demo/duplicate-agents-light.webp#only-light){ loading=lazy data-src="images/demo/duplicate-light.webp#only-light" data-title="agent-east with no paths, beside its copy" }
  <figcaption>agent-east, left with no paths by its copy</figcaption>
</figure>

Someone deployed agent-east's config twice. The copy registers the same paths with the same identity, and the newer
registration takes each one: agent-east-copy serves all six, and agent-east stays connected with none. The two settle;
agent-east waits, rather than the two taking the paths from each other every few seconds. The command prints the proxy's
log line, which names both agents by agentId and gives the fix, if both should serve the paths:
`agent.consolidated = true` on each, and a label that tells their series apart. The proxy told agent-east, whose
dashboard lists its six paths as `retrying`, each taken over by agent-east-copy. `./demo.sh duplicate-agent-stop`
removes the copy, and agent-east, told that no agent serves its paths any more, takes them back within seconds, with no
restart.

### A Login for the Dashboard

```bash
./demo.sh login       # restarts the proxy with a dashboard password in its environment
```

<figure markdown="span">
  ![The dashboard's login page](images/demo/login.webp#only-dark){ loading=lazy }
  ![The dashboard's login page](images/demo/login-light.webp#only-light){ loading=lazy }
  <figcaption>The dashboard's login page</figcaption>
</figure>

Within a few seconds the screens page shows the dashboard's [login page](web-dashboard.md#login), since the restarted
proxy asks for one, and the page's list of agents is behind it. Sign in as `admin`, with the password `admin`, and the
screens page comes back. **Log out**, the exit icon at the right end of the top bar, signs you out. The password comes from the proxy's environment, `DEMO_DASHBOARD_PASSWORD` in
`docker/compose.yml`, not from `config/proxy.conf`, so it never sits in a file, and a script sends the login as HTTP
Basic Auth instead: `curl -u admin:admin http://localhost:8094/dashboard/paths`. A restart clears what the proxy holds
in memory, so the tour does this last: the agents reconnect within a few seconds, and the dashboard's histories start
over. `./demo.sh login-off` restarts the proxy without the password.

## Scenario Reference

| Command | Effect | How it works |
|---|---|---|
| `demo.sh outage [service]` | The service answers 500 (default `payments`) | demo-app's control API: `POST /control/<service>/error` |
| `demo.sh slow [service]` | The service hangs past the agent's scrape timeout (default `inventory`) | `POST /control/<service>/slow`: demo-app holds each request 10 seconds, past the agent's 3-second `scrapeTimeoutSecs` |
| `demo.sh recover` | Every service returns to normal | `POST /control/all/ok` |
| `demo.sh discover` / `undiscover` | Adds or removes the search, recommendations, and notifications services through agent-east's discovery file | demo-app rewrites `/discovery/targets.json`, which agent-east re-reads every 5 seconds |
| `demo.sh agent-stop` / `agent-start [agent]` | Stops or starts an agent (default `agent-west-2`) | `docker compose stop` / `start`: the agent's connection closes as it exits |
| `demo.sh agent-freeze` / `agent-thaw [agent]` | Pauses or resumes an agent's container (default `agent-west-2`) | `docker compose pause` / `unpause`: the connection stays open but silent, so the proxy evicts the agent after 30 seconds |
| `demo.sh rogue-agent` / `rogue-agent-stop` | Starts or removes the contractor's agent | Starts or removes `agent-rogue` (compose profile `rogue`), which presents the contractor identity's token, allowed only `contractor_*` paths |
| `demo.sh proxy-down` / `proxy-up` | Stops or starts the proxy | `docker compose stop` / `start proxy`: each agent's connection closes, and the agent tries again every 3 seconds (`agent.internal.reconnectPauseSecs`) until the proxy is back |
| `demo.sh login` / `login-off` | Turns the dashboard's login on (`admin`, password `admin`) or off | Restarts the proxy with or without `DASHBOARD_PASSWORD`, from `DEMO_DASHBOARD_PASSWORD` in `docker/compose.yml` |
| `demo.sh duplicate-agent` / `duplicate-agent-stop` | Starts a second copy of agent-east, or removes it, and agent-east takes its paths back | Starts or removes `agent-east-copy` (profile `duplicate`): agent-east's config under another name, not consolidated |
| `make tour [PART=n]` | Walks through the guided tour, from part 1 or the one given, pausing before each step |  |
| `make status` | The containers, the services' modes, and the URLs |  |
| `make logs [SERVICE=name]` | Follows the logs, of every service or the one given |  |
| `make open` | Opens the proxy's screens page, which holds every screen, in the browser |  |

`recover`, `undiscover`, `agent-thaw`, `agent-start`, `rogue-agent-stop`, `proxy-up`, `duplicate-agent-stop`, and
`login-off` undo every scenario. For a clean slate, `make down && make up`.

## Next Steps { #going-further }

- The demo's [README](https://github.com/pambrose/prometheus-proxy/tree/master/demos/basics) has these scenarios
  as a guided tour, explaining how each one works, and lists the files that set the demo up.
- [Proxy Dashboard](web-dashboard.md) covers every part of the dashboard, and how to turn it on for your own proxy.
- [Agent Dashboard](agent-dashboard.md) covers the agent's dashboard, direct and relayed, and how to turn it on for
  your agents.
- [Grafana & Alerting](grafana.md) covers the dashboards and alerting rules the project ships.
- The other demos, in the order the [Demos](demos/index.md) page gives them:
    - [Network Demo](network-demo.md): a simulated WAN between the agents and the proxies, and what a far, thin, dead,
      flaky, or missing link does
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
