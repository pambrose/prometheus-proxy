@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import ch.qos.logback.classic.Level
import com.google.common.util.concurrent.Service
import io.kotest.assertions.nondeterministic.continually
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.Agent
import io.prometheus.Proxy
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.captureLogs
import io.prometheus.common.TestPorts.PATH_TAKEOVER_HTTP_PORT
import io.prometheus.common.startAndAwaitReady
import io.prometheus.harness.HarnessConstants.FAST_RECONNECT_ARGS
import io.prometheus.harness.support.TestUtils.ownerOf
import io.prometheus.harness.support.TestUtils.startAgent
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.waitersOf
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.TestUtils.withTeardown
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.proxy.ProxyPathManager
import io.prometheus.proxy.RemovalReason
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO

// Two agents of different launches registering the same exclusive path, as a redeploy or a config deployed twice does.
// The second takes the path over. The proxy tells the first, which shows the path as taken over rather than registered,
// and takes it back once the second leaves, without reconnecting and without taking it from the second while it stays.
// path-takeover.conf sets a 60s retry, so taking the path back within seconds shows the proxy's notice did it.
class AgentPathTakeoverTest : StringSpec() {
  init {
    "a displaced agent should show the path taken over, and take it back once the other agent leaves" {
      withProxyAndTarget { serverName, client, targetUrl ->
        withServices { stopAfter ->
          val agentA = connectedAgent(stopAfter, serverName, "takeover-agent-a")
          val agentB = connectedAgent(stopAfter, serverName, "takeover-agent-b")
          agentA.pathManager.registerPath(SHARED_PATH, targetUrl)
          eventually(10.seconds) { ownerOf(SHARED_PATH) shouldBe agentA.agentId }

          agentB.pathManager.registerPath(SHARED_PATH, targetUrl)

          eventually(10.seconds) {
            agentA.pathManager.takenOverContexts.map { it.path } shouldBe [SHARED_PATH]
            agentA.pathManager.pathFailures.getValue(SHARED_PATH).reason.message shouldContain "takeover-agent-b"
          }
          agentA.pathManager.registeredPaths.shouldBeEmpty()
          // The first agent waits rather than taking the path back, so the two settle.
          continually(3.seconds) { ownerOf(SHARED_PATH) shouldBe agentB.agentId }

          agentB.stopSync(10.seconds)

          // The same agentId: the first agent took the path back on its connection, without reconnecting. The proxy
          // records the path before it answers, so the agent's side follows a moment later.
          eventually(5.seconds) {
            ownerOf(SHARED_PATH) shouldBe agentA.agentId
            agentA.pathManager.registeredPaths.map { it.path } shouldBe [SHARED_PATH]
            agentA.pathManager.takenOverContexts.shouldBeEmpty()
          }
          client.get("http://localhost:$PATH_TAKEOVER_HTTP_PORT/$SHARED_PATH").status shouldBe HttpStatusCode.OK
        }
      }
    }

    // An agent heartbeats only when idle, so one still scraped for its other paths would never hear a notice sent
    // with a heartbeat. Its own stream reaches it whatever it's doing.
    "a displaced agent busy with its other paths should still be told" {
      withProxyAndTarget { serverName, client, targetUrl ->
        withServices { stopAfter ->
          val agentA = connectedAgent(stopAfter, serverName, "takeover-agent-a")
          val agentB = connectedAgent(stopAfter, serverName, "takeover-agent-b")
          agentA.pathManager.registerPath(SHARED_PATH, targetUrl)
          agentA.pathManager.registerPath(OWN_PATH, targetUrl)
          eventually(10.seconds) { ownerOf(OWN_PATH) shouldBe agentA.agentId }

          coroutineScope {
            val scrapes =
              launch {
                while (isActive) {
                  client.get("http://localhost:$PATH_TAKEOVER_HTTP_PORT/$OWN_PATH")
                  delay(100.milliseconds)
                }
              }
            agentB.pathManager.registerPath(SHARED_PATH, targetUrl)

            eventually(10.seconds) {
              agentA.pathManager.takenOverContexts.map { it.path } shouldBe [SHARED_PATH]
            }
            scrapes.cancel()
          }
          agentA.pathManager.registeredPaths.map { it.path } shouldBe [OWN_PATH]
        }
      }
    }

    // A displaced agent left without paths is the one a reverse proxy's idle timeout cuts off, as nginx's default did
    // every minute. It forgot the takeover as it reconnected and registered its static path again the usual way,
    // taking it back from the agent holding it, which did the same at its own next reconnect.
    "a displaced agent should keep waiting across a reconnect, and take the path back once the other agent leaves" {
      withProxyAndTarget { serverName, _, targetUrl ->
        withServices { stopAfter ->
          val agentA = connectedAgent(stopAfter, serverName, "takeover-agent-a", STATIC_CONFIG_ARG, FAST_RECONNECT_ARGS)
          val agentB = connectedAgent(stopAfter, serverName, "takeover-agent-b")
          eventually(10.seconds) { ownerOf(SHARED_PATH) shouldBe agentA.agentId }
          agentB.pathManager.registerPath(SHARED_PATH, targetUrl)
          eventually(10.seconds) {
            agentA.pathManager.takenOverContexts.map { it.path } shouldBe [SHARED_PATH]
          }

          val firstAgentId = agentA.agentId
          proxy.shouldNotBeNull().removeAgentContext(firstAgentId, RemovalReason.TERMINATION)
          eventually(15.seconds) {
            agentA.agentId.shouldNotBeEmpty() shouldNotBe firstAgentId
            agentA.isConnectedToProxy.shouldBeTrue()
          }

          // Reconnected, the first agent still waits rather than taking the path from the second: its reclaim was
          // refused, which put its new connection on the proxy's waiting list for the path.
          eventually(5.seconds) { waitersOf(SHARED_PATH) shouldBe [agentA.agentId] }
          ownerOf(SHARED_PATH) shouldBe agentB.agentId
          agentA.pathManager.takenOverContexts.map { it.path } shouldBe [SHARED_PATH]

          agentB.stopSync(10.seconds)

          // Within seconds, though its retry interval is 60s: the waiting list told it the path was free.
          eventually(5.seconds) {
            ownerOf(SHARED_PATH) shouldBe agentA.agentId
            agentA.pathManager.registeredPaths.map { it.path } shouldBe [SHARED_PATH]
          }
        }
      }
    }

    // Refused the path because a consolidated agent held it, both are told together that it's free. Each registered it
    // as before, so the second took it from the first, which had just got it. Asking for it as a reclaim, the second
    // leaves it to the first.
    "agents refused a path should not take it from each other once it's free" {
      withProxyAndTarget(SOON_FREED_ARGS) { serverName, _, targetUrl ->
        withServices { stopAfter ->
          val (holder, refused) = holderAndRefused(stopAfter, serverName, targetUrl, holderArgs = CONSOLIDATED_ARGS)

          val takeovers =
            captureLogs<ProxyPathManager>(Level.INFO) {
              holder.stopSync(10.seconds)
              // Within seconds, though they retry every 60s: the one that got it first, and the other waiting for it.
              eventually(5.seconds) {
                refused.flatMap { it.pathManager.registeredPaths }.map { it.path } shouldBe [SHARED_PATH]
                refused.flatMap { it.pathManager.takenOverContexts }.map { it.path } shouldBe [SHARED_PATH]
              }
            }.filter { "Overwriting path" in it.formattedMessage }

          takeovers.shouldBeEmpty()
          ownerOf(SHARED_PATH) shouldBe refused.single { it.pathManager.registeredPaths.isNotEmpty() }.agentId
        }
      }
    }

    // The proxy refuses a reclaim while another agent has the path, but not a consolidated agent's, which joins it.
    "consolidated agents refused a path should all serve it once it's free" {
      withProxyAndTarget(SOON_FREED_ARGS) { serverName, _, targetUrl ->
        withServices { stopAfter ->
          val (holder, refused) = holderAndRefused(stopAfter, serverName, targetUrl, refusedArgs = CONSOLIDATED_ARGS)

          holder.stopSync(10.seconds)

          eventually(5.seconds) {
            refused.flatMap { it.pathManager.registeredPaths }.map { it.path } shouldBe [SHARED_PATH, SHARED_PATH]
          }
        }
      }
    }
  }

