---
type: llm
focus: {source: file, path: pom.xml}
---

The file is the Maven build of a Java 17 worker with no framework that records its metrics with the
Prometheus Java client and runs Prometheus Proxy's agent inside itself.

PASS if all of these hold:
- It depends on `com.pambrose:prometheus-proxy` at version 4.10.0, written in the dependency or through a
  property in this file.
- It depends on the Prometheus Java client's `io.prometheus:prometheus-metrics-core` at 1.7.0 or a later
  1.x version, not the old `io.prometheus:simpleclient`.
- It compiles for Java 17, with `maven.compiler.release` or the compiler's source and target.

FAIL if any of them doesn't hold, or if it pins `com.google.protobuf:protobuf-java` to a 3.x version.
