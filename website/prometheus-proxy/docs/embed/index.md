# Embed

For developers whose app runs on the JVM, or is written in Go or Rust: the agent can run inside the app instead of as a
separate process. It reads the app's metrics in-process, so the app needs no `/metrics` endpoint and no port for the
agent to scrape. Set it up in code, or let the Ktor plugin or the Spring Boot starter start it with the app.

To see it on the JVM first, [watch the video's two minutes on embedding](https://youtu.be/jYlvJiahM5w?t=167): the code
for a plain Kotlin or Java app, the Ktor plugin, the Spring Boot starter, and a worker that Prometheus scrapes though it
listens on no port.

## You Need a Proxy

The agent connects out to a proxy, and Prometheus scrapes the proxy, so start a proxy first. Each guide below tells the
agent where it is with a `proxy` setting, which its examples read from `PROMETHEUS_PROXY`.

<div class="pp-ways" markdown>

- [Start a proxy on your machine](../getting-started.md#installation)

    The Quick Start's steps 1 and 2, Install and Start the Proxy, with a JAR, Homebrew, or Docker. Stop once the proxy
    is running and come back here: your app's agent takes the place of step 3's. The proxy takes agents on port 50051
    and Prometheus's scrapes on 8080, so an app on the same machine sets `PROMETHEUS_PROXY` to `localhost:50051`.

- [Run a proxy in a container](../docker.md#production-setup)

    The proxy's Docker image, with TLS and an agent token, which the agent then needs too.

- [Run a proxy for an app on a cloud platform](../cloud-platforms.md#where-to-run-the-proxy)

    A proxy beside Prometheus on AWS, GCP, Azure, DigitalOcean, or Railway, for an app on ECS, Cloud Run, or Azure
    Container Apps.

</div>

## Guides

<div class="pp-ways" markdown>

- [Embedded Agent](../embedded-agent.md)

    When to embed the agent, and how a JVM app does: in code with `embeddedAgent { }`, or from a config file, serving
    the app's metrics registry in-process.

- [Ktor Plugin](../ktor-plugin.md)

    `install(PrometheusProxyAgent)` starts the agent with a Ktor app, stops it with the app, and serves the app's
    metrics registry.

- [Spring Boot Starter](../spring-boot-starter.md)

    A dependency and a few properties start the agent with a Spring Boot app, serve its metrics, and report the
    agent's connection in Actuator's health.

- [Go Agent](../go-agent.md)

    A Go module, a smaller agent that serves a program's `http.Handler`, such as `promhttp.Handler()`, through the
    proxy.

- [Rust Agent](../rust-agent.md)

    A crate, with the Go agent's features, that serves a program's `prometheus-client` registry, or any closure that
    gives its metrics, through the proxy.

</div>

## API, Debugging, and Upgrading

For the agent in a JVM app:

<div class="pp-ways" markdown>

- [Embedded Agent API](../embedded-api.md)

    The methods and types an app that embeds the agent calls, with what each takes, returns, and throws.

- [Debugging an Embedded Agent](../embedded-debugging.md)

    Where the agent logs, its admin and debug endpoints, its dashboard, and the proxy's view of it.

- [Upgrading an Embedded Agent](../embedded-upgrading.md)

    What each release since 4.0 changed for code that embeds the agent, and what to do about it.

</div>

## Demos

Each runs on your laptop with `make up`, in Docker, with a guided tour.

<div class="pp-ways" markdown>

- [Ktor Demo](../ktor-demo.md)

    A coffee shop, a Ktor app that runs the agent in-process through the Ktor plugin.

- [Spring Boot Demo](../spring-boot-demo.md)

    A roastery, a Spring Boot app in Java whose agent the starter starts from properties.

- [Plain Kotlin Demo](../plain-kotlin-demo.md)

    A bakery's ovens: workers with no framework or HTTP server, each running the agent from a few lines of its `main`.

- [Go Demo](../go-demo.md)

    Three food trucks: Go programs with no HTTP server, whose agents reach the proxy through an HTTP proxy, their only
    way out.

- [Rust Demo](../rust-demo.md)

    Three vending machines: Rust programs in other people's buildings, whose agents prove who they are, and move to a
    standby proxy by themselves.

</div>
