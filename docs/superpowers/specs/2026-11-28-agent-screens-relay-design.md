# Agent Screens: Agents' Dashboards on the Proxy's Screens Page

**Date:** 2026-11-28. **Status:** approach B chosen; reviewed by a builder check; design awaiting approval.

## Intent

The proxy's screens page (`/screens`) is meant to be the one place to watch a metrics setup, but every tab on it is
written by hand in `proxy.dashboard.screens`, and each tab is a frame that loads its page straight from the browser.
An agent's dashboard runs on the agent's own port, behind the firewall, where the browser can't reach it, so even a
hand-written tab for it is blank in the setups this project exists for.

This design makes `/screens` show, without any hand-written entry, a tab for each agent connected to the proxy,
holding that agent's full dashboard: its Paths, Connection, Activity, and Settings views, live, with Scrape now. The
dashboard reaches the browser through the proxy, carried over the gRPC connection the agent already makes out through
the firewall, so the browser never needs to reach the agent.

The user's aim, in their words: "insight into what is going on with all the elements of his metrics collection. There
is not a single thing they are trying to find out. All the useful is potentially helpful and relevant." So the tab is
the agent's whole dashboard, not a summary.

It's for whoever runs the proxy and Prometheus, usually from outside the firewall, where the agents can't be reached.

## Goals

- **A tab per connected agent, without configuration** beyond one proxy setting: it appears as the agent connects,
  beside the hand-written screens, which keep working.
- **The agent's full dashboard in the tab:** the four views as the agent's own page draws them, updated live, with
  Scrape now, and the same look, search, and selection behavior.
- **Works with the agent unreachable from the browser:** everything travels over the agent's own outbound gRPC
  connection; the agent opens no port for it (its dashboard port can stay off).
- **One login:** the proxy's dashboard login covers the agent tabs.
- **Cost grows with agents being watched, not with viewers:** an agent sends one stream of state however many browsers
  watch it, and nothing while none do.

## Non-Goals

