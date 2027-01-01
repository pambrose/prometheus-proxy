@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import brave.handler.MutableSpan
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.google.protobuf.ByteString
import com.pambrose.common.util.zip
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.spyk
import io.mockk.unmockkConstructor
import io.mockk.verify
import io.prometheus.Proxy
import io.prometheus.common.AgentValues.shownValue
import io.prometheus.common.CountingProxyMetrics
import io.prometheus.common.ScrapeResults
import io.prometheus.common.ScrapeTracing.Companion.FETCH_SPAN
import io.prometheus.common.ScrapeTracing.Companion.FORWARD_SPAN
import io.prometheus.common.ScrapeTracing.Companion.SCRAPE_SPAN
import io.prometheus.common.TestPorts.PROXY_HTTP_PORT
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.common.collectingScrapeTracing
import io.prometheus.common.proxyOptions
import io.prometheus.grpc.ScrapeRequest
import io.prometheus.grpc.chunkData
import io.prometheus.grpc.chunkedScrapeResponse
import io.prometheus.grpc.headerData
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.CRC32
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

// ScrapeDispatch sends a scrape to a path's agents and merges their answers, for the scrape route and the dashboard's
// scrape-now alike: the request's admission, queueing, timeout, and cleanup, the body's decoding and content type, the
// outcome labels, and the merge of consolidated agents' answers. ProxyHttpRoutesTest covers the route around it, which
// records the scrapes Prometheus makes.
@Suppress("LargeClass")
class ScrapeDispatchTest : StringSpec() {
  private val testProxies: MutableList<Proxy> = []

  private fun createSpyProxyForSubmit(
    timeoutSecs: Int = 1,
    args: List<String> = [],
  ): Proxy {
    val proxy = spyk(
      Proxy(
        options = proxyOptions(["-Dproxy.internal.scrapeRequestTimeoutSecs=$timeoutSecs"] + args),
        inProcessServerName = "proxy-submit-test-${System.nanoTime()}",
        testMode = true,
      ),
    )
    every { proxy.isRunning } returns true
    testProxies += proxy
    return proxy
  }

  // [agentContext]'s part of a scrape of a path registered under [identity], as ScrapeDispatch.submitScrapeRequests
  // sends it, its body given back as it returns.
  private suspend fun submitOne(
    agentContext: AgentContext,
    proxy: Proxy,
    scrape: ScrapeSpec,
    identity: String = "",
  ): ScrapeRequestResponse =
    ScrapeBodies.of(proxy).use { bodies ->
      val pathInfo =
        ProxyPathManager.AgentContextInfo(
          isConsolidated = false,
          agentContexts = [agentContext],
          identityName = identity,
        )
      ScrapeDispatch.submitScrapeRequest(agentContext, proxy, scrape, pathInfo, bodies)
    }

  // A scrape of [info]'s agents, as ScrapeDispatch.submitScrapeRequests sends it, its bodies given back as it returns.
  private suspend fun submitAll(
    info: ProxyPathManager.AgentContextInfo,
    proxy: Proxy,
    scrape: ScrapeSpec,
  ): List<ScrapeRequestResponse> =
    ScrapeBodies.of(proxy).use { ScrapeDispatch.submitScrapeRequests(info, proxy, scrape, it) }

  // Runs one successful scrape whose target answered with Content-Type [contentType], and returns the proxy's response.
  private suspend fun submitWithContentType(contentType: String): ScrapeRequestResponse =
    submitResult(contentType = contentType)

