---
max_turns: 40
timeout_seconds: 900
allowed_tools: [Read, Glob, Grep, Write, Edit, Skill, WebFetch, WebSearch]
---

Add Prometheus Proxy to a Java 17 worker with no framework, built with Maven, so our Prometheus, which can't reach the
network the worker will run in, can scrape its metrics. The worker takes jobs off a queue in a loop until it's stopped
(stub the queue), records its metrics with the Prometheus Java client, has no HTTP server, and shouldn't open a port.
The agent should run inside the worker rather than as a separate process. Our proxy requires a token from its agents.
Starting from an empty directory, write `pom.xml` and the worker in `src/main/java/com/example/worker/Worker.java`.
