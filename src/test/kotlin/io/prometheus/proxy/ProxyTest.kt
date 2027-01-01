@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import io.prometheus.common.MetricBuilders.metricLabel
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.prometheus.common.captureLogs
import ch.qos.logback.classic.Level
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.verify
import io.prometheus.Proxy
import io.prometheus.common.CountingProxyMetrics
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.ScrapeTracing
import io.prometheus.common.TestPorts.PROXY_FAILED_SHUTDOWN_HTTP_PORT
import io.prometheus.common.TestPorts.PROXY_FAILED_SHUTDOWN_METRICS_PORT
import io.prometheus.common.TestPorts.ZIPKIN_UNREACHABLE_PORT
import io.prometheus.common.TestPorts.PROXY_FAILED_START_ADMIN_PORT
import io.prometheus.common.TestPorts.PROXY_FAILED_START_METRICS_PORT
import io.prometheus.common.TestPorts.PROXY_FAILED_SUB_SERVICE_ADMIN_PORT
import io.prometheus.common.TestPorts.PROXY_FAILED_SUB_SERVICE_AGENT_PORT
import io.prometheus.common.TestPorts.PROXY_FAILED_SUB_SERVICE_HTTP_PORT
import io.prometheus.common.TestPorts.PROXY_GC_HTTP_PORT
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.TestPorts.PROXY_SHUTDOWN_ORDER_HTTP_PORT
import io.prometheus.grpc.chunkedScrapeResponse
import io.prometheus.grpc.headerData
import io.prometheus.grpc.registerAgentRequest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import com.google.common.util.concurrent.Service
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.prometheus.metrics.model.registry.PrometheusRegistry
import java.lang.ref.WeakReference
import java.net.BindException
import java.net.ServerSocket
import io.kotest.assertions.nondeterministic.eventually
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import com.pambrose.common.service.ServletGroup
import io.prometheus.common.BaseOptions.Companion.DEBUG
import jakarta.servlet.Servlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

@Suppress("LargeClass")
class ProxyTest : StringSpec() {
  private fun createTestProxy(
    vararg extraArgs: String,
    initBlock: (Proxy.() -> Unit)? = null,
  ) = Proxy(
    options = ProxyOptions(extraArgs.asList()),
    inProcessServerName = "proxy-test-${System.nanoTime()}",
    testMode = true,
    initBlock = initBlock,
  )

  private fun createAgentContext(
    name: String = "test-agent",
    host: String = "test-host",
    consolidated: Boolean = false,
    clock: TimeSource = TimeSource.Monotonic,
  ): AgentContext =
    AgentContext("test-remote", clock = clock).apply {
      assignProperties(
        registerAgentRequest {
          agentName = name
          hostName = host
          launchId = "launch-${System.nanoTime()}"
          this.consolidated = consolidated
        },
      )
    }

  // A proxy with its admin port and /debug on, built but not started, so no port is bound, and the text its /debug
  // servlet serves, read as a GET would read it. The admin server keeps its servlets to itself, so a constructor mock
  // of ServletGroup takes the servlet as the proxy adds it.
  private fun proxyWithDebugServlet(vararg extraArgs: String): Pair<Proxy, () -> String> {
    val servlets = ConcurrentHashMap<String, Servlet>()
    mockkConstructor(ServletGroup::class)
    try {
      every { anyConstructed<ServletGroup>().addServlet(any(), any()) } answers {
        servlets[firstArg()] = secondArg()
        callOriginal()
      }
      val proxy = createTestProxy("--admin", "--debug", *extraArgs)
      val debugServlet = servlets.getValue(DEBUG)
      return proxy to { debugServlet.servedText() }
    } finally {
      unmockkConstructor(ServletGroup::class)
    }
  }

  // What a GET of this servlet answers with.
  private fun Servlet.servedText(): String {
    val body = StringWriter()
    val request = mockk<HttpServletRequest> { every { method } returns "GET" }
    val response = mockk<HttpServletResponse>(relaxed = true) { every { writer } returns PrintWriter(body) }
    service(request, response)
    return body.toString()
  }

  // A line of /debug's recent requests: the time logActivity was called, then what it was given.
  private fun activityLine(desc: String) = Regex("""\d{2}:\d{2}:\d{2}\.\d{3}: ${Regex.escape(desc)}""")

  // Waits for this thread to wait for a monitor, failing once it has ended, or waited for none for 5 seconds.
  private fun Thread.awaitBlocked() {
    val start = TimeSource.Monotonic.markNow()
    while (state != Thread.State.BLOCKED) {
      check(isAlive && start.elapsedNow() < 5.seconds) { "$name never waited for the lock: it was $state" }
      Thread.sleep(5)
    }
  }

