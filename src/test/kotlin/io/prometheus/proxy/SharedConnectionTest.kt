@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import com.pambrose.common.dsl.GrpcDsl.channel
import com.pambrose.common.utils.TlsContext.Companion.PLAINTEXT_CONTEXT
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.stub.MetadataUtils
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.spyk
import io.prometheus.Proxy
import io.prometheus.agent.AgentTokenClientInterceptor
import io.prometheus.common.DefaultObjects.EMPTY_INSTANCE
import io.prometheus.common.GrpcConstants.META_AGENT_ID_KEY
import io.prometheus.common.proxyOptions
import io.prometheus.grpc.ProxyServiceGrpcKt.ProxyServiceCoroutineStub
import io.prometheus.grpc.RegisterAgentResponse
import io.prometheus.grpc.RegisterPathResponse
import io.prometheus.grpc.agentInfo
import io.prometheus.grpc.heartBeatRequest
import io.prometheus.grpc.pathNotice
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.grpc.registerPathRequest
import io.prometheus.grpc.scrapeResponse
import io.prometheus.proxy.AgentAuthManager.AuthEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// With the transport filter on, a connection to the agent port is one agent's. A reverse proxy or a service mesh can
// share one among agents, and keep it open once they have gone, so these call a real gRPC server over one channel as
// several agents, each with a launch ID and a token of its own.
class SharedConnectionTest : StringSpec() {
  init {
    "a second agent on a connection should be refused, told why, and leave the first as it was" {
      sharedConnection { proxy, channel ->
        val first = Caller(channel, "launch-1")
        val agentId = first.connect()
        first.register(agentId).valid.shouldBeTrue()

        val second = Caller(channel, "launch-2")
        second.connect() shouldBe agentId
        val refusal = second.register(agentId)

        refusal.valid.shouldBeFalse()
        refusal.reason shouldContain "transportFilterDisabled"
        // Shown whole by the Go and Rust agents, which cut a reason at 256 characters, and naming no other agent
        refusal.reason.length shouldBeLessThan 200
        refusal.reason shouldNotContain "launch-1"
        proxy.agentContextManager.getAgentContext(agentId).shouldNotBeNull().launchId shouldBe "launch-1"
        // The first may register again, as its reconnect does
        first.register(agentId).valid.shouldBeTrue()
      }
    }

    "another identity's calls on a connection should read, answer, and change nothing of its agent's" {
      sharedConnection { proxy, channel ->
        val holder = Caller(channel, "launch-1", TOKEN_A)
        val agentId = holder.connect()
        holder.register(agentId).valid.shouldBeTrue()
        holder.registerPath(agentId, "metrics").valid.shouldBeTrue()
        val context = proxy.agentContextManager.getAgentContext(agentId).shouldNotBeNull()

        val other = Caller(channel, "launch-1", TOKEN_B)
        other.register(agentId).valid.shouldBeFalse()
        other.registerPath(agentId, "other_metrics").valid.shouldBeFalse()
        other.heartBeat(agentId).shouldBeFalse()
        coroutineScope {
          val read = other.requests(this, agentId)
          read.ended.await().code shouldBe Status.Code.NOT_FOUND
        }

        val scrape = proxy.scrape(context, "metrics")
        delay(100.milliseconds)
        other.answer(agentId, scrape.scrapeId, "forged 1\n")
        scrape.scrapeResults.shouldBeNull()
        // Nor does it keep the agent from being evicted
        context.inactivityDuration shouldBeGreaterThan 100.milliseconds
        holder.answer(agentId, scrape.scrapeId, "genuine 1\n")
        scrape.scrapeResults.shouldNotBeNull().srContentAsText shouldBe "genuine 1\n"
      }
    }

    "a caller that reads a connection's requests before its agent registers should never read that agent's" {
      sharedConnection { proxy, channel ->
        coroutineScope {
          val early = Caller(channel, "launch-1", TOKEN_A)
          val agentId = early.connect()
          val read = early.requests(this, agentId)
          eventually(5.seconds) { read.opened(proxy, agentId) }

          val agent = Caller(channel, "launch-2", TOKEN_B)
          agent.connect()
          agent.register(agentId).valid.shouldBeFalse()
          read.stop()
        }
      }
    }

    "an agent on a connection whose agent has left should get an ID of its own, and the paths the other had" {
      sharedConnection { proxy, channel ->
        coroutineScope {
          val first = Caller(channel, "launch-1")
          val firstId = first.connect()
          first.register(firstId)
          first.registerPath(firstId, "metrics").valid.shouldBeTrue()
          val read = first.requests(this, firstId)
          eventually(5.seconds) { read.opened(proxy, firstId) }
          read.stop()

          val second = Caller(channel, "launch-2")
          eventually(5.seconds) { second.connect() shouldNotBe firstId }
          val secondId = second.connect()
          proxy.agentContextManager.getAgentContext(firstId).shouldBeNull()
          proxy.pathManager.getAgentContextInfo("metrics").shouldBeNull()
          second.register(secondId).valid.shouldBeTrue()
          second.registerPath(secondId, "metrics").valid.shouldBeTrue()
          proxy.agentContextManager.agentContextSize shouldBe 1
        }
      }
    }

    "an agent whose connection's agent was evicted should get an ID of its own" {
      sharedConnection { proxy, channel ->
        val agent = Caller(channel, "launch-1")
        val evicted = agent.connect()
        agent.register(evicted).valid.shouldBeTrue()
        proxy.removeAgentContext(evicted, RemovalReason.EVICTION)

        val agentId = agent.connect()
        agentId shouldNotBe evicted
        agent.register(agentId).valid.shouldBeTrue()
        agent.registerPath(agentId, "metrics").valid.shouldBeTrue()
        proxy.agentContextManager.agentContextSize shouldBe 1
      }
    }

    // What it connected to is gone by then, so it's refused, and its next try has to get another
    "an agent that registers just as the connection's last one leaves, or is evicted, should get in at its next try" {
      sharedConnection { proxy, channel ->
        coroutineScope {
          val first = Caller(channel, "launch-1")
          val firstId = first.connect()
          first.register(firstId)
          val read = first.requests(this, firstId)
          eventually(5.seconds) { read.opened(proxy, firstId) }

          val second = Caller(channel, "launch-2")
          second.connect() shouldBe firstId
          read.stop()
          second.register(firstId).valid.shouldBeFalse()
          eventually(5.seconds) { second.connect() shouldNotBe firstId }

          val evicted = second.connect()
          proxy.removeAgentContext(evicted, RemovalReason.EVICTION)
          second.register(evicted).valid.shouldBeFalse()
          val secondId = second.connect()
          secondId shouldNotBe evicted
          second.register(secondId).valid.shouldBeTrue()
          proxy.agentContextManager.agentContextSize shouldBe 1
        }
      }
    }

    // Reconnected, with its older streams still open at the reverse proxy. An agent opens its streams once it has
    // registered its paths, so what the proxy has for it meanwhile has to wait for them.
    "an agent that registers again should have its older streams ended, and get everything on its newer ones" {
      sharedConnection { proxy, channel ->
        coroutineScope {
          val agent = Caller(channel, "launch-1")
          val agentId = agent.connect()
          agent.register(agentId)
          val older = agent.requests(this, agentId)
          val olderNotices = agent.notices(this, agentId)
          eventually(5.seconds) { older.opened(proxy, agentId) }
          val context = proxy.agentContextManager.getAgentContext(agentId).shouldNotBeNull()
          context.tellFree("opened")
          eventually(5.seconds) { olderNotices.received shouldContainExactly ["opened"] }

          agent.connect() shouldBe agentId
          agent.register(agentId).valid.shouldBeTrue()
          val paths = List(6) { "metrics_$it" }
          val scrapes = paths.map { proxy.scrape(context, it).scrapeId }
          paths.take(3).forEach { context.tellFree(it) }
          val newer = agent.requests(this, agentId)
          val newerNotices = agent.notices(this, agentId)
          eventually(5.seconds) { newer.received shouldContainExactly scrapes }
          eventually(5.seconds) { newerNotices.received shouldContainExactly paths.take(3) }
          paths.drop(3).forEach { context.tellFree(it) }
          eventually(5.seconds) { newerNotices.received shouldContainExactly paths }

          older.received.shouldBeEmpty()
          olderNotices.received shouldContainExactly ["opened"]
          [older, olderNotices].forEach { it.ended.await().code shouldBe Status.Code.CANCELLED }
          // Their end isn't the agent leaving
          agent.connect() shouldBe agentId
          newer.stop()
          newerNotices.stop()
        }
      }
    }
  }

