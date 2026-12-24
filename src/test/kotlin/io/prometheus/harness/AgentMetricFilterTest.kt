@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.prometheus.common.TestPorts.METRIC_FILTER_HTTP_PORT
import io.prometheus.metrics.core.metrics.Gauge
import io.prometheus.metrics.core.metrics.Histogram
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.common.Exposition
import io.prometheus.common.serving
import io.prometheus.common.written
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.withServices
import kotlin.time.Duration.Companion.seconds

// Per-path metric filtering (Feature 4) end to end. The agent scrapes a target exposing two metric
// families, and harness.conf denies "go_.*" on this path, so only the allowed family should reach
// the proxy. A regression that stopped applying the filter would leak go_goroutines into the body.
class AgentMetricFilterTest : StringSpec() {
  init {
    "a filtered path returns a reduced payload end to end" {
      // Two families: go_goroutines is denied by harness.conf, app_requests is not.
      val body =
        """
        # HELP go_goroutines Number of goroutines
        # TYPE go_goroutines gauge
        go_goroutines 12
        # HELP app_requests Total requests
        # TYPE app_requests counter
        app_requests 42
        """.trimIndent() + "\n"

      withFilteredPath({ respondText(body) }) { client, url ->
        val response = client.get(url)
        response.status shouldBe HttpStatusCode.OK
        val text = response.bodyAsText()

        // The allowed family survives in full.
        text shouldContain "app_requests 42"
        text shouldContain "# TYPE app_requests counter"

        // The denied family is gone, HELP and TYPE lines included.
        text shouldNotContain "go_goroutines"
        text shouldNotContain "Number of goroutines"
      }
    }

    // Prometheus reads native histograms only in protobuf, so the filter has to leave the families it keeps as they
    // were written, and a body it leaves nothing of is still an answer: a failed scrape would mark the target down.
    "a filtered path returns the native histograms its filter keeps, and an empty body when it keeps nothing" {
      val denied = inProtobuf { Gauge.builder().name("go_goroutines").register(it).set(12.0) }
      val kept = inProtobuf { Histogram.builder().name("app_seconds").register(it).observe(0.3) }
      val target: suspend ApplicationCall.() -> Unit = {
        val body = if (request.queryParameters["all"] != null) denied + kept else denied
        respondBytes(body, ContentType.parse(PrometheusProtobufWriter.CONTENT_TYPE))
      }

      withFilteredPath(target) { client, url ->
        ["$url?all=1" to kept, url to byteArrayOf()].forEach { (from, expected) ->
          val response = client.get(from) { header(HttpHeaders.Accept, PrometheusProtobufWriter.CONTENT_TYPE) }
          response.status shouldBe HttpStatusCode.OK
          response.headers[HttpHeaders.ContentType].orEmpty() shouldContain Exposition.PROTOBUF_MEDIA_TYPE
          response.bodyAsBytes() shouldBe expected
        }
      }
    }
  }

  // What a registry holding what [register] adds to it gives in protobuf
  private fun inProtobuf(register: (PrometheusRegistry) -> Unit): ByteArray =
    PrometheusRegistry().also(register).scrape().written()

  // Runs [block], until it passes or 10 seconds are up, with a client and the proxy's URL for a path that harness.conf
  // filters, whose target answers each scrape with [target].
  private suspend fun withFilteredPath(
    target: suspend ApplicationCall.() -> Unit,
    block: suspend (HttpClient, String) -> Unit,
  ) {
    PrometheusRegistry.defaultRegistry.clear()
    val serverName = "metric-filter-${System.nanoTime()}"

    serving({ get("/metrics") { call.target() } }) { targetPort ->
      HttpClient(CIO).use { client ->
        withServices { stopAfter ->
          // This spec's own port, in TestPorts with every other spec's, so TestPortsTest catches a collision.
          startProxy(serverName = serverName, proxyPort = METRIC_FILTER_HTTP_PORT).also(stopAfter)
          val agent = startAgent(serverName = serverName).also(stopAfter)
          agent.awaitInitialConnection(10.seconds).shouldBeTrue()
          // Must match the filters[].path in harness.conf; a leading slash on either is ignored.
          agent.pathManager.registerPath("filtered_metrics", "http://localhost:$targetPort/metrics")

          eventually(10.seconds) { block(client, "http://localhost:$METRIC_FILTER_HTTP_PORT/filtered_metrics") }
        }
      }
    }
  }
}
