@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.prometheus.common.NATIVE_HISTOGRAMS_ACCEPT
import io.prometheus.common.mockAgentForMetrics
import io.prometheus.metrics.config.ExporterFilterProperties
import io.prometheus.metrics.config.PrometheusProperties
import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.metrics.exporter.common.PrometheusHttpExchange
import io.prometheus.metrics.exporter.common.PrometheusHttpRequest
import io.prometheus.metrics.exporter.common.PrometheusHttpResponse
import io.prometheus.metrics.exporter.common.PrometheusScrapeHandler
import io.prometheus.metrics.model.registry.PrometheusRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLClassLoader
import java.util.Collections
import java.util.function.Function

// A registry served in-process, as MetricsSource.of and the builder's source(path, registry) serve it, and the agent's
// own metrics, as agent.metrics.proxyPath (agentMetricsAt) serves them: each series served once, at one path.
class RegistryMetricsSourceTest : StringSpec() {
  private val defaultRegistry = PrometheusRegistry.defaultRegistry
  private val openMetrics = mutableListOf<AgentMetrics>()

  // An agent's metrics, as an agent that collects them builds them, under launchId
  private fun agentMetrics(launchId: String): AgentMetrics {
    val agent = mockAgentForMetrics()
    every { agent.launchId } returns launchId
    return AgentMetrics(agent).also { openMetrics += it }
  }