  // Runs one scrape whose agent answers with a result of [statusCode], [contentType], and [body], sent as text or, with
  // [zipped], gzipped, as [bytes] when it isn't text, on a proxy started with [args], and returns the proxy's response.
  private suspend fun submitResult(
    statusCode: Int = 200,
    contentType: String = "text/plain; charset=utf-8",
    body: String = "metric_value 1.0",
    args: List<String> = [],
    zipped: Boolean = false,
    bytes: ByteArray = body.encodeToByteArray(),
  ): ScrapeRequestResponse =
    coroutineScope {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30, args = args)
      val agentContext = AgentContext("test-remote")
      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        proxy.scrapeRequestManager.assignScrapeResults(
          ScrapeResults(
            srAgentId = agentContext.agentId,
            srScrapeId = wrapper.scrapeId,
            srValidResponse = true,
            srStatusCode = statusCode,
            srContentType = contentType,
            srZipped = zipped,
            srContentAsText = if (zipped) "" else body,
            srContentAsZipped = if (zipped) bytes.zip() else byteArrayOf(),
            srUrl = "http://target/metrics",
          ),
        ) { true }
      }
      submitOne(agentContext, proxy, ScrapeSpec("metrics"))
    }

  // Runs [handler] while [agentContext]'s agent opens a chunked transfer for the scrape it is sent, a header and one
  // chunk, and then keeps its stream open with no summary. Returns what [handler] returned, and how many transfers were
  // open once the chunk was read and once [handler] had returned, both before the stream ends and sweeps what is left.
  private suspend fun <T> withUnfinishedTransfer(
    proxy: Proxy,
    agentContext: AgentContext,
    handler: suspend CoroutineScope.(transferOpen: CompletableDeferred<Unit>) -> T,
  ): Triple<T, Int, Int> =
    coroutineScope {
      val transferOpen = CompletableDeferred<Unit>()
      val handlerDone = CompletableDeferred<Unit>()
      var openDuring = -1
      val stream =
        launch {
          val scrapeId = agentContext.readScrapeRequest()!!.scrapeId
          val data = "metric 1".toByteArray()
          ProxyServiceImpl(proxy).writeChunkedResponsesToProxy(
            flow {
              emit(
                chunkedScrapeResponse {
                  header = headerData {
                    headerValidResponse = true
                    headerScrapeId = scrapeId
                    headerAgentId = agentContext.agentId
                    headerStatusCode = 200
                    headerContentType = "text/plain"
                  }
                },
              )
              emit(
                chunkedScrapeResponse {
                  chunk = chunkData {
                    chunkScrapeId = scrapeId
                    chunkCount = 1
                    chunkByteCount = data.size
                    chunkChecksum = CRC32().apply { update(data) }.value
                    chunkBytes = ByteString.copyFrom(data)
                  }
                },
              )
              openDuring = proxy.agentContextManager.chunkedContextSize
              transferOpen.complete(Unit)
              handlerDone.await()
            },
          )
        }
      val result = handler(transferOpen)
      val openAfter = proxy.agentContextManager.chunkedContextSize
      handlerDone.complete(Unit)
      stream.join()
      Triple(result, openDuring, openAfter)
    }

  // Plays [agentContext]'s agent for one scrape, answering it with a small plain-text body, and returns the scrape
  // request it was sent.
  private fun CoroutineScope.answerOne(
    proxy: Proxy,
    agentContext: AgentContext,
  ): Deferred<ScrapeRequest> =
    async {
      val wrapper = agentContext.readScrapeRequest()!!
      proxy.scrapeRequestManager.assignScrapeResults(plainResults(agentContext, wrapper, "metric 1")) { true }
      wrapper.scrapeRequest
    }

  // A successful plain-text result for [wrapper]'s scrape, as [agentContext]'s agent would send it, of [contentType].
  private fun plainResults(
    agentContext: AgentContext,
    wrapper: ScrapeRequestWrapper,
    body: String,
    contentType: String = "text/plain; charset=utf-8",
  ) = ScrapeResults(
    srAgentId = agentContext.agentId,
    srScrapeId = wrapper.scrapeId,
    srValidResponse = true,
    srStatusCode = 200,
    srContentType = contentType,
    srContentAsText = body,
  )

  // Plays [agentContext]'s agent for one scrape, answering it with [body] gzipped, as the agent sends a body past
  // agent.minGzipSizeBytes.
  private fun CoroutineScope.answerZipped(
    proxy: Proxy,
    agentContext: AgentContext,
    body: String,
  ) = launch {
    val wrapper = agentContext.readScrapeRequest()!!
    proxy.scrapeRequestManager.assignScrapeResults(
      ScrapeResults(
        srAgentId = agentContext.agentId,
        srScrapeId = wrapper.scrapeId,
        srValidResponse = true,
        srStatusCode = 200,
        srContentType = "text/plain; charset=utf-8",
        srZipped = true,
        srContentAsZipped = body.zip(),
      ),
    ) { true }
  }

  // Plays [agentContext]'s agent for one scrape, answering it with [body] of [contentType].
  private fun CoroutineScope.answerTyped(
    proxy: Proxy,
    agentContext: AgentContext,
    contentType: String,
    body: String,
  ) = launch {
    val wrapper = agentContext.readScrapeRequest()!!
    proxy.scrapeRequestManager.assignScrapeResults(plainResults(agentContext, wrapper, body, contentType)) { true }
  }

  // What a scrape of a path with several agents came to: each agent's response, the merge of them, and the warnings it
  // logged, or those it and the same scrapes before it did.
  private class SharedScrape(
    val agents: List<AgentContext>,
    val responses: List<ScrapeRequestResponse>,
    val warnings: List<String>,
  ) {
    val merged = ScrapeDispatch.mergeResponseResults(responses)
    val outcomes = responses.map { it.updateMsg }
  }

  // The warnings [block] logs of answers left out of a merge, by either of the two that do.
  private inline fun mergeWarnings(block: () -> Unit): List<String> {
    var ofFormats: List<ILoggingEvent> = []
    val ofAnswers = captureLogs<MergeCheck>(Level.WARN) { ofFormats = captureLogs<ScrapeDispatch>(Level.WARN, block) }
    return (ofAnswers + ofFormats).map { it.formattedMessage }
  }

  // Scrapes a consolidated path, [times] times, whose agents answer with [answers], a content type and a body each.
  private suspend fun scrapeShared(
    vararg answers: Pair<String, String>,
    times: Int = 1,
  ): SharedScrape {
    val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
    val agents = List(answers.size) { AgentContext("remote-$it") }
    val info = ProxyPathManager.AgentContextInfo(isConsolidated = true, agentContexts = agents)
    var responses: List<ScrapeRequestResponse> = []
    val warnings =
      mergeWarnings {
        repeat(times) {
          coroutineScope {
            agents.zip(answers).forEach { (agent, answer) -> answerTyped(proxy, agent, answer.first, answer.second) }
            responses = submitAll(info, proxy, ScrapeSpec("metrics"))
          }
        }
      }
    return SharedScrape(agents, responses, warnings)
  }

  private val openMetrics = ContentType("application", "openmetrics-text").withParameter("version", "1.0.0")

  private val protobuf = ContentType.parse(PrometheusProtobufWriter.CONTENT_TYPE)

  // A successful response of [bytes], a protobuf body.
  private fun okBinary(vararg bytes: Byte) = ok(protobuf, "").copy(binary = BinaryBody(bytes))

  // A successful response of [body], in [contentType].
  private fun ok(
    contentType: ContentType,
    body: String,
  ) = ScrapeRequestResponse(
    statusCode = HttpStatusCode.OK,
    updateMsg = "success",
    contentType = contentType,
    contentText = body,
    fetchDuration = 10.milliseconds,
  )

  init {
    afterTest {
      testProxies.forEach { proxy ->
        proxy.scrapeRequestManager.failAllInFlightScrapeRequests("test cleanup", ProxyFailure.PROXY_STOPPED)
        proxy.agentContextManager.invalidateAllAgentContexts()
      }
      testProxies.clear()
    }

    // ==================== submitScrapeRequest Tests ====================
    // submitScrapeRequest is internal, so accessible from same-package tests.
    // These tests exercise the error and success branches in the core scrape request handler.

    "submitScrapeRequest should return agent_disconnected on ClosedSendChannelException" {
      val proxy = createSpyProxyForSubmit()
      val agentContext = AgentContext("test-remote")
      agentContext.invalidate()

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      response.updateMsg shouldBe "agent_disconnected"
    }

    "submitScrapeRequest should return timed_out when scrape request times out" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 1)
      val agentContext = AgentContext("test-remote")

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      response.updateMsg shouldBe "timed_out"
    }

    // The dashboard's scrape-now waits less than the proxy's scrape timeout, each agent on its own, so on a
    // consolidated path one slow agent leaves the others' answers standing, as Prometheus would get them.
    "submitScrapeRequest should time out at a timeout it is given rather than the proxy's" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)

      val elapsed =
        measureTime {
          submitOne(
            AgentContext("test-remote"),
            proxy,
            ScrapeSpec("metrics", timeout = 100.milliseconds),
          ).updateMsg shouldBe "timed_out"
        }

      (elapsed < 10.seconds) shouldBe true
    }

    // Beyond maxInFlightScrapeRequests across all agents, a scrape is refused at once with a 503 rather than
    // queued, and the refused request is not left tracked.
    "submitScrapeRequest should return 503 when the proxy's in-flight limit is reached" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 5, args = ["-Dproxy.internal.maxInFlightScrapeRequests=1"])
      val agentContext = AgentContext("test-remote")

      val first =
        async { submitOne(agentContext, proxy, ScrapeSpec("metrics")) }
      eventually(2.seconds) { proxy.scrapeRequestManager.scrapeMapSize shouldBe 1 }

      val refused = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      refused.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      refused.updateMsg shouldBe "proxy_in_flight_limit"
      proxy.scrapeRequestManager.scrapeMapSize shouldBe 1
      agentContext.invalidate()
      first.await()
    }

    // The scrapes for one identity's paths may hold only their share of the in-flight slots, so others' scrapes still
    // go (December 4 audit, #11).
    "submitScrapeRequest should return 503 when its identity's share of the in-flight scrapes is reached" {
      val proxy =
        createSpyProxyForSubmit(timeoutSecs = 5, args = ["-Dproxy.internal.maxInFlightScrapeRequestsPerIdentity=1"])

      val teamA = AgentContext("team-a-remote")
      val teamB = AgentContext("team-b-remote")

      val first = async { submitOne(teamA, proxy, ScrapeSpec("metrics"), identity = "team_a") }
      eventually(2.seconds) { proxy.scrapeRequestManager.scrapeMapSize shouldBe 1 }

      val refused = submitOne(teamA, proxy, ScrapeSpec("metrics"), identity = "team_a")
      val other = async { submitOne(teamB, proxy, ScrapeSpec("metrics"), identity = "team_b") }

      refused.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      refused.updateMsg shouldBe ScrapeDispatch.IDENTITY_IN_FLIGHT_LIMIT_LABEL
      eventually(2.seconds) { proxy.scrapeRequestManager.scrapeMapSize shouldBe 2 }
      proxy.scrapeRequestManager.inFlightFor("team_a") shouldBe 1
      teamA.invalidate()
      teamB.invalidate()
      first.await()
      other.await()
      proxy.scrapeRequestManager.inFlightFor("team_a") shouldBe 0
    }

    // A result past the in-flight result budget fails its scrape with a 503 of its own label.
    "submitScrapeRequest should return 503 when the agent's result doesn't fit the in-flight result budget" {
      val response =
        submitResult(body = "x".repeat(2 * 1024 * 1024), args = ["-Dproxy.internal.maxInFlightResultMBytes=1"])

      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      response.updateMsg shouldBe "proxy_result_bytes_limit"
      response.failureReason shouldContain "maxInFlightResultMBytes"
    }

    // December 16 review #3: a result counted against the in-flight result budgets only at its gzipped size, and only
    // until its agent had answered, so the body it unzipped to, up to about a thousand times larger, was held outside
    // every budget. The body counts as it's unzipped, and one past the budget fails its scrape.
    "a gzipped body that unzips past the in-flight result budget should fail its scrape" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30, args = ["-Dproxy.internal.maxInFlightResultMBytes=1"])
      val agentContext = AgentContext("test-remote")
      val info = ProxyPathManager.AgentContextInfo(isConsolidated = false, agentContexts = [agentContext])
      val body = "a".repeat(2 shl 20)
      answerZipped(proxy, agentContext, body)

      val response = submitAll(info, proxy, ScrapeSpec("metrics")).single()

      body.zip().size shouldBeLessThan (64 * 1024)
      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      response.updateMsg shouldBe ProxyFailure.RESULT_BYTES_LIMIT.label
      response.failureReason shouldContain "maxInFlightResultMBytes"
      proxy.scrapeRequestManager.resultBytes.held shouldBe 0L
    }

    // December 16 review #3: maxUnzippedContentSizeMBytes held each agent's body alone, so a scrape of a consolidated
    // path held that much for each of its agents, up to maxAgentsPerPath of them, and then merged them all into one
    // more copy. The agents' bodies are held to it together: an agent whose body is past what the others' leave fails
    // its part of the scrape with a 413, and the path answers with the rest.
    "a consolidated scrape's bodies should be held to maxUnzippedContentSizeMBytes together" {
      val proxy =
        createSpyProxyForSubmit(timeoutSecs = 30, args = ["-Dproxy.internal.maxUnzippedContentSizeMBytes=1"])
      val agents = [AgentContext("first-remote"), AgentContext("second-remote")]
      val info = ProxyPathManager.AgentContextInfo(isConsolidated = true, agentContexts = agents)
      val body = "a".repeat(600 * 1024)
      agents.forEach { answerZipped(proxy, it, body) }

      val responses = submitAll(info, proxy, ScrapeSpec("metrics"))

      responses.map { it.updateMsg } shouldContainExactlyInAnyOrder ["success", "payload_too_large"]
      responses.single { it.statusCode == HttpStatusCode.PayloadTooLarge }.failureReason shouldContain "exceeds"
      ScrapeDispatch.mergeResponseResults(responses).contentText shouldBe body
      proxy.scrapeRequestManager.resultBytes.held shouldBe 0L
    }

    // Each agent's queue is capped at twice scrapeRequestBacklogUnhealthySize; here that is 2.
    "submitScrapeRequest should return 503 when the agent's backlog cap is reached" {
      val proxy =
        createSpyProxyForSubmit(timeoutSecs = 5, args = ["-Dproxy.internal.scrapeRequestBacklogUnhealthySize=1"])
      val agentContext = AgentContext("test-remote")

      val queued =
        List(2) {
          async { submitOne(agentContext, proxy, ScrapeSpec("metrics")) }
        }
      eventually(2.seconds) { agentContext.scrapeRequestBacklogSize shouldBe 2 }

      val refused = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      refused.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      refused.updateMsg shouldBe "agent_backlog_full"
      proxy.scrapeRequestManager.scrapeMapSize shouldBe 2
      agentContext.invalidate()
      queued.awaitAll()
    }

    // Doubled as an Int, a size above 1,073,741,823 came out negative, so every scrape was over the cap, and answered
    // 503.
    "the backlog cap should be twice scrapeRequestBacklogUnhealthySize, or the most an Int holds" {
      fun proxyOf(size: Int) =
        createSpyProxyForSubmit(args = ["-Dproxy.internal.scrapeRequestBacklogUnhealthySize=$size"])

      ScrapeDispatch.maxAgentBacklog(proxyOf(25)) shouldBe 50
      ScrapeDispatch.maxAgentBacklog(proxyOf(Int.MAX_VALUE / 2)) shouldBe Int.MAX_VALUE - 1
      ScrapeDispatch.maxAgentBacklog(proxyOf(Int.MAX_VALUE / 2 + 1)) shouldBe Int.MAX_VALUE
      ScrapeDispatch.maxAgentBacklog(proxyOf(Int.MAX_VALUE)) shouldBe Int.MAX_VALUE

      // Queued, and given up on, rather than refused
      submitOne(AgentContext("test-remote"), proxyOf(Int.MAX_VALUE), ScrapeSpec("metrics", timeout = 100.milliseconds))
        .updateMsg shouldBe "timed_out"
    }

    "submitScrapeRequest should report agent_disconnected (not timed_out) when the agent disconnects mid-scrape" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      // Once the scrape is queued, so its wait, not the check before it, sees the disconnect.
      launch {
        eventually(5.seconds) { agentContext.scrapeRequestBacklogSize shouldBe 1 }
        agentContext.invalidate()
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      // invalidate() fails the buffered wrapper as the proxy's own AGENT_DISCONNECTED failure. It was reported as a
      // 502 upstream_error, which sent operators to the target instead of the agent connection.
      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      response.updateMsg shouldBe "agent_disconnected"
    }

    "submitScrapeRequest should unblock immediately when agent is removed" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")
      proxy.agentContextManager.addAgentContext(agentContext)

      launch {
        eventually(5.seconds) { agentContext.scrapeRequestBacklogSize shouldBe 1 }
        proxy.removeAgentContext(agentContext.agentId, RemovalReason.TERMINATION)
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      // Proxy.removeAgentContext fails the agent's in-flight scrapes as AGENT_DISCONNECTED, the same outcome as a
      // disconnect before the request was queued.
      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      response.updateMsg shouldBe "agent_disconnected"
    }

    // A chunked transfer outlived its scrape: the handler's finally stopped tracking the scrape but left its transfer,
    // which an agent keeping the stream open then held for as long as it stayed connected (November #13).
    "submitScrapeRequest should drop its scrape's unfinished chunked transfer when it times out" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 1)
      val agentContext = AgentContext("test-remote")

      val (response, openDuring, openAfter) =
        withUnfinishedTransfer(proxy, agentContext) {
          submitOne(agentContext, proxy, ScrapeSpec("metrics"))
        }

      response.updateMsg shouldBe "timed_out"
      openDuring shouldBe 1
      openAfter shouldBe 0
    }

    // The handler's drop of a transfer was logged at DEBUG and counted nowhere, though the stream's sweep and an
    // agent's removal each counted theirs as abandoned. The stream's sweep, when it ends, finds the transfer gone, so
    // it's counted once.
    "submitScrapeRequest should count the unfinished chunked transfer it drops as abandoned, once" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 1)
      val counts = CountingProxyMetrics().also { it.installOn(proxy) }
      val agentContext = AgentContext("test-remote")

      val (response, _, _) =
        withUnfinishedTransfer(proxy, agentContext) {
          submitOne(agentContext, proxy, ScrapeSpec("metrics"))
        }

      response.updateMsg shouldBe "timed_out"
      counts.abandonedTransfers.get() shouldBe 1.0
    }

    "submitScrapeRequest should drop its scrape's unfinished chunked transfer when Prometheus hangs up" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      val (_, openDuring, openAfter) =
        withUnfinishedTransfer(proxy, agentContext) { transferOpen ->
          val handler =
            async { submitOne(agentContext, proxy, ScrapeSpec("metrics")) }
          transferOpen.await()
          handler.cancelAndJoin()
        }

      openDuring shouldBe 1
      openAfter shouldBe 0
    }

    "submitScrapeRequest should unblock immediately when proxy is shut down" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")
      proxy.agentContextManager.addAgentContext(agentContext)

      launch {
        eventually(5.seconds) { agentContext.scrapeRequestBacklogSize shouldBe 1 }
        // Simulate what Proxy.shutDown() does, in its order: fail in-flight requests, then invalidate the agents
        proxy.scrapeRequestManager.failAllInFlightScrapeRequests("Proxy is shutting down", ProxyFailure.PROXY_STOPPED)
        proxy.agentContextManager.invalidateAllAgentContexts()
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      // The same outcome as a scrape that arrives once the proxy has stopped.
      response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
      response.updateMsg shouldBe "proxy_stopped"
    }

    // A request completes with its results, published with its failure, together, so no scrape that completes reaches
    // this guard; a wrapper whose results read null stands in for one that completed without them.
    "submitScrapeRequest should answer 503 missing_results for a completed request with no results" {
      mockkConstructor(ScrapeRequestWrapper::class)
      try {
        every { anyConstructed<ScrapeRequestWrapper>().scrapeResults } returns null

        val response = submitResult()

        response.statusCode shouldBe HttpStatusCode.ServiceUnavailable
        response.updateMsg shouldBe ScrapeDispatch.MISSING_RESULTS_LABEL
      } finally {
        unmockkConstructor(ScrapeRequestWrapper::class)
      }
    }

    // A chunk or summary that fails validation, or a response the proxy can't process, is the proxy's finding about
    // what the agent sent, not a status the target returned.
    "submitScrapeRequest should label a response the proxy could not process invalid_response" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        proxy.scrapeRequestManager.failScrapeRequest(
          wrapper.scrapeId,
          "Chunk validation failed: checksum mismatch",
          ProxyFailure.INVALID_RESPONSE,
        )
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.BadGateway
      response.updateMsg shouldBe "invalid_response"
      response.failureReason shouldContain "checksum mismatch"
    }

    "submitScrapeRequest should return success for valid non-zipped response" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        val results = ScrapeResults(
          srAgentId = agentContext.agentId,
          srScrapeId = wrapper.scrapeId,
          srValidResponse = true,
          srStatusCode = 200,
          srContentType = "text/plain; charset=utf-8",
          srContentAsText = "metric_value 1.0",
          srUrl = "http://localhost:$PROXY_HTTP_PORT/metrics",
        )
        proxy.scrapeRequestManager.assignScrapeResults(results) { true }
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.OK
      response.updateMsg shouldBe "success"
      response.contentText shouldBe "metric_value 1.0"
      response.url shouldBe "http://localhost:$PROXY_HTTP_PORT/metrics"
    }

    "submitScrapeRequest should unzip zipped response content" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")
      val originalContent = "metric_value 1.0\nmetric_value2 2.0"

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        val results = ScrapeResults(
          srAgentId = agentContext.agentId,
          srScrapeId = wrapper.scrapeId,
          srValidResponse = true,
          srStatusCode = 200,
          srContentType = "text/plain; charset=utf-8",
          srZipped = true,
          srContentAsZipped = originalContent.zip(),
          srUrl = "http://localhost:$PROXY_HTTP_PORT/metrics",
        )
        proxy.scrapeRequestManager.assignScrapeResults(results) { true }
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.OK
      response.updateMsg shouldBe "success"
      response.contentText shouldBe originalContent
    }

    // Decoded as UTF-8, a protobuf body lost every byte that isn't, and Prometheus failed the scrape.
    "submitScrapeRequest should keep a protobuf body as its own bytes, and its content type's parameters" {
      val body = ByteArray(256) { it.toByte() }

      val response = submitResult(contentType = "$protobuf; escaping=underscores", bytes = body, zipped = true)

      response.updateMsg shouldBe "success"
      response.contentType shouldBe protobuf.withParameter("escaping", "underscores")
      response.binary?.bytes?.toList() shouldBe body.toList()
      response.contentText shouldBe ""
      response.byteCount shouldBe 256L
    }

    "submitScrapeRequest should return BadGateway for invalid gzip content" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        val results = ScrapeResults(
          srAgentId = agentContext.agentId,
          srScrapeId = wrapper.scrapeId,
          srValidResponse = true,
          srStatusCode = 200,
          srContentType = "text/plain; charset=utf-8",
          srZipped = true,
          srContentAsZipped = "not-gzip".toByteArray(),
          srUrl = "http://localhost:$PROXY_HTTP_PORT/metrics",
        )
        proxy.scrapeRequestManager.assignScrapeResults(results) { true }
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.BadGateway
      response.updateMsg shouldBe "invalid_gzip"
      response.failureReason shouldBe "The agent's gzipped result can't be unzipped: it's damaged"
    }

    "submitScrapeRequest should return PayloadTooLarge for zip bombs" {
      // Set a very small limit for testing via system property
      val proxy = createSpyProxyForSubmit(
        timeoutSecs = 30,
        args = ["-Dproxy.internal.maxUnzippedContentSizeMBytes=0"],
      )

      val agentContext = AgentContext("test-remote")
      val originalContent = "a".repeat(1024)

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        val results = ScrapeResults(
          srAgentId = agentContext.agentId,
          srScrapeId = wrapper.scrapeId,
          srValidResponse = true,
          srStatusCode = 200,
          srContentType = "text/plain; charset=utf-8",
          srZipped = true,
          srContentAsZipped = originalContent.zip(),
          srUrl = "http://localhost:$PROXY_HTTP_PORT/metrics",
        )
        proxy.scrapeRequestManager.assignScrapeResults(results) { true }
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.PayloadTooLarge
      response.updateMsg shouldBe "payload_too_large"
      response.failureReason shouldContain "exceeds limit"
    }

    // The limit is checked against what has unzipped so far, so a gzipped body of exactly maxUnzippedContentSizeMBytes
    // is served, and one a byte longer is a 413.
    "submitScrapeRequest should serve a gzipped body of exactly maxUnzippedContentSizeMBytes, and refuse a byte more" {
      val oneMiB = ["-Dproxy.internal.maxUnzippedContentSizeMBytes=1"]
      val atLimit = submitResult(body = "a".repeat(1 shl 20), args = oneMiB, zipped = true)
      val pastLimit = submitResult(body = "a".repeat((1 shl 20) + 1), args = oneMiB, zipped = true)

      atLimit.statusCode shouldBe HttpStatusCode.OK
      atLimit.byteCount shouldBe (1L shl 20)
      atLimit.encoding shouldBe ProxyMetrics.ENCODING_GZIPPED
      pastLimit.statusCode shouldBe HttpStatusCode.PayloadTooLarge
      pastLimit.updateMsg shouldBe "payload_too_large"
    }

    "submitScrapeRequest should fallback to plain text on content type parse error" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        val results = ScrapeResults(
          srAgentId = agentContext.agentId,
          srScrapeId = wrapper.scrapeId,
          srValidResponse = true,
          srStatusCode = 200,
          srContentType = "this-is-not-a-valid-content-type!!!",
          srContentAsText = "metric_value 1.0",
          srUrl = "http://localhost:$PROXY_HTTP_PORT/metrics",
        )
        proxy.scrapeRequestManager.assignScrapeResults(results) { true }
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.OK
      response.updateMsg shouldBe "success"
      response.contentType shouldBe ContentType.Text.Plain.withCharset(Charsets.UTF_8)
    }

    // The proxy served whatever Content-Type the target sent from its own origin, so a compromised target (or an agent
    // limited to its own paths) could return text/html with a script that ran on the proxy's origin in an operator's
    // browser, able to read every other path. Only the Prometheus exposition types pass through.
    "submitScrapeRequest should serve a non-exposition content type as text/plain" {
      for (served in ["text/html; charset=utf-8", "application/javascript", "image/svg+xml"]) {
        val response = submitWithContentType(served)

        withClue(served) {
          response.statusCode shouldBe HttpStatusCode.OK
          response.contentType shouldBe ContentType.Text.Plain.withCharset(Charsets.UTF_8)
        }
      }
    }

    // November #12: an unparseable content type was logged whole at WARN on every scrape, and one served as text/plain
    // whole at DEBUG; an agent could make either 4 MiB a scrape, with its CR/LF intact (November #16).
    "a huge agent content type should be logged cut and escaped, whether or not it parses" {
      for (contentType in [
        "bad\r\nforged" + "x".repeat(
          1 shl 20,
        ), "text/html; a=\"\r\nforged" + "x".repeat(1 shl 20),
      ]) {
        val messages =
          captureLogs<ScrapeDispatch>(Level.DEBUG) { submitWithContentType(contentType) }
            .map { it.formattedMessage }
            .filter { "content type" in it }

        withClue(contentType.take(16)) {
          val message = messages.single()
          message.length shouldBeLessThan 10_000
          message shouldContain "\\r\\nforged"
          message.none { it == '\r' || it == '\n' }.shouldBeTrue()
        }
      }
    }

    "submitScrapeRequest should keep the Prometheus exposition content types" {
      for (served in [
        "text/plain; version=0.0.4; charset=utf-8",
        "application/openmetrics-text; version=1.0.0; charset=utf-8",
        "application/vnd.google.protobuf; proto=io.prometheus.client.MetricFamily; encoding=delimited",
      ]) {
        withClue(served) { submitWithContentType(served).contentType shouldBe ContentType.parse(served) }
      }
    }

    // An exposition type passed every parameter through, so an agent could make the scrape's Content-Type header
    // megabytes long, past what Prometheus and a reverse proxy take, or give it a parameter name with CR/LF in it,
    // which Ktor refused only as it wrote the header, answering 500. Only the exposition formats' own parameters are
    // kept, each with a short token for its value.
    "submitScrapeRequest should keep only an exposition type's own parameters, each with a short token value" {
      val served =
        mapOf(
          "text/plain; a=${"x".repeat(1 shl 20)}" to "text/plain",
          "text/plain; a\r\nb=1" to "text/plain",
          "text/plain; version=${"9".repeat(1000)}; charset=utf-8" to "text/plain; charset=utf-8",
          "text/plain; charset=\"utf-8\r\nX-Forged: 1\"" to "text/plain",
          "text/plain; version=0.0.4; version=1.0.0" to "text/plain; version=0.0.4",
          "TEXT/Plain; Version=0.0.4" to "text/plain; version=0.0.4",
          // The proxy's answer is always in UTF-8, which the formats are whatever a target's server says
          "text/plain; version=0.0.4; charset=ISO-8859-1" to "text/plain; version=0.0.4; charset=utf-8",
          "application/openmetrics-text; Charset=us-ascii" to "application/openmetrics-text; charset=utf-8",
          "text/plain; charset=no-such-charset" to "text/plain; charset=utf-8",
          "application/openmetrics-text; version=1.0.0; charset=utf-8; escaping=underscores; extra=1" to
            "application/openmetrics-text; version=1.0.0; charset=utf-8; escaping=underscores",
          // A value of MAX_PARAMETER_VALUE_LENGTH characters is kept, and one a character longer dropped.
          "text/plain; version=${"9".repeat(64)}" to "text/plain; version=${"9".repeat(64)}",
          "text/plain; version=${"9".repeat(65)}; charset=utf-8" to "text/plain; charset=utf-8",
        )

      served.forEach { (sent, expected) ->
        val contentType = submitWithContentType(sent).contentType

        withClue(sent.take(100)) {
          contentType shouldBe ContentType.parse(expected)
          contentType.toString() shouldBe expected.lowercase()
        }
      }
    }

    // An agent's status went out as it was sent, any 32-bit number: an interim 1xx, which desynchronizes the client's
    // connection, a 204 or 205 with the body after it, or a number that isn't an HTTP status at all.
    "submitScrapeRequest should answer 502 invalid_response for a status the proxy can't serve" {
      for (status in [-1, 0, 99, 100, 101, 103, 204, 205, 304, 600, 99_999]) {
        val response = submitResult(statusCode = status)

        withClue(status) {
          response.statusCode shouldBe HttpStatusCode.BadGateway
          response.updateMsg shouldBe ProxyFailure.INVALID_RESPONSE.label
          response.contentText shouldBe ""
          response.failureReason shouldContain "$status"
          response.url shouldBe "http://target/metrics"
        }
      }
    }

    "submitScrapeRequest should pass a target's other statuses through" {
      for ((status, body) in [200 to "metric_value 1.0", 203 to "metric_value 1.0", 302 to "", 404 to "", 503 to ""]) {
        val response = submitResult(statusCode = status)

        withClue(status) {
          response.statusCode shouldBe HttpStatusCode.fromValue(status)
          response.contentText shouldBe body
        }
      }
    }

    // maxUnzippedContentSizeMBytes bounded only a gzipped body, so a plain one, up to gRPC's 4 MiB message limit,
    // passed any lower limit, including 0, which is to refuse all content.
    "submitScrapeRequest should hold a plain body to maxUnzippedContentSizeMBytes, in bytes" {
      val refused = submitResult(body = "a", args = ["-Dproxy.internal.maxUnzippedContentSizeMBytes=0"])
      val oneMiB = ["-Dproxy.internal.maxUnzippedContentSizeMBytes=1"]
      val atLimit = submitResult(body = "a".repeat(1 shl 20), args = oneMiB)
      // Half a MiB of characters, but a byte past a MiB of UTF-8.
      val pastLimit = submitResult(body = "é".repeat(1 shl 19) + "a", args = oneMiB)

      refused.statusCode shouldBe HttpStatusCode.PayloadTooLarge
      refused.updateMsg shouldBe "payload_too_large"
      refused.failureReason shouldContain "exceeds limit"
      refused.url shouldBe "http://target/metrics"
      atLimit.statusCode shouldBe HttpStatusCode.OK
      atLimit.byteCount shouldBe (1L shl 20)
      pastLimit.statusCode shouldBe HttpStatusCode.PayloadTooLarge
      pastLimit.updateMsg shouldBe "payload_too_large"
    }

    // Finding 10: a non-2xx upstream status must map to a label that reflects the cause, so operators
    // can tell a down target, a timeout, an oversized payload, and a truly unknown path apart -- instead
    // of every failure being labeled path_not_found.
    "Finding 10: upstreamErrorLabel maps status codes to distinct labels" {
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.NotFound) shouldBe "path_not_found"
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.RequestTimeout) shouldBe "upstream_timed_out"
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.GatewayTimeout) shouldBe "upstream_timed_out"
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.PayloadTooLarge) shouldBe "content_too_large"
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.InternalServerError) shouldBe "upstream_error"
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.BadGateway) shouldBe "upstream_error"
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.ServiceUnavailable) shouldBe "upstream_error"
    }

    // Labeling both legs "timed_out" collapsed them into one series even though they have opposite
    // remediations: fix the agent, or the link to it, versus raise the agent's scrape timeout / fix the
    // slow target.
    "upstreamErrorLabel should not reuse the proxy-side timed_out label for an upstream timeout" {
      val upstream = ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.RequestTimeout)

      upstream shouldNotBe ScrapeDispatch.PROXY_TIMEOUT_LABEL
      upstream shouldBe "upstream_timed_out"
      ScrapeDispatch.upstreamErrorLabel(HttpStatusCode.GatewayTimeout) shouldNotBe
        ScrapeDispatch.PROXY_TIMEOUT_LABEL
    }

    // Prometheus sends its scrape timeout in X-Prometheus-Scrape-Timeout-Seconds as a decimal number of seconds.
    "scrapeTimeoutFromHeader should parse whole and fractional seconds" {
      ScrapeHeaders.scrapeTimeoutFromHeader("10") shouldBe 10.seconds
      ScrapeHeaders.scrapeTimeoutFromHeader(" 2.5 ") shouldBe 2500.milliseconds
    }

    "scrapeTimeoutFromHeader should ignore a missing, malformed, or non-positive value" {
      [null, "", " ", "abc", "0", "-1", "NaN", "Infinity"].forEach { value ->
        ScrapeHeaders.scrapeTimeoutFromHeader(value) shouldBe null
      }
    }

    // How long the agent is told it may take, null for its own timeout, and how long the proxy waits for it, given what
    // the client sent.
    "ScrapeSpec.forClient should set a scrape's waits by its client's timeout, and the kind of path" {
      fun waitsOf(
        client: Duration?,
        isConsolidated: Boolean,
      ): Pair<Duration?, Duration?> =
        ScrapeSpec
          .forClient("metrics", "a=1", ScrapeHeaders(scrapeTimeout = client), isConsolidated, limit = 90.seconds)
          .let { it.headers.scrapeTimeout to it.timeout }

      // An exclusive path's agent has all of it, and the proxy waits a second longer, but never past its own limit
      waitsOf(10.seconds, isConsolidated = false) shouldBe (10.seconds to 11.seconds)
      waitsOf(1.seconds, isConsolidated = false) shouldBe (1.seconds to 2.seconds)
      waitsOf(120.seconds, isConsolidated = false) shouldBe (120.seconds to 90.seconds)

      // A consolidated path's leaves time for the merged answer
      waitsOf(10.seconds, isConsolidated = true) shouldBe (9.5.seconds to 9.75.seconds)
      waitsOf(1.seconds, isConsolidated = true) shouldBe (0.8.seconds to 0.9.seconds)
      waitsOf(120.seconds, isConsolidated = true) shouldBe (119.5.seconds to 90.seconds)

      [false, true].forEach { waitsOf(null, isConsolidated = it) shouldBe (null to 90.seconds) }
    }

    "ScrapeSpec.forClient should keep what the client asked for" {
      val headers = ScrapeHeaders(authorization = "Bearer t", accept = "text/plain", scrapeTimeout = 10.seconds)

      [false, true].forEach { isConsolidated ->
        ScrapeSpec.forClient("metrics", "a=1", headers, isConsolidated, limit = 90.seconds).apply {
          path shouldBe "metrics"
          queryParams shouldBe "a=1"
          this.headers.copy(scrapeTimeout = 10.seconds) shouldBe headers
          origin shouldBe ScrapeOrigin.PROMETHEUS
        }
      }
    }

    "Finding 10: submitScrapeRequest labels a 500 upstream response upstream_error" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        val results = ScrapeResults(
          srAgentId = agentContext.agentId,
          srScrapeId = wrapper.scrapeId,
          srValidResponse = false,
          srStatusCode = 500,
          srContentType = "text/plain; charset=utf-8",
          srFailureReason = "Internal Server Error",
          srUrl = "http://localhost:$PROXY_HTTP_PORT/metrics",
        )
        proxy.scrapeRequestManager.assignScrapeResults(results) { true }
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.InternalServerError
      response.updateMsg shouldBe "upstream_error"
      response.failureReason shouldBe "Internal Server Error"
      response.contentText shouldBe ""
    }

    "submitScrapeRequest should return path_not_found for a 404 (unregistered path) status" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        val results = ScrapeResults(
          srAgentId = agentContext.agentId,
          srScrapeId = wrapper.scrapeId,
          srValidResponse = false,
          srStatusCode = 404,
          srContentType = "text/plain; charset=utf-8",
          srFailureReason = "Endpoint not found",
          srUrl = "http://localhost:$PROXY_HTTP_PORT/missing",
        )
        proxy.scrapeRequestManager.assignScrapeResults(results) { true }
      }

      val response = submitOne(agentContext, proxy, ScrapeSpec("metrics"))

      response.statusCode shouldBe HttpStatusCode.NotFound
      response.updateMsg shouldBe "path_not_found"
      response.failureReason shouldBe "Endpoint not found"
      response.contentText shouldBe ""
    }

    // ============== mergeResponseResults (consolidated status/contentType selection) ==============

    // One OK + one failure: the merged response is OK, takes the OK result's contentType, and merges
    // the bodies. This selection was previously only exercised by the Docker-gated consolidated test.
    "mergeResponseResults should prefer OK status and the OK result's contentType" {
      val okContentType = ContentType.Application.Json
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "unavailable",
          contentType = ContentType.Text.Plain.withCharset(Charsets.UTF_8),
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentType = okContentType,
          contentText = "metric_a 1.0",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeResponseResults(results)

      merged.statusCode shouldBe HttpStatusCode.OK
      merged.contentType shouldBe okContentType
      merged.contentText shouldContain "metric_a 1.0"
    }

    // No agent returns OK: the merged status is the first distinct status code (statusCodes[0]).
    "mergeResponseResults should return the first status code when no agent returns OK" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "unavailable",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.NotFound,
          updateMsg = "not_found",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeResponseResults(results)

      merged.statusCode shouldBe HttpStatusCode.ServiceUnavailable
    }

    // No agent returns OK: the contentType falls back to the first distinct contentType (contentTypes[0]).
    "mergeResponseResults should fall back to the first contentType when no agent returns OK" {
      val firstContentType = ContentType.Application.Json
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "unavailable",
          contentType = firstContentType,
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.NotFound,
          updateMsg = "not_found",
          contentType = ContentType.Text.Plain.withCharset(Charsets.UTF_8),
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeResponseResults(results)

      merged.contentType shouldBe firstContentType
    }

    // December 16 review #4: the merge joined every agent's body whatever its format, and served the mix as the first
    // OK agent's, so a consolidated path whose agents answered in OpenMetrics and in the text format served a body that
    // Prometheus's parser for either format refuses, and the path's every series went stale. Only the bodies in the
    // format served are merged.
    "mergeResponseResults should merge only the bodies in the format it serves" {
      val merged =
        ScrapeDispatch.mergeResponseResults(
          [
            ok(openMetrics, "a_total 1\n# EOF"),
            ok(ContentType.Text.Plain.withParameter("version", "0.0.4"), "# TYPE b untyped\nb 2"),
            ok(openMetrics.withParameter("charset", "utf-8"), "c_total 3\n# EOF"),
          ],
        )

      merged.statusCode shouldBe HttpStatusCode.OK
      merged.contentType shouldBe openMetrics
      merged.contentText shouldBe "a_total 1\nc_total 3\n# EOF"
      merged.updateMsgs shouldBe List(3) { "success" }
    }

    // An agent whose body holds nothing, from an empty registry or a filter that dropped every family, decided the
    // format when it answered first, so the path was served as its empty body, and every other agent's series left out.
    // The first OK body that holds anything but whitespace and `# EOF` decides it.
    "mergeResponseResults should serve the format of the first OK body that holds anything" {
      val text = ContentType.Text.Plain.withParameter("version", "0.0.4")

      val afterEmptyText = ScrapeDispatch.mergeResponseResults([ok(text, ""), ok(openMetrics, "a_total 1\n# EOF")])
      val afterBareEof = ScrapeDispatch.mergeResponseResults([ok(openMetrics, "# EOF\n"), ok(text, "b 2")])
      val allEmpty = ScrapeDispatch.mergeResponseResults([ok(text, " "), ok(openMetrics, "# EOF")])

      (afterEmptyText.contentType to afterEmptyText.contentText) shouldBe (openMetrics to "a_total 1\n# EOF")
      (afterBareEof.contentType to afterBareEof.contentText) shouldBe (text to "b 2")
      // With nothing in any body, the first OK one's format is served, as before.
      allEmpty.contentType shouldBe text
    }

    // holdsAnything is asked of each body on every scrape, so it reads the body in place rather than trimming a copy of
    // it, and must still say what the trimmed copy would: whether anything but whitespace and a last # EOF line is
    // left.
    "holdsAnything should be whether a body holds more than whitespace and a last # EOF line" {
      fun holds(body: String) =
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = body,
          fetchDuration = 10.milliseconds,
        ).holdsAnything

      val bodies =
        [
          "" to false,
          " \n\t" to false,
          "# EOF" to false,
          "# EOF\n" to false,
          " \n# EOF \n" to false,
          "EOF" to true,
          "a 1" to true,
          "a 1\n# EOF\n" to true,
          "a 1# EOF" to true,
          // An indented # EOF is no end, so the merge keeps it.
          "  # EOF" to true,
          "# HELP a Jobs that read # EOF" to true,
          "# EOF\n# EOF" to true,
          "# EOF\na 1" to true,
          "\u00a0a\u00a0" to true,
        ]

      bodies.forEach { (body, expected) ->
        withClue(body) {
          holds(body) shouldBe expected
          // What the merge, which trims a copy and takes off a last line of # EOF alone, would leave.
          holds(body) shouldBe body.trimEnd().replace(Regex("(^|\n)# EOF$"), "").isNotBlank()
        }
      }
    }

    // ==================== Bug #13: Consolidated OpenMetrics EOF Handling Tests ====================

    // Bug #13: When consolidated paths have multiple agents returning OpenMetrics format,
    // each agent's response ends with "# EOF". Naively joining with "\n" produces
    // "# EOF" markers mid-stream, which is invalid OpenMetrics. mergeContentTexts()
    // strips intermediate "# EOF" markers and appends a single one at the end.

    "Bug #13: mergeContentTexts should strip intermediate EOF markers" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_b 2.0"
      // Should end with exactly one # EOF
      merged.trimEnd().endsWith("# EOF") shouldBe true
      // Should NOT have # EOF in the middle
      val eofCount = merged.split("# EOF").size - 1
      eofCount shouldBe 1
    }

    "Bug #13: mergeContentTexts should not add EOF when no results have it" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_b 2.0"
      merged shouldNotContain "# EOF"
    }

    "Bug #13: mergeContentTexts should return single result unchanged" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      // Single result should be returned as-is
      merged shouldBe "metric_a 1.0\n# EOF"
    }

    "Bug #13: mergeContentTexts should handle three agents with EOF" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_c 3.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_b 2.0"
      merged shouldContain "metric_c 3.0"
      val eofCount = merged.split("# EOF").size - 1
      eofCount shouldBe 1
      merged.trimEnd().endsWith("# EOF") shouldBe true
    }

    // ==================== Bug #4: Empty Content from Failed Agents ====================

    // Bug #4: mergeContentTexts included empty contentText from failed agents in the
    // join, producing extra newlines (e.g., "metric_a 1.0\n\n"). The fix filters out
    // results with empty contentText before merging.

    "Bug #4: mergeContentTexts should exclude empty content from failed agents" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "agent_disconnected",
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldBe "metric_a 1.0\n"
      merged shouldNotContain "\n\n"
    }

    "Bug #4: mergeContentTexts should handle multiple failed agents with one success" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "timed_out",
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "agent_disconnected",
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldBe "metric_b 2.0\n"
    }

    "Bug #4: mergeContentTexts should return empty string when all agents fail" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "timed_out",
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "agent_disconnected",
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldBe ""
    }

    "Bug #4: mergeContentTexts should not add blank lines from empty failed agents" {
      // Without the fix, the empty string from the failed agent would be joined in,
      // producing three consecutive newlines between the two metrics.
      // With the fix, the empty result is filtered out first.
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "agent_disconnected",
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_c 3.0\n",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_c 3.0"
      // The empty agent should not produce a blank line between the two metrics.
      // Without the fix this would be "metric_a 1.0\n\n\nmetric_c 3.0\n" (three newlines).
      // With the fix it's "metric_a 1.0\nmetric_c 3.0": each result is trimmed, then joined by one newline.
      merged shouldNotContain "\n\n\n"
    }

    "Bug #4: mergeContentTexts should handle failed agents with EOF results" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "agent_disconnected",
          contentText = "",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_c 3.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_c 3.0"
      val eofCount = merged.split("# EOF").size - 1
      eofCount shouldBe 1
      merged.trimEnd().endsWith("# EOF") shouldBe true
    }

    "Bug #13: mergeContentTexts should handle mixed EOF and non-EOF results" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_b 2.0"
      // If any result had EOF, the merged result should end with EOF
      val eofCount = merged.split("# EOF").size - 1
      eofCount shouldBe 1
      merged.trimEnd().endsWith("# EOF") shouldBe true
    }

    // Only a line that is "# EOF" alone ends an OpenMetrics body. A text-format body whose last line only ended in it,
    // as a HELP text can, lost that text to the merge, which then ended the text-format body with an "# EOF".
    "mergeContentTexts should keep a last line that only ends in # EOF" {
      val text = ContentType.Text.Plain
      val results = [ok(text, "metric_a 1.0\n# HELP metric_b Jobs that read # EOF\n"), ok(text, "metric_c 2.0\n")]

      ScrapeDispatch.mergeContentTexts(results) shouldBe
        "metric_a 1.0\n# HELP metric_b Jobs that read # EOF\nmetric_c 2.0"
    }

    // An OpenMetrics body's "# EOF" line ends it after a CRLF as after a LF.
    "mergeContentTexts should strip an # EOF line that follows a CRLF" {
      val results = [ok(openMetrics, "metric_a 1.0\r\n# EOF\r\n"), ok(openMetrics, "metric_b 2.0\n# EOF\n")]

      ScrapeDispatch.mergeContentTexts(results) shouldBe "metric_a 1.0\nmetric_b 2.0\n# EOF"
    }

    // ==================== Bug #14: Trailing Whitespace Inconsistency in mergeContentTexts ====================

    // Bug #14: When merging content from multiple agents, lines ending with "# EOF" had
    // trailing whitespace stripped (via trimEnd()), but lines without "# EOF" preserved
    // the raw text including trailing newlines. When joined with "\n", this produced
    // double-newlines in the merged output — e.g., "metric1\nmetric2\n\n# EOF".
    // The fix uses `trimmed` instead of `text` for the non-EOF branch.

    "Bug #14: mergeContentTexts should not produce double newlines with trailing whitespace" {
      // Agent1 has EOF with trailing newline; Agent2 has trailing newline but no EOF
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      // Before the fix: "metric_a 1.0\nmetric_b 2.0\n\n# EOF" (double newline)
      // After the fix:  "metric_a 1.0\nmetric_b 2.0\n# EOF" (single newline)
      merged shouldNotContain "\n\n"
      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_b 2.0"
      merged.trimEnd().endsWith("# EOF") shouldBe true
    }

    "Bug #14: mergeContentTexts should trim trailing whitespace from non-EOF results" {
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      // Both results have trailing newlines; they should be trimmed before joining
      merged shouldBe "metric_a 1.0\nmetric_b 2.0"
      merged shouldNotContain "\n\n"
    }

    "Bug #14: mergeContentTexts should handle mixed trailing whitespace with EOF" {
      // Three agents: two with trailing newlines + EOF, one without EOF but with trailing whitespace
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0  \n  ",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_c 3.0\n# EOF\n",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      merged shouldContain "metric_a 1.0"
      merged shouldContain "metric_b 2.0"
      merged shouldContain "metric_c 3.0"
      merged shouldNotContain "\n\n"
      val eofCount = merged.split("# EOF").size - 1
      eofCount shouldBe 1
    }

    "Bug #14: mergeContentTexts should produce clean output with no trailing whitespace per entry" {
      // Verify that each entry's trailing whitespace is stripped before joining,
      // regardless of whether the entry has EOF
      val results = [
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_a 1.0\n# EOF\n\n",
          fetchDuration = 10.milliseconds,
        ),
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.OK,
          updateMsg = "success",
          contentText = "metric_b 2.0\n\n\n",
          fetchDuration = 10.milliseconds,
        ),
      ]

      val merged = ScrapeDispatch.mergeContentTexts(results)

      // Both entries have multiple trailing newlines that should be trimmed
      merged shouldBe "metric_a 1.0\nmetric_b 2.0\n# EOF"
    }

    // An agent whose registry is empty, or whose metric filter dropped every family, answers OpenMetrics with "# EOF"
    // alone. Its body was empty once the marker was stripped, and joining it left a blank line, which OpenMetrics
    // forbids, so Prometheus refused the whole consolidated scrape. A body of whitespace alone did the same.
    "mergeContentTexts should leave no blank line for an agent that answered only # EOF, or only whitespace" {
      fun merged(vararg bodies: String) =
        ScrapeDispatch.mergeContentTexts(
          bodies.map {
            ScrapeRequestResponse(
              statusCode = HttpStatusCode.OK,
              updateMsg = "success",
              contentText = it,
              fetchDuration = 10.milliseconds,
            )
          },
        )

      merged("metric_a 1.0\n# EOF\n", "# EOF\n") shouldBe "metric_a 1.0\n# EOF"
      merged("# EOF\n", "metric_b 2.0\n# EOF\n") shouldBe "metric_b 2.0\n# EOF"
      merged("# EOF\n", "# EOF\n") shouldBe "# EOF"
      merged("metric_a 1.0\n", " \n") shouldBe "metric_a 1.0"
      merged(" \n", "\n") shouldBe ""
    }

    // Only a target that ignores the text it was asked for answers a consolidated path in protobuf. The delimited
    // format is one family after another, so two bodies end to end are one, and neither agent's series are lost.
    "mergeResponseResults should join protobuf bodies end to end, and pass a single one on as it is" {
      val single = okBinary(1, 2)

      val results = [okBinary(1, 2), okBinary(), ok(openMetrics, "a 1"), okBinary(-1)]

      val joined = ScrapeDispatch.mergeResponseResults(results)

      joined.contentType shouldBe protobuf
      joined.binary?.bytes?.toList() shouldBe [1, 2, -1]
      joined.contentText shouldBe ""
      ScrapeDispatch.mergeResponseResults([single]).binary shouldBe single.binary
      ScrapeDispatch.mergeResponseResults([ok(openMetrics, "a 1")]).binary shouldBe null
    }

    "a protobuf body should hold something unless it's empty, so an empty one doesn't decide the format" {
      okBinary(0).holdsAnything shouldBe true
      okBinary().holdsAnything shouldBe false
      ScrapeDispatch.mergeResponseResults([okBinary(), ok(openMetrics, "a_total 1\n# EOF")]).apply {
        contentType shouldBe openMetrics
        contentText shouldBe "a_total 1\n# EOF"
        binary shouldBe null
      }
    }

    // ==================== submitScrapeRequests Tests ====================

    // One agent left on a consolidated path changes nothing: see submitScrapeRequests' KDoc for why.
    "submitScrapeRequests should say it can carry protobuf for an exclusive path, and not for a consolidated one" {
      suspend fun carried(
        isConsolidated: Boolean,
        agents: Int,
      ): List<Boolean> {
        val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
        val contexts = List(agents) { AgentContext("remote-$it") }
        val info = ProxyPathManager.AgentContextInfo(isConsolidated = isConsolidated, agentContexts = contexts)
        val requests = contexts.map { answerOne(proxy, it) }
        submitAll(info, proxy, ScrapeSpec("metrics"))
        return requests.awaitAll().map { it.protobuf }
      }

      carried(isConsolidated = false, agents = 1) shouldBe [true]
      carried(isConsolidated = true, agents = 1) shouldBe [false]
      carried(isConsolidated = true, agents = 2) shouldBe [false, false]
    }

    // The scrape route zips the responses with the path's agents to record each agent's outcome, so they must come back
    // in the agents' order, not in the order the agents answered.
    "submitScrapeRequests should answer in the agents' order, whichever agent answers first" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val first = AgentContext("first-remote")
      val second = AgentContext("second-remote")
      val info = ProxyPathManager.AgentContextInfo(isConsolidated = true, agentContexts = [first, second])
      val secondAnswered = CompletableDeferred<Unit>()

      launch {
        val wrapper = first.readScrapeRequest()!!
        secondAnswered.await()
        proxy.scrapeRequestManager.assignScrapeResults(plainResults(first, wrapper, "first_metric 1")) { true }
      }
      launch {
        val wrapper = second.readScrapeRequest()!!
        proxy.scrapeRequestManager.assignScrapeResults(plainResults(second, wrapper, "second_metric 2")) { true }
        secondAnswered.complete(Unit)
      }

      val responses = submitAll(info, proxy, ScrapeSpec("metrics"))

      responses.map { it.contentText } shouldBe ["first_metric 1", "second_metric 2"]
    }

    // The merge leaves out a body in another format than the one it serves, so the path's series from that agent go
    // missing while its part of the scrape counts as a success: the proxy warns of it, naming the agent and its format,
    // at most once a minute for the path.
    "a scrape whose agents answer in more than one format should warn of the bodies left out, once a minute" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val first = AgentContext("first-remote")
      val second = AgentContext("second-remote")
      val info = ProxyPathManager.AgentContextInfo(isConsolidated = true, agentContexts = [first, second])

      val warnings =
        captureLogs<ScrapeDispatch>(Level.WARN) {
          repeat(2) {
            answerTyped(proxy, first, "application/openmetrics-text; version=1.0.0", "a_total 1\n# EOF")
            answerTyped(proxy, second, "text/plain; version=0.0.4", "b 2")
            submitAll(info, proxy, ScrapeSpec("metrics"))
              .map { it.updateMsg } shouldBe ["success", "success"]
          }
        }.map { it.formattedMessage }

      warnings.size shouldBe 1
      warnings.single().apply {
        this shouldContain "/metrics"
        this shouldContain "agentId ${second.agentId} (Unassigned, text/plain)"
        this shouldContain "application/openmetrics-text"
        this shouldNotContain first.agentId
      }
    }

    // A body that holds nothing but `# EOF`, from an empty registry, loses no series when it's left out, so it's no
    // cause for a warning, in whichever format it came.
    "a scrape whose body in another format holds nothing should not warn" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val first = AgentContext("first-remote")
      val second = AgentContext("second-remote")
      val info = ProxyPathManager.AgentContextInfo(isConsolidated = true, agentContexts = [first, second])

      val warnings =
        captureLogs<ScrapeDispatch>(Level.WARN) {
          answerTyped(proxy, first, "text/plain; version=0.0.4", "b 2")
          answerTyped(proxy, second, "application/openmetrics-text; version=1.0.0", "# EOF\n")
          submitAll(info, proxy, ScrapeSpec("metrics")).map { it.updateMsg } shouldBe ["success", "success"]
        }

      warnings.shouldBeEmpty()
    }

    // A target's web page or JSON, answered with a 200, was joined to the other agents' metrics as text, or, when it
    // came first, served in place of them, so Prometheus could parse none of it, and every agent's series were lost. It
    // fails its agent's part of the scrape instead.
    "a page one agent's target answers with should be left out of the path's metrics, and its agent named" {
      val text = "text/plain; version=0.0.4"
      val metrics = "# TYPE a_total counter\na_total 1"
      val pages =
        [
          "text/html; charset=utf-8" to "<!DOCTYPE html>\n<html><body>Sign in</body></html>",
          // PHP calls whatever a script prints text/html, JSON too.
          "text/html" to """{"error": "expired"}""",
          // A byte order mark, as IIS sends, and blank lines before the page
          "TEXT/HTML" to "\uFEFF\r\n  <html></html>",
          "application/xhtml+xml" to "<?xml version=\"1.0\"?><html/>",
          "text/xml" to "<status/>",
          "application/json" to """[{"up": 1}]""",
          "application/problem+json; charset=utf-8" to """{"status": 401}""",
        ]

      pages.forEach { page ->
        withClue(page) {
          // Last, and first, where the page decided the format too
          val last = scrapeShared(text to metrics, page)
          val first = scrapeShared(page, "$openMetrics" to "$metrics\n# EOF")

          last.outcomes shouldBe ["success", "invalid_response"]
          last.merged.statusCode shouldBe HttpStatusCode.OK
          last.merged.contentText shouldBe metrics
          last.warnings.single() shouldContain "agentId ${last.agents[1].agentId} (Unassigned)"
          last.warnings.single() shouldContain page.first.substringBefore(';')

          first.outcomes shouldBe ["invalid_response", "success"]
          first.merged.contentType shouldBe openMetrics
          first.merged.contentText shouldBe "$metrics\n# EOF"
          first.warnings.single() shouldContain "agentId ${first.agents[0].agentId} (Unassigned)"
          first.warnings.single() shouldNotContain first.agents[1].agentId
        }
      }
    }

    // A hand-written exporter in PHP sends its metrics as text/html, PHP's default, and Prometheus takes them as text.
    "metrics a target calls a page should still be merged" {
      ["text/html; charset=UTF-8", "application/json", "text/xml"].forEach { type ->
        withClue(type) {
          val scrape = scrapeShared(type to "\n# HELP a_total Help <b>\na_total 1\n", "text/plain" to "b 2\n")

          scrape.merged.contentText shouldBe "\n# HELP a_total Help <b>\na_total 1\nb 2"
          scrape.outcomes shouldBe ["success", "success"]
          scrape.warnings.shouldBeEmpty()
        }
      }
    }

    // OpenMetrics ends with a # EOF line so that a reader can tell a body that was cut short, but the merge ended the
    // path's body with one if any agent's had it, so a cut body passed for whole, and Prometheus stored the number it
    // was cut in.
    "an OpenMetrics body without its # EOF line should be left out of the path's metrics, and its agent named" {
      val whole = "b_total 1\n# EOF\n"

      ["a_total 98", "a_total 98765\n# EO", "a_total 98765\n", "# HELP a Reads # EOF", ""].forEach { cut ->
        withClue(cut) {
          val scrape = scrapeShared("$openMetrics" to cut, "$openMetrics" to whole)

          scrape.outcomes shouldBe ["invalid_response", "success"]
          scrape.merged.statusCode shouldBe HttpStatusCode.OK
          scrape.merged.contentText shouldBe whole
          scrape.responses[0].failureReason shouldContain "# EOF"
          scrape.warnings.single() shouldContain "agentId ${scrape.agents[0].agentId} (Unassigned)"
          scrape.warnings.single() shouldContain "# EOF"
        }
      }
    }

    // What follows the line differs from target to target: nothing, a line feed, a CRLF, or blank lines.
    "an OpenMetrics body should be whole whatever blank space follows its # EOF line" {
      ["# EOF", "# EOF\n", "# EOF\r\n", "# EOF \t\n\n"].forEach { end ->
        withClue(end) {
          val scrape = scrapeShared("$openMetrics" to "a_total 1\r\n$end", "$openMetrics" to "b_total 2\n$end")

          scrape.merged.contentText shouldBe "a_total 1\nb_total 2\n# EOF"
          scrape.warnings.shouldBeEmpty()
        }
      }
    }

    // Such a target answers so every time, and any client of the port can scrape the path in a loop.
    "an answer left out of the path's metrics should be warned of once a minute for each agent" {
      val scrape = scrapeShared("text/html" to "<html></html>", "$openMetrics" to "a_total 98", times = 3)

      scrape.outcomes shouldBe ["invalid_response", "invalid_response"]
      scrape.warnings.size shouldBe 2
      scrape.agents.forEach { agent ->
        scrape.warnings.count { "agentId ${agent.agentId} (Unassigned)" in it } shouldBe 1
      }
    }

    // An empty 200 would give `up` 1 with no metrics.
    "a consolidated scrape with no body it can use should fail" {
      val page = "text/html" to "<html></html>"
      val cut = "$openMetrics" to "a_total 98"

      [[page, page], [cut, cut], [page, cut]].forEach { answers ->
        withClue(answers) {
          val scrape = scrapeShared(*answers.toTypedArray())

          scrape.merged.statusCode shouldBe HttpStatusCode.BadGateway
          scrape.merged.contentText shouldBe ""
          scrape.warnings.size shouldBe 2
        }
      }
    }

    // With one agent, Prometheus gets what the target sent, and refuses a page or a cut body itself.
    "a path's only agent should have its body passed on as it is, a page or a cut one too" {
      ["text/html" to "<html></html>", "$openMetrics" to "a_total 98"].forEach { (type, body) ->
        [true, false].forEach { isConsolidated ->
          withClue("$type, consolidated $isConsolidated") {
            val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
            val agent = AgentContext("remote")
            val info =
              ProxyPathManager.AgentContextInfo(isConsolidated = isConsolidated, agentContexts = [agent])

            val warnings =
              mergeWarnings {
                answerTyped(proxy, agent, type, body)
                val merged = ScrapeDispatch.mergeResponseResults(submitAll(info, proxy, ScrapeSpec("metrics")))

                merged.statusCode shouldBe HttpStatusCode.OK
                merged.updateMsgs shouldBe ["success"]
                merged.contentText shouldBe body
              }

            warnings.shouldBeEmpty()
          }
        }
      }
    }

    // The dashboard's scrape-now submits through here, and must leave no trace in what the proxy reports: only the
    // scrape route records a scrape, around this call. So with debug and the dashboard both on, a scrape submitted here
    // writes no /debug line, scrape record, or event, and touches no metric.
    "submitScrapeRequests should record nothing the proxy reports" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val options = spyk(proxy.options)
      every { options.debugEnabled } returns true
      every { options.dashboardEnabled } returns true
      every { proxy.options } returns options
      val bus = mockk<ProxyEventBus>(relaxed = true)
      every { proxy.eventBus } returns bus
      val agentContext = AgentContext("test-remote")
      val info = ProxyPathManager.AgentContextInfo(isConsolidated = false, agentContexts = [agentContext])

      launch {
        val wrapper = agentContext.readScrapeRequest()!!
        proxy.scrapeRequestManager.assignScrapeResults(plainResults(agentContext, wrapper, "metric_value 1.0")) { true }
      }

      val responses = submitAll(info, proxy, ScrapeSpec("metrics"))

      responses.single().updateMsg shouldBe "success"
      verify(exactly = 0) { proxy.logActivity(any()) }
      verify(exactly = 0) { proxy.recordScrape(any()) }
      verify(exactly = 0) { proxy.metrics(any<ProxyMetrics.() -> Unit>()) }
      verify(exactly = 0) { bus.emit(any()) }
    }

    // What a scrape asks for reaches the agent as it was given. So does who asked for it, which the agent leaves out of
    // the scrape metrics it reports to Prometheus when it was the dashboard: false for Prometheus's scrapes, the
    // default and what a proxy predating the field sends, and true for the dashboard's.
    "a scrape request should carry the scrape's query, headers, and origin to the agent" {
      val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
      val agentContext = AgentContext("test-remote")
      val headers = ScrapeHeaders(accept = "text/plain", scrapeTimeout = 2.seconds)
      val origins = [ScrapeOrigin.PROMETHEUS, ScrapeOrigin.DASHBOARD]
      val sent =
        async {
          origins.map {
            val wrapper = agentContext.readScrapeRequest()!!
            proxy.scrapeRequestManager.assignScrapeResults(plainResults(agentContext, wrapper, "metric 1")) { true }
            wrapper.scrapeRequest
          }
        }

      origins.forEach { origin ->
        submitOne(agentContext, proxy, ScrapeSpec("metrics", "a=1", headers, origin = origin))
          .updateMsg shouldBe "success"
      }

      sent.await().apply {
        map { "${it.path}?${it.encodedQueryParams} ${it.accept}" } shouldBe List(2) { "metrics?a=1 text/plain" }
        map { it.scrapeTimeoutMillis } shouldBe [2_000L, 2_000L]
        map { it.dashboardScrape } shouldBe [false, true]
      }
    }

    // ==================== Forward spans ====================

    // Each agent of a consolidated path gets a forward span of its own under the scrape's, and its request carries that
    // span's trace, so the agent's fetch joins the span of its own request.
    "each agent of a consolidated path should get a forward span under the scrape's, carried in its own request" {
      val spans = CopyOnWriteArrayList<MutableSpan>()
      collectingScrapeTracing(spans).use { tracing ->
        val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
        every { proxy.tracing } returns tracing
        val agents = [AgentContext("first-remote"), AgentContext("second-remote")]
        val info = ProxyPathManager.AgentContextInfo(isConsolidated = true, agentContexts = agents)
        val sent = agents.map { agent -> answerOne(proxy, agent) }
        val scrape = tracing.newTrace(SCRAPE_SPAN)

        submitAll(info, proxy, ScrapeSpec("metrics", trace = scrape.context()))
          .map { it.updateMsg } shouldBe ["success", "success"]

        val forwards = spans.filter { it.name() == FORWARD_SPAN }
        forwards.map { it.traceId() to it.parentId() } shouldBe
          List(2) { scrape.context().traceIdString() to scrape.context().spanIdString() }
        forwards.map { it.tag("agentId") } shouldContainExactlyInAnyOrder agents.map { it.agentId }
        sent.awaitAll().zip(agents).forEach { (request, agent) ->
          val fetch = tracing.joined(request.traceContextMap, FETCH_SPAN).also { it.abandon() }
          fetch.context().parentIdString() shouldBe forwards.single { it.tag("agentId") == agent.agentId }.id()
        }
      }
    }

    // A failed forward is tagged with how it failed, as the scrape counters label it, and as an error, which Zipkin
    // shows in red.
    "a forward span should end as an error tagged with its failure: timed out, or the agent gone" {
      val spans = CopyOnWriteArrayList<MutableSpan>()
      collectingScrapeTracing(spans).use { tracing ->
        val proxy = createSpyProxyForSubmit()
        every { proxy.tracing } returns tracing
        val silent = AgentContext("silent-remote")
        val gone = AgentContext("gone-remote").apply { invalidate() }
        val trace = tracing.newTrace(SCRAPE_SPAN).context()

        [silent, gone].forEach { agent ->
          submitOne(
            agent,
            proxy,
            ScrapeSpec("metrics", timeout = 200.milliseconds, trace = trace),
          )
        }

        spans.map { it.tags().filterKeys { key -> key != "agentId" && key != "agentName" } } shouldBe
          [ScrapeDispatch.PROXY_TIMEOUT_LABEL, ProxyFailure.AGENT_DISCONNECTED.label].map { label ->
            mapOf("outcome" to label, "http.status_code" to "503", "error" to label)
          }
      }
    }

    // A dashboard's scrape-now has no trace, so it records no span, and its request carries no trace to the agent.
    "a scrape that isn't traced should have no forward span, and send no trace to the agent" {
      val spans = CopyOnWriteArrayList<MutableSpan>()
      collectingScrapeTracing(spans).use { tracing ->
        val proxy = createSpyProxyForSubmit(timeoutSecs = 30)
        every { proxy.tracing } returns tracing
        val agent = AgentContext("test-remote")
        val sent = answerOne(proxy, agent)

        submitOne(agent, proxy, ScrapeSpec("metrics", origin = ScrapeOrigin.DASHBOARD))
          .updateMsg shouldBe "success"

        sent.await().traceContextMap.shouldBeEmpty()
        spans.shouldBeEmpty()
      }
    }

    // The agent's name is its own to report, so its forward span shows it cut and escaped, as a log line does: a line
    // break in it can't split what Zipkin shows.
    "a forward span should show the agent's name cut and escaped" {
      val spans = CopyOnWriteArrayList<MutableSpan>()
      collectingScrapeTracing(spans).use { tracing ->
        val proxy = createSpyProxyForSubmit()
        every { proxy.tracing } returns tracing
        val name = "evil\nname-" + "x".repeat(100)
        val agent = AgentContext("test-remote").apply { assignProperties(registerAgentRequest { agentName = name }) }
        val trace = tracing.newTrace(SCRAPE_SPAN).context()

        submitOne(
          agent,
          proxy,
          ScrapeSpec("metrics", timeout = 50.milliseconds, trace = trace),
        )

        spans.single().apply {
          tag("agentName") shouldBe shownValue(name)
          tag("agentName").orEmpty() shouldNotContain "\n"
          tag("agentName").orEmpty() shouldStartWith "evil\\nname-"
          tag("agentId") shouldBe agent.agentId
        }
      }
    }

    // The Authorization header is forwarded to the agent, so over a gRPC connection without TLS the proxy says that
    // credentials may be exposed in transit: once, not on every scrape.
    "an Authorization header forwarded without TLS should be warned about once" {
      val proxy = createSpyProxyForSubmit()
      val agentContext = AgentContext("test-remote")
      agentContext.invalidate()
      val field = ScrapeDispatch::class.java.getDeclaredField("authHeaderWithoutTlsWarned")
      field.isAccessible = true
      val warned = field.get(ScrapeDispatch) as AtomicBoolean
      warned.store(false)

      val warnings =
        captureLogs<ScrapeDispatch>(Level.WARN) {
          repeat(2) {
            val headers = ScrapeHeaders(authorization = "Bearer token")
            submitOne(agentContext, proxy, ScrapeSpec("metrics", headers = headers))
              .updateMsg shouldBe "agent_disconnected"
          }
        }.map { it.formattedMessage }
          .filter { "non-TLS" in it }

      warnings.size shouldBe 1
      warned.store(false)
    }

    // A status the proxy can't serve, a content type that doesn't parse, and a body past maxUnzippedContentSizeMBytes
    // each logged a WARN, or for the body an ERROR, on every scrape: a target answering so repeats it every scrape
    // interval, and any client of the scrape port can scrape its path in a loop. Each kind of line is a WARN once a
    // minute for each path, the repeats at DEBUG (December 16 review, #9).
    "a result the proxy can't serve as sent should be warned of once a minute for each kind and path" {
      val proxy =
        createSpyProxyForSubmit(timeoutSecs = 30, args = ["-Dproxy.internal.maxUnzippedContentSizeMBytes=1"])
      val agentContext = AgentContext("test-remote")
      val tooLarge = "a".repeat((1 shl 20) + 1)

      // Scrapes [path], its agent answering with [status], [contentType], and [body], and returns the outcome's label.
      suspend fun scrape(
        path: String,
        status: Int = 200,
        contentType: String = "text/plain; version=0.0.4",
        body: String = "metric 1",
      ): String =
        coroutineScope {
          launch {
            val wrapper = agentContext.readScrapeRequest()!!
            proxy.scrapeRequestManager.assignScrapeResults(
              ScrapeResults(
                srAgentId = agentContext.agentId,
                srScrapeId = wrapper.scrapeId,
                srValidResponse = true,
                srStatusCode = status,
                srContentType = contentType,
                srContentAsText = body,
              ),
            ) { true }
          }
          submitOne(agentContext, proxy, ScrapeSpec(path)).updateMsg
        }

      val outcomes = mutableListOf<String>()
      val events =
        captureLogs("io.prometheus.proxy", Level.DEBUG) {
          repeat(3) { outcomes += scrape("metrics", status = 204) }
          outcomes += scrape("other_metrics", status = 204)
          repeat(2) { outcomes += scrape("metrics", contentType = "this-is-not-a-valid-content-type!!!") }
          repeat(2) { outcomes += scrape("metrics", body = tooLarge) }
        }

      outcomes shouldBe
        List(4) { ProxyFailure.INVALID_RESPONSE.label } + List(2) { "success" } + List(2) { "payload_too_large" }
      events.levelsOf("which the proxy can't serve") shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG, Level.WARN]
      events.levelsOf("Error parsing content type") shouldBe [Level.WARN, Level.DEBUG]
      events.levelsOf("maxUnzippedContentSizeMBytes") shouldBe [Level.WARN, Level.DEBUG]
      events.filter { it.level == Level.ERROR }.shouldBeEmpty()
    }
  }
}
