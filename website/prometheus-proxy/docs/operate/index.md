# Operate

For the team that runs the proxy once it's deployed, often for several teams at once: seeing what the proxy and its
agents are doing, giving each team's agents an identity of their own, upgrading, watching their metrics and alerts,
and finding out why a scrape fails.

<div class="pp-ways" markdown>

- [Dashboards](../dashboards/index.md)

    The proxy's dashboard and each agent's, the screens page that holds them in one browser tab, and what to do before
    anyone but the proxy host reaches them.

- [Onboarding a Team](../onboarding.md)

    Give a team's agents an identity of their own, scoped to the paths they may register, so one proxy serves every
    team.

- [Upgrading](../upgrading.md)

    Moving the proxy and its agents to a new release: which versions work together, what to upgrade first, what a
    restart interrupts, and how to go back.

- [Monitoring](../monitoring.md)

    The proxy's and the agents' own metrics and admin endpoints: how to turn them on, and what each metric measures.

- [Grafana & Alerting](../grafana.md)

    Ready-to-import Grafana dashboards and Prometheus alerting rules built on those metrics.

- [Troubleshooting](../troubleshooting.md)

    Every status Prometheus can get from the proxy, and every way an agent can fail to connect or register, from what
    the dashboard or a `curl` shows to the fix.

</div>