  init {
    afterEach {
      openMetrics.forEach { it.close() }
      openMetrics.clear()
    }

    val registry = PrometheusRegistry()
    Counter.builder().name("orders").help("Orders placed").register(registry).inc(3.0)
    Gauge.builder().name("queue_depth").help("Orders waiting").register(registry).set(7.0)
    val source = MetricsSource.of(registry)

    "writes every family in the text format the scrape accepts" {
      val (contentType, body) = source.written()

      contentType shouldStartWith "text/plain; version=0.0.4"
      body shouldContain "orders_total 3.0"
      body shouldContain "queue_depth 7.0"
    }

    "writes the text format when the scrape names no format" {
      source.written(accept = "").first shouldStartWith "text/plain; version=0.0.4"
    }

    "writes OpenMetrics when the scrape prefers it" {
      val (contentType, body) = source.written(accept = OPEN_METRICS)

      contentType shouldStartWith "application/openmetrics-text"
      body shouldContain "orders_total 3.0"
      body shouldEndWith "# EOF\n"
    }

    // Prometheus's name[] parameter, which the agent passes on as the names
    "writes only the families the scrape names" {
      source.written(names = ["queue_depth"]).second.also {
        it shouldContain "queue_depth 7.0"
        it shouldNotContain "orders"
      }
    }

    // What an app serves over HTTP with the client's own handler is what the agent serves of the same registry. The
    // source served families the app's io.prometheus.exporter.filter settings keep from Prometheus, and took a name[]
    // only for the family it's equal to, where the client's takes every family the name starts with.
    "writes the families the client's own scrape handler does, by the app's filter settings and the names asked for" {
      val served = PrometheusRegistry()
      Counter.builder().name("orders").help("Orders placed").register(served).inc(3.0)
      Gauge.builder().name("orders_open").help("Orders waiting").register(served).set(7.0)
      Gauge.builder().name("secret_key_age").help("Age").register(served).set(1.0)
      Histogram.builder().name("latency_seconds").help("Latency").classicOnly().register(served).observe(0.2)

      val settings =
        mapOf(
          "none" to ExporterFilterProperties.builder(),
          "allowed names" to ExporterFilterProperties.builder().allowedNames("orders", "latency_seconds_count"),
          "excluded names" to ExporterFilterProperties.builder().excludedNames("orders_total", "secret_key_age"),
          "allowed prefixes" to ExporterFilterProperties.builder().allowedPrefixes("orders"),
          "excluded prefixes" to ExporterFilterProperties.builder().excludedPrefixes("secret_", "orders_o"),
          "all four" to
            ExporterFilterProperties.builder()
              .allowedNames("orders_open", "secret_key_age")
              .excludedNames("orders_open")
              .allowedPrefixes("secret_", "orders")
              .excludedPrefixes("late"),
        )
      val asked: List<Set<String>> =
        [
          [],
          ["orders"],
          ["orders_total"],
          ["orders_open", "secret_key_age"],
          ["latency_seconds_bucket"],
          ["order"],
          ["no_such_metric", ""],
        ]
      for ((what, builder) in settings) {
        val filter = builder.build()
        for (names in asked) {
          withClue("$what, asked for $names") {
            RegistryMetricsSource(served, filter).written(names = names).second shouldBe
              writtenByClient(served, filter, names)
          }
        }
      }
      // Neither says so by serving nothing of everything
      val kept = RegistryMetricsSource(served, settings.getValue("excluded prefixes").build()).written().second
      kept shouldContain "orders_total 3.0"
      kept shouldNotContain "secret_"
    }

    // The client reads its settings once for the JVM, so the sources are loaded again, with their client, once one is
    // set. They're the app's for its own metrics, so the agent's path goes on without them.
    "reads the app's filter settings as the client does, which the agent's own source doesn't obey" {
      // Read before the property is set, so no other spec finds it
      PrometheusProperties.get()
      val excluded = "io.prometheus.exporter.filter.metric_name_must_not_start_with"
      System.setProperty(excluded, "my_,app_")
      try {
        val written = writtenBySources(classpath, TEXT)

        written[1] shouldBe ""
        written[3] shouldContain "app_jobs_total 1.0"
      } finally {
        System.clearProperty(excluded)
      }
    }

    // Prometheus 3 offers escaping=allow-utf-8, and the client's own scrape handler, serving the same registry over
    // HTTP, keeps a name outside the legacy character set as it is. The source wrote every name with underscores, so
    // moving an app from a URL target to source() renamed such a series.
    "writes a name outside the legacy character set as it is when the scrape allows UTF-8 names" {
      val dotted = PrometheusRegistry()
      Counter.builder().name("my.requests").help("Requests").register(dotted).inc()
      val dottedSource = MetricsSource.of(dotted)

      dottedSource.written(accept = UTF8_TEXT).second.also {
        it shouldContain """# TYPE "my.requests_total" counter"""
        it shouldContain """{"my.requests_total"} 1.0"""
        it shouldNotContain "my_requests"
      }
      dottedSource.written(accept = UTF8_OPEN_METRICS).second.also {
        it shouldContain """# TYPE "my.requests" counter"""
        it shouldContain """{"my.requests_total"} 1.0"""
        it shouldNotContain "my_requests"
      }
    }

    "writes a name outside the legacy character set with underscores when the scrape doesn't allow UTF-8 names" {
      val dotted = PrometheusRegistry()
      Counter.builder().name("my.requests").help("Requests").register(dotted).inc()

      MetricsSource.of(dotted).written().second.also {
        it shouldContain "my_requests_total 1.0"
        it shouldNotContain "my.requests"
      }
    }

    "writes protobuf when the scrape prefers it" {
      source.written(accept = NATIVE_HISTOGRAMS_ACCEPT).first shouldStartWith "application/vnd.google.protobuf"
    }

    // The client's protobuf writer is in a module of its own, prometheus-metrics-exposition-formats, which an app may
    // leave out. The client picks that writer by the header alone, and it then throws, so every scrape of a job with
    // scrape_native_histograms failed with a 503.
    "writes the text format, names as the scrape asks, when the client's protobuf writer isn't on the classpath" {
      val without = classpath.filterNot { File(it).name.startsWith("prometheus-metrics-exposition-formats-") }
      without.size shouldBe classpath.size - 1

      val written = writtenBySources(without, NATIVE_HISTOGRAMS_ACCEPT)
      written[0] shouldStartWith "application/openmetrics-text"
      written[1] shouldContain """{"my.requests_total"} 1.0"""
      written[2] shouldStartWith "application/openmetrics-text"
      written[3] shouldContain "app_jobs_total 1.0"
    }

    "MetricsSource.of, called from Java, gives the same source" {
      RegistrySourceFromJava.of(registry).written() shouldBe source.written()
    }

    // A plain program's own metrics are in the default registry, beside the agent's, which agentMetricsAt serves
    "a source of the default registry leaves out the agent metrics while an agent collects them" {
      val jobs = Counter.builder().name("app_jobs").help("Jobs run").register().apply { inc() }
      try {
        agentMetrics("app-launch")
        val appSource = MetricsSource.of(defaultRegistry)

        appSource.written().second.also {
          it shouldContain "app_jobs_total 1.0"
          it shouldNotContain "agent_"
        }
        // Named, by either of a counter's names or a series', they're left out too
        val named: Set<String> =
          ["agent_disconnects_total", "agent_connected", "agent_scrape_queue_wait_seconds_count", "app_jobs"]
        appSource.written(names = named).second.also {
          it shouldContain "app_jobs_total 1.0"
          it shouldNotContain "agent_"
        }
      } finally {
        defaultRegistry.unregister(jobs)
      }
    }

    // Read from AgentMetrics.isCollected, not assumed: with no agent collecting, a family of the app's own with an
    // agent metric's name is served too, which a source that always left the agent's names out would drop.
    "a source of the default registry serves it all while no agent collects the agent metrics" {
      AgentMetrics.isCollected.shouldBeFalse()
      val jobs = Counter.builder().name("app_jobs").help("Jobs run").register().apply { inc() }
      val connected = Gauge.builder().name("agent_connected").help("The app's own").register().apply { set(1.0) }
      try {
        MetricsSource.of(defaultRegistry).written().second.also {
          it shouldContain "app_jobs_total 1.0"
          it shouldContain "agent_connected 1.0"
        }
      } finally {
        defaultRegistry.unregister(jobs)
        defaultRegistry.unregister(connected)
      }
    }

    // The agent metrics are only ever in the default registry, so another registry's family of the same name is the
    // app's own
    "a source of another registry keeps a family that has an agent metric's name" {
      agentMetrics("app-launch")
      val other = PrometheusRegistry()
      Gauge.builder().name("agent_connected").help("The app's own").register(other).set(1.0)

      MetricsSource.of(other).written().second shouldContain "agent_connected 1.0"
    }

    "the agent's own source serves its agent metrics, with only its own series, and nothing else in the registry" {
      val jobs = Counter.builder().name("app_jobs").help("Jobs run").register().apply { inc() }
      try {
        val first = agentMetrics("first-launch")
        val second = agentMetrics("second-launch")
        first.scrapeQueueWait.labelValues("first-launch").observe(0.1)
        second.scrapeQueueWait.labelValues("second-launch").observe(0.1)

        val (contentType, body) = AgentMetricsSource { "first-launch" }.written()

        contentType shouldStartWith "text/plain; version=0.0.4"
        // A counter, a gauge, and a histogram, each with this agent's series alone
        body shouldContain """agent_disconnects_total{launch_id="first-launch"} 0.0"""
        body shouldContain """agent_connected{launch_id="first-launch"} 0.0"""
        body shouldContain """agent_scrape_queue_wait_seconds_count{launch_id="first-launch"} 1"""
        body shouldNotContain "second-launch"
        body shouldNotContain "app_jobs"
      } finally {
        defaultRegistry.unregister(jobs)
      }
    }

    "the agent's own source writes only the families the scrape names" {
      agentMetrics("first-launch")
      val source = AgentMetricsSource { "first-launch" }

      source.written(names = ["agent_connected"]).second.also {
        it shouldContain """agent_connected{launch_id="first-launch"} 0.0"""
        it shouldNotContain "agent_disconnects"
      }
      source.written(names = ["agent_disconnects_total"]).second.also {
        it shouldContain """agent_disconnects_total{launch_id="first-launch"} 0.0"""
        it shouldNotContain "agent_connected"
      }
      // A series' name takes its family, as it does from a registry's source
      openMetrics.single().scrapeQueueWait.labelValues("first-launch").observe(0.1)
      source.written(names = ["agent_scrape_queue_wait_seconds_bucket"]).second.also {
        it shouldContain """agent_scrape_queue_wait_seconds_count{launch_id="first-launch"} 1"""
        it shouldNotContain "agent_connected"
      }
    }

    // A standalone agent's JVM is its own, so its path serves the JVM's metrics too, as its metrics port would
    "a standalone agent's own source serves the rest of the default registry too, with only its own agent series" {
      val jvm = Gauge.builder().name("test_standalone_jvm_threads").help("Threads").register().apply { set(12.0) }
      try {
        agentMetrics("first-launch")
        agentMetrics("second-launch")
        val source = AgentMetricsSource(standalone = { true }, launchId = { "first-launch" })

        source.written().second.also {
          it shouldContain "test_standalone_jvm_threads 12.0"
          it shouldContain """agent_connected{launch_id="first-launch"} 0.0"""
          it shouldNotContain "second-launch"
        }
        source.written(names = ["test_standalone_jvm_threads"]).second.also {
          it shouldContain "test_standalone_jvm_threads 12.0"
          it shouldNotContain "agent_"
        }
      } finally {
        defaultRegistry.unregister(jvm)
      }
    }

    "the agent's own source writes nothing once its agent's metrics are gone" {
      agentMetrics("first-launch").close()
      openMetrics.clear()

      AgentMetricsSource { "first-launch" }.written().second shouldBe ""
    }
  }

