---
type: llm
focus: {source: file, path: pom.xml}
---

The file is the Maven build of a Spring Boot 4.1 web app in Java, with Actuator, that runs Prometheus
Proxy's agent inside itself through the Prometheus Proxy Spring Boot starter.

PASS if all of these hold:
- Its parent is `org.springframework.boot:spring-boot-starter-parent` at a 4.1.x version.
- It depends on the starter, `com.pambrose:prometheus-proxy-spring-boot-starter`, at version 4.10.0,
  written in the dependency or through a property in this file.
- It depends on `org.springframework.boot:spring-boot-starter-actuator`.
- Its `<properties>` set `kotlin-coroutines.version` to 1.11.0 or later and `prometheus-client.version` to
  1.7.0 or later, such as 1.10.0: Spring Boot 4.1's dependency management sets both below the versions
  the agent runs on, and the parent reads these two properties to set them.

FAIL if any of them doesn't hold, or if it imports the `spring-boot-dependencies` BOM in place of the
parent, under which those two properties have no effect.
