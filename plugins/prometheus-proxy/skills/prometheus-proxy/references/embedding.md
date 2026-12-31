# Embedding the Agent

An embedded agent runs inside a JVM app, connects out to the proxy from there, and reads the app's metrics registry
in-process for each scrape, so the app opens no metrics port. Every way of embedding it builds the same settings, with
`EmbeddedAgentConfig`'s builder. The pages are [Embedded Agent](https://prometheus-proxy.com/embedded-agent/),
[Ktor Plugin](https://prometheus-proxy.com/ktor-plugin/),
[Spring Boot Starter](https://prometheus-proxy.com/spring-boot-starter/), and
[Embedded Agent API](https://prometheus-proxy.com/embedded-api/).

## Dependencies

A JVM app without Ktor or Spring Boot:

<!-- snippet: EmbeddedAgentExamples.txt:gradle-dependency -->
```kotlin
// build.gradle.kts
repositories {
  mavenCentral()
}

dependencies {
  implementation("com.pambrose:prometheus-proxy:4.11.0")
}
```

<!-- snippet: EmbeddedAgentExamples.txt:maven-dependency -->
```xml
<!-- pom.xml -->
<dependencyManagement>
  <dependencies>
    <!-- Every module of the Prometheus Java client at the agent's version, whichever library brings it -->
    <dependency>
      <groupId>io.prometheus</groupId>
      <artifactId>prometheus-metrics-bom</artifactId>
      <version>1.10.0</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>com.pambrose</groupId>
    <artifactId>prometheus-proxy</artifactId>
    <version>4.11.0</version>
  </dependency>
</dependencies>
```

A Ktor app, with Micrometer for its registry:

<!-- snippet: EmbeddedAgentExamples.txt:ktor-gradle-dependency -->
```kotlin
// build.gradle.kts: the plugin, and Micrometer for the app's metrics registry
dependencies {
  implementation("com.pambrose:prometheus-proxy-ktor:4.11.0")
  implementation("io.ktor:ktor-server-metrics-micrometer:$ktorVersion")
  implementation("io.micrometer:micrometer-registry-prometheus:$micrometerVersion")
}
```

A Spring Boot app, with Actuator, which puts the app's meters in the `PrometheusRegistry` bean the agent serves:

<!-- snippet: EmbeddedAgentExamples.txt:starter-gradle-dependency -->
```kotlin
// build.gradle.kts, with Spring Boot's dependency management
// (the io.spring.dependency-management plugin)
dependencies {
  implementation("com.pambrose:prometheus-proxy-spring-boot-starter:4.11.0")
  implementation("org.springframework.boot:spring-boot-starter-actuator")
}
```

A Kotlin app compiles against the agent with Kotlin 2.4 or later. The agent needs protobuf-java 4.31.1 or later,
kotlinx-coroutines 1.11.0 or later, and the Prometheus Java client 1.7.0 or later, and refuses to start on an older one,
naming it. On Spring Boot 4.0 or 4.1, set the `kotlin-coroutines.version` property to `1.11.0` and
`prometheus-client.version` to `1.10.0` (`extra["…"] = "…"` in Gradle, `<properties>` in Maven), or the agent refuses to
start, naming both. On Spring Boot 4.0.7 or earlier, set `netty.version` to `4.2.22.Final` as well.

The app and the agent share one version of each library both use. In these apps, that needs a line in the build:

- **Maven, with Micrometer 1.16 or older, or an older Prometheus client:** import `prometheus-metrics-bom`, as above. A
  Ktor app does too.
- **Maven, with a gRPC client or server of the app's:** import `io.grpc:grpc-bom` 1.86.0 and
  `com.google.protobuf:protobuf-bom` 4.36.2, both, and leave the version off the app's gRPC and Protobuf lines.
- **Maven, with a library on an older Netty** (Lettuce 6, Redisson 3, BigQuery's client): import
  `io.netty:netty-bom` at 4.2.22.Final.
- **Maven, with a library on an old Kotlin** (Milvus's or Vertex AI's client): import
  `org.jetbrains.kotlin:kotlin-bom` at 2.5.0.
- **Maven, with a Ktor app:** the app's Ktor must be the agent's version or later, so import `io.ktor:ktor-bom` at it.
  In Gradle, the agent raises every Ktor module of the app's itself.
- **Jetty 11 or older** (Javalin 6, Dropwizard 4, WireMock 3), in Gradle or Maven: exclude the groups
  `org.eclipse.jetty` and `org.eclipse.jetty.ee11` from the agent's dependency, in Maven with
  `<artifactId>*</artifactId>` in each `<exclusion>`, and leave the agent's admin and metrics ports off.

## A JVM App

`embeddedAgent { }` in Kotlin, or `EmbeddedAgentConfig.builder()` in Java, then `startIfConfigured()`, which returns
null, logging why, when no proxy is set or the start fails, or `start()`, which throws when it fails.

The Java version of SKILL.md's worker, serving a registry in-process:

<!-- snippet: EmbeddedAgentSourceJavaExample.java:embedded-java-source -->
```java
import io.prometheus.agent.EmbeddedAgentConfig;
import io.prometheus.agent.EmbeddedAgentInfo;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

public class EmbeddedAgentSourceJavaExample {
  // A worker with no HTTP server of its own: the agent reads its metrics
  // from the registry, in-process, for each scrape, and serves its own
  // beside them. Without PROMETHEUS_PROXY, as on a developer's machine, the
  // worker runs without it.
  public static void runWorker(String version, Runnable work) {
    EmbeddedAgentConfig config =
      EmbeddedAgentConfig.builder()
        .name("worker-" + version)
        .fromEnvironment()
        // Where the worker's metrics are: Micrometer's
        // PrometheusMeterRegistry gives its own with getPrometheusRegistry()
        .source("worker_metrics", PrometheusRegistry.defaultRegistry)
        // The agent's own, for the Agents dashboard
        .agentMetricsAt("worker_agent_metrics")
        .build();
    // Null when the agent stays off, which try-with-resources takes: the
    // worker runs either way
    try (EmbeddedAgentInfo agent = config.startIfConfigured(false)) {
      work.run();
    }
  }
}
```

An app that already serves `/metrics` can have the agent scrape it on `127.0.0.1` instead, with `scrapeSelf`:

<!-- snippet: EmbeddedAgentConfigKotlinExample.kt:embedded-kotlin-config -->
```kotlin
import io.prometheus.agent.EmbeddedAgentInfo
import io.prometheus.agent.embeddedAgent
import kotlin.time.Duration.Companion.seconds

// Starts the agent from the app's own settings, in memory, so no config file holds the token or the password. Returns
// null when the agent is off, without PROMETHEUS_PROXY, or can't start, which it logs: the app's metrics aren't worth
// an outage.
fun startPrometheusAgent(
  appVersion: String,
  appPort: Int,
): EmbeddedAgentInfo? =
  embeddedAgent {
    // The version tells the old and new revisions apart during a deploy
    name = "my-app-$appVersion"
    // The proxy, its token, and its certificate: PROMETHEUS_PROXY, PROMETHEUS_AGENT_TOKEN, and PROMETHEUS_PROXY_CERT
    fromEnvironment()
    // The app's own /metrics, on 127.0.0.1; the agent sends the credentials as Basic Auth
    scrapeSelf(
      path = "my_app_metrics",
      port = appPort,
      username = env("METRICS_USER"),
      password = env("METRICS_PASSWORD"),
    )
    // How long the agent's stop may hold up the app's shutdown: inside the platform's window after SIGTERM, such as
    // Cloud Run's 10 seconds
    stopTimeout = 8.seconds
  }.startIfConfigured(logBanner = false)

private fun env(name: String) = System.getenv(name).orEmpty().trim()
```

A program that runs until it's stopped, such as a queue consumer, stops its work on SIGTERM, then the agent:

<!-- snippet: EmbeddedAgentShutdownKotlinExample.kt:embedded-kotlin-shutdown -->
```kotlin
import io.prometheus.agent.embeddedAgent
import kotlin.time.Duration.Companion.seconds

fun main(args: Array<String>) {
  val worker = Worker(args)

  // On SIGTERM, the JVM runs its shutdown hooks, then exits without returning from main. This one has the worker
  // finish what it's doing, then waits for main to return, by which time use { } has stopped the agent. It waits 25
  // seconds at most, short of the 30 Kubernetes gives a pod to stop. Once it's added, don't call exitProcess() in main:
  // exitProcess() waits for the hooks, and this one would wait for main until its time is up.
  val mainThread = Thread.currentThread()
  Runtime.getRuntime().addShutdownHook(
    Thread {
      worker.stop()
      mainThread.join(25000)
    },
  )

  embeddedAgent {
    // The agent's settings
    fromEnvironment()
    // Its stop, as use { } ends, fits inside the hook's 25 seconds
    stopTimeout = 20.seconds
  }.startIfConfigured().use { worker.run() }
}
```

The builder's other methods include `proxy`, `token`, `trustCertificatePem`, `clientCertificatePem`, `tls()` (TLS by
the JVM's trust store), `path(path, url)` for a target the agent scrapes over HTTP, `consolidated`, `dashboard`,
`onFailure(handler)`, which `startIfConfigured()` tells why a start failed, and `setting(key, value)` for a setting
without a method of its own, whose key the agent checks only as it starts, warning about one it doesn't know.
[Embedded Agent API](https://prometheus-proxy.com/embedded-api/) lists each, with what it takes and throws.

The agent's thread is a daemon, so it never keeps the app's JVM running. Its stop waits `stopTimeout`, 30 seconds
unless set, so set it inside the platform's shutdown window, such as Cloud Run's 10 seconds.

## Ktor

`install(PrometheusProxyAgent)` starts the agent once the app has started, and stops it when the server stops, before
the server drains its requests. Its settings are `prometheus-proxy.agent` in the app's config file, then the install
block's, whose `agent { }` takes `EmbeddedAgentConfig`'s builder. A registry needs a `path`, which has no default.
Without a proxy, as on a developer's machine or in `testApplication`, the agent stays off; `required = true` has the
app fail to start instead.

The settings in `application.conf`:

<!-- snippet: ktor-plugin/src/test/resources/website/application.conf:conf -->
```hocon
prometheus-proxy.agent {
  // Unset, as on a developer's machine, the agent stays off
  proxy = ${?PROMETHEUS_PROXY}
  token = ${?PROMETHEUS_AGENT_TOKEN}
  name = my-app
  // The proxy's path the app's registry is served at, and its labels in the proxy's service discovery
  path = my_app_metrics
  labels { team = web }
}
```

<!-- snippet: ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:install-file -->
```kotlin
fun Application.moduleWithFileSettings() {
  val meterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
  install(MicrometerMetrics) { registry = meterRegistry }

  // The rest comes from prometheus-proxy.agent in application.conf
  install(PrometheusProxyAgent) {
    registry = meterRegistry.prometheusRegistry
  }
}
```

Being told why the agent couldn't start, and a stop that fits the platform's window:

<!-- snippet: ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:on-failure -->
```kotlin
fun Application.moduleWithFailureAlerts(alert: (String) -> Unit) {
  val meterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
  install(MicrometerMetrics) { registry = meterRegistry }

  // The rest comes from prometheus-proxy.agent in application.conf
  install(PrometheusProxyAgent) {
    registry = meterRegistry.prometheusRegistry
    agent {
      // Inside the platform's shutdown window, such as Cloud Run's 10 seconds after SIGTERM
      stopTimeout = 5.seconds
      // An agent that can't start stays off, and the app runs on without it: this tells someone why
      onFailure { reason, _ -> alert("The Prometheus agent could not start: $reason") }
    }
  }
}
```

The plugin logs a start that fails itself. A handler that logs as well, through Ktor's `log` in place of `alert`, needs
`import io.ktor.server.application.log`, since `log` is an extension of `Application`.

The agent's connection, for a route that always answers 200:

<!-- snippet: ktor-plugin/src/test/kotlin/website/KtorPluginExample.kt:health -->
```kotlin
// The agent's connection, for a dashboard or a person; always 200, since a proxy that's away shouldn't take the app
// out of a load balancer or have it restarted
fun Route.agentHealth() {
  get("/health/agent") {
    val agent = call.application.prometheusProxyAgent
    // An agent that stopped for good, as a JVM Error stops it, won't connect again until the app restarts
    val status =
      when {
        agent == null -> "off"
        agent.isConnected -> "connected to ${agent.proxyEndpoint}"
        !agent.isRunning -> agent.failure?.let { "stopped: ${it.javaClass.name}" } ?: "stopped"
        else -> "connecting"
      }
    call.respondText(status)
  }
}
```

## Spring Boot

The starter runs the agent as a bean that starts once the app is up and stops first on shutdown, before a graceful
shutdown drains the web server, waiting up to `stop-timeout`, 30 seconds by default. With only
`prometheus-proxy.agent.proxy` set (SKILL.md's `application.yml`), the app gets:

- its `PrometheusRegistry` bean served at the app's name followed by `_metrics`, such as `/roastery_metrics`;
- an agent named for the app, with the build's version after it when the build has build info;
- with Actuator, a `prometheusAgent` health component, UP while connected and UNKNOWN otherwise, never DOWN;
- an agent that stays off without a proxy or when it can't start, logging why; `required: true` has the app fail to
  start instead.

Each property can come straight from the environment by Spring Boot's rules: `PROMETHEUSPROXY_AGENT_PROXY` sets
`prometheus-proxy.agent.proxy`. What properties can't hold goes in a customizer bean, which takes the builder:

<!-- snippet: spring-boot-starter/src/test/java/website/AgentCustomizations.java:starter-customizer -->
```java
import io.prometheus.agent.spring.PrometheusProxyAgentCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class AgentCustomizations {
  // What properties can't hold: the proxy's certificate, read from the app's secret store as the agent starts, a
  // registry of the app's own, which isn't a bean, served at a path of its own, and who hears why an agent couldn't
  // start, which stays off while the app runs on
  @Bean
  PrometheusProxyAgentCustomizer agentCustomizer(SecretStore secrets, BatchJobs batchJobs, Alerts alerts) {
    return builder ->
        builder
            .trustCertificatePem(secrets.read("prometheus-proxy-ca"), "prometheus-proxy")
            .source("batch_jobs_metrics", batchJobs.registry())
            .onFailure((reason, e) -> alerts.send("No metrics from this app: " + reason));
  }
}
```

[Spring Boot Starter](https://prometheus-proxy.com/spring-boot-starter/#properties) lists every property.

## The Agent's Handle

`EmbeddedAgentInfo`, from `start()`, `startIfConfigured()`, the Ktor plugin's `Application.prometheusProxyAgent`, or
the starter's `PrometheusProxyAgent` bean's `agent()`:

- `isConnected` and `proxyEndpoint` give its connection, live, for a health check that never fails the app, and
  `isRunning` and `failure` tell a reconnect from an agent that stopped for good;
- `close()`, or `shutdown()`, stops the agent, waiting at most its `stopTimeout`.
