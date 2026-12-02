---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

Add Prometheus Proxy to our order service, a Spring Boot 4.1 web app in Java with Actuator, built with Maven under
Spring Boot's starter parent, so our Prometheus, which can't reach the network the service will run in, can scrape its
metrics. The agent should run inside the app rather than as a separate process. Our proxy requires a token from its
agents. Starting from an empty directory, write `pom.xml`, the app in
`src/main/java/com/example/orders/OrdersApplication.java`, and `src/main/resources/application.yml`.
