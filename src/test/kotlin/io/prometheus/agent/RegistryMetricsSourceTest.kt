@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.prometheus.common.mockAgentForMetrics
import io.prometheus.metrics.core.metrics.Counter
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.model.registry.PrometheusRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLClassLoader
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

  // What a source writes for a scrape: its content type and its body
  private fun MetricsSource.written(
    accept: String = TEXT,
    names: Set<String> = [],
  ): Pair<String, String> {
    val out = ByteArrayOutputStream()
    val contentType = write(accept = accept, names = names, out = out)
    return contentType to out.toString(Charsets.UTF_8)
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
      source.written(accept = PROTOBUF).first shouldStartWith "application/vnd.google.protobuf"
    }

    // The client's protobuf writer is in a module of its own, prometheus-metrics-exposition-formats, which an app may
    // leave out. The client picks that writer by the header alone, and it then throws, so every scrape of a job with
    // scrape_native_histograms failed with a 503.
    "writes the text format, names as the scrape asks, when the client's protobuf writer isn't on the classpath" {
      val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
      val without = classpath.filterNot { File(it).name.startsWith("prometheus-metrics-exposition-formats-") }
      without.size shouldBe classpath.size - 1

      // The platform's loader is the parent, so every class but the JDK's is loaded again, without the module's
      val urls = without.map { File(it).toURI().toURL() }.toTypedArray()
      URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use {
        @Suppress("UNCHECKED_CAST")
        val writtenBySources =
          it.loadClass(WrittenBySources::class.java.name).getDeclaredConstructor().newInstance()
            as Function<String, List<String>>

        // Each source's content type, then its body
        val written = writtenBySources.apply(PROTOBUF)
        written[0] shouldStartWith "application/openmetrics-text"
        written[1] shouldContain """{"my.requests_total"} 1.0"""
        written[2] shouldStartWith "application/openmetrics-text"
        written[3] shouldContain "app_jobs_total 1.0"
      }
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
        // Named, by either of a counter's names, they're left out too
        appSource.written(names = ["agent_disconnects_total", "agent_connected", "app_jobs"]).second.also {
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

  private companion object {
    const val TEXT = "text/plain;version=0.0.4;q=0.5,*/*;q=0.1"
    const val OPEN_METRICS = "application/openmetrics-text;version=1.0.0;q=0.9,$TEXT"

    // What Prometheus 3 offers by default, and with its scrape_protocols set to the text format alone
    const val UTF8_TEXT = "text/plain;version=1.0.0;escaping=allow-utf-8;q=0.3,text/plain;version=0.0.4;q=0.2,*/*;q=0.1"
    const val UTF8_OPEN_METRICS =
      "application/openmetrics-text;version=1.0.0;escaping=allow-utf-8;q=0.5," +
        "application/openmetrics-text;version=0.0.1;q=0.4,$UTF8_TEXT"

    // What Prometheus 3 asks for with scrape_native_histograms on
    const val PROTOBUF =
      "application/vnd.google.protobuf;proto=io.prometheus.client.MetricFamily;encoding=delimited;" +
        "escaping=allow-utf-8;q=0.6,$UTF8_OPEN_METRICS"
  }
}

// The content type and body each of the agent's sources writes for the Accept header it's given: a registry's, then the
// agent's own. Its types are the JDK's, so a spec can call it as another class loader loaded it.
internal class WrittenBySources : Function<String, List<String>> {
  override fun apply(accept: String): List<String> {
    val registry = PrometheusRegistry()
    Counter.builder().name("my.requests").help("Requests").register(registry).inc()
    Counter.builder().name("app_jobs").help("Jobs run").register().inc()
    val sources = [MetricsSource.of(registry), AgentMetricsSource(standalone = { true }, launchId = { "launch" })]
    return sources.flatMap { source ->
      val out = ByteArrayOutputStream()
      [source.write(accept = accept, names = [], out = out), out.toString(Charsets.UTF_8)]
    }
  }
}
