---
icon: lucide/monitor
---

# Dashboards

The proxy and each agent can serve a dashboard, off by default, that shows what it's doing without anyone reading its
logs. Anyone who can reach the proxy's dashboard can read it until you set a login, so read Exposing the Proxy
Dashboard before anyone but the proxy host reaches it.

<div class="pp-ways" markdown>

- [Proxy Dashboard](../web-dashboard.md)

    The proxy's view of its agents, their paths, and their recent scrapes, in four views: Agents, Paths, Activity, and
    Settings.

- [Screens Page](../screens-page.md)

    The proxy's dashboard, direct and relayed agent dashboards, Prometheus, and Grafana in one browser tab: one at a
    time, two side by side, or all in a grid.

- [Exposing the Proxy Dashboard](../dashboard-exposure.md)

    What the dashboard guards against on its own, a reverse proxy in front, which ports to firewall, and an HA pair.

- [Agent Dashboard](../agent-dashboard.md)

    What the proxy's dashboard can't show: an agent's connection while it can't reach the proxy, each path the proxy
    refused and why, and each path's scrapes as the agent saw them.

</div>