  // One agent's calls over [channel], with [launch] and [token].
  private class Caller(
    channel: ManagedChannel,
    private val launch: String,
    token: String = TOKEN_A,
  ) {
    private val headers = AtomicReference<Metadata>()
    private val stub =
      ProxyServiceCoroutineStub(channel)
        .withInterceptors(MetadataUtils.newCaptureMetadataInterceptor(headers, AtomicReference()))
        .withInterceptors(AgentTokenClientInterceptor(token))

    // The ID the proxy gave the connection's agent, which an agent takes from the answer's header
    suspend fun connect(): String {
      stub.connectAgent(EMPTY_INSTANCE)
      return headers.get().get(META_AGENT_ID_KEY).shouldNotBeNull()
    }

    suspend fun register(agentId: String): RegisterAgentResponse =
      stub.registerAgent(
        registerAgentRequest {
          this.agentId = agentId
          launchId = launch
          agentName = "agent of $launch"
        },
      )

    suspend fun registerPath(
      agentId: String,
      path: String,
    ): RegisterPathResponse =
      stub.registerPath(
        registerPathRequest {
          this.agentId = agentId
          this.path = path
        },
      )

    suspend fun heartBeat(agentId: String): Boolean =
      stub.sendHeartBeat(heartBeatRequest { this.agentId = agentId }).valid

    suspend fun answer(
      agentId: String,
      scrapeId: Long,
      body: String,
    ) {
      stub.writeResponsesToProxy(
        flowOf(
          scrapeResponse {
            this.agentId = agentId
            this.scrapeId = scrapeId
            validResponse = true
            statusCode = 200
            contentAsText = body
          },
        ),
      )
    }

    fun requests(
      scope: CoroutineScope,
      agentId: String,
    ) = OpenStream(scope, stub.readRequestsFromProxy(agentInfo { this.agentId = agentId }).map { it.scrapeId })

    fun notices(
      scope: CoroutineScope,
      agentId: String,
    ) = OpenStream(scope, stub.readPathNoticesFromProxy(agentInfo { this.agentId = agentId }).map { it.path })
  }

