# Get Started

Start here if you haven't run Prometheus Proxy yet: the Quick Start has Prometheus scraping through a proxy and an
agent, and Architecture explains how. To watch the whole system run on your laptop first, try a
[demo](../demos/index.md).

<div class="pp-ways" markdown>

- [Quick Start](../getting-started.md)

    Install the proxy and an agent from the JAR, Homebrew, Docker, or Helm, and watch Prometheus scrape a target
    behind the firewall through them.

- [Architecture](../architecture.md)

    The proxy and the agent, the path a scrape takes from Prometheus to a target and back, and what the gRPC
    connection between them carries: chunking, compression, heartbeats, and the cleanup of stale agents.

- [Alternatives](../alternatives.md)

    How Prometheus Proxy compares with PushProx, with tunnels such as Cloudflare Tunnel and Tailscale, with pushing
    metrics out through Prometheus's agent mode or the Pushgateway, and with scraping through a Kubernetes API server,
    and when each fits well.

- [Using a Coding Agent](../coding-agents.md)

    What the project gives a coding agent that builds an app with it: a skill to install, the docs as Markdown, and
    rules for the app's `AGENTS.md`.

</div>