  private var proxy: Proxy? = null

  private fun ownerOf(path: String): String? = proxy?.ownerOf(path)

  // The agentIds the proxy tells once [path] is free.
  private fun waitersOf(path: String): List<String> = proxy?.waitersOf(path).orEmpty()

  // Runs [block] against a proxy, given [proxyArgs], an HTTP client, and a target that answers every scrape, and stops
  // them all after.
  private suspend fun withProxyAndTarget(
    proxyArgs: List<String> = [],
    block: suspend (String, HttpClient, String) -> Unit,
  ) {
    PrometheusRegistry.defaultRegistry.clear()
    val serverName = "path-takeover-${System.nanoTime()}"
    val target =
      embeddedServer(ServerCIO, host = LOOPBACK_HOST, port = 0) {
        routing { get("/metrics") { call.respondText("up 1\n") } }
      }
    val targetPort = target.startAndAwaitReady()
    val started =
      startProxy(serverName, args = proxyArgs, proxyPort = PATH_TAKEOVER_HTTP_PORT, configArgs = CONFIG_ARG)
    proxy = started
    val client = HttpClient(CIO)
    withTeardown({
      client.close()
      stopAll(started)
      proxy = null
      target.stop(0, 0)
    }) {
      block(serverName, client, "http://localhost:$targetPort/metrics")
    }
  }