  private val classpath: List<String> get() = System.getProperty("java.class.path").split(File.pathSeparator)

  // What WrittenBySources gives for [accept], loaded again from [classpath] with every class but the JDK's, whose
  // loader, the platform's, is the parent: each source's content type, then its body
  private fun writtenBySources(
    classpath: List<String>,
    accept: String,
  ): List<String> {
    val urls = classpath.map { File(it).toURI().toURL() }.toTypedArray()
    return URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use {
      @Suppress("UNCHECKED_CAST")
      val written =
        it.loadClass(WrittenBySources::class.java.name).getDeclaredConstructor().newInstance()
          as Function<String, List<String>>
      written.apply(accept)
    }
  }

  private companion object {
    const val OPEN_METRICS = "application/openmetrics-text;version=1.0.0;q=0.9,$TEXT"

    // What Prometheus 3 offers by default, and with its scrape_protocols set to the text format alone
    const val UTF8_TEXT = "text/plain;version=1.0.0;escaping=allow-utf-8;q=0.3,text/plain;version=0.0.4;q=0.2,*/*;q=0.1"
    const val UTF8_OPEN_METRICS =
      "application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.5," +
        "application/openmetrics-text;version=0.0.1;q=0.4,$UTF8_TEXT"
  }
}

private const val TEXT = "text/plain;version=0.0.4;q=0.5,*/*;q=0.1"

