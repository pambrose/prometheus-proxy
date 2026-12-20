# Deploy

Once the Quick Start works, these pages run the proxy and its agents for real. Pick the page for where they'll run,
and read Running in Production before they carry production scrapes, whichever you pick.

<div class="pp-ways" markdown>

- [Docker](../docker.md)

    The multi-platform images on Docker Hub, run on their own or with Docker Compose, from a first run to a
    production setup with TLS and a token.

- [Kubernetes](../kubernetes.md)

    The Helm charts: the proxy beside Prometheus, an agent inside each target cluster, and how Prometheus finds the
    paths, with TLS, health probes, and resources.

- [Cloud Platforms](../cloud-platforms.md)

    An app on ECS, Cloud Run, or Azure Container Apps, scraped through an embedded agent, with the proxy on AWS, GCP,
    Azure, DigitalOcean, or Railway.

- [Running in Production](../production.md)

    A pre-flight checklist, then security, running as a service, high availability, sizing, logging, and shutdown,
    section by section.

- [Scaling & Sizing](../scaling.md)

    How many agents, paths, and scrapes one proxy was measured carrying, and how to size its heap and CPU for your
    fleet.

- [Advanced Topics](../advanced.md)

    nginx in front of the proxy, Prometheus federation, consolidated mode, gRPC reflection and keepalive tuning,
    performance tuning, stale agent cleanup, and Zipkin tracing.

</div>
