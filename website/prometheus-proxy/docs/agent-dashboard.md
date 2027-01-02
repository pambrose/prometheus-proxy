---
icon: lucide/radar
description: >-
  The agent's dashboard, direct on the agent's port or relayed on the proxy's screens page: its connection to the proxy,
  its paths and their scrapes, Scrape now, its activity, and its settings.
---

# Agent Dashboard

The proxy's [dashboard](web-dashboard.md) shows each connected agent, its paths, and the scrapes the proxy saw. It
can't show what happens on the agent's side of the firewall, and that's where the answer often is. An agent that can't
reach its proxy never appears there. A path the proxy refused never registers. A target the agent scrapes is behind the
firewall too.

The agent's dashboard shows those. You open it as a direct agent dashboard, on the agent's port, or as a
relayed agent dashboard, which a proxy shows on its screens page through the agent's connection
([Direct and Relayed Agent Dashboards](#direct-and-relayed-agent-dashboards)). Either way, it answers five questions:

- **Is the agent connected?** If not, why not: each proxy endpoint, in failover order, with the last error the agent
  got connecting to it.
- **Is each path registered?** Every path the agent has, configured or discovered, and for one the proxy refused,
  the proxy's reason, whether it's retried, and when.
- **Is each target answering?** Each path's recent scrapes as the agent saw them: the target's status, how long the
  fetch took, and what the agent did with the body. A Scrape now button fetches a target from the agent at once,
  whether or not the proxy has the path.
- **What is the agent doing with it?** Each path's metric filter and what it has dropped, the agent's discovery file and
  how its last read went, and the settings the agent resolved.
- **What happened?** The agent's connection made, lost, and failed over, its paths registered and refused, and its
  discovery file failing, in the order they happened.

!!! warning "Shown on proxies by default, and open until you set a password"

    The direct agent dashboard is off by default, but the dashboard isn't hidden: a proxy with
    `proxy.dashboard.agentScreens` on shows it as a relayed agent dashboard on its
    [screens page](screens-page.md#agent-screens) to everyone who can sign in to that proxy's dashboard, unless
    `agent.dashboard.showOnProxy` is `false` ([Showing It as a Relayed Agent Dashboard](#showing-it-on-the-proxy)).
    There the proxy's login guards it, not the agent's.

    A direct agent dashboard, like the proxy's, has **no TLS**, and **no authentication until you set a password**
    (`agent.dashboard.password`, or `DASHBOARD_PASSWORD`). It listens on all interfaces by default, and
    without a login the agent logs a warning at startup when it does. Set `agent.dashboard.host` (or
    `--dashboard_host`) to `127.0.0.1` to keep it on the agent's host.

    Either way, it shows the agent's paths, target URLs (their passwords masked), proxy endpoints, and settings (never a
    token or password), so treat it as internal.

!!! tip "See it running"

    Every demo's screens page shows its agents' relayed dashboards. The
    [Basics Demo](basics-demo.md#an-agents-own-dashboard-shows-a-refused-path-and-a-lost-proxy) shows a refused path
    and a lost proxy, and Scrape now, and the [Network Demo](network-demo.md#what-this-demo-shows) the proxies an
    agent fails over between. The
    [Kubernetes Demo](kubernetes-demo.md#the-agents-own-dashboard-reached-with-kubectl-port-forward) shows it from a
    cluster that exposes nothing, as a relayed agent dashboard, and as a direct one through `kubectl port-forward`;
    the [Ktor Demo](ktor-demo.md#the-agents-own-dashboard) and the
    [Spring Boot Demo](spring-boot-demo.md#the-agents-dashboard) serve it from inside an app as well.

## Enabling the Direct Agent Dashboard { #enabling-it }

=== "Config file"

    ```hocon
    agent {
      dashboard {
        enabled = true
        port = 8095                 // Its own port, after the agent's admin port (8093)
        path = "dashboard"          // Served at http://<agent>:8095/dashboard
        host = "0.0.0.0"            // "127.0.0.1" keeps it on the agent's host
        refreshIntervalSecs = 2     // How often the page is re-pushed
        pathHistorySize = 20        // Recent scrapes kept per path
        scrapeNowEnabled = true     // A Scrape now button on each path
        activityLogSize = 500       // Lines kept in the Activity view
        username = "admin"          // The login's username, once a password is set
        password = ""               // Requires a login; better set as DASHBOARD_PASSWORD
      }
    }
    ```

=== "Command line"

    ```bash
    java -jar prometheus-agent.jar --config agent.conf --dashboard --dashboard_port 8095
    ```

=== "Environment"

    ```bash
    DASHBOARD_ENABLED=true DASHBOARD_PORT=8095 java -jar prometheus-agent.jar --config agent.conf
    ```

=== "Embedded agent"

    ```kotlin
    embeddedAgent {
      proxy("proxy.example.com")
      scrapeSelf(path = "my_app_metrics", port = 8080)
      dashboard(port = 8095, host = "127.0.0.1")
    }.start()
    ```

=== "Helm"

    ```bash
    helm upgrade prometheus-agent ./charts/prometheus-agent --reuse-values --set dashboard.enabled=true
    kubectl port-forward deploy/prometheus-agent 8095
    ```

    Add `--namespace` and `-n` if you installed the agent in one, as the chart's README does in `monitoring`. The
    chart has the dashboard listen on the pod's loopback (`dashboard.host`, `127.0.0.1`) and keeps its port off the
    Service, so only `kubectl port-forward` reaches it; `dashboard.login.existingSecret` names a Secret holding the
    login's password.

Then open `http://<agent-host>:8095/dashboard`.

Turning it on restarts the agent, which interrupts the scrapes of the paths it serves. A proxy with `agentScreens` on
shows a connected agent's relayed dashboard without that restart
([Showing It as a Relayed Agent Dashboard](#showing-it-on-the-proxy)).

The flags and the environment variables have the same names as the proxy's, and each process reads them for its
dashboard, as with the admin and metrics settings. The other settings, `maxSessions`, `allowedOrigins`,
`allowedHosts`, `trustedProxies`, and `framingEnabled`, work as the proxy's do; see
[Exposure](dashboard-exposure.md#exposure).

## Showing It as a Relayed Agent Dashboard { #showing-it-on-the-proxy }

A proxy with `proxy.dashboard.agentScreens` on can show this dashboard on its
[screens page](screens-page.md#agent-screens) as a relayed agent dashboard, through the agent's connection, with no port
opened on the agent. `agent.dashboard.showOnProxy` allows it, and is `true` by default; it's independent of
`agent.dashboard.enabled`, so an agent with its direct dashboard off still shows on the proxy. Set `showOnProxy = false`
to keep it off every proxy: in the agent's config file, or as `-Dagent.dashboard.showOnProxy=false`, since it has no
flag or environment variable; an embedded agent's is `setting("dashboard.showOnProxy", false)`, or the Spring Boot
starter's or the Ktor plugin's `settings.dashboard.showOnProxy`. The Settings view shows it as Show on proxy.

On the proxy, the page is behind the proxy's dashboard login, not the agent's, and everyone who can sign in there sees
every agent that shows; see [The Dashboard on a Shared Proxy](security/index.md#the-dashboard-on-a-shared-proxy).

An agent that shows on a proxy keeps its activity feed from startup, within `activityLogSize`, though its direct
dashboard is off, and its per-path scrape history, within `pathHistorySize`, only with its direct dashboard on or once a
proxy asks for its relayed one. Because of that, `refreshIntervalSecs`, `pathHistorySize`, and `activityLogSize` must be
positive unless both the direct dashboard and `showOnProxy` are off, or the agent refuses to start. Its relayed
dashboard shows at most the newest 1,000 lines of the feed, all the agent sends the proxy.

## Direct and Relayed Agent Dashboards

The same dashboard reaches you two ways, and each shows what the other can't. A direct agent dashboard, on the agent's
port, answers whether or not the agent is connected, so it can show why an agent can't reach its proxy, the first
question above, which no proxy can show for an agent it never heard from. A relayed agent dashboard comes over the
connection the agent already opened, so the agent opens no port, and one page shows every connected agent.

| | Direct | Relayed |
|---|---|---|
| Turned on by | `agent.dashboard.enabled`: a restart of each agent | `proxy.dashboard.agentScreens`, with the proxy's dashboard on: one proxy restart for every agent |
| Through the firewall | A port the viewer can reach: from inside the firewall, with `kubectl port-forward`, or over a VPN | Nothing opened on the agent |
| Guarded by | The agent's own login, `agent.dashboard.password` | The proxy's dashboard login |
| While the agent isn't connected | Answers, with why it can't connect | No tab; a page already open keeps its last state, shown down |
| Through a failover | Answers throughout | Shown down on the old proxy's page, and on the new proxy's once the agent connects to it |
| Scrape now | While the agent's `scrapeNowEnabled` is on | While both the agent's and the proxy's `scrapeNowEnabled` are on |

Day to day, relayed agent dashboards are the ones to use: the proxy's screens page shows every connected agent's, with
no port to open on any of them. Keep an agent's direct dashboard, reachable from inside the firewall, for when the
agent won't connect or is failing over, and for an agent that no proxy shows (`showOnProxy = false`).

To have both on one page, list the agent's direct dashboard as a screen too
([Listing Screens](screens-page.md#listing-screens)), at an address the browser can reach. Its tab answers wherever the
agent is connected, beside the relayed one, marked with a signal, while the agent is connected to that proxy. The
[Network Demo](network-demo.md)'s standby does this, since its agents connect to it only when they fail over.

## The Paths View

The default view lists every path the agent knows about: those in `agent.pathConfigs`, those its
[discovery file](configuration/agent.md#dynamic-target-discovery) lists, and any registered at runtime. Each row has a
light and a tag for where the path stands with the proxy:

| State      | Light | Tag     | Meaning                                                                                                  |
|:-----------|:------|:--------|:---------------------------------------------------------------------------------------------------------|
| registered | green | none    | The proxy routes the path's scrapes to this agent                                                        |
| retrying   | red   | amber   | The proxy refused it for a cause that can clear, such as another agent holding it, or couldn't be asked, or another agent took it over |
| refused    | red   | red     | The proxy refused it for a cause that can't clear, such as an identity not allowed the path              |
| pending    | red   | neutral | Not registered yet: the agent isn't connected, or hasn't reached it                                      |

Under its URL, a path the proxy has scraped shows the status of its last scrape, then its recent scrapes as a strip of
dots, oldest on the left, green for a success and red for a failure, and the share that succeeded. A registered path the
proxy hasn't scraped says so: Prometheus isn't asking for it.

Select a path to see its URL, its labels, and, while it isn't registered, the proxy's reason, when it was refused, and
when the agent tries it again. [Registration Is Rejected](troubleshooting.md#registration-is-rejected) says what each
reason means, and how to fix it.

A search above the list keeps the paths whose path, target, or name contains what you type, and **Problems only** the
refused and retrying ones. Both go into the page's URL, a selected path's included, so selecting a path keeps the list
filtered, and the filtered view with its path selected is a link you can bookmark or share.

<figure markdown="span">
  ![agent-rogue's relayed dashboard on the screens page, its Paths view with two paths: /contractor_metrics, registered and answering 200, and /payments_metrics, refused and selected, under Refused by the proxy the reason "Agent identity 'contractor' is not authorized to register path /payments_metrics" and Next try "not until the agent reconnects"](images/demo/agent.webp#only-dark){ loading=lazy }
  ![agent-rogue's relayed dashboard on the screens page, its Paths view with two paths: /contractor_metrics, registered and answering 200, and /payments_metrics, refused and selected, under Refused by the proxy the reason "Agent identity 'contractor' is not authorized to register path /payments_metrics" and Next try "not until the agent reconnects"](images/demo/agent-light.webp#only-light){ loading=lazy }
  <figcaption>The Basics Demo's agent-rogue, its relayed dashboard on the proxy's screens page: a path its identity may not register, refused, with the proxy's reason</figcaption>
</figure>

A path another agent took over, without consolidated mode, as a redeploy's new version
or a copy of the agent deployed by mistake does, says so, and names that agent: the agent waits while the other serves
the path, and takes it back as soon as no agent does, without reconnecting
([An Agent Is Connected but Serves No Paths](troubleshooting.md#an-agent-is-connected-but-serves-no-paths)). A path
with a [metric filter](configuration/agent.md#metric-filtering) shows the
filter's rules, how many bytes it has dropped from Prometheus's scrapes, with how many lines when they were in text, and
whether it has ever let a scrape through unfiltered.

**Recent scrapes** lists the path's last scrapes, newest first, as many as `pathHistorySize` keeps: when each ran, the
target's status, how long the agent's fetch took, and what the agent did with the body. That's its size as the target
sent it, its size after the filter when the filter dropped anything, and whether it was gzipped and sent to the proxy
in chunks. A failed scrape shows the agent's reason, such as a refused connection or the agent's timeout. A scrape the
proxy's dashboard asked for, with its Scrape now, is marked `from the proxy's dashboard`.

The agent keeps these while its dashboard is on, or from the time a proxy that shows it accepts its connection, and
only for scrapes the proxy asked for; it starts empty when the agent does.

## Scrape Now

A selected path's **Scrape now** button fetches its target from the agent at once and shows the result above the list:
the status, the size before and after the path's filter, its metric families and samples, and the start of the body as
Prometheus would get it, after the filter. It works whether or not the proxy has the path, so the target of a path the
proxy refused, or of an agent that can't connect, can still be checked.

A browser names a path, never a URL: the agent scrapes only a path it has configured, discovered, or registered, at the
URL it has for it. Like the proxy's, the button is limited to four scrapes at once and one per path every five seconds,
and a scrape waits at most ten seconds for its target.

A Scrape now leaves no trace in what the agent reports: not in its `agent_scrape_*` metrics,
`agent_dashboard_scrapes_total`, its filter's counts, or the path's Recent scrapes. The agent logs it, with the address
it came from. Turn the button off with `agent.dashboard.scrapeNowEnabled = false`.

## The Connection View

<figure markdown="span">
  ![agent-east's direct dashboard with its proxy stopped, its Connection view failing on proxy:50051: the endpoint tagged trying, beside the agent's last error, ConnectException: Connection refused (connect failed), and under Discovery its file, /discovery/targets.json, read every 5s, its last read ok, with no entries skipped](images/demo/agent-connection.webp#only-dark){ loading=lazy }
  ![agent-east's direct dashboard with its proxy stopped, its Connection view failing on proxy:50051: the endpoint tagged trying, beside the agent's last error, ConnectException: Connection refused (connect failed), and under Discovery its file, /discovery/targets.json, read every 5s, its last read ok, with no entries skipped](images/demo/agent-connection-light.webp#only-light){ loading=lazy }
  <figcaption>The Basics Demo's agent-east, its proxy stopped: the endpoint it keeps trying, with the error from its last try</figcaption>
</figure>

The connection's state, `connected`, `connecting`, or `failing`, and the endpoint in use or being tried, marked
`failed over` when it isn't the first. Under it:

- **Proxy endpoints**, in failover order, each with the last error the agent got connecting to it, until a connect to
  it succeeds, once the proxy has registered the agent and its paths. A proxy that's down, a wrong port, a refused
  token, a TLS mismatch, and a proxy that refuses the agent or every one of its paths each show here, rather than only
  in the agent's log. [Agent Can't Connect to the Proxy](troubleshooting.md#agent-cant-connect-to-the-proxy) and
  [TLS Handshake Failures](troubleshooting.md#tls-handshake-failures) say how to fix each.
- **Discovery**, when it's on: the file, how often it's read, whether the last read failed, and the entries it skipped,
  without a single-segment path and a URL, or found colliding with a static path or listed twice.

The agent's settings are on the [Settings view](#the-settings-view).

## The Activity View

<figure markdown="span">
  ![agent-east's Activity view with its proxy stopped, newest first: connect failed, with the agent's error, and disconnected, from proxy:50051; before them, three discovered paths registered, and its six paths taken over by agent-east-copy, then registered again](images/demo/agent-activity.webp#only-dark){ loading=lazy }
  ![agent-east's Activity view with its proxy stopped, newest first: connect failed, with the agent's error, and disconnected, from proxy:50051; before them, three discovered paths registered, and its six paths taken over by agent-east-copy, then registered again](images/demo/agent-activity-light.webp#only-light){ loading=lazy }
  <figcaption>The Basics Demo's agent-east: its proxy lost, listed once, after its paths taken over by a copy of the agent and taken back</figcaption>
</figure>

What has happened to the agent, newest first: the history the other views can't show, since they show only how
things stand now. It's where you see that a path was refused just after the agent failed over, or that a connection
dropped and came back while nobody was watching.

| Event               | Shown as | When                                                                                           |
|:--------------------|:---------|:-----------------------------------------------------------------------------------------------|
| connected           | plain    | The agent connected to a proxy endpoint                                                        |
| disconnected        | amber    | A connection ended, with why when an error ended it                                            |
| connect failed      | red      | A connect failed, or the proxy refused the agent or all its paths; a repeat isn't listed again |
| failed over         | amber    | The agent left its first endpoint for the next                                                 |
| back to primary     | plain    | The agent went back to its first endpoint                                                      |
| registered          | plain    | The proxy accepted a path, configured, discovered, or registered at runtime                    |
| refused             | red      | The proxy refused a path, with its reason                                                      |
| taken over          | amber    | The proxy gave a path to another agent, which it names                                         |
| unregistered        | plain    | A path was removed, such as one that left the discovery file                                   |
| discovery failed    | red      | The discovery file couldn't be read, so the agent keeps the paths it last read                 |
| discovery recovered | plain    | The discovery file was read again after it failed, with how many entries it has                |
| entries skipped     | red      | The discovery file listed entries without a single-segment path or a URL                       |
| not filtered        | red      | A path's metric filter let a scrape through unfiltered, with why                               |

Like events in a burst share a line, such as the agent registering its paths as it connects, counted and naming the
first few paths. The same event again, such as failing over on every retry through a long outage, adds to the line
it repeats. A proxy that keeps refusing the agent shows its connect, the refused paths, and **connect failed** once,
and again only when the reason changes, not on every retry; the agent's connect and its paths show once the proxy
takes them. An error shows as the first line of its message, up to 200 characters, here and in the other views; the
agent's log has all of it. The view keeps `activityLogSize` lines (500), in memory, so a restart empties it. The
search filters by event, path, with its slash or without, or detail, and **Problems only** keeps the red lines. The
view updates as each line is added.

## The Settings View

<figure markdown="span">
  ![agent-east's Settings view: About, with its version, name, launch ID, start time, and config file; Proxy connection, with its endpoint, proxy:50051, its token set, and its reconnect pause, deadline, keepalives, and heartbeat; and the start of Scraping](images/demo/agent-settings.webp#only-dark){ loading=lazy }
  ![agent-east's Settings view: About, with its version, name, launch ID, start time, and config file; Proxy connection, with its endpoint, proxy:50051, its token set, and its reconnect pause, deadline, keepalives, and heartbeat; and the start of Scraping](images/demo/agent-settings-light.webp#only-light){ loading=lazy }
  <figcaption>The Settings view of the Basics Demo's agent-east</figcaption>
</figure>

Every setting the agent resolved from its flags, environment variables, config, and defaults, as on the proxy's
[Settings view](web-dashboard.md#the-settings-layout):

| Group | What it shows |
|---|---|
| About | the version, the agent's name, its launch ID, when it started, where its config came from, and the keys of any `-D` overrides |
| Proxy connection | the proxy endpoints in failover order, whether a token is set, consolidated mode, the transport filter, the reconnect pause, gRPC deadlines and keepalive, and the heartbeat |
| Scraping | the scrape timeout and retries, chunking and gzip thresholds, the largest scrape, HTTP client limits and cache, and how targets' certificates are checked |
| Paths | how many paths are configured and filtered, how a refused path is retried, the backlog threshold, and discovery |
| TLS | plaintext, TLS, or mutual TLS, where each certificate and key comes from, and the override authority |
| Dashboard | where it listens, its login's username, its limits, what it keeps, and whether a proxy may show it |
| Admin, Metrics, Tracing, Logging | each service's port and paths, the JVM metrics turned on, Zipkin, and the log level |

No secret reaches the page: the agent's token, the trust store's password, the dashboard's password, and TLS material
given as PEM show only as set or not set, and a `-D` override shows only its key. The page is sent the settings once
when it opens, and again after the agent restarts.

## The Status Bar

The bar along the top shows, on every view:

- which agent the page is, after the logo: its name, as `Agent: agent-east`, the one the Settings view gives
  (`agent.name`, or `Unnamed-` and its host's name when none is set), so the dashboards of several agents are told
  apart at a glance;
- whether the page is live, as on the proxy's dashboard;
- the agent's connection state and endpoint;
- how many paths it has, and how many aren't registered;
- its backlog: the scrape requests that wait to run, not the scrapes that are running.

The tab's title names the agent the same way and counts the problems, each path refused or retrying and a failing
connection, as `(2 problems) Agent: agent-east`. A tab in the background gets no updates, so its count is as of when
you last had it in view. At the bar's end, the theme button moves the dashboard through light,
dark, and **auto**, the default, which follows your system's, a click at a time, as on the proxy's
[dashboard](web-dashboard.md#the-status-bar); the browser remembers the choice for each dashboard.