// What a source writes for a scrape: its content type and its body
private fun MetricsSource.written(
  accept: String = TEXT,
  names: Set<String> = [],
): Pair<String, String> {
  val out = ByteArrayOutputStream()
  val contentType = write(accept = accept, names = names, out = out)
  return contentType to out.toString(Charsets.UTF_8)
}

// The body the client's own scrape handler, set up with [settings], writes for a scrape of [registry] that asks for
// [names]
private fun writtenByClient(
  registry: PrometheusRegistry,
  settings: ExporterFilterProperties,
  names: Set<String>,
): String {
  val out = ByteArrayOutputStream()
  val request = mockk<PrometheusHttpRequest>()
  every { request.method } returns "GET"
  every { request.getHeaders(any()) } returns Collections.emptyEnumeration()
  every { request.getHeader(any()) } returns null
  every { request.getHeader("Accept") } returns TEXT
  every { request.getParameter(any()) } returns null
  every { request.getParameterValues("name[]") } returns names.toTypedArray()
  val response = mockk<PrometheusHttpResponse>(relaxed = true)
  every { response.sendHeadersAndGetBody(200, any()) } returns out
  val exchange = mockk<PrometheusHttpExchange>(relaxed = true)
  every { exchange.request } returns request
  every { exchange.response } returns response
  every { exchange.handleException(any<IOException>()) } answers { throw firstArg<IOException>() }
  every { exchange.handleException(any<RuntimeException>()) } answers { throw firstArg<RuntimeException>() }

  val properties = PrometheusProperties.builder().exporterFilterProperties(settings).build()
  PrometheusScrapeHandler(properties, registry).handleRequest(exchange)
  return out.toString(Charsets.UTF_8)
}

// The content type and body each of the agent's sources writes for the Accept header it's given: a registry's, then the
// agent's own. Its types are the JDK's, so a spec can call it as another class loader loaded it.
internal class WrittenBySources : Function<String, List<String>> {
  override fun apply(accept: String): List<String> {
    val registry = PrometheusRegistry()
    Counter.builder().name("my.requests").help("Requests").register(registry).inc()
    Counter.builder().name("app_jobs").help("Jobs run").register().inc()
    val sources = [MetricsSource.of(registry), AgentMetricsSource(standalone = { true }, launchId = { "launch" })]
    return sources.flatMap { it.written(accept).toList() }
  }
}
