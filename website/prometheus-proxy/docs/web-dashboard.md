---
icon: lucide/layout-dashboard
---

# Proxy Dashboard

The proxy's dashboard answers the question this system raises most often: **why isn't this target scraping?** Without
it, that answer lives in the logs of two different machines, or in a JSON debug servlet. The proxy already holds
everything needed to answer it: which agents are connected, which paths they serve, and how recent scrapes went. The
dashboard shows it on one page, live.

<figure class="pp-shot-excerpt" style="--pp-shot-px: 1226" markdown="span">
  ![Nine rows of the Paths view, each a path, the agent serving it, and its last scrape's status, all 200: agent-east serves its path and the catalog, inventory, orders, payments, and proxy paths, agent-west-1 and agent-west-2 serve theirs, and shipping_metrics is served by agent-west-2 and one more agent](images/demo/layout-paths-rows.webp#only-dark){ loading=lazy data-src="images/demo/layout-paths.webp#only-dark" data-title="The Paths view in the Basics Demo: nine paths, each beside its agent, identity, target URL, last scrape, and history" }
  ![Nine rows of the Paths view, each a path, the agent serving it, and its last scrape's status, all 200: agent-east serves its path and the catalog, inventory, orders, payments, and proxy paths, agent-west-1 and agent-west-2 serve theirs, and shipping_metrics is served by agent-west-2 and one more agent](images/demo/layout-paths-rows-light.webp#only-light){ loading=lazy data-src="images/demo/layout-paths-light.webp#only-light" data-title="The Paths view in the Basics Demo: nine paths, each beside its agent, identity, target URL, last scrape, and history" }
  <figcaption>The Path, Agent(s), and Status columns of the Paths view in the Basics Demo</figcaption>
</figure>

To see it running, run `make up` in a clone's
[`demos/basics`](https://github.com/pambrose/prometheus-proxy/tree/master/demos/basics): it starts the dashboard with
three agents, a set of simulated services, Prometheus, and Grafana, all on one machine, and `make down` removes the
demo. The [Basics Demo](basics-demo.md) page walks through a failing target, paths discovered at runtime, and an
evicted agent, with screenshots of each. Select any screenshot on either page to see the whole view full size.

## Four Views { #four-layouts }

The tabs in the top bar switch between four views, each a URL you can bookmark or share. The Left and Right arrow keys
open the view before or after the current one, except while you're typing in the search, or in a region you've tabbed
to that scrolls sideways, such as a Scrape now result with long lines, which they scroll.

| View | Answers |
|---|---|
| [**Agents**](#the-agents-layout)<br>`/dashboard` | "what is this agent doing?" |
| [**Paths**](#the-paths-layout)<br>`/dashboard/paths` | "why isn't this target scraping?" |
| [**Activity**](#the-activity-layout)<br>`/dashboard/activity` | "what just happened?" |
| [**Settings**](#the-settings-layout)<br>`/dashboard/settings` | "how is this proxy set up?" |

Start from **Paths** when Prometheus reports a target failing: that view is organized the way the alert is. Use
**Agents** when you already know which agent you care about. Use **Activity** when an agent's paths never appeared, or
the agent never did: what the proxy refused is in no other view, since nothing was added. Use **Settings** to check
what the proxy is running with.

This dashboard shows agents once they connect. For an agent that can't, or a path the proxy refused, turn on the
agent's [dashboard](agent-dashboard.md), which shows its connection and each path from the agent's side.

<span id="screens"></span><span id="agent-screens"></span>The [screens page](screens-page.md) holds this dashboard,
direct agent dashboards, Prometheus, and Grafana in one browser tab, and can show
[relayed agent dashboards](screens-page.md#agent-screens), which come through the agents' connections, when the agents
are behind a firewall.

Every view shows times in your browser's time zone, as Grafana does, whatever zone the proxy runs in, so a failed
scrape here and the spike it caused in a Grafana panel read the same clock. Hover over a time for its date and zone.

## Enabling It

!!! warning "Off by default, and open until you set a password"

    The dashboard has **no TLS**, and **no authentication until you set a password** (`DASHBOARD_PASSWORD`; see
    [Login](#login)). It shows agent names, hostnames, target URLs, labels, recent activity, and the proxy's settings
    in one place, though never a token or password. Anyone who can reach it can also have the proxy scrape a path and
    read the start of what it returns. Treat its port as internal, and don't expose it publicly, with a login or
    without one.

    <span id="exposure"></span><span id="behind-a-reverse-proxy"></span><span id="client-addresses"></span>
    <span id="why-it-is-on-its-own-port"></span><span id="offline-and-airgapped-deployments"></span>
    <span id="running-an-ha-pair"></span><span id="cost"></span><span id="limits"></span>It listens on all interfaces by
    default, and without a login the proxy logs a warning at startup when it does. Set `proxy.dashboard.host` (or
    `--dashboard_host`) to `127.0.0.1` to keep it on the proxy host. Before anyone else reaches it, read
    [Exposing the Proxy Dashboard](dashboard-exposure.md): who can reach it, putting it
    [behind a reverse proxy](dashboard-exposure.md#behind-a-reverse-proxy), running it on an
    [HA pair](dashboard-exposure.md#running-an-ha-pair), and its [limits](dashboard-exposure.md#limits).

=== "Config file"

    ```hocon
    proxy {
      dashboard {
        enabled = true
        port = 8094                 // Its own port, not the admin port
        path = "dashboard"          // Served at http://<proxy>:8094/dashboard
        host = "0.0.0.0"            // "127.0.0.1" keeps it on the proxy host
        refreshIntervalSecs = 2     // How often drifting counters are re-pushed
        pathHistorySize = 20        // Scrapes kept per path, for History and each agent's Recent scrapes
        departedPathRetentionSecs = 3600  // How long a path whose agent has gone stays listed
        activityLogSize = 500       // Lines kept in the Activity view
        scrapeNowEnabled = true     // A Scrape button on each path; false removes it and its route
        links = []                  // Links from each path into other tools; see Links below
        username = "admin"          // The login's username, once a password is set
        password = ""               // Requires a login; better set as DASHBOARD_PASSWORD, see Login below
      }
    }
    ```

=== "Command line"

    ```bash
    java -jar prometheus-proxy.jar --dashboard --dashboard_port 8094
    ```

=== "Environment"

    ```bash
    DASHBOARD_ENABLED=true DASHBOARD_PORT=8094 java -jar prometheus-proxy.jar
    ```

Then open `http://<proxy-host>:8094/dashboard`.

The proxy reads these settings only as it starts, so turning the dashboard on restarts the proxy, which interrupts
every team's scrapes ([What a Proxy Restart Interrupts](upgrading.md#what-a-proxy-restart-interrupts)). Turn it on
before you need it, rather than during an incident.

## Login

Set a password, and the dashboard asks for a login before it shows anything: a browser gets its login page, and after
a right login, the page it asked for. The username is `admin` unless you set another.

<figure markdown="span">
  ![The dashboard's login page](images/demo/login.webp#only-dark){ loading=lazy }
  ![The dashboard's login page](images/demo/login-light.webp#only-light){ loading=lazy }
  <figcaption>The login page, once a password is set</figcaption>
</figure>

=== "Config file"

    ```hocon
    proxy {
      dashboard {
        enabled = true
        username = "ops"            // admin unless set; DASHBOARD_USERNAME
        password = ${?OPS_PASSWORD} // From the environment, so the file holds no password
      }
    }
    ```

=== "Environment"

    ```bash
    DASHBOARD_ENABLED=true DASHBOARD_PASSWORD='<a long password>' java -jar prometheus-proxy.jar
    ```

The username and password have no command-line flags, since a command line shows in `ps`. Set the password from the
environment, or from a Secret on a platform that has them, rather than in a config file others can read.

A login in a browser starts a session, which ends after 24 hours without a request, 7 days after the login, or with
**Log out**, the exit icon at the end of the top bar. A script sends the login with each request as HTTP Basic Auth
instead, and needs no session:

```bash
curl -u admin:'<the password>' http://proxy-host:8094/dashboard/paths
```

??? info "How sessions, the cookie, and Basic Auth work"

    The browser keeps its session in a cookie. The proxy keeps sessions in memory, so a restart signs everyone out. A
    page left open when its session ends goes to the login page by itself: at once after Log out in another tab, within
    one refresh interval (`proxy.dashboard.refreshIntervalSecs`, 2 seconds by default) after the session expires, and
    once the proxy is back after a restart. The cookie is:

    - `HttpOnly` and `SameSite=Lax`;
    - named for the dashboard's port, so two proxies on one host keep separate sessions;
    - set at the dashboard's path, and at `/screens` too while the proxy serves the
      [screens page](screens-page.md#screens);
    - `Secure` when the browser reached the dashboard over `https`, as through a reverse proxy.

    Signing in from a link into the screens page returns to it, with the screen and view the link named. Signing in
    with no page to return to, as from the login page Log out leaves a browser on, goes where the dashboard port's root
    does: the screens page while the proxy serves one, else the dashboard. A browser already signed in, as from
    another tab, that opens the login page goes straight on to the page it was for. With a login set, the dashboard
    tells the browser to keep none of its pages (`Cache-Control: no-store`), so a page behind the login isn't kept to
    be shown again after Log out.

    A browser can't use Basic Auth: it always gets the login page, even with a Basic login it saved for the dashboard's
    address earlier, so Log out signs it out. The dashboard tells a browser by the headers a script doesn't send: a
    page navigation's `Accept: text/html` or `Upgrade-Insecure-Requests`, an `Origin` or a `Referer`, or
    `Sec-Fetch-Mode`, which a browser sends only over `https` or to `localhost`. So a script that sends one of those
    gets the login page, or a 401, as a browser does.

After 10 wrong logins from one address within a minute, or 100 from all of them together, the dashboard refuses every
login from that address, or from any, with a 429, the right password included. It refuses them until the oldest of
those wrong logins is a minute old, which slows a guesser down. Logins sent at the same moment can pass a limit
together, since each may be checked before the others are counted, so choose a long, random password all the same. An
IPv6 address counts as its /64, since a client given one can take a fresh address from it for every guess. The limit on
all of them together doesn't refuse an address that logged in rightly within the last week, so a guesser with many
addresses can't lock out the people who use the dashboard, though each address keeps its own limit. Behind a reverse
proxy, every login comes from the proxy's address, so the first limit is everyone's, and during an attack the real users
wait out the minute too. List the reverse proxy in `proxy.dashboard.trustedProxies` to fix that; see
[Client Addresses](dashboard-exposure.md#client-addresses).

The proxy logs the username and that a password is set, never the password. It logs each sign-in on the login page,
and each Log out, at INFO, with the [client's address](dashboard-exposure.md#client-addresses). It logs a wrong login
at WARN, with the address, at most once a minute for each address and twenty a minute in all, the rest at DEBUG, and
logs reaching the limit. It refuses to start with an empty username, a colon in it (where Basic Auth splits the
username from the password), or a control character in either, such as the trailing newline of a password read from a
file.

!!! warning "Put TLS in front of it"

    The dashboard serves plain HTTP, so the password, and the session cookie after it, cross the network readable by
    anyone who can watch the traffic. Off the proxy host, reach the dashboard through a reverse proxy that terminates
    TLS (list its public origin in `allowedOrigins`; see [Exposure](dashboard-exposure.md#exposure)), an SSH tunnel, or
    `kubectl port-forward`. A login doesn't make the port safe to expose publicly.

## The Status Bar

The bar across the top appears in every view. It starts with the logo and which proxy the page is: its host's name
and the port Prometheus scrapes, as `Proxy: proxy:8080`, so the dashboards of several proxies are told apart at a
glance. After the tabs it shows the connection's **live** indicator, the current **agents** and **paths** counts, how
many paths are **failing** (their last scrape failed, for any one of the agents sharing the path) or **departed** (their
agent has gone) when there are any, and two health gauges, **chunks** and **scrapes**.

The browser tab's title names the proxy the same way and counts the failing and departed paths too, as
`(3 problems) Proxy: proxy:8080`, so a row of tabs says which dashboard to look at. A tab in the background gets no
updates, so its count is as of when you last had it in view.

At the bar's end, the theme button shows the theme in force, **light** (the sun), **dark** (the moon), or **auto**
(the half-filled circle), the default, which follows your system's light or dark setting. Each click moves to the next
theme, in that order, and its tooltip names the theme in force and the next. The browser remembers the choice for that
dashboard, and its login page uses it too. The dashboard's other open pages follow a change at once, the
[screens page](screens-page.md#screens) and the dashboard in its frame included.

### The Live Indicator

The **live** indicator is the connection's status, not the proxy's. If the proxy restarts or the
connection drops, the green dot turns red and reads **reconnecting…**; the browser retries roughly every
two seconds and the dot returns to green on its own once it reconnects — no reload.

A host that freezes, or a network that drops, can leave the connection open with nobody at the other end. So a page that
has heard nothing for 10 seconds asks the proxy whether it's up. When nothing answers, or a reverse proxy answers in the
proxy's place, the dot turns red, within 15 seconds of the last time the page heard from the proxy, or of your return to
it. When the proxy answers but the page's connection doesn't, as when a firewall has dropped it, the page opens another.

A tab in the background gives up its connection and reconnects as soon as you return to it. That is a
pause, not an outage, so it doesn't turn the dot red, and tabs left open in the background don't count
against `proxy.dashboard.maxSessions`.

Once that many pages are open, 50 by default, the next one shows the state it loaded with and stays at
**reconnecting…** until another closes. The proxy's log has a warning that names the setting.

The retry interval is deliberately short and fixed. htmx's default WebSocket backoff doubles after each
failed attempt, up to a minute, which for an internal dashboard means the page can stay dark for tens of
seconds after the proxy is already back. A steady two-second retry recovers within about that long of
the proxy returning, at the cost of retry traffic that is negligible on a LAN.

### `chunks` and `scrapes`

`chunks` and `scrapes` are **transient in-flight gauges**, not running totals — they count work happening
*right now*, so at rest they sit at `0`. The number after the slash is a health threshold, not a capacity.

- **scrapes `N`/800** — scrape requests currently being serviced. The proxy adds one for each agent it sends a
  scrape to, a [Scrape now](#scrape-now) included, and removes it the moment the agent responds, times out, or
  disconnects. It rises with concurrent in-flight scrapes — many paths at once, a slow endpoint, or a high scrape
  rate — and falls back to `0` as they drain.
- **chunks `N`/800** — large responses currently being reassembled. A response is streamed in chunks only
  when its gzipped body reaches `agent.chunkContentSizeKbs` (default 32 KB); the proxy holds one context per
  such response until its final chunk arrives. Small metrics payloads never touch it, so it stays `0` unless a
  big endpoint is mid-transfer.

Two things keep them near `0` in practice. Each entry is removed as soon as its request completes, and the
bar re-samples them on the refresh timer (`proxy.dashboard.refreshIntervalSecs`, ~2 s) rather than on every
scrape, so a fast scrape opens and closes well inside that window. To watch them move, point an agent at an
endpoint whose body gzips to 32 KB or more, usually several hundred KB of text (chunks), or drive concurrent or
slow scrapes (scrapes), ideally with a shorter `refreshIntervalSecs`.

The `/800` is the **unhealthy threshold** (`proxy.internal.scrapeRequestMapUnhealthySize` and
`chunkContextMapUnhealthySize`, by default 80% of `maxInFlightScrapeRequests`). When either count reaches
it, both turn amber — a backpressure signal that requests are not draining: agents stuck or slow,
or a leak. Green and near `0` is the healthy resting state.

## The Agents View { #the-agents-layout }

<figure markdown="span">
  ![The Agents view in the Basics Demo, with agent-east selected](images/demo/layout-agents.webp#only-dark){ loading=lazy }
  ![The Agents view in the Basics Demo, with agent-east selected](images/demo/layout-agents-light.webp#only-light){ loading=lazy }
  <figcaption>The Agents view in the Basics Demo, with agent-east selected</figcaption>
</figure>

Agents are listed on the left. Selecting one shows, on the right:

| Panel | What it shows |
|---|---|
| **Identity** | agent name, remote address, host name, the [auth identity](security/index.md) it connected as, launch ID, consolidated flag |
| **Liveness** | uptime, idle time, the backlog (scrape requests the agent hasn't taken from the proxy yet, 0 even for [a busy agent](monitoring.md#a-busy-agent)), and, while the [stale-agent check](configuration/proxy.md#internal-settings) runs, seconds until it evicts the agent |
| **Paths** | how many paths this agent has registered, the first 500 of them, and whether a path is shared with other agents; for an agent with more, the [Paths view's search](#searching-and-filtering) finds the rest |
| **Recent scrapes** | this agent's latest 25 scrapes across its paths, newest first, with status, duration and payload size |

An agent's recent scrapes come from each path's history, the one behind the [History](#the-paths-layout) column, so
other agents' busy paths can't push them out. A path several agents share keeps all of their scrapes, and each agent's
panel lists only that agent's.

The remote address is the `host:port` the agent's connection came from, without a reverse DNS lookup. With the
transport filter disabled, as behind an nginx reverse proxy, it reads `Unknown`: the connection there comes from the
reverse proxy, not the agent. Before 4.3.0 it read `Unknown` for every agent.

Selection lives in the URL, so one agent's panel is a link you can bookmark or share. The link names the agent by its
launch ID, so it lasts as long as the agent's process does, through a reconnect or a restart of the proxy. An agent that
restarts has a new link.

The page updates **live over a WebSocket** — an agent connecting, disconnecting, or registering a path
appears without a refresh. If the agent you are looking at disconnects, the panel says so explicitly,
naming the agent as the other views do, rather than silently freezing on stale data. (The top-bar **live**
indicator that reflects the connection itself is described under [The status bar](#the-status-bar).)

## The Paths View { #the-paths-layout }

Every path on one row, as in the [screenshot at the top of this page](#proxy-dashboard), with the endpoint behind it and
how its last scrape went:

| Column | What it shows |
|---|---|
| **Path** | the registered path Prometheus scrapes, with a button beside it that copies its URL on the proxy, the one to curl, built from the address you opened the dashboard at and the proxy's scrape port, and one that [scrapes it now](#scrape-now) |
| **Agent(s)** | the agent serving it; for a consolidated path, [one of its agents](#shared-path-rows) plus a `+N` count of the others |
| **Identity** | with [agent authentication](security/index.md) on, the identity that registered the path, which any other agent joining it must share; the legacy shared `agentToken` reads *shared token* |
| **Target** | the URL the agent actually fetches, with a button beside it that copies it to the clipboard |
| **Src** | `cfg` for a statically configured path, `disc` for one from [dynamic discovery](configuration/agent.md#dynamic-target-discovery) |
| **Last scrape / Status / Duration** | the most recent result for that path, from the agent the row names |
| **History** | the path's recent scrapes as a row of dots, oldest on the left, green for a success and red for a failure, with faint dots holding the places of scrapes still to come, then the share that succeeded |
| **Links** | with [links](#links) configured, the path's links into other tools, such as Prometheus and Grafana, by name or by the tool's icon |

The dashboard explains the columns too: **Column guide**, at the right end of the search bar, opens a short
explanation of each under the bar, which stays open as the table updates.

Status says how the last scrape went; History says whether that is news. A target that fails every scrape and one that
failed once in twenty look the same in Status alone. Each path keeps its last `pathHistorySize` scrapes (default 20)
whatever the other paths are doing, and the percentage is rounded down, so a path with any failure never reads 100%.

<span id="shared-path-rows"></span>A row is about one agent. On a [consolidated](advanced.md#consolidated-mode) path,
which several share, that's the first whose last scrape failed, or else the first to have registered the path. The
target, source, status, and duration are all that agent's, and the path counts as failing while the last scrape failed
for any of its agents. The History column has every agent's scrapes.

The copy button copies the URL as the table shows it. The agent [redacts](security/index.md#credentials-in-urls) a
target URL's user info and query values before sending it to the proxy, so a URL that carries either is copied with
`***` in their place.

### What a Failing Row Means

Status gives the HTTP status of the path's last scrape, from the agent the row names. Each red status, a `gone` agent,
and a path with no row has a Troubleshooting section that says why, and what to do:

| The row shows | What it means | See |
|---|---|---|
| <span class="pp-status pp-status--crit">404</span> | The target answered 404: the target URL names a page it doesn't serve | [404 Not Found](troubleshooting.md#404-not-found) |
| <span class="pp-status pp-status--crit">503</span> | The agent couldn't reach the target, left, was too busy, or didn't answer in time | [503 Service Unavailable](troubleshooting.md#503-service-unavailable) |
| <span class="pp-status pp-status--crit">502</span> | The target answered 502, or the proxy couldn't use the agent's answer | [502 Bad Gateway](troubleshooting.md#502-bad-gateway) |
| <span class="pp-status pp-status--crit">413</span> | The body passed the agent's or the proxy's size limit | [413 Payload Too Large](troubleshooting.md#413-payload-too-large) |
| <span class="pp-status pp-status--crit">408</span> or <span class="pp-status pp-status--crit">504</span> | The target was too slow for the agent's scrape timeout, or answered so itself | [408 Request Timeout and Other Timeouts](troubleshooting.md#scrape-hangs-then-times-out) |
| <span class="pp-status pp-status--crit">499</span> | Prometheus hung up at its `scrape_timeout`, before the agent answered | [408 Request Timeout and Other Timeouts](troubleshooting.md#scrape-hangs-then-times-out) |
| Another red status | The target's answer, passed through | [Prometheus Scrape Returns an Error](troubleshooting.md#prometheus-scrape-returns-an-error) |
| `gone` | The path's agent left, and Prometheus gets a 404 for the path | [Agent Can't Connect to the Proxy](troubleshooting.md#agent-cant-connect-to-the-proxy) |
| No row | No agent registered the path; a refusal shows in the [Activity](#the-activity-layout) view | [404 Not Found](troubleshooting.md#404-not-found) |

### Searching and Filtering

A search box above the table keeps only the rows whose path, agent, target URL or identity contains what you type, as
the row shows it, ignoring case, so `team-a` shows one team's paths, and `/payments_metrics`, copied from Prometheus,
finds that path. **Problems only** keeps the paths whose last scrape failed or whose agent has gone. Both apply as you
type, and while either is on, the table says how many of the paths it is showing. The table draws at most 500 rows,
and past that says how many it left out, so search to narrow a proxy with more paths.

The search goes into the page's URL, as `/dashboard/paths?q=team-a&problems=1`, so a filtered view is a link you can
bookmark or send. Pressing Enter in the box does the same as typing, and the form works as a plain link without the
page's script.

### Scrape Now

The button after a path's copy button scrapes it at once, through its agent, exactly as Prometheus would. The result
shows above the table: the status, how long it took, the size, the content type, how many metric families and samples
came back, and the first 2 KB of the body. It asks for the text format, so a target's
[native histograms](configuration/agent.md#native-histograms) show as classic ones. Only a body in the Prometheus text
or OpenMetrics format is counted and shown, so one that's protobuf all the same shows its size alone. A failed scrape
shows the agent's reason instead. A consolidated path is scraped from every agent and merged, as Prometheus sees it. Use
it to check a fix without waiting for Prometheus's next scrape, or for a curl from a machine that can reach the scrape
port.

A scrape from the dashboard isn't one of Prometheus's, so it leaves no trace in what the proxy reports: not in the
`proxy_scrape_*` metrics, the path's History, or the agent's recent scrapes. The [Activity](#the-activity-layout) view
records it instead, and so does the proxy's log, with the [address](dashboard-exposure.md#client-addresses) of the
browser that asked. The proxy tells the agent the scrape came from the dashboard, so the agent counts it in
`agent_dashboard_scrapes_total` rather than its `agent_scrape_*` counters and latency histogram. An agent older than
this feature can't tell, and counts it as one of Prometheus's. The target sees it as any other scrape.

So clicks can't crowd out Prometheus, at most four dashboard scrapes run at once, a path is scraped from the dashboard
at most once every five seconds, and each waits at most ten seconds for its target. Past either limit the panel says
why instead. `proxy.dashboard.scrapeNowEnabled = false` removes the button and its route.

### Links

Each row can carry links that open its path in other tools: a Prometheus query, a Grafana dashboard, a runbook, a log
search. Write each as a URL template in `proxy.dashboard.links`, and each row fills in its path's values. With any
link configured, the table ends with a **Links** column naming each row's links, or showing their tools' icons; each
opens in a new tab, or, on the [screens page](screens-page.md#listing-screens), in its tool's tab there, beside the
dashboard, when the page lists the tool.

```hocon
proxy {
  dashboard {
    links = [
      {
        name = "Prometheus"
        url = "http://prometheus:9090/query?g0.expr=up%7Bjob%3D%22{label.job}%22%7D"
        icon = "prometheus"
      }
      { name = "Grafana", url = "http://grafana:3000/d/proxy-targets?var-job={label.job}", icon = "grafana" }
      { name = "Runbook", url = "https://runbooks.example.com/proxy/{path}" }
    ]
  }
}
```

Being a list, `proxy.dashboard.links` must be set in a config file rather than with `-D`.

A link with an `icon` shows its tool's icon, in the tool's color, in place of its name. Hovering over the icon
shows a tooltip such as *Open in Grafana*, and a screen reader says the name. The dashboard has two, `prometheus` and
`grafana`, matched ignoring case; leave `icon` out, or empty, to show the name. The proxy serves the icons itself, so
the dashboard still needs no access to the internet. The icons are from [Simple Icons](https://simpleicons.org) (CC0);
the marks belong to their owners.

A template can use:

| Placeholder | Filled with |
|---|---|
| `{path}` | the path, without its leading slash |
| `{agent}` | the name of the agent serving the path, as the Agent(s) column shows it, so on a path agents share, one whose last scrape failed comes first |
| `{identity}` | the path's [auth identity](security/index.md); there is none with agent auth off or with the legacy shared `agentToken` |
| `{label.<name>}` | the value of the label `<name>` the agent registered the path with, such as `{label.job}` |

The proxy can't build a Prometheus link on its own. Service discovery gives every path the same target, the proxy's
scrape address, and Prometheus drops `__metrics_path__` once relabeling is done. So what tells one path's series from
another's is up to your deployment. It's usually a label the agent registers the path with, such as a separate job,
which is what `{label.job}` reads. To identify series by path instead, keep the path as a label, `metrics_path`, with
the `relabel_configs` of [Service Discovery's config](service-discovery.md#prometheus-configuration). Don't name it
`path`: Prometheus would rename the `path` label that an app's series, and some of the agent's, already have to
`exported_path`.

The label holds the path with its leading slash, after any path prefix in `proxy.service.discovery.targetPrefix`, so
with no prefix a link can query `up{metrics_path="/{path}"}`, written into the URL as
`http://prometheus:9090/query?g0.expr=up%7Bmetrics_path%3D%22%2F{path}%22%7D`.

- **A missing value drops the link.** A row whose path lacks a value a template needs, such as a label it didn't
  register, gets no link for that template, never one with an empty slot. A row left with no link shows a dash.
- **Paths whose agent has gone** keep no labels, so they keep only the links that use no `{label.…}`. They keep
  their identity, so an `{identity}` link still works on them.
- **Values are encoded.** Each value is percent-encoded as a URL component, so a label can't add a path, query, or
  fragment, and a slash in a path becomes `%2F`. Write the rest of the template already encoded: PromQL's
  braces and quotes as `%7B`, `%7D`, and `%22`, as above. A label reads as the agent registered it, including one
  [service discovery](service-discovery.md#labels) keeps out, such as a job with `reserveJobAndInstanceLabels` on.
- **Checked at startup.** A link needs a name and an absolute `http` or `https` URL, and may use only the placeholders
  above, and only after the URL's host, so a label can't choose the site a link opens. A brace that isn't part of a
  placeholder fails too, as does an `icon` the dashboard doesn't have. Any of these stops the proxy at startup with a
  message naming the link.

### Paths Whose Agent Has Gone

A path whose agent disconnected **stays on this screen**, marked `gone`, still naming the agent that was
serving it, the identity it was registered as, and the target URL that agent scraped, with its copy button.
This is the view's main reason to exist.

The proxy deletes a path the moment its last agent departs, so the Agents view cannot show it — a
target that *stopped* working simply disappears from that view, at exactly the moment you are looking
for it. The Paths view keeps those rows from what the proxy recorded as each path left, and from its
scrape history, both of which outlive the agent. A path whose agent left before Prometheus ever scraped it
still gets its row, with an en dash for its scrape columns. Otherwise the row keeps its History column, so
you can see whether the target was failing before its agent went. The search finds a gone path by its
identity as it does a live one, so `?q=team-a` shows a team's gone paths too.

A gone path stays for `departedPathRetentionSecs` (default 3600, an hour) after it was last seen: when its agent
left, or its last scrape, if that came later. That is measured in time, not in scrapes, so a busy proxy keeps a
gone path as long as a quiet one does. Earlier versions rebuilt these rows from the 200 most recent scrapes
across all paths, which on a proxy with a hundred paths scraped every 15 seconds is about 30 seconds of history.
At most 1,000 gone paths are kept, the one seen least recently dropped first, and none survives a proxy restart.
It is a recent-past view, not an audit log.

## The Activity View { #the-activity-layout }

<figure markdown="span">
  ![The Activity view in the Basics Demo, searched for one agent, with a path the proxy refused](images/demo/layout-activity.webp#only-dark){ loading=lazy }
  ![The Activity view in the Basics Demo, searched for one agent, with a path the proxy refused](images/demo/layout-activity-light.webp#only-light){ loading=lazy }
  <figcaption>The Activity view in the Basics Demo, searched for one agent, with a path the proxy refused</figcaption>
</figure>

What the proxy did with its agents and their paths, newest first:

| Event | When |
|---|---|
| `connected` | an agent registered, with the address it connected from and its host name |
| `disconnected` | an agent's connection closed or its stream ended, with how many paths it served |
| `evicted` | the proxy removed an agent it hadn't heard from within [`proxy.internal.maxAgentInactivitySecs`](configuration/proxy.md#internal-settings) |
| `registered` / `unregistered` | an agent added a path, or removed one; re-registering a path it already serves isn't news |
| `taken over` | an agent took a path another agent of the same identity was serving, as a redeploy does |
| `scraped now` | a browser scraped a path with [Scrape now](#scrape-now), with the result and the browser's address |
| `rejected` | the proxy refused a path, with its reason: one its identity may not register, a malformed or overlong path, a path another identity holds, a consolidated agent and a path that isn't (or the reverse), one with more than `maxLabelsPerPath` labels, or one past the agent's `maxPathsPerAgent`, its identity's `maxPathsPerIdentity`, or a path budget, `maxPathMBytes` or `maxPathMBytesPerIdentity` |
| `refused` | an identity was already at `proxy.internal.maxAgentsPerIdentity`, so a connect was turned away |
| `bad token` | a call came with no agent token or an unknown one, naming the host it came from |

The last three, and `evicted`, are what **Problems only** keeps, marked in red; a take-over is marked in amber.
Troubleshooting's [From the Dashboard](troubleshooting.md#from-the-dashboard) leads from each of them to the section
that explains it. The search works as on the Paths view, matching the event, agent, identity, paths, and detail, and
goes into the URL the same way, and **Column guide** explains this table's columns as it does the Paths table's.

Two refusals aren't here: of an agent whose `transportFilterDisabled` differs from the proxy's, and of one that came on
[another agent's connection](troubleshooting.md#shared-connection). The proxy's log has both, and
[`proxy_agent_connect_refusals_total`](monitoring.md#proxy-metrics) counts them.

A burst of like events from one agent within five seconds is one row, counted (`registered ×40`) and naming its first
three paths. So an agent registering two thousand paths takes one row rather than the whole feed. A path the burst
repeats, such as Scrape now clicked again on one path, is named and counted once. A rejection appears the first time the
agent is told it, not on each retry. Bad tokens from one host within a minute are counted on one row. At most ten hosts
a minute each get a row, and the rest of that minute's are counted on one, so a flood from many addresses can't
push everything else out of the feed. A connect or a path change appears at once; a refusal or a bad token, which
changes nothing else on the page, by the next refresh. The table is sent to your page again only when the feed has
changed, or your search has, so a row you are reading or selecting isn't replaced on every refresh.

The feed keeps the last `activityLogSize` rows (default 500), in memory only, so a restart empties it. It is a view of
the recent past, for finding out why something didn't appear, not an audit log; the proxy's log has every event.

## The Settings View { #the-settings-layout }

<figure markdown="span">
  ![The Settings view in the Basics Demo](images/demo/layout-settings.webp#only-dark){ loading=lazy }
  ![The Settings view in the Basics Demo](images/demo/layout-settings-light.webp#only-light){ loading=lazy }
  <figcaption>The Settings view in the Basics Demo</figcaption>
</figure>

Every setting the proxy resolved from its flags, environment variables, config file, and defaults, so you can check
what it runs with without reading its startup log:

| Group | What it shows |
|---|---|
| About | the version, launch ID, when the proxy started, where its config came from, and the keys of any `-D` overrides |
| Listeners | the scrape address, its idle timeout and request logging, the agent port, and blitz |
| Agent authentication | off, a shared token, or how many identities; each identity's name and the path globs it may register; reflection; and the transport filter |
| TLS | plaintext, TLS, or mutual TLS, and where each certificate and key comes from |
| Scrapes | the scrape timeout, how many scrapes may be in flight, and the sizes and thresholds that turn the healthcheck unhealthy |
| Agent limits | the stale-agent check, and the limits on what one agent, or one identity's agents, may register and report, and on the memory all the paths, and one identity's, may hold |
| gRPC server | handshake, keepalive, and connection age settings, with gRPC's default named where one is left unset |
| Service discovery | the endpoint's path and target, and whether agents' `job` and `instance` labels are kept |
| Dashboard | where it listens, its login's username, its limits, what it keeps, its links, and its screens |
| Admin, Metrics, Tracing, Logging | each service's port and paths, the JVM metrics turned on, Zipkin, and the log level |

No secret reaches the page. The agent token, each identity's token, the dashboard's password, and TLS material given as
PEM show only as set or not set, and a `-D` override shows only its key, never its value. File paths, identity names,
their globs, and the login's username are shown: they are what you check when an agent is refused or a scrape fails.

A warning the proxy logs at startup shows here too: an agent port any reachable peer can register on, or agent tokens
sent without TLS.

The settings don't change while the proxy runs, so the page is sent them once when it opens, and a value you select
stays selected. If the proxy restarts, the page reconnects and shows the new process's settings.

## Accessibility

Text clears WCAG AA's contrast ratio of 4.5:1, with 4.59:1 the lowest measured, and non-text indicators clear 3:1. The
path table marks its headers, and a screen reader is told when the page loses its connection and gets it back, which
the page never shows by color alone.
