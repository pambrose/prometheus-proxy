@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import com.pambrose.common.dsl.KtorDsl.get
import com.pambrose.common.dsl.KtorDsl.withHttpClient
import com.pambrose.common.util.simpleClassName
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.prometheus.Agent
import io.prometheus.common.TestPorts
import io.prometheus.common.TestPorts.HARNESS_AGENT_ADMIN_PORT
import io.prometheus.common.TestPorts.HARNESS_AGENT_METRICS_PORT
import io.prometheus.common.TestPorts.HARNESS_PROXY_ADMIN_PORT
import io.prometheus.common.TestPorts.HARNESS_PROXY_METRICS_PORT
import io.prometheus.harness.HarnessConstants.DEFAULT_CHUNK_SIZE_KBS
import io.prometheus.harness.HarnessConstants.DEFAULT_SCRAPE_TIMEOUT_SECS
import io.prometheus.harness.HarnessConstants.HARNESS_CONFIG
import io.prometheus.harness.HarnessConstants.PROXY_PORT
import io.prometheus.harness.support.AbstractHarnessTests
import io.prometheus.harness.support.HarnessSetup
import io.prometheus.harness.support.ProxyCallTestArgs
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.withPrefix
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds

class NettyTestWithAdminMetricsTest :
  AbstractHarnessTests(
    argsProvider = {
      ProxyCallTestArgs(
        agent = agent,
        proxyPort = PROXY_PORT,
        startPort = TestPorts.NETTY_WITH_ADMIN_START_PORT,
        caller = simpleClassName,
      )
    },
  ) {
  companion object : HarnessSetup() {
    private const val CONSOLIDATED_PATH = "consolidated_metrics"

    // A series in the text format: its name and label matchers, as written, and its value.
    private val SERIES_LINE = Regex("""^(proxy_[a-z_]+(?:\{[^}]*})?) (\S+)$""", RegexOption.MULTILINE)
  }

  // The proxy's series on its metrics port, by name and labels as the text format writes them.
  private suspend fun proxySeries(): Map<String, Double> {
    var series = emptyMap<String, Double>()
    withHttpClient {
      get("$HARNESS_PROXY_METRICS_PORT/metrics".withPrefix()) { response ->
        response.status shouldBe HttpStatusCode.OK
        series =
          SERIES_LINE.findAll(response.bodyAsText()).associate { it.groupValues[1] to it.groupValues[2].toDouble() }
      }
    }
    return series
  }

  // A consolidated agent named [name], with no static paths and its ports off, connecting to the proxy over Netty.
  private fun consolidatedAgent(name: String): Agent =
    startAgent(args = ["-Dagent.name=$name", "-Dagent.consolidated=true"], configArgs = [])

  init {
    beforeSpec {
      setupProxyAndAgent(
        proxyPort = PROXY_PORT,
        proxySetup = {
          startProxy(
            adminEnabled = true,
            debugEnabled = true,
            metricsEnabled = true,
          )
        },
        agentSetup = {
          startAgent(
            adminEnabled = true,
            debugEnabled = true,
            metricsEnabled = true,
            scrapeTimeoutSecs = DEFAULT_SCRAPE_TIMEOUT_SECS,
            chunkContentSizeKbs = DEFAULT_CHUNK_SIZE_KBS,
            maxConcurrentClients = HARNESS_CONFIG.concurrentClients,
            args = ["-Dagent.internal.heartbeatMaxInactivitySecs=1"],
          )
        },
        actions = {
          // Waits for a heartbeat, so the heartbeat runs over Netty for code coverage. A second without traffic sends
          // one (heartbeatMaxInactivitySecs above), where the default 5s had this sleep 15s. The proxy's counter is
          // shared by every spec in the JVM, so it's compared with its value now.
          val heartbeats = proxy.metrics.heartbeatCount.get()
          runBlocking { eventually(10.seconds) { proxy.metrics.heartbeatCount.get() shouldBeGreaterThan heartbeats } }
        },
      )
    }

    afterSpec {
      takeDownProxyAndAgent()
    }

    // Each port serves its own component's page, which names it; ProxyTest checks what the proxy's lists.
    "should return debug info from admin endpoints" {
      withHttpClient {
        get("$HARNESS_AGENT_ADMIN_PORT/debug".withPrefix()) { response ->
          val body = response.bodyAsText()
          body shouldContain "Prometheus Agent Info"
          response.status shouldBe HttpStatusCode.OK
        }
      }

      withHttpClient {
        get("$HARNESS_PROXY_ADMIN_PORT/debug".withPrefix()) { response ->
          val body = response.bodyAsText()
          body shouldContain "Prometheus Proxy Info"
          response.status shouldBe HttpStatusCode.OK
        }
      }
    }

    // The proxy and agent run in this JVM and share Prometheus' default registry, so each metrics endpoint serves
    // both components' families. Under the 1.x client a name collision between them fails every scrape with a 500
    // rather than serving duplicates, so both endpoints are scraped.
    "metrics endpoints should serve both components' series in the text format" {
      [HARNESS_PROXY_METRICS_PORT, HARNESS_AGENT_METRICS_PORT].forEach { port ->
        withHttpClient {
          get("$port/metrics".withPrefix()) { response ->
            val body = response.bodyAsText()
            response.status shouldBe HttpStatusCode.OK
            response.headers[HttpHeaders.ContentType].orEmpty() shouldStartWith "text/plain; version=0.0.4"
            body shouldContain "\nproxy_connect_count_total "
            body shouldContain "\nproxy_agent_map_size "
            body shouldContain "\nproxy_start_time_seconds{launch_id=\""
            body shouldContain "\nagent_start_time_seconds{launch_id=\""
            body shouldContain "\nagent_scrape_backlog_size{launch_id=\""
            // The 1.x client no longer exposes the counters' and histograms' _created series by default.
            body shouldNotContain "_created"
          }
        }
      }
    }

    // October #47: harness.conf turns on the three JVM metric groups #314 added, but only the proxy_* and agent_*
    // families were checked, so the flags could be dropped between the config and common-utils unnoticed. Native
    // memory exports nothing unless the JVM runs with -XX:NativeMemoryTracking, which the test JVM doesn't. This
    // relies on setupProxyAndAgent having SystemMetrics forget the default registry it clears.
    "metrics endpoints should serve the JVM buffer pool and compilation metrics harness.conf turns on" {
      [HARNESS_PROXY_METRICS_PORT, HARNESS_AGENT_METRICS_PORT].forEach { port ->
        withHttpClient {
          get("$port/metrics".withPrefix()) { response ->
            val body = response.bodyAsText()
            response.status shouldBe HttpStatusCode.OK
            body shouldContain "\njvm_buffer_pool_used_bytes{pool=\""
            body shouldContain "\njvm_compilation_time_seconds_total "
            body shouldNotContain "jvm_native_memory_"
          }
        }
      }
    }

    // Prometheus 3 asks for OpenMetrics first.
    "metrics endpoint should serve OpenMetrics when the Accept header asks for it" {
      withHttpClient {
        get(
          "$HARNESS_PROXY_METRICS_PORT/metrics".withPrefix(),
          setUp = { header(HttpHeaders.Accept, "application/openmetrics-text; version=1.0.0") },
        ) { response ->
          val body = response.bodyAsText()
          response.status shouldBe HttpStatusCode.OK
          response.headers[HttpHeaders.ContentType].orEmpty() shouldStartWith "application/openmetrics-text"
          body shouldContain "# TYPE proxy_connect_count counter"
          body.trimEnd() shouldEndWith "# EOF"
        }
      }
    }

    // The limits, each identity's paths and agents, the consolidated paths, and the connection lifetimes, as the proxy
    // serves them over Netty. Two consolidated agents with no auth identity, as every agent here has, join this spec's
    // agent and share a path, then leave one at a time: the first leaves the path one agent, and its connection's
    // lifetime recorded as a termination, and the second takes the path's series with it.
    "metrics endpoint should serve the limits, identities, consolidated paths, and connection lifetimes" {
      val target = "http://localhost:$HARNESS_PROXY_METRICS_PORT/metrics"
      withServices { started ->
        val first = consolidatedAgent("consolidated-a").also { started += it }
        val second = consolidatedAgent("consolidated-b").also { started += it }
        first.awaitInitialConnection(10.seconds).shouldBeTrue()
        second.awaitInitialConnection(10.seconds).shouldBeTrue()
        first.pathManager.registerPath(CONSOLIDATED_PATH, target)
        second.pathManager.registerPath(CONSOLIDATED_PATH, target)

        proxySeries().apply {
          get("""proxy_consolidated_path_agents{path="$CONSOLIDATED_PATH"}""") shouldBe 2.0
          get("""proxy_identity_agents{identity="none"}""") shouldBe 3.0
          get("""proxy_identity_paths{identity="none"}""").shouldNotBeNull() shouldBeGreaterThan 1.0
          get("proxy_agent_paths_max").shouldNotBeNull() shouldBeGreaterThan 0.0
          get("""proxy_identity_path_bytes{identity="none"}""").shouldNotBeNull() shouldBeGreaterThan 0.0
          get("proxy_path_max_bytes").shouldNotBeNull() shouldBeGreaterThan 0.0
          get("proxy_identity_path_max_bytes").shouldNotBeNull() shouldBeGreaterThan 0.0
          get("""proxy_limit{setting="maxPathsPerAgent"}""") shouldBe 20_000.0
          get("""proxy_limit{setting="maxPathsPerIdentity"}""") shouldBe 100_000.0
          // Not in force with the transport filter on, as here, so none.
          get("""proxy_limit{setting="maxAgentsPerIdentity"}""") shouldBe 0.0
          ["total_full", "too_large", "resending"].forEach {
            get("""proxy_agent_screens_partial{reason="$it"}""") shouldBe 0.0
          }
        }

        val terminations =
          proxySeries()["""proxy_agent_connection_duration_seconds_count{reason="termination"}"""] ?: 0.0
        stopAll(first)
        eventually(10.seconds) {
          proxySeries().apply {
            get("""proxy_consolidated_path_agents{path="$CONSOLIDATED_PATH"}""") shouldBe 1.0
            get("""proxy_agent_connection_duration_seconds_count{reason="termination"}""") shouldBe terminations + 1
          }
        }
      }
      eventually(10.seconds) {
        proxySeries().keys.filter { it.startsWith("proxy_consolidated_path_agents") }.shouldBeEmpty()
      }
    }

    // Netty puts the peer address in the transport attributes before transportReady(); the in-process tests can't
    // show that the filter reads the key Netty actually sets.
    "the proxy should record the connected agent's remote address" {
      val addresses = proxy.agentContextManager.agentContextEntries.map { it.value.remoteAddr }

      addresses.shouldNotBeEmpty()
      addresses.forEach { it shouldMatch Regex("""(127\.0\.0\.1|\[0:0:0:0:0:0:0:1]):\d+""") }
    }
  }
}