  // How much proxy_chunked_transfers_abandoned_total rose while an agent's stream opened a transfer, with a header and
  // no summary, and then [ending] removed the agent and ended the stream (endStream), in the order it chooses. The
  // proxy's metrics are shared by every proxy in the JVM, so they're closed again at the end.
  private suspend fun abandonedTransfers(
    ending: suspend (proxy: Proxy, owner: AgentContext, endStream: suspend () -> Unit) -> Unit,
  ): Double {
    val proxy = createTestProxy("-Dproxy.metrics.enabled=true")
    try {
      val counter = proxy.metrics.chunkedTransfersAbandoned
      val before = counter.get()
      val owner = createAgentContext().also { proxy.agentContextManager.addAgentContext(it) }
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      proxy.scrapeRequestManager.tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE)
      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrape.scrapeId
          headerAgentId = owner.agentId
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }
      val headerRead = CompletableDeferred<Unit>()
      val streamEnd = CompletableDeferred<Unit>()
      coroutineScope {
        val stream = async {
          ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
            flow {
              emit(header)
              headerRead.complete(Unit)
              streamEnd.await()
            },
          )
        }
        headerRead.await()
        proxy.agentContextManager.chunkedContextSize shouldBe 1
        ending(proxy, owner) {
          streamEnd.complete(Unit)
          stream.await()
        }
      }
      return counter.get() - before
    } finally {
      proxy.metrics.close()
    }
  }

  init {
    // ==================== buildServiceDiscoveryJson Tests ====================

    "buildServiceDiscoveryJson should return empty array when no paths registered" {
      val proxy = createTestProxy()

      val json = proxy.buildServiceDiscoveryJson()

      json.size shouldBe 0
    }

    "buildServiceDiscoveryJson should return correct structure for single path" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy.example.com:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext(name = "agent-01", host = "internal.host.com")
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("app1_metrics", "", agentContext)

      val json = proxy.buildServiceDiscoveryJson()

      json.size shouldBe 1
      val entry = json[0].jsonObject
      val targets = entry["targets"]!!.jsonArray
      targets.size shouldBe 1
      targets[0].jsonPrimitive.content shouldBe "proxy.example.com:$PROXY_HTTP_PORT"

      val labels = entry["labels"]!!.jsonObject
      labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/app1_metrics"
      labels["agentName"]!!.jsonPrimitive.content shouldBe "agent-01"
      labels["hostName"]!!.jsonPrimitive.content shouldBe "internal.host.com"
    }

    // Prometheus rejects a target that contains "/", so a URL prefix -- the documented form -- gave no targets at all.
    // Its host:port is now the target, its scheme the __scheme__ label, and its path a prefix of __metrics_path__.
    "buildServiceDiscoveryJson should split a URL target prefix into the target, __scheme__, and the path prefix" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=https://proxy.example.com:8443/prom/")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("app1_metrics", "", agentContext)

      val entry = proxy.buildServiceDiscoveryJson().single().jsonObject
      val labels = entry["labels"]!!.jsonObject

      entry["targets"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe ["proxy.example.com:8443"]
      labels["__scheme__"]!!.jsonPrimitive.content shouldBe "https"
      labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/prom/app1_metrics"
    }

    "buildServiceDiscoveryJson should leave __scheme__ to the scrape config for a host:port target prefix" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy.example.com:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("app1_metrics", "", agentContext)

      val labels = proxy.buildServiceDiscoveryJson().single().jsonObject["labels"]!!.jsonObject

      labels["__scheme__"].shouldBeNull()
      labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/app1_metrics"
    }

    // Prometheus percent-encodes __metrics_path__ as it scrapes, so a URL's path prefix kept encoded, as /team%20a, was
    // sent encoded twice. The path itself is advertised as registered: the scrape route finds a path Prometheus encoded
    // by decoding it once, which a path decoded here, such as a%41 advertised as /aA, wouldn't survive.
    "buildServiceDiscoveryJson should advertise a URL's path prefix decoded, and each path as registered" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=https://gw.example.com/team%20a/")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("m%C3%A9triques", "", agentContext)

      val labels = proxy.buildServiceDiscoveryJson().single().jsonObject["labels"]!!.jsonObject

      labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/team a/m%C3%A9triques"
    }

    // Kotlin sets a property where it's declared, so the formatter of /debug's lines and the lock service discovery
    // builds its response under, declared below the init block, were still null while an initBlock ran. An initBlock
    // that starts the proxy, as the harness's do, serves requests that read them: an unregistered path's /debug line
    // and a service discovery request threw a NullPointerException, answered as a 500.
    "an initBlock should be able to log activity and build service discovery's response" {
      // Either one's NullPointerException escapes the constructor and fails the test.
      var sdText: String? = null
      createTestProxy {
        logActivity("Invalid path request /unknown-metrics")
        sdText = runBlocking { serviceDiscoveryText() }
      }

      sdText shouldBe "[]"
    }

    // Built on every request, service discovery's response took about 9 KB a path for each of the scrape port's
    // unauthenticated requests (December 4 audit, #4). It's built again only once the paths, or an agent's name,
    // change.
    "serviceDiscoveryText should be built again only once the path map or an agent on it changes" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext(name = "before")
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("a", "", agentContext)

      val first = proxy.serviceDiscoveryText()
      proxy.serviceDiscoveryText() shouldBeSameInstanceAs first

      proxy.pathManager.addPath("b", "", agentContext)
      proxy.serviceDiscoveryText() shouldContain "/b"
      proxy.pathManager.removePath("b", agentContext.agentId)
      proxy.serviceDiscoveryText() shouldBe first

      agentContext.assignProperties(registerAgentRequest { agentName = "after" })
      proxy.pathManager.noteAgentChanged(agentContext.agentId)
      proxy.serviceDiscoveryText() shouldContain "after"
    }

    "buildServiceDiscoveryJson should produce multiple entries for multiple paths" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("metrics1", "", agentContext)
      proxy.pathManager.addPath("metrics2", "", agentContext)

      val json = proxy.buildServiceDiscoveryJson()

      json.size shouldBe 2
      val paths = json.map { it.jsonObject["labels"]!!.jsonObject["__metrics_path__"]!!.jsonPrimitive.content }
      paths.toSet() shouldBe ["/metrics1", "/metrics2"]
    }

    // A consolidated path is one target, whichever agent answers, so its agents are named together in one entry rather
    // than an entry each or the first agent's name alone.
    "buildServiceDiscoveryJson should give a consolidated path one entry naming each of its agents" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      ["agent-a" to "host-1", "agent-b" to "host-2"].forEach { (name, host) ->
        val agent = createAgentContext(name, host, consolidated = true)
        proxy.agentContextManager.addAgentContext(agent)
        proxy.pathManager.addPath("shared_metrics", "", agent).shouldBeNull()
      }

      val entry = proxy.buildServiceDiscoveryJson().single().jsonObject
      val labels = entry["labels"]!!.jsonObject

      entry["targets"]!!.jsonArray.map { it.jsonPrimitive.content } shouldBe ["proxy:$PROXY_HTTP_PORT"]
      labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/shared_metrics"
      labels["agentName"]!!.jsonPrimitive.content shouldBe "agent-a, agent-b"
      labels["hostName"]!!.jsonPrimitive.content shouldBe "host-1, host-2"
    }

    // The agents were named in the order they registered, so one that reconnected, and so registered last, changed the
    // labels of a path the same agents served. Prometheus then started new series for it, and an increase() over the
    // change, and the one back, counted the time between them twice.
    "buildServiceDiscoveryJson should name a consolidated path's agents in the same order however they registered" {
      val agents = ["api" to "host-2", "api" to "host-1", "admin" to "host-3"]

      fun labelsFor(order: List<Pair<String, String>>): List<String> {
        val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
        order.forEach { (name, host) ->
          val agent = createAgentContext(name, host, consolidated = true)
          proxy.agentContextManager.addAgentContext(agent)
          proxy.pathManager.addPath("shared_metrics", "", agent).shouldBeNull()
        }
        val labels = proxy.buildServiceDiscoveryJson().single().jsonObject["labels"]!!.jsonObject
        return ["agentName", "hostName"].map { labels[it]!!.jsonPrimitive.content }
      }

      // By name, and then by host, so the two labels list the agents alike
      val sorted = ["admin, api, api", "host-3, host-1, host-2"]
      labelsFor(agents) shouldBe sorted
      labelsFor(agents.reversed()) shouldBe sorted
      labelsFor([agents[1], agents[2], agents[0]]) shouldBe sorted
    }

    "buildServiceDiscoveryJson should include custom labels from agent" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("metrics", """{"environment":"production","service":"web"}""", agentContext)

      val json = proxy.buildServiceDiscoveryJson()

      json.size shouldBe 1
      val labels = json[0].jsonObject["labels"]!!.jsonObject
      labels["environment"]!!.jsonPrimitive.content shouldBe "production"
      labels["service"]!!.jsonPrimitive.content shouldBe "web"
    }

    "buildServiceDiscoveryJson should skip invalid JSON labels gracefully" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext(name = "agent-bad-labels")
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("metrics", "not-valid-json{{{", agentContext)

      val json = proxy.buildServiceDiscoveryJson()

      json.size shouldBe 1
      val labels = json[0].jsonObject["labels"]!!.jsonObject
      // Standard labels should still be present
      labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/metrics"
      labels["agentName"]!!.jsonPrimitive.content shouldBe "agent-bad-labels"
      // Invalid JSON labels should not cause custom keys to appear
      labels.containsKey("environment").shouldBeFalse()
    }

    // Prometheus decodes service discovery labels as a map of string to string with valid label names, and one label
    // that isn't fails the whole response: every target behind the proxy stops updating, and after a restart
    // Prometheus has none. Such labels are left out of the response, and the rest kept.
    "buildServiceDiscoveryJson should leave out labels Prometheus couldn't decode" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      val labels = """{"count":1,"nested":{"b":"c"},"list":["x"],"":"empty","a-b":"dash","team":"web"}"""
      proxy.pathManager.addPath("metrics", labels, agentContext)

      val served = proxy.buildServiceDiscoveryJson().single().jsonObject["labels"]!!.jsonObject

      served.keys shouldBe ["__metrics_path__", "agentName", "hostName", "team"]
      served.values.all { it is JsonPrimitive && it.isString } shouldBe true
    }

    // Agent-supplied labels must not clobber the proxy-computed reserved keys (__metrics_path__,
    // agentName, hostName). An agent label with a reserved key is dropped when the path registers, so an
    // agent cannot redirect the scrape target or spoof identity via a colliding label name.
    "buildServiceDiscoveryJson should not let agent labels override reserved keys" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext(name = "agent-real", host = "real-host")
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath(
        "metrics",
        """{"__metrics_path__":"/evil","hostName":"spoofed","env":"prod"}""",
        agentContext,
      )

      val json = proxy.buildServiceDiscoveryJson()

      val labels = json[0].jsonObject["labels"]!!.jsonObject
      // Proxy-computed reserved values win over the agent-supplied collisions.
      labels["__metrics_path__"]!!.jsonPrimitive.content shouldBe "/metrics"
      labels["hostName"]!!.jsonPrimitive.content shouldBe "real-host"
      // Non-reserved custom labels are still applied.
      labels["env"]!!.jsonPrimitive.content shouldBe "prod"
    }

    // In HTTP service discovery a target's labels override the scrape config's __scheme__, __scrape_interval__,
    // __scrape_timeout__, and __param_*, so an agent could change how Prometheus scrapes it. Every __-prefixed agent
    // label is dropped; ordinary labels, job included by default, still apply.
    "buildServiceDiscoveryJson should drop agent labels that set Prometheus meta labels" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath(
        "metrics",
        """{"__scheme__":"https","__param_target":"x","__scrape_timeout__":"1s","env":"prod","job":"team-a"}""",
        agentContext,
      )

      val labels = proxy.buildServiceDiscoveryJson()[0].jsonObject["labels"]!!.jsonObject

      labels.keys.filter { it.startsWith("__") } shouldBe ["__metrics_path__"]
      labels["env"]!!.jsonPrimitive.content shouldBe "prod"
      labels["job"]!!.jsonPrimitive.content shouldBe "team-a"
    }

    // With per-agent identities, a job or instance label lets one team's agent pass its targets off as another's.
    // Deployments that separate teams can reserve both.
    "with reserveJobAndInstanceLabels, agent job and instance labels should be dropped" {
      val proxy =
        createTestProxy(
          "-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT",
          "-Dproxy.service.discovery.reserveJobAndInstanceLabels=true",
        )
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("metrics", """{"job":"team-b","instance":"other:9100","env":"prod"}""", agentContext)

      val labels = proxy.buildServiceDiscoveryJson()[0].jsonObject["labels"]!!.jsonObject

      labels.containsKey("job") shouldBe false
      labels.containsKey("instance") shouldBe false
      labels["env"]!!.jsonPrimitive.content shouldBe "prod"
    }

    // Prometheus polls service discovery every refresh interval, so a reserved label warned about on every build
    // repeated for as long as the path was registered. It is reported once, when the path registers.
    "a reserved agent label should be warned about once, at registration" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)

      val registrationWarnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          proxy.pathManager.addPath(
            "metrics",
            """{"__scheme__":"https","hostName":"spoofed","env":"prod"}""",
            agentContext,
          )
        }.map { it.formattedMessage }
      val buildWarnings =
        captureLogs<Proxy>(Level.WARN) {
          repeat(3) { proxy.buildServiceDiscoveryJson() }
        }

      registrationWarnings.single() shouldContain "__scheme__"
      registrationWarnings.single() shouldContain "hostName"
      buildWarnings shouldBe []
    }

    // November #15: service discovery re-parsed every path's labels on every request, and logged each value that isn't
    // a JSON object whole at WARN each time: up to 8 KiB times 20,000 paths, about 160 MiB a GET of the unauthenticated
    // scrape port. The labels are parsed once, when the path registers, and only that warns.
    "service discovery requests should not warn about a path's invalid labels again" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)

      val registrationWarnings =
        captureLogs<ProxyPathManager>(Level.WARN) {
          proxy.pathManager.addPath("metrics", """{"a":""", agentContext)
        }.map { it.formattedMessage }
      val buildWarnings =
        captureLogs("io.prometheus", Level.WARN) {
          repeat(2) { proxy.buildServiceDiscoveryJson().size shouldBe 1 }
        }

      registrationWarnings.single() shouldContain "JSON object"
      buildWarnings.shouldBeEmpty()
    }

    // The path's entry keeps the labels parsed once: those with a value, which the dashboard shows and its links read,
    // the ones service discovery leaves out included, such as a reserved job, and what service discovery serves,
    // filtered by October #24's rules. It no longer keeps the labels as sent too.
    "addPath should keep the labels parsed once, and the ones service discovery serves" {
      val proxy =
        createTestProxy(
          "-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT",
          "-Dproxy.service.discovery.reserveJobAndInstanceLabels=true",
        )
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      val labels = """{"count":1,"__scheme__":"https","hostName":"x","job":"j","a-b":"dash","team":"web","o":{}}"""

      proxy.pathManager.addPath("metrics", labels, agentContext).shouldBeNull()

      val info = proxy.pathManager.getAgentContextInfo("metrics").shouldNotBeNull()
      info.labels.keys shouldBe ["count", "__scheme__", "hostName", "job", "a-b", "team"]
      info.sdLabels shouldBe JsonObject(mapOf("team" to JsonPrimitive("web")))
      proxy.pathManager.addPath("blank", "", agentContext).shouldBeNull()
      proxy.pathManager.getAgentContextInfo("blank").shouldNotBeNull().labels shouldBe JsonObject(emptyMap())
    }

    "a path with no reserved agent labels should register without a warning" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)

      captureLogs<ProxyPathManager>(Level.WARN) {
        proxy.pathManager.addPath("metrics", """{"env":"prod","job":"team-a"}""", agentContext)
      } shouldBe []
    }

    // Bug #10: __metrics_path__ must include a leading slash per Prometheus SD convention
    "buildServiceDiscoveryJson should include leading slash in __metrics_path__" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("my_metrics", "", agentContext)

      val json = proxy.buildServiceDiscoveryJson()

      json.size shouldBe 1
      val labels = json[0].jsonObject["labels"]!!.jsonObject
      val metricsPath = labels["__metrics_path__"]!!.jsonPrimitive.content
      metricsPath shouldBe "/my_metrics"
      metricsPath[0] shouldBe '/'
    }

    // Multi-segment paths are rejected at registration: the get("/*") scrape route matches only a
    // single segment, so such a path would be advertised yet 404. Confirm a rejected path never
    // reaches the service-discovery document.
    "buildServiceDiscoveryJson should omit a rejected multi-segment path" {
      val proxy = createTestProxy("-Dproxy.service.discovery.targetPrefix=proxy:$PROXY_HTTP_PORT")
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)

      val reason = proxy.pathManager.addPath("app/metrics", "", agentContext)?.reason

      reason.shouldNotBeNull()
      proxy.buildServiceDiscoveryJson().size shouldBe 0
    }

    // ==================== removeAgentContext Tests ====================

    "removeAgentContext should throw on empty agentId" {
      val proxy = createTestProxy()

      shouldThrow<IllegalArgumentException> {
        proxy.removeAgentContext("", RemovalReason.TERMINATION)
      }
    }

    "removeAgentContext should delegate to both managers" {
      val proxy = createTestProxy()
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("metrics", "", agentContext)

      val removed = proxy.removeAgentContext(agentContext.agentId, RemovalReason.TERMINATION)

      removed.shouldNotBeNull()
      removed.agentId shouldBe agentContext.agentId
      // Path should be removed
      proxy.pathManager.pathMapSize shouldBe 0
      // Agent context should be removed
      proxy.agentContextManager.getAgentContext(agentContext.agentId).shouldBeNull()
    }

    // A transfer was recorded as owned by the header's headerAgentId, which the agent sends, so a buggy agent (or any
    // peer, with auth off) that put another agentId there left a buffer of up to maxZippedContentSizeMBytes that
    // removing its agent never reclaimed. The owner is now the agent the scrape was sent to.
    "removeAgentContext should reclaim a chunked transfer whose header names another agent" {
      val proxy = createTestProxy()
      val owner = createAgentContext()
      proxy.agentContextManager.addAgentContext(owner)
      val scrape = ScrapeRequestWrapper(owner, "metrics", "", "", null, false)
      proxy.scrapeRequestManager.tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE)

      val header = chunkedScrapeResponse {
        header = headerData {
          headerValidResponse = true
          headerScrapeId = scrape.scrapeId
          headerAgentId = "some-other-agent"
          headerStatusCode = 200
          headerContentType = "text/plain"
        }
      }
      val headerRead = CompletableDeferred<Unit>()
      val agentRemoved = CompletableDeferred<Unit>()

      coroutineScope {
        // The stream stays open across the removal, so only removeAgentContext can reclaim the transfer.
        val stream = async {
          ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
            flow {
              emit(header)
              headerRead.complete(Unit)
              agentRemoved.await()
            },
          )
        }
        headerRead.await()
        proxy.agentContextManager.chunkedContextSize shouldBe 1

        proxy.removeAgentContext(owner.agentId, RemovalReason.TERMINATION)

        proxy.agentContextManager.chunkedContextMapView.shouldBeEmpty()
        agentRemoved.complete(Unit)
        stream.await()
      }
    }

    // Two paths reclaim an unfinished transfer when its agent goes: the stream's end-of-stream sweep, which counted it
    // in proxy_chunked_transfers_abandoned_total, and removeAgentContext, which didn't. On a disconnect the second
    // usually wins, and on an eviction it always does, so the counter stayed near zero (November #2). Only one of the
    // two gets each transfer, so each is counted once, whichever goes first.
    "removeAgentContext should count a transfer it reclaims as abandoned, once" {
      val abandoned =
        abandonedTransfers { proxy, owner, endStream ->
          proxy.removeAgentContext(owner.agentId, RemovalReason.TERMINATION)
          endStream()
        }

      abandoned shouldBe 1.0
    }

    "a transfer the stream's sweep abandons first should not be counted again by removeAgentContext" {
      val abandoned =
        abandonedTransfers { proxy, owner, endStream ->
          endStream()
          proxy.removeAgentContext(owner.agentId, RemovalReason.TERMINATION)
        }

      abandoned shouldBe 1.0
    }

    "removeAgentContext should return null for unknown agentId" {
      val proxy = createTestProxy()

      val removed = proxy.removeAgentContext("nonexistent-id", RemovalReason.TERMINATION)

      removed.shouldBeNull()
    }

    // ==================== isBlitzRequest Tests ====================

    "isBlitzRequest should return false when blitz is disabled" {
      val proxy = createTestProxy()

      proxy.isBlitzRequest("any-path").shouldBeFalse()
    }

    "isBlitzRequest should return true when blitz enabled and path matches" {
      val proxy = createTestProxy(
        "-Dproxy.internal.blitz.enabled=true",
        "-Dproxy.internal.blitz.path=mu-test-blitz.txt",
      )

      proxy.isBlitzRequest("mu-test-blitz.txt").shouldBeTrue()
    }

    "isBlitzRequest should return false when blitz enabled but path does not match" {
      val proxy = createTestProxy(
        "-Dproxy.internal.blitz.enabled=true",
        "-Dproxy.internal.blitz.path=mu-test-blitz.txt",
      )

      proxy.isBlitzRequest("other-path").shouldBeFalse()
    }

    // ==================== metrics Tests ====================

    "metrics should not invoke lambda when metrics disabled" {
      val proxy = createTestProxy()

      var invoked = false
      proxy.metrics { invoked = true }

      invoked.shouldBeFalse()
    }

    // The block runs against the proxy's own metrics, which are shared by every proxy in the JVM, so they're closed
    // again at the end.
    "metrics should invoke lambda with the proxy's metrics when metrics enabled" {
      val proxy = createTestProxy("-Dproxy.metrics.enabled=true")
      try {
        var given: ProxyMetrics? = null
        proxy.metrics { given = this }

        given shouldBeSameInstanceAs proxy.metrics
      } finally {
        proxy.metrics.close()
      }
    }

    // Only evictions were counted, so an agent whose connection kept closing showed nothing in the proxy's metrics. A
    // connection that never authenticated, such as a port probe, isn't an agent, so its removal isn't counted.
    "an agent's removal should count as a disconnect by its reason, and an unannounced connection's should not" {
      val proxy = spyk(createTestProxy())
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }

      RemovalReason.entries.forEach { reason ->
        val agent = createAgentContext().also { proxy.agentContextManager.addAgentContext(it) }
        proxy.removeAgentContext(agent.agentId, reason)
      }
      val probe = AgentContext("probe-remote").also { proxy.agentContextManager.addAgentContext(it, announce = false) }
      proxy.removeAgentContext(probe.agentId, RemovalReason.TERMINATION)

      RemovalReason.entries.associate {
        it.metricLabel to counts.agentDisconnects.labelValues(it.metricLabel).get()
      } shouldBe
        mapOf("eviction" to 1.0, "termination" to 1.0, "stream_terminated" to 1.0, "replaced" to 1.0)
    }

    // Recorded beside the disconnect, by the same reason, so a panel tells connections that end young, as through a
    // flaky link, from those that last. Each agent here is connected for 90 seconds by its context's monotonic clock,
    // while the wall clock barely moves, as a wall clock set back makes it: measured on the wall clock, from when the
    // agent connected, every connection that ended within a step back was recorded as 0 (December 16 review, #67).
    "an agent's removal should record how long it was connected, by its reason, and an unannounced connection's not" {
      val proxy = spyk(createTestProxy())
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }

      RemovalReason.entries.forEach { reason ->
        val clock = TestTimeSource()
        val agent = createAgentContext(clock = clock)
        proxy.agentContextManager.addAgentContext(agent)
        clock += 90.seconds
        proxy.removeAgentContext(agent.agentId, reason)
      }
      val probe = AgentContext("probe-remote").also { proxy.agentContextManager.addAgentContext(it, announce = false) }
      proxy.removeAgentContext(probe.agentId, RemovalReason.TERMINATION)

      val observed = counts.connectionDurations.collect().dataPoints.associateBy { it.labels.get("reason") }
      observed.keys shouldBe RemovalReason.entries.map { it.metricLabel }.toSet()
      observed.values.forEach {
        it.count shouldBe 1L
        it.sum shouldBe 90.0
      }
    }

    // An eviction is the agent going quiet, the problem the feed exists to show; a closed connection is an agent
    // stopping or losing its link, which the proxy can't tell apart, so it is only news.
    "an agent that leaves should go in the activity feed, an eviction as a problem, with the paths it served" {
      val proxy = createTestProxy("--dashboard")
      val log = proxy.activityLog.shouldNotBeNull()

      fun leave(reason: RemovalReason): ActivityEntry {
        val agent = createAgentContext(name = "agent-east").also { proxy.agentContextManager.addAgentContext(it) }
        proxy.pathManager.addPath("orders_metrics", "{}", agent).shouldBeNull()
        proxy.removeAgentContext(agent.agentId, reason)
        return log.entries().first()
      }

      leave(RemovalReason.EVICTION).apply {
        kind shouldBe ActivityKind.AGENT_EVICTED
        agentName shouldBe "agent-east"
        detail shouldBe "No contact within proxy.internal.maxAgentInactivitySecs (60s); released 1 path"
      }
      leave(RemovalReason.TERMINATION).apply {
        kind shouldBe ActivityKind.AGENT_DISCONNECTED
        detail shouldBe "Connection closed; released 1 path"
      }
      leave(RemovalReason.STREAM_TERMINATED).detail shouldBe
        "Stream terminated (transport filter disabled); released 1 path"
      leave(RemovalReason.REPLACED).detail shouldBe "Replaced by a newer connection of the same agent; released 1 path"
    }

    // A registration that takes a path from a stale connection of its own agent, the agent having reconnected before
    // the proxy saw the old connection close, orphans it. The orphan was only invalidated: a scrape it had already been
    // sent hung until the orphan was evicted or the scrape timed out, a chunked transfer it had begun stayed buffered,
    // and it stayed in the context manager, to be counted as an eviction later. It is removed at once now, as a
    // connection its agent replaced.
    "a context orphaned by a registration of its own launch should be removed at once, failing its scrapes" {
      val proxy = createTestProxy("--dashboard")

      fun connect(remote: String) =
        AgentContext(remote).apply {
          assignProperties(
            registerAgentRequest {
              agentName = "agent-east"
              launchId = "launch-east"
            },
          )
          proxy.agentContextManager.addAgentContext(this)
        }

      val stale = connect("stale-remote")
      val current = connect("current-remote")
      proxy.pathManager.addPath("metrics", "", stale).shouldBeNull()
      // Sent to the stale connection and read off its queue, so only removing it can fail the scrape.
      val scrape = ScrapeRequestWrapper(stale, "metrics", "", "", null, false)
      proxy.scrapeRequestManager.tryAddToScrapeRequestMap(scrape, Int.MAX_VALUE).shouldBeTrue()

      proxy.pathManager.addPath("metrics", "", current).shouldBeNull()

      proxy.agentContextManager.getAgentContext(stale.agentId).shouldBeNull()
      proxy.agentContextManager.getAgentContext(current.agentId).shouldNotBeNull()
      scrape.proxyFailure shouldBe ProxyFailure.AGENT_DISCONNECTED
      proxy.activityLog.shouldNotBeNull().entries().first().apply {
        kind shouldBe ActivityKind.AGENT_DISCONNECTED
        detail shouldBe "Replaced by a newer connection of the same agent; released 0 paths"
      }
    }

    // A connection that closed before it authenticated was never shown as connected, so it mustn't be shown leaving.
    "removing a context that was never announced should not emit AgentDisconnected" {
      val proxy = createTestProxy()
      val pending = createAgentContext().also { proxy.agentContextManager.addAgentContext(it, announce = false) }
      val marker = ProxyEvent.PathRegistered("marker", "none")

      val seen =
        collectEvents(proxy.eventBus, 1) {
          proxy.removeAgentContext(pending.agentId, RemovalReason.TERMINATION)
          proxy.eventBus.emit(marker)
        }

      seen shouldBe [marker]
    }

    // An announced agent is shown leaving once: Proxy.removeAgentContext emits its AgentDisconnected, and the context
    // manager, which once emitted one too, emits none, so the dashboard isn't told of each disconnect twice.
    "removing an announced context should emit exactly one AgentDisconnected" {
      val proxy = createTestProxy()
      val agent = createAgentContext().also { proxy.agentContextManager.addAgentContext(it) }
      val marker = ProxyEvent.PathRegistered("marker", "none")

      val seen =
        collectEvents(proxy.eventBus, 2) {
          proxy.removeAgentContext(agent.agentId, RemovalReason.TERMINATION)
          proxy.eventBus.emit(marker)
        }

      seen shouldBe [ProxyEvent.AgentDisconnected(agent.agentId, RemovalReason.TERMINATION), marker]
    }

    // ==================== Bug #20: shutDown ordering Tests ====================

    // Bug #20: shutDown fails the scrapes in flight before it invalidates the agents, so a scrape still queued for its
    // agent gets "Proxy is shutting down" and the proxy's stop as its outcome, not the agent_disconnected invalidating
    // it first would give it. A scrape the agent has taken, no longer queued, gets the same.
    "stopping the proxy should fail a scrape queued for its agent, and one the agent took, as the proxy stopping" {
      val proxy = createTestProxy("--port", "$PROXY_SHUTDOWN_ORDER_HTTP_PORT")
      proxy.startSync()
      val agentContext = createAgentContext().also { proxy.agentContextManager.addAgentContext(it) }
      val (taken, queued) =
        List(2) {
          ScrapeRequestWrapper(agentContext, "metrics", "", "", null, false).also { wrapper ->
            proxy.scrapeRequestManager.tryAddToScrapeRequestMap(wrapper, Int.MAX_VALUE).shouldBeTrue()
            agentContext.writeScrapeRequest(wrapper).shouldBeTrue()
          }
        }
      agentContext.readScrapeRequest() shouldBeSameInstanceAs taken
      agentContext.scrapeRequestBacklogSize shouldBe 1

      proxy.stopSync()

      assertSoftly {
        mapOf("taken" to taken, "queued" to queued).forEach { (name, wrapper) ->
          withClue(name) {
            wrapper.proxyFailure shouldBe ProxyFailure.PROXY_STOPPED
            wrapper.scrapeResults?.srFailureReason.orEmpty() shouldContain "Proxy is shutting down"
          }
        }
      }
    }

    // ==================== logActivity and /debug Tests ====================

    "/debug should serve logActivity's entries, newest first, each with its time, as many as the queue keeps" {
      val (proxy, debugText) = proxyWithDebugServlet("-Dproxy.admin.recentRequestsQueueSize=2")
      debugText() shouldNotContain "most recent requests"

      proxy.logActivity("first request to /metrics")
      proxy.logActivity("second request to /health")
      proxy.logActivity("third request to /metrics")

      val recent = debugText().substringAfter("\n2 most recent requests:\n").lines()
      recent.size shouldBe 2
      recent[0] shouldMatch activityLine("third request to /metrics")
      recent[1] shouldMatch activityLine("second request to /health")
    }

    // Bug #6: logActivity adds to the queue on the scrape route's threads, and /debug reads it on Jetty's, and an
    // EvictingQueue isn't thread-safe, so each holds the queue's lock. With the lock held here, both wait for it.
    "logActivity and /debug should each wait for the recent requests' lock" {
      val (proxy, debugText) = proxyWithDebugServlet()
      val recentReqs = Proxy::class.java.getDeclaredField("recentReqs").run {
        isAccessible = true
        get(proxy)
      }

      val (writer, reader) =
        synchronized(recentReqs) {
          val writer = thread(name = "activity-writer") { proxy.logActivity("request while the lock was held") }
          val reader = thread(name = "debug-reader") { debugText() }
          writer.awaitBlocked()
          reader.awaitBlocked()
          writer to reader
        }
      writer.join()
      reader.join()

      debugText() shouldContain ": request while the lock was held"
    }

    // ==================== toString Tests ====================

    "toString should contain proxyPort and service info" {
      val proxy = createTestProxy()

      val str = proxy.toString()

      str shouldContain "proxyPort"
      str shouldContain "adminService"
      str shouldContain "metricsService"
    }

    // ==================== removeAgentContext Ordering Tests ====================

    "removeAgentContext should invalidate the agent context before sweeping the path map" {
      val proxy = createTestProxy()
      val agentContext = spyk(createAgentContext())

      // Capture how many paths were still registered at the instant invalidate() ran. The sweep in
      // removeFromPathManager must come after invalidation, so the path is still present here.
      var pathMapSizeAtInvalidation = -1
      every { agentContext.invalidate() } answers {
        pathMapSizeAtInvalidation = proxy.pathManager.pathMapSize
        callOriginal()
      }

      proxy.agentContextManager.addAgentContext(agentContext)
      proxy.pathManager.addPath("metrics", "", agentContext)
      proxy.pathManager.pathMapSize shouldBe 1

      proxy.removeAgentContext(agentContext.agentId, RemovalReason.TERMINATION)

      // If the sweep ran first this is 0, which leaves an unguarded window: a registerPath blocked on
      // the pathMap monitor during the sweep is released into it and strands a path pointing at a
      // context that is about to be invalidated, and no later sweep removes it (finding 7).
      pathMapSizeAtInvalidation shouldBe 1
      proxy.pathManager.pathMapSize shouldBe 0
    }

    "removeAgentContext should reject a path registered for the removed context" {
      val proxy = createTestProxy()
      val agentContext = createAgentContext()
      proxy.agentContextManager.addAgentContext(agentContext)

      proxy.removeAgentContext(agentContext.agentId, RemovalReason.TERMINATION)
      val error = proxy.pathManager.addPath("metrics", "", agentContext)?.reason

      error.shouldNotBeNull()
      error shouldContain "was invalidated during registration"
      proxy.pathManager.pathMapSize shouldBe 0
    }

    // ==================== Service Registration ====================

    // The ServiceManager, its failure listener and the all_services_healthy check see only the services registered
    // before the constructor's initServletService() builds it. The cleanup service used to register when startUp()
    // first touched it, too late, so common-utils logged that it "was added after Proxy was initialized".
    "the stale-agent cleanup service should be registered while the proxy is built" {
      cleanupServiceRegistrations { createTestProxy() } shouldBe 1
    }

    // Registered but never started, it would hold the all_services_healthy check unhealthy.
    "the stale-agent cleanup service should not be registered when stale-agent checks are off" {
      cleanupServiceRegistrations {
        createTestProxy("-Dproxy.internal.staleAgentCheckEnabled=false")
      } shouldBe 0
    }

    "the stale-agent cleanup service should be registered when a disabled transport filter forces it on" {
      cleanupServiceRegistrations {
        createTestProxy("-Dproxy.internal.staleAgentCheckEnabled=false", "--tf_disabled")
      } shouldBe 1
    }

    // ProxyGrpcService added a JVM shutdown hook for its gRPC server and never removed it. The hook held the server,
    // and through it the whole Proxy, so every Proxy built in a JVM stayed reachable until the JVM exited.
    "a stopped proxy should become garbage collectable" {
      var proxy: Proxy? = createTestProxy("--port", "$PROXY_GC_HTTP_PORT")
      proxy!!.startSync()
      proxy.stopSync()
      val ref = WeakReference(proxy)
      proxy = null

      eventually(10.seconds) {
        System.gc()
        ref.get().shouldBeNull()
      }
    }

    // ==================== Failed startup ====================

    // Guava calls shutDown() only after startUp() succeeds. When a sub-service failed to start, the admin and metrics
    // servers super.startUp() had started and the sub-services already running were left up: a standalone proxy with
    // a taken port logged the failure but never exited, its admin server's threads keeping the JVM alive.
    "a failed startup should stop what the proxy started" {
      PrometheusRegistry.defaultRegistry.clear()
      ServerSocket(0).use { takenHttpPort ->
        val proxy =
          createTestProxy(
            "--port",
            "${takenHttpPort.localPort}",
            "--admin",
            "--admin_port",
            "$PROXY_FAILED_START_ADMIN_PORT",
            "--metrics",
            "--metrics_port",
            "$PROXY_FAILED_START_METRICS_PORT",
          )

        shouldThrow<IllegalStateException> { proxy.startSync() }

        // Captured as values first, so each check reports on its own inside assertSoftly.
        val state = proxy.state()
        val adminPortFree = runCatching { ServerSocket(PROXY_FAILED_START_ADMIN_PORT).close() }.isSuccess
        val metricsRunning = proxy.metricsService.isRunning

        assertSoftly {
          state shouldBe Service.State.FAILED
          adminPortFree.shouldBeTrue()
          metricsRunning.shouldBeFalse()
        }
      }
    }

    // The case above fails at the second sub-service, over an in-process gRPC server that holds no port, so it passes
    // even if only super.shutDown() runs. Here the dashboard, started after gRPC and HTTP, fails: both must be stopped
    // too, or their threads and ports outlive the failed start just as the admin server's did.
    "a failed startup should also stop the sub-services that started before the failure" {
      PrometheusRegistry.defaultRegistry.clear()
      val agentPort = PROXY_FAILED_SUB_SERVICE_AGENT_PORT
      val httpPort = PROXY_FAILED_SUB_SERVICE_HTTP_PORT
      val adminPort = PROXY_FAILED_SUB_SERVICE_ADMIN_PORT
      ServerSocket(0).use { takenDashboardPort ->
        val proxy =
          Proxy(
            options =
              ProxyOptions(
                listOf(
                  "--agent_port",
                  "$agentPort",
                  "--port",
                  "$httpPort",
                  "--admin",
                  "--admin_port",
                  "$adminPort",
                  "--dashboard",
                  "--dashboard_port",
                  "${takenDashboardPort.localPort}",
                ),
              ),
            testMode = true,
          )

        shouldThrow<IllegalStateException> { proxy.startSync() }

        [agentPort, httpPort, adminPort]
          .filterNot { port -> runCatching { ServerSocket(port).close() }.isSuccess }
          .shouldBeEmpty()
      }
    }

    // The rollback stopped the gRPC server without invalidating the agent contexts first, as shutDown() does, so the
    // stream of an agent that connected before a later service failed held up the server's stop for its whole grace
    // period, and it never closed the tracing a gRPC call had built (November 26 review, #5). It now runs shutDown()'s
    // own steps, and the failure to start is the one that's thrown.
    "a failed startup should invalidate the agents that connected and close the tracing" {
      PrometheusRegistry.defaultRegistry.clear()
      ServerSocket(0).use { takenHttpPort ->
        val proxy = createTestProxy("--port", "${takenHttpPort.localPort}", *zipkinArgs())
        // An agent that connected, and the tracing its call built, before the HTTP service failed to start.
        val agentContext = createAgentContext().also { proxy.agentContextManager.addAgentContext(it) }
        val tracing = spiedTracing(proxy)
        try {
          val failure = shouldThrow<IllegalStateException> { proxy.startSync() }

          // Captured as values first, so each check reports on its own inside assertSoftly. What startUp() threw,
          // which Guava's exception wraps, carries what the rollback threw.
          val startFailure = failure.cause
          val rollbackFailures = startFailure?.suppressed.orEmpty().toList()
          val contextValid = agentContext.isValid()
          val tracingClosed = closedOnce(tracing)
          val reporterRunning = proxy.zipkinReporterService.isRunning

          assertSoftly {
            startFailure.causes().any { it is BindException }.shouldBeTrue()
            // The HTTP service that failed to start is FAILED, which can't be stopped, and isn't.
            rollbackFailures shouldBe []
            contextValid.shouldBeFalse()
            tracingClosed.shouldBeTrue()
            reporterRunning.shouldBeFalse()
          }
        } finally {
          unmockkObject(tracing)
        }
      }
    }

    // ==================== Failed shutdown ====================

    // shutDown() stopped the sub-services, closed the tracing and the metrics, and ran super.shutDown() one after
    // another, so a step that threw, a sub-service that failed to stop or timed out, skipped every step after it: the
    // scrape port stayed bound, the shared proxy metrics kept the proxy, and the metrics server, the Zipkin reporter,
    // and the JVM shutdown hook outlived the stop (November 26 review, #5). The gRPC service stops first, so its
    // failure skipped all of them.
    "a failed gRPC shutdown should still stop the proxy's other services and close its tracing and metrics" {
      PrometheusRegistry.defaultRegistry.clear()
      mockkConstructor(ProxyGrpcService::class)
      try {
        // Its own shutdown first, so the in-process server doesn't outlive the case.
        every { anyConstructed<ProxyGrpcService>()["shutDown"]() } answers {
          callOriginal()
          throw IllegalStateException("gRPC shutdown failed")
        }
        val proxy =
          createTestProxy(
            "--port",
            "$PROXY_FAILED_SHUTDOWN_HTTP_PORT",
            "--metrics",
            "--metrics_port",
            "$PROXY_FAILED_SHUTDOWN_METRICS_PORT",
            *zipkinArgs(),
          )
        proxy.startSync()
        val tracing = spiedTracing(proxy)
        val launchIdsWhileRunning = buildInfoLaunchIds()

        val stopFailure = runCatching { proxy.stopSync() }.exceptionOrNull()

        // Captured as values first, so each check reports on its own inside assertSoftly.
        val state = proxy.state()
        val httpPortFree = canBind(PROXY_FAILED_SHUTDOWN_HTTP_PORT)
        val metricsPortFree = canBind(PROXY_FAILED_SHUTDOWN_METRICS_PORT)
        val reporterRunning = proxy.zipkinReporterService.isRunning
        val launchIdsAfterStop = buildInfoLaunchIds()
        val tracingClosed = closedOnce(tracing)
        unmockkObject(tracing)

        assertSoftly {
          stopFailure.causes().any { it.message == "gRPC shutdown failed" }.shouldBeTrue()
          state shouldBe Service.State.FAILED
          httpPortFree.shouldBeTrue()
          metricsPortFree.shouldBeTrue()
          reporterRunning.shouldBeFalse()
          launchIdsWhileRunning shouldContain proxy.launchId
          launchIdsAfterStop shouldNotContain proxy.launchId
          tracingClosed.shouldBeTrue()
        }
      } finally {
        unmockkConstructor(ProxyGrpcService::class)
      }
    }
  }

  // Zipkin on, sending to a port nothing listens on, which fails without holding up a start or a stop.
  private fun zipkinArgs() =
    arrayOf(
      "-Dproxy.internal.zipkin.enabled=true",
      "-Dproxy.internal.zipkin.hostname=$LOOPBACK_HOST",
      "-Dproxy.internal.zipkin.port=$ZIPKIN_UNREACHABLE_PORT",
    )

  // Whether nothing holds [port], bound with a listening socket as the proxy's servers bind theirs.
  private fun canBind(port: Int) = runCatching { ServerSocket(port).close() }.isSuccess

  // This throwable and its causes, outermost first; none for null.
  private fun Throwable?.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }

  // The launch IDs proxy_build_info has a series for: one for each proxy whose metrics are open.
  private fun buildInfoLaunchIds(): Set<String> =
    PrometheusRegistry.defaultRegistry.scrape()
      .filter { it.metadata.name == "proxy_build_info" }
      .flatMap { it.dataPoints }
      .mapNotNull { it.labels.get("launch_id") }
      .toSet()

  // Builds [proxy]'s tracing, as the first gRPC call or scrape does, and spies on it in place, so the close() of the
  // instance the proxy holds is recorded. Not Brave's Tracing.current(), which is JVM-wide and set only while no other
  // Tracing is, so one another spec left open hid the proxy's; nor a constructor mock, which didn't record the close.
  private fun spiedTracing(proxy: Proxy): ScrapeTracing = proxy.tracing.shouldNotBeNull().also { mockkObject(it) }

  // Whether [tracing] was closed once; a value, not verify()'s throw, so it reports on its own inside assertSoftly.
  private fun closedOnce(tracing: ScrapeTracing): Boolean =
    runCatching { verify(exactly = 1) { tracing.close() } }.isSuccess

  // How many times common-utils logged registering the cleanup service with the proxy while [block] ran. It logs that
  // at DEBUG, since common-utils 5.3.0.
  private fun cleanupServiceRegistrations(block: () -> Unit): Int =
    captureLogs(SERVICE_LOGGER, Level.DEBUG) { block() }
      .map { it.formattedMessage }
      .count { it.startsWith("Adding service") && "AgentContextCleanupService" in it }

  companion object {
    // The logger common-utils' GenericService logs service registrations with.
    private const val SERVICE_LOGGER = "com.pambrose.common.service"
  }
}