- **Agents not connected to this proxy.** An agent that can't connect, or has failed over to another proxy, has no tab
  here (it shows on the proxy it's connected to). Its own dashboard port remains the way to see why it can't connect.
- **Per-team visibility on a shared proxy.** The proxy's dashboard has one login; everyone signed in sees every agent
  that allows it. An agent owner who objects opts out.
- **Per-agent logins through the proxy.** The agent's `agent.dashboard.password` keeps guarding its own port only.
- **A general tunnel** to other pages behind the firewall (Grafana, the targets themselves).
- **Changes to the agent's own dashboard** on its port, beyond what sharing code with the relay needs.
- **New metrics.** (Each new metric would need Grafana panels in `grafana/*.json` and the demos' dashboards, alerts,
  and screenshots; none is needed to ship this.)
- **Switching the demos** from hand-written agent screens to agent screens: a follow-up, once this ships, with the
  demos' screenshots.

## Anti-Goals

- **The relay costing a scrape.** A relay failure ending an agent's connection, relay traffic delaying scrape requests
  or results, or Scrape now clicks crowding out Prometheus's scrapes would each make this a failure however good the
  tabs look.
- **Browser input reaching an agent** beyond a path name for Scrape now. Nothing a browser sends is forwarded to an
  agent as a request, header, or URL.
- **An agent's dashboard shown that nobody chose to show:** before the proxy operator turns agent screens on, or after
  the agent's owner opts out.
- **A frame on the screens page reloading or moving** as agents connect and leave.
- **An agent able to show its state under the tab of an agent of another auth identity** (see "Identity" for agents
  of the same one).

## Decisions Made in the Conversation

- **Approach B** (below): the agent sends its dashboard's state as data; the proxy draws the agent's views itself.
- **Who agrees (option 1):** the proxy turns agent screens on with one setting, off by default; agents allow it unless
  their owner opts out with an agent setting, on by default. Embedded agents (the builder, the Ktor plugin, the Spring
  Boot starter) follow the same default.
- **The tab is the agent's full dashboard,** all four views and Scrape now.
- **Login:** the proxy's login covers the agent tabs; the agent's own password isn't asked for.
- **Scrape now** works in the agent tab: the proxy sends the agent a typed request naming the path, and the agent runs
  its own Scrape now, unchanged in its rules, and sends back the summary the result panel shows.
- **Updates:** while a tab is open, the agent sends its state at once, on each change, and on its refresh tick, and the
  proxy pushes each update to the open pages; when the last viewer leaves, the agent stops.
- **All paths, at any size:** an agent's tab shows every path it has, up to the 20,000 an agent may register by
  default. Its full state goes in batches when a tab opens, then only what changed (chosen over a capped subset of
  paths, whose search couldn't reach past the cap without sending the page's search text to the agent).
- **No login required:** agent screens work on a proxy dashboard without a password, as the dashboard itself does,
  with a warning at startup (chosen over refusing to start, and over read-only tabs without a login).
- **The design review's points (2026-11-28):** the user had the design reviewed and asked that what's useful be
  adopted: hidden agent tabs close their sockets; scrape history records only once needed; the Paths view searches and
  caps the rows it draws; the registry bounds its memory, gives update streams generations, ties Scrape now replies to
  their agent, and keeps an entry's identity; agent tabs keep their last state visible; clock skew is corrected; and
  the docs note active/standby pairs and embedded agents. Its watch-ID suggestion was declined (see "On the proxy").

## Constraints

- **Agent-supplied values** (`AGENTS.md`, "Agent-supplied values"): the proxy bounds or cuts every field of the state
  and the Scrape now result before storing it, escapes it through `AgentValues.shownValue` before logging it, and never
  trusts a path name, URL, or label it renders into markup or a link without the checks the proxy already applies to
  the same kind of value (`AgentValues.pathCharacterProblem`, URL redaction as in `ProxyPathManager.addPath`).
- **gRPC compatibility, both ways,** as every field in `proxy_service.proto` is documented today: an agent predating
  the relay and a proxy predating it each keep working with the other, and neither is sent anything it can't read.
- **Keepalives:** each new stream keeps a reverse proxy's idle timeout from closing it (`proxy.internal.streamKeepAliveSecs`),
  and every wait that ends in a keepalive goes through `receiveCatchingWithin` (`common/Channels.kt`), never a receive
  inside `withTimeoutOrNull`.
- **JVM errors:** the agent's relay tasks catch failures with `runCatchingNonFatal`, as the other connection tasks do.
- **Dashboard rules** in `.claude/rules/dashboard-constraints.md`, for the agent views drawn by the proxy and for the
  screens page: the live region outside pushed regions, `DashboardCss.darkRule`, contrast on `--surface-2`,
  `agentLabel()` for agent identity, the route base normalized once, every action behind `pageGuard`, framing through
  `Framing.of` alone, versioned asset URLs, and the screens page never moving a frame, with `setSrc` the one place a
  frame's `src` is set.
- **Scrape now's rules** (same file): the agent's Scrape now fetches through `AgentHttpService.fetchForDashboard`,
  counts nothing, records nothing in `AgentScrapeHistory`, and scrapes only a URL the agent already has for a path.
- **Options:** new settings go in `config/config.conf`, `ConfigVals` regenerated with `make tsconfig`, resolved in the
  section's `assign*` function through `BaseOptions`' `resolve*Option`; the website's config tables and CLI Reference
  follow, as `WebsiteConfigKeysTest` and `CliReferenceTest` check.
- **The `Agent` class is at detekt's 40-function cap** with no suppressions: put the relay's code in classes of its own,
  reached through the agent's services.
- **TLA+:** `specs/tla/ProxyRegistry.tla` models `AgentContextManager`, `AgentContext`'s invalidate and drain, and
  `Proxy.removeAgentContext`. If the relay changes the locking, ordering, or lifecycle of any of those, the spec's
  matching action changes too and `make tla-checks` runs; keeping the relay's state outside them avoids that (see the
  design).
- **Tests:** Kotest `StringSpec` with `init {}`, MockK where it helps; harness specs in `harness/` with their own
  `TestPorts` entries; every new spec named in `docs/TESTING.md`.
- **CodeScene's function-level rules** stay on: split a function it rates complex rather than work around a rule.

## Approaches

