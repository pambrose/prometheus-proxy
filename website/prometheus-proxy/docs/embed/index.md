# Embed

For developers whose app runs on the JVM: the agent can run inside the app instead of as a process of its own, and can
read the app's metrics registry in-process, so the app needs no `/metrics` endpoint and no port for the agent to
scrape. Set it up in code, or let the Ktor plugin or the Spring Boot starter start it with the app.

## Guides

<div class="pp-ways" markdown>

- [Embedded Agent](../embedded-agent.md)

    When to embed the agent, and how: in code with `embeddedAgent { }`, or from a config file, serving the app's
    metrics registry in-process.

- [Ktor Plugin](../ktor-plugin.md)

    `install(PrometheusProxyAgent)` starts the agent with a Ktor app, stops it with the app, and serves the app's
    metrics registry.

- [Spring Boot Starter](../spring-boot-starter.md)

    A dependency and a few properties start the agent with a Spring Boot app, serve its metrics, and report the
    agent's connection in Actuator's health.

</div>

## API, Debugging, and Upgrading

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

    A coffee shop, a Ktor app that runs the agent in its own JVM through the Ktor plugin.

- [Spring Boot Demo](../spring-boot-demo.md)

    A roastery, a Spring Boot app in Java whose agent the starter starts from properties.

- [Plain Kotlin Demo](../plain-kotlin-demo.md)

    A bakery's ovens: workers with no framework or HTTP server, each running the agent from a few lines of its `main`.

</div>