  // An agent of a launch of its own, named [name], connected to the proxy in-process. It's given to [stopAfter] before
  // it connects, so it's stopped after a connect that fails as well.
  private fun connectedAgent(
    stopAfter: (Service) -> Unit,
    serverName: String,
    name: String,
    configArgs: List<String> = CONFIG_ARG,
    args: List<String> = [],
  ): Agent =
    startAgent(serverName, args = ["-Dagent.name=$name"] + args, configArgs = configArgs)
      .also(stopAfter)
      .also { it.awaitInitialConnection(10.seconds).shouldBeTrue() }

  // An agent serving the shared path, and two the proxy refused it, waiting to be told that it's free.
  private suspend fun holderAndRefused(
    stopAfter: (Service) -> Unit,
    serverName: String,
    targetUrl: String,
    holderArgs: List<String> = [],
    refusedArgs: List<String> = [],
  ): Pair<Agent, List<Agent>> {
    val holder = connectedAgent(stopAfter, serverName, "takeover-holder", args = holderArgs)
    holder.pathManager.registerPath(SHARED_PATH, targetUrl)
    eventually(10.seconds) { ownerOf(SHARED_PATH) shouldBe holder.agentId }
    val refused =
      ["takeover-agent-a", "takeover-agent-b"].map {
        connectedAgent(stopAfter, serverName, it, STATIC_CONFIG_ARG, refusedArgs)
      }
    eventually(10.seconds) { waitersOf(SHARED_PATH) shouldContainExactlyInAnyOrder refused.map { it.agentId } }
    return holder to refused
  }

  companion object {
    private const val SHARED_PATH = "takeover_shared_metrics"
    private const val OWN_PATH = "takeover_own_metrics"
    private val CONFIG_ARG = ["--config", "config/test-configs/path-takeover.conf"]
    private val STATIC_CONFIG_ARG = ["--config", "config/test-configs/path-takeover-static.conf"]
    private val CONSOLIDATED_ARGS = ["-Dagent.consolidated=true"]

    // A proxy that tells an agent of the other mode that a path is free after a second, not 30
    private val SOON_FREED_ARGS = ["-Dproxy.internal.freedPathNoticeDelaySecs=1"]
  }
}