- **A. Tunnel the agent's own dashboard.** The agent opens a new two-way stream; the proxy forwards everything under an
  agent's path down it (page requests, assets, Scrape now's POST, and each page's WebSocket), and the agent's own
  dashboard server answers. The page is exactly the agent's own at the agent's version, and later agent-dashboard
  changes need no proxy change. But it is the most code (an HTTP and WebSocket tunnel inside gRPC), its traffic grows
  with viewers (each open tab gets a frame of HTML every 2 seconds through the agent's connection), it gives browser
  input a path to agents behind the firewall, and the agent dashboard's Origin and Host checks, client addresses,
  sessions, and base path all assume a browser talking to it directly.
- **B. Send the agent's state; the proxy draws the views (chosen).** The proxy tells an agent when someone watches it;
  the agent then sends its dashboard state (what `AgentSnapshot` holds) as protobuf, and the proxy serves the agent's
  four views through its own login, guards, sessions, and push loop, drawing them with the agent dashboard's own
  renderers (`AgentDashboardHtml`). Traffic grows with watched agents, not viewers; nothing a browser sends reaches an
  agent; the browser's script is the agent page's own, which closes its socket while its pane is hidden (see "Watching means an open socket"). The cost: the state needs a protobuf form kept in step with the dashboard,
  and the proxy draws the views at its own version (an older agent's missing fields show as a dash, a newer agent's
  additions wait for the proxy's upgrade).
- **Dropped:** agents advertising a URL for their dashboard (the browser can't reach it, which is the problem), and the
  agent drawing HTML for the proxy to forward (pays both costs above).

The user chose B.

## Design

### Settings

Two settings, names my call:

- **`proxy.dashboard.agentScreens`** (boolean, default `false`): the proxy shows a tab on `/screens` for each connected
  agent that allows it, and serves the agent views behind it. Off, the proxy asks no agent for anything and nothing
  below happens. On without `proxy.dashboard.password`, the proxy logs a WARN at startup that every agent allowing it
  is shown, Scrape now included, to anyone who can reach the dashboard's port, and the docs say to set a password or
  bind the dashboard (`proxy.dashboard.host`) to a private address.
- **`agent.dashboard.showOnProxy`** (boolean, default `true`): the agent allows a proxy with agent screens on to show
  its dashboard. Independent of `agent.dashboard.enabled`, which opens the agent's own port and stays off by default.
  An agent with it off never offers the relay.

Whether each gets a CLI flag and environment variable follows the pattern of the neighbouring dashboard booleans
(builder's call; `CliReferenceTest` checks whichever is chosen). The embedded agent reaches its setting through the
paths it reaches the other `agent.dashboard` settings today: `setting("agent.dashboard.showOnProxy", false)` on the
builder, the Ktor plugin's `prometheus-proxy.agent` file section, and the Spring Boot starter's properties (builder's
call whether the builder and the starter get a typed method or property of their own; a public addition goes in
`docs/packages.md` and the starter's configuration metadata).

### What changes on every agent

Today an agent keeps its activity feed (`AgentActivityLog`) and per-path scrape history (`AgentScrapeHistory`) only with
`agent.dashboard.enabled` on. The relayed dashboard needs both, and the feed must hold what happened before anyone
opened the tab, so an agent with `showOnProxy` on keeps its feed from startup (`agent.dashboard.activityLogSize`, 500
lines, written only on the connection's, paths', discovery's, and filters' events: cheap). Its scrape history, which
records on every scrape and at 20,000 paths holds 400,000 records, records only while the agent's own dashboard is on or
once a proxy grants the relay (`RegisterAgentResponse.dashboard_relay`); recent scrapes refill within a few scrape
intervals (adopted from the design review). The feed is a behavior change for every agent after upgrade and goes under
"Before you upgrade" in the notes, with the note that embedded agents appear on any proxy that turns agent screens on
unless they opt out.

### Protocol

Capability flags at registration, so neither side opens or expects a stream the other can't serve:

- `RegisterAgentRequest.dashboard_relay` (new field): the agent offers its dashboard (`showOnProxy` on).
- `RegisterAgentResponse.dashboard_relay` (new field): the proxy wants it (`agentScreens` on and the agent offered).

The agent opens the relay streams only when the response says so. A proxy predating it leaves the response field
false, so the agent opens nothing and needs no `UNIMPLEMENTED` handling; an agent predating it leaves the request field
false, so the proxy shows no tab for it.

Two new RPCs, in the style of the existing pairs (a server stream the proxy writes, a client stream the agent writes),
names my call:

- **`readDashboardRequestsFromProxy(AgentInfo) returns (stream DashboardRequest)`**, proxy to agent: `watch` (start
  sending state), `unwatch` (stop), `scrape_now` (a request ID, the path name, and the browser's address for the
  agent's log), and a keepalive.
- **`writeDashboardUpdatesToProxy(stream DashboardUpdate) returns (Empty)`**, agent to proxy: `state` (the dashboard
  state), `scrape_now_result` (the request ID and either the summary or a refusal with its status and reason), and a
  keepalive. Each message carries the agent ID, as `ScrapeResponse` does, for the transport-filter-disabled mode.

Both streams come in the same release, so their keepalives need no flag, as `readPathNoticesFromProxy`'s didn't. The
proxy checks each stream as it checks the existing stream of the same direction: `readDashboardRequestsFromProxy`
looks its context up once with `readableAgentContext` (`ProxyServiceImpl.kt`, as `readRequestsFromProxy` and
`readPathNoticesFromProxy` do). `writeDashboardUpdatesToProxy` takes its agent from the connection
(`ProxyServerInterceptor.CONNECTION_AGENT_ID_KEY`), as `writeResponsesToProxy` does; with the transport filter
disabled, where there's no connection agent, from its first message, whose agent the caller's identity must be bound
to (`isCallerBoundTo`), and a later message naming another agent ends the stream. The auth interceptor already covers
every call.

**A relay failure never ends the agent's connection** (my call, from the first anti-goal). Today any connection task
that ends ends the connection; the relay's tasks catch their own failures, log them, and retry the streams after a
pause for as long as the connection lasts, and the proxy, seeing a relay stream end, marks that agent's tab
"dashboard unavailable" while the agent stays connected and scraping.

**The relay shares the agent's connection with its scrapes** (my call). Separate RPCs give each stream its own HTTP/2
flow-control window, but every stream on the connection shares its connection-level window and its TCP connection, so
relay traffic does compete with scrape results. Real isolation would need a second connection, which the proxy can't
tie to the agent today (it makes a context per connection, `ProxyServerTransportFilter`, and checks each stream against
its own connection's agent ID): new binding, new context lifecycle, and likely `ProxyRegistry.tla` changes. Instead the
relay keeps its share small and never holds the window: each relay message is bounded well below the gRPC limit, the
agent sends one at a time and paces them (below), and the proxy reads every relay message at once into the registry,
never waiting on a browser, so a slow page can't back the stream up. The steady cost is what changed, not the agent's
whole state (see "The state").

### The state

A protobuf form of what `AgentSnapshot` holds: the agent's name, ID, launch ID, uptime, and backlog; its connection
(state, endpoints with the current one and each one's last failure, since, connects, transport, whether a token is
set); its paths (path, source, redacted URL, state, name, labels, registration failure, filter summary, recent
scrapes); discovery; settings groups (secrets shown as set or not set, as `AgentSettings` does today); the history size;
whether Scrape now is enabled; and the activity feed with its change count. Enums the proxy might not know travel as
strings, as `RegisterPathRequest.path_source` does, so a newer agent never fails an older proxy's parse. The exact
messages are the builder's to design, mapped to and from the existing view classes so the renderers stay as they are.

**A full state, then changes** (the user's choice: every path, at any size). An agent may hold up to
`proxy.internal.maxPathsPerAgent` paths (20,000 by default), and at that size its state with each path's recent scrapes
is about 20 MB, where gRPC refuses a message over 4 MiB, so no update is ever the whole state in one message:

- **On `watch`, the full state, in batches:** a first message that starts it afresh and carries the agent-level parts
  (name, IDs, uptime, backlog, connection, discovery, settings, history size, Scrape now, and the activity feed), then
  the paths in batches, then a message that ends it. The proxy replaces what it held for the agent and draws the tab
  from the new state only once the end arrives, so a page never shows half of one.
- **Then only what changed,** on each write to the activity feed (spaced as the agent's own page's pushes are: the first
  at once, then at most every 250 ms) and on the refresh tick (`agent.dashboard.refreshIntervalSecs`, 2 seconds):
  the agent-level values that changed (uptime and the backlog drift, so they go every tick), the paths added, changed
  (any value the page shows: state, failure, filter counts, a new scrape), or removed, and the activity feed's new and
  folded lines. The proxy applies each in order to its copy. Settings go only in the full state.
- **Any restart starts afresh:** a new `watch`, or a relay stream that restarted, gets a full state, so no change is
  ever applied to a copy it didn't come from. The stream is ordered, so nothing between is lost.
- **Pacing and size:** every relay message is bounded by a size the builder sets, well below the gRPC limit, and the
  agent sends them one at a time; a tick's changes that don't fit one message go as several. A 20,000-path agent scraped
  every 15 seconds sends roughly 250 KB a second while watched, a typical agent of tens of paths a few KB a tick, and an
  idle one little more than its uptime.

The agent remembers what it last sent of each path to know what changed, and forgets it on `unwatch`. The proxy cuts
each field and each list to its own limits (field length as `maxAgentFieldLength`, paths as `maxPathsPerAgent`, each
path's history to `pathHistorySize`'s bound, the feed to a set cap) before storing anything, and a message over its
size, or one out of order (a change before any full state, a feed change past the feed it holds), ends the relay
stream (never the connection), which the agent restarts with a full state. A changed path is sent whole, so a change
never depends on the path's earlier rows.

### On the proxy

**The relay registry** holds, per relayed agent, the latest state, when it arrived, whether the agent is connected and
its relay up, and how many pages watch it. It lives beside `AgentContextManager`, not inside `AgentContext`'s locked
lifecycle: the registry hears of a context's removal through the existing removal path and marks the agent
disconnected, so `ProxyRegistry.tla`'s actions are unchanged (my call; the builder confirms it holds, or updates the
spec). From the design review, the registry also:

- **bounds its memory:** a connected agent's copy is dropped when nobody watches it (a new `watch` brings a full state
  anyway), and a disconnected agent's is kept for 10 minutes after its last viewer leaves, at most 100 of them, the
  oldest dropped first;
- **gives each update stream a generation:** a newer `writeDashboardUpdatesToProxy` stream for an agent replaces an
  older one, whose updates are then refused, so two streams can never interleave into one copy;
- **ties a pending Scrape now to the agent it was sent to,** ignoring a reply from any other;
- **keeps each entry's auth identity for its whole life,** disconnected included, so an agent of another identity
  can't claim a launch whose tab is still open.

The agent finishes one `watch` before it starts the next (it stops and joins the old sender first), and a full state
always resets the proxy's copy, so updates from an earlier watch can't be applied to a later one's copy; no watch ID is
needed.

**Watching means an open socket** (adopted from the design review). The screens page never unloads a frame, and a
browser reports a frame's visibility from its top-level tab, so a hidden pane's page would keep its socket: every agent a
reader had clicked through would keep sending, and every hidden frame would hold one of `proxy.dashboard.maxSessions`'
slots (50 by default), which a few readers clicking through a fleet would exhaust, locking out the proxy's own pages.
So the screens page, which knows each pane's visibility in every layout, tells each same-origin frame when its pane is
shown or hidden (a `postMessage` to `location.origin`, and again on the frame's `load`), and a hidden agent page closes
its socket, without showing "reconnecting", and opens it again when shown; the frame keeps its page, selection, filter,
and scroll. A page's socket is then the only thing that watches: the first open socket of an agent sends `watch`, and
when none is left, the proxy sends `unwatch`. A page shown again gets its first frame once the agent's next state
arrives, one round trip. A socket for a launch the registry no longer holds gets a frame saying "This agent is no
longer connected to this proxy."

**Identity.** A tab and its URLs are keyed by the agent's launch ID, which stays the same across reconnects, so an open
tab survives one; the agent's name, through `agentLabel()`, is its title, with enough of the launch ID added to tell
apart two agents of the same name (my call). The launch ID is agent-supplied: the proxy accepts only one of a bounded
length and safe characters (the agent's own are 15 random alphanumerics), and a launch ID already held by a connected
agent of another auth identity is refused a tab (the mechanism is the builder's). Between agents of the same identity,
including every agent when auth is off, the proxy trusts the launch ID as it already trusts such agents with each
other's paths: any of them can take a path over today, which is worse than showing a false tab, so a per-launch secret
would close nothing the auth model leaves open (my call). During a reconnect, where an old context of the same launch
may linger until swept, the tab follows the newest live context.

**The agent views.** The proxy's dashboard server serves each relayed agent's four views at
`<base>/agent-dashboard/<launch>/` (`connection`, `activity`, `settings`, a selected path, Scrape now, and the page's
WebSocket; not under `<base>/agents/`, where the proxy's Agents view already serves an agent's detail at
`<base>/agents/{agentId}`), drawn from the registry's state with the agent dashboard's renderers. They share everything the server
already gives the proxy's own pages: the login and its session cookie (whose path, the base, covers them), the Origin
and Host checks, `pageGuard` on every action, framing, the session cap, and the versioned assets. `DashboardServer`
serves one site with one snapshot today; how it comes to serve a second, keyed by agent, is the builder's call (a
second mount sharing the server's login, guards, and assets, or one site whose view names the agent), with two rules:

- **An agent's update pushes only to the pages showing that agent,** and the proxy's own pages keep their own cadence:
  twenty watched agents each updating every 2 seconds must not redraw every open proxy page ten times a second.
- **The renderers' links, WebSocket, session check, and Log out** must resolve under the proxy, not the agent's own
  base: links and the WebSocket at the agent's relay base, the assets at the proxy's, and Log out at the proxy's login.
  How the renderers take the two bases is the builder's.

The agent view adds one thing the agent's own page lacks: while the agent is disconnected or its relay is down, the
page keeps showing the last state it got, with a notice saying so and when the state is from, in a region outside the
pushed ones (the live region rule). Its title is the tab's (`agentLabel()`, with the launch ID's tiebreaker), and its
lost-socket message names the proxy, whose socket it is.

**The Paths view at scale** (adopted from the design review). The Paths view draws every row on every push today, which
at 20,000 paths is 10 to 12 MB of HTML per viewer every 2 seconds. It gets a search (the `RowFilter` the Activity view
uses, matching a path as its row shows it), draws at most 500 matching rows with "Showing 500 of N paths; search to
narrow", and isn't pushed when nothing in it changed. The search runs over the proxy's whole copy, so every path stays
reachable. The agent's own page gets the same, from the same renderers.

The proxy also corrects the agent's wall-clock times (connected since, failures, scrapes, activity) for clock skew,
from the update's `sent_at_millis` and the time it arrived.

**Scrape now** in an agent view posts to `<base>/agent-dashboard/<launch>/scrape?path=…` behind `pageGuard`. On the
agent, the relay uses the agent's one `AgentScrapeNow`, shared with its own dashboard. The proxy checks Scrape now
limits of its own for relayed scrapes (a `ScrapeNowLimits` apart from its own button's, keyed by launch and path, so a
slow agent can't starve the proxy's button and one agent's cooldown never holds another's), sends `scrape_now` to that agent with a request
ID, waits for the result a little past the agent's own 10-second timeout, and draws it with `ScrapeNowHtml`. An agent
that doesn't answer in time, or disconnects meanwhile, gets the panel's usual failure. The button shows only while both
the agent's `agent.dashboard.scrapeNowEnabled` (from its state) and the proxy's `proxy.dashboard.scrapeNowEnabled` are
on (my call: a proxy operator who turned Scrape now off wants no scrapes started from that dashboard), and the agent
refuses a request it hasn't enabled anyway. The proxy's own Scrape button on its Paths view is unchanged: it tests the
whole chain, proxy to agent to target, where the agent tab's tests the target from the agent, even for a path the proxy
refused.

### The screens page

- **Served** while `proxy.dashboard.screens` lists any or `agentScreens` is on: the outside page, the root's redirect
  to it, the session cookie's paths, and `Framing.of`'s same-origin framing all follow the new condition (today each
  keys on the screens list alone).
- **Tabs:** the proxy's first, the hand-written screens in the config's order, then the agents connected at page load,
  sorted by title. Agent tab IDs carry a prefix no hand-written screen's ID can have, so the two never clash; the
  32-screen cap stays the hand-written list's, and the More menu holds the rest.
- **Live list:** the page asks the proxy for the agent list (ID, title, connected, relay up) on its existing probe
  interval (5 seconds, while visible), behind the login, which checks the session without counting the request as
  activity (`DashboardSessions.isValid` with `counts = false`, as the push loop checks it): the probes send no cookie
  so that a page left open doesn't keep its login from going idle, and the list keeps that rule; a 401 from it reloads
  the page, which leads to the login page. An agent that connects meanwhile gets a tab, a pane, a menu entry, and an
  option in every pane's picker, added at the end, which moves no existing frame; the tabs are measured again only
  when the set of tabs changes. One that leaves keeps its tab and pane, its dot down, showing its last state with the
  page's own notice, until the page reloads: an agent tab never gets the pane's opaque down cover, which would hide
  that state, and isn't reloaded when it comes back. One that reconnects (same launch) is marked up again. A restarted
  agent has a new launch, so a new tab. A reload lists only connected agents. Agent tabs take their dots from this list
  rather than a probe each.
- **Frames:** an agent tab's frame loads `<base>/agent-dashboard/<launch>/` under the same load rule as every frame (`setSrc`,
  first shown, All's lazy loading).
- **Sessions:** each shown agent frame holds one WebSocket session on the proxy's dashboard, counted against
  `proxy.dashboard.maxSessions` (default 50) like any page; a hidden one holds none (see "Watching means an open
  socket"), so only the shown panes count: one in One, two in Split, the tiles in view in All. The docs say so, and that
  an active/standby pair shows an agent's tab only on the proxy it's connected to.

The proxy's own dashboard links each relayed agent, in its Agents view's detail pane, to its tab on `/screens` (my
call: small, and it joins the two views).

## Suggested Order of Work

The builder sets the final split; a natural one, each step shippable on its own behind `agentScreens`:

1. The settings, the agent's always-kept feed and history, the protocol (flags, the two RPCs, the state messages), the
   agent's sender, and the proxy's registry, with harness specs for watch, unwatch, updates, a reconnect, a relay
   failure that leaves scraping untouched, and each side against a peer predating the relay.
2. The agent views on the proxy and Scrape now through the relay, with the dashboard rules' specs for the new pages.
3. The screens page's agent tabs and live list, the proxy dashboard's link, and the docs: the dashboard and agent
   dashboard pages, the configuration tables and CLI Reference, `AGENTS.md`'s gRPC and dashboard sections, the dashboard
   rules file, `docs/TESTING.md`, and both changelogs.
4. A follow-up: the demos on agent screens, with their screenshots.

## Left to the Builder

- The exact protobuf messages for the state, its batches, and its changes, and their mapping to and from the view
  classes; how the agent tracks what changed, and whether the feed's changes go by line or as the whole feed.
- How `DashboardServer` serves the agent views (within the two rules above), and how the renderers take two bases.
- The relay streams' retry pause, the Scrape now wait, and the size limits and caps on the state.
- The launch-ID binding mechanism that keeps one agent out of another's tab.
- CLI flags and environment variables for the two settings, and typed embedded-API methods or properties, if any.
- The PR split.

## Calls I Made (for review)

- The setting names, and the agent views at `<base>/agent-dashboard/<launch>/`.
- Every agent keeping its activity feed while `showOnProxy` is on (its scrape history records only once a proxy grants
  the relay, or with its own dashboard on, from the design review).
- A relay failure never ending the connection.
- The relay sharing the agent's connection, kept small and never holding its window, rather than a second connection.
- Tabs keyed by launch ID, titled with `agentLabel()`; agents of the same auth identity trusted with each other's
  launch IDs, as they are with each other's paths.
- The relay registry outside `AgentContext`'s lifecycle.
- Scrape now needing both sides enabled.
- Agent pages counting against `maxSessions`, hidden ones holding no socket (from the design review).
- The proxy dashboard's link to an agent's tab.
- The demos as a follow-up.
