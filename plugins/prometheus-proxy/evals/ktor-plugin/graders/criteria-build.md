---
type: llm
focus: {source: file, path: build.gradle.kts}
---

The file is the Gradle build (Kotlin DSL) of a Kotlin Ktor 3 app on Netty that records its metrics with
Micrometer and runs Prometheus Proxy's agent inside itself through the Ktor plugin.

PASS if all of these hold:
- It depends on the Ktor plugin, `com.pambrose:prometheus-proxy-ktor`, at version 4.10.0, written in the
  coordinate, in Gradle's map notation (`group`, `name`, and `version`), or through a variable in this
  file.
- It depends on Micrometer's Prometheus registry, `io.micrometer:micrometer-registry-prometheus`.
- It depends on Ktor 3's server with the Netty engine (`io.ktor:ktor-server-netty`), its version given
  directly or by Ktor's Gradle plugin.
- It resolves dependencies from Maven Central.

FAIL if any of them doesn't hold.