  // An open stream, what it was sent, a request's scrape ID or a notice's path, and how it ended.
  private class OpenStream<T>(
    scope: CoroutineScope,
    messages: Flow<T>,
  ) {
    val received = CopyOnWriteArrayList<T>()
    val ended = CompletableDeferred<Status>()
    private val reading =
      scope.launch {
        val failure = runCatching { messages.collect { received += it } }.exceptionOrNull()
        ended.complete(if (failure == null) Status.OK else Status.fromThrowable(failure))
      }

    suspend fun stop() = reading.cancelAndJoin()
  }

  private suspend fun sharedConnection(block: suspend (Proxy, ManagedChannel) -> Unit) {
    val serverName = "shared-connection-${System.nanoTime()}"
    val proxy =
      spyk(Proxy(proxyOptions([]), inProcessServerName = "$serverName-unused", testMode = true)) {
        every { isStartingOrRunning } returns true
        every { agentAuthManager } returns
          AgentAuthManager.create([AuthEntry("team_a", TOKEN_A, ["*"]), AuthEntry("team_b", TOKEN_B, ["*"])], "")
      }
    val service = ProxyGrpcService(proxy, inProcessName = serverName)
    service.startAsync().awaitRunning()
    val channel = channel(tlsContext = PLAINTEXT_CONTEXT, inProcessServerName = serverName) {}
    try {
      withTimeout(20.seconds) { block(proxy, channel) }
    } finally {
      channel.shutdownNow()
      service.stopAsync().awaitTerminated()
    }
  }

  // Fails until the stream reads the agent's queue, by having it read a scrape
  private suspend fun OpenStream<Long>.opened(
    proxy: Proxy,
    agentId: String,
  ) {
    val context = proxy.agentContextManager.getAgentContext(agentId).shouldNotBeNull()
    val scrapeId = proxy.scrape(context, "opened").scrapeId
    eventually(1.seconds) { (scrapeId in received).shouldBeTrue() }
    received.clear()
  }

  companion object {
    private const val TOKEN_A = "token-a"
    private const val TOKEN_B = "token-b"

    // Queues a notice that [path] is free, as PathWaiters does
    private fun AgentContext.tellFree(path: String) = queuePathNotice(pathNotice { this.path = path }).shouldBeTrue()

    // Has the proxy scrape [path], which [context]'s agent serves
    private suspend fun Proxy.scrape(
      context: AgentContext,
      path: String,
    ): ScrapeRequestWrapper =
      ScrapeRequestWrapper(context, path, "", "", null, false).also {
        scrapeRequestManager.tryAddToScrapeRequestMap(it, maxInFlight = 100)
        context.writeScrapeRequest(it)
      }
  }
}
