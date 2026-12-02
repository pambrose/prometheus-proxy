---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

Add Prometheus Proxy to a small Kotlin order service built with Gradle on Ktor 3 and Netty, so our Prometheus, which
can't reach the network the service will run in, can scrape it. The service records its metrics with Micrometer, and the
agent should run inside the app rather than as a separate process. Our proxy requires a token from its agents. The app
reads its own configuration from `src/main/resources/application.conf` at startup, through `EngineMain`, but set the
agent up in the app's code, reading where the proxy is and the token from the environment. Our builds don't use a
version catalog. Starting from an empty directory, write `build.gradle.kts`, the app in
`src/main/kotlin/com/example/Application.kt`, and `src/main/resources/application.conf`.
