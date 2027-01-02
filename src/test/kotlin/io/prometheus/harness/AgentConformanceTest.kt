@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.harness

import ch.qos.logback.classic.Level
import com.google.common.util.concurrent.Service
import com.pambrose.common.util.zip
import io.kotest.assertions.nondeterministic.continually
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.nondeterministic.eventuallyConfig
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.prometheus.Proxy
import io.prometheus.common.Exposition.isProtobufContentType
import io.prometheus.common.GrpcConstants.MAX_INBOUND_MESSAGE_BYTES
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.TestCerts.CA_CERT
import io.prometheus.common.TestCerts.CLIENT_CERT
import io.prometheus.common.TestCerts.CLIENT_KEY
import io.prometheus.common.TestCerts.SERVER_AUTHORITY
import io.prometheus.common.TestCerts.SERVER_CERT
import io.prometheus.common.TestCerts.SERVER_KEY
import io.prometheus.common.TestCerts.base64
import io.prometheus.common.TestCerts.read
import io.prometheus.common.TestPorts
import io.prometheus.common.captureLogs
import io.prometheus.common.levelsOf
import io.prometheus.common.runEachOrThrow
import io.prometheus.harness.HarnessConstants.FREED_AT_ONCE
import io.prometheus.harness.support.AgentEndedException
import io.prometheus.harness.support.AgentSettings
import io.prometheus.harness.support.AgentUnderTest
import io.prometheus.harness.support.AgentUnderTest.Companion.leavesOutNotices
import io.prometheus.harness.support.AgentUnderTest.Companion.leavesOutProtobuf
import io.prometheus.harness.support.ReverseProxyStandIn
import io.prometheus.harness.support.TestUtils.ownerOf
import io.prometheus.harness.support.TestUtils.startProxy
import io.prometheus.harness.support.TestUtils.stopAll
import io.prometheus.harness.support.TestUtils.withServices
import io.prometheus.harness.support.TestUtils.withTeardown
import io.prometheus.metrics.expositionformats.PrometheusProtobufWriter
import io.prometheus.metrics.model.registry.PrometheusRegistry
import io.prometheus.proxy.ProxyPathManager
import io.prometheus.proxy.ProxyServiceImpl
import io.prometheus.proxy.RemovalReason
import io.prometheus.proxy.ScrapeHeaders.Companion.SCRAPE_TIMEOUT_HEADER
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.time.measureTimedValue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay

// What docs/AGENT_PROTOCOL.md asks of an agent, whatever its language, checked against a real proxy over Netty. It runs
// the JVM's agent, which proves the suite, unless -PconformanceAgent names a program that wraps another
// (AgentUnderTest). A case therefore sees the agent only as the proxy and Prometheus do, and waits long enough for one
// that keeps the agent's default timings: 3 seconds before a reconnect, 5 of quiet before a heartbeat, and 10 before
// a refused path's first retry.
class AgentConformanceTest : StringSpec() {
  init {
    "an agent should register itself and its paths, and answer a scrape with what the path serves" {
      conformance {
        val proxy = proxy()
        agent(AgentSettings(PROXY, name = "orders", bodies = SMALL_METRICS, labels = mapOf("team" to """a "b" é""")))

        scrapeEventually(SMALL) shouldBe SMALL_BODY
        val path = proxy.pathManager.getAgentContextInfo(SMALL).shouldNotBeNull()
        path.labels.toString() shouldBe """{"team":"a \"b\" é"}"""
        path.isConsolidated shouldBe false
        val context = path.agentContexts.single()
        context.agentName shouldBe "orders"
        context.launchId.shouldNotBeBlank()
        context.hostName.shouldNotBeBlank()
        context.proxyEndpoints shouldBe [PROXY]
        context.currentEndpointIndex shouldBe 0

        val response = scrape(SMALL)
        response.headers[HttpHeaders.ContentType].shouldNotBeNull() shouldContain "text/plain"
      }
    }

    // The largest is over gRPC's largest message once gzipped, so it can arrive only in chunks. The proxy checks each
    // chunk's count and checksum, and the summary's, and answers a 502 to a transfer that fails one.
    "a body of any size should arrive byte for byte, one too large for a message in chunks" {
      conformance {
        val largest = metricsOf(6_800_000)
        largest.zip().size shouldBeGreaterThan MAX_INBOUND_MESSAGE_BYTES
        val bodies =
          mapOf(
            "empty" to "",
            "under_gzip_size" to metricsOf(300),
            "gzipped" to metricsOf(20_000),
            "over_chunk_size" to metricsOf(400_000),
            "largest" to largest,
          )
        proxy()
        agent(AgentSettings(PROXY, bodies = bodies))
        // Compared as a boolean, since a mismatch would print both bodies
        bodies.forEach { (path, body) -> withClue(path) { (scrapeEventually(path) == body) shouldBe true } }
      }
    }

    "scrapes in flight at once should each get their own path's body" {
      conformance {
        val bodies = (1..4).associate { "path_$it" to metricsOf(300_000, seed = it) }
        proxy()
        agent(AgentSettings(PROXY, bodies = bodies))
        bodies.keys.forEach { scrapeEventually(it) }

        coroutineScope {
          val answers = (1..5).flatMap { bodies.keys }.map { path -> async { path to scrape(path).bodyAsText() } }
          answers.awaitAll().forEach { (path, body) -> withClue(path) { (body == bodies[path]) shouldBe true } }
        }
      }
    }

    // An agent may offer an exclusive path protobuf, as the JVM's does, or leave it out, so only the text formats are
    // looked for there. The proxy joins a consolidated path's bodies as text.
    "a path should be told which metrics and formats a scrape asks for, but protobuf never on a consolidated path" {
      conformance {
        proxy()
        agent(AgentSettings(PROXY, name = "exclusive", echoPath = "echo"))
        agent(AgentSettings(PROXY, name = "consolidated", echoPath = "shared_echo", consolidated = true))

        ["echo", "shared_echo"].forEach { path ->
          withClue(path) {
            scrapeEventually(path)
            val asked = scrape(path, PROTOBUF_ACCEPT, names = ["b_metric", "a metric&c"]).bodyAsText()
            asked shouldContain "names=\"a metric&c,b_metric\""
            asked shouldContain "text/plain"
            asked shouldContain "application/openmetrics-text"
            if (path == "shared_echo")
              asked shouldNotContain "protobuf"
          }
        }
      }
    }

    // The proxy carries a protobuf body, which no text can hold, as the bytes it is. An agent that leaves protobuf out
    // asks every path for text, which these two answer with nothing.
    "a protobuf body of any size should arrive byte for byte, from an agent that asks for one" {
      conformance {
        val bodies = mapOf("a_little" to Random(1).nextBytes(20), "a_lot" to Random(2).nextBytes(100_000))
        proxy()
        agent(SERVING_SMALL.copy(protobufBodies = bodies))
        scrapeEventually(SMALL)

        bodies.forEach { (path, body) ->
          withClue(path) {
            val response = scrape(path, PROTOBUF_ACCEPT)
            response.status shouldBe HttpStatusCode.OK
            isProtobufContentType(response.headers[HttpHeaders.ContentType].orEmpty()) shouldBe !leavesOutProtobuf
            response.bodyAsBytes().contentEquals(if (leavesOutProtobuf) ByteArray(0) else body) shouldBe true
            scrape(path).bodyAsText() shouldBe ""
          }
        }
      }
    }

    "a path too slow for its scrape should time out alone, at the scrape's deadline" {
      conformance {
        val proxy = proxy()
        agent(SERVING_SMALL.copy(slowPath = "slow"))
        scrapeEventually(SMALL)
        val agentId = proxy.ownerOf(SMALL)

        coroutineScope {
          val slow = async { measureTimedValue { scrape("slow", timeoutSecs = 2) } }
          delay(0.5.seconds)
          scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
          slow.isCompleted shouldBe false
          val (answer, took) = slow.await()
          answer.status shouldBe HttpStatusCode.RequestTimeout
          took shouldBeLessThan 5.seconds
        }

        // The abandoned call may still be under way: the path goes on failing, but holds nothing up, though one more
        // scrape of it comes than the JVM's agent here runs at once
        coroutineScope {
          val answers = List(5) { async { scrape("slow", timeoutSecs = 1) } }.awaitAll()
          answers.forEach { it.status.value shouldBeGreaterThan 399 }
        }
        scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
        proxy.ownerOf(SMALL) shouldBe agentId
      }
    }

    // Far more than the agents here run at once, so most have run out of time before their turn comes. An agent that
    // stops reading the stream while a few dozen wait takes the rest for new ones once it reads them.
    "scrapes that ran out of time as they waited their turn should hold no other scrape up" {
      conformance {
        // Its queue for the agent has room for all of them
        proxy("-Dproxy.internal.scrapeRequestBacklogUnhealthySize=$MANY_SCRAPES")
        agent(SERVING_SMALL.copy(slowPath = "slow"))
        scrapeEventually(SMALL)

        coroutineScope {
          // A hundred at a time, since macOS resets some of 300 connections made before the proxy accepts them
          val slow =
            List(MANY_SCRAPES) { i ->
              if (i > 0 && i % 100 == 0)
                delay(100.milliseconds)
              async { scrape("slow", timeoutSecs = 1) }
            }
          delay(1.3.seconds)
          val (answer, took) = measureTimedValue { scrape(SMALL) }
          answer.bodyAsText() shouldBe SMALL_BODY
          took shouldBeLessThan 2.seconds
          slow.awaitAll().forEach { it.status.value shouldBeGreaterThan 399 }
        }
      }
    }

    "a path that can't be collected, or is too large, should fail its own scrape and leave the agent connected" {
      conformance {
        val proxy = proxy()
        val huge = "# ${"x".repeat(98)}\n".repeat(110_000)
        agent(AgentSettings(PROXY, bodies = SMALL_METRICS + ("huge" to huge), failingPath = "failing"))
        scrapeEventually(SMALL)
        val agentId = proxy.ownerOf(SMALL)

        scrape("failing").status shouldBe HttpStatusCode.ServiceUnavailable
        scrape("huge").status shouldBe HttpStatusCode.PayloadTooLarge
        scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
        proxy.ownerOf(SMALL) shouldBe agentId
      }
    }

    "an agent should connect again to a proxy that restarts" {
      conformance {
        val first = proxy()
        agent()
        scrapeEventually(SMALL)

        stopAll(first)
        // Longer than the pause between attempts, so one fails
        delay(4.seconds)
        proxy()
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent the proxy evicts should connect again, and serve its paths" {
      conformance {
        val proxy = proxy()
        agent()
        scrapeEventually(SMALL)

        val evicted = proxy.ownerOf(SMALL).shouldNotBeNull()
        proxy.removeAgentContext(evicted, RemovalReason.EVICTION)
        scrapeEventually(SMALL) shouldBe SMALL_BODY
        proxy.ownerOf(SMALL) shouldNotBe evicted
      }
    }

    // No stream keepalives, so only its heartbeats keep the agent from being evicted, which a silent one is within 8
    // seconds: the 7 it may be inactive, and the second between checks
    "an idle agent should send heartbeats, which keep it from being evicted" {
      conformance {
        val proxy =
          proxy(
            "-Dproxy.internal.streamKeepAliveSecs=0",
            "-Dproxy.internal.staleAgentCheckEnabled=true",
            "-Dproxy.internal.staleAgentCheckPauseSecs=1",
            "-Dproxy.internal.maxAgentInactivitySecs=7",
          )
        agent()
        scrapeEventually(SMALL)

        val agentId = proxy.ownerOf(SMALL).shouldNotBeNull()
        continually(9.seconds) { proxy.ownerOf(SMALL) shouldBe agentId }
      }
    }

    "an agent should fail over through its proxies in order, and start from the first when a connection drops" {
      conformance {
        val first = proxy()
        val second = proxy(httpPort = BACKUP_HTTP_PORT, grpcPort = BACKUP_GRPC_PORT)
        agent(SERVING_SMALL.copy(proxy = "$PROXY,$BACKUP_PROXY"))
        scrapeEventually(SMALL) shouldBe SMALL_BODY
        second.pathManager.getAgentContextInfo(SMALL).shouldBeNull()

        stopAll(first)
        scrapeEventually(SMALL, httpPort = BACKUP_HTTP_PORT) shouldBe SMALL_BODY
        val onBackup = second.pathManager.getAgentContextInfo(SMALL).shouldNotBeNull().agentContexts.single()
        onBackup.currentEndpointIndex shouldBe 1
        onBackup.proxyEndpoints shouldBe [PROXY, BACKUP_PROXY]

        // The first is back, and the agent goes to it only once it loses the second
        val firstAgain = proxy()
        continually(4.seconds) { firstAgain.ownerOf(SMALL).shouldBeNull() }
        val dropped = second.ownerOf(SMALL).shouldNotBeNull()
        second.removeAgentContext(dropped, RemovalReason.EVICTION)
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent should send its token, and one whose token is refused should keep trying until it's taken" {
      conformance {
        val refusing = proxy("--agent_token", "another-token")
        agent(SERVING_SMALL.copy(token = "the-token"))
        continually(4.seconds) { refusing.ownerOf(SMALL).shouldBeNull() }

        stopAll(refusing)
        proxy("--agent_token", "the-token")
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent should connect over TLS, checking the proxy's certificate" {
      conformance {
        proxy(*SERVER_TLS)
        agent(OVER_TLS)
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    "an agent should refuse a proxy whose certificate names another host" {
      conformance {
        val proxy = proxy(*SERVER_TLS)
        agent(OVER_TLS.copy(authority = "proxy.example.org"))
        continually(4.seconds) { proxy.ownerOf(SMALL).shouldBeNull() }
      }
    }

    "an agent should present its certificate to a proxy that asks for one" {
      conformance {
        proxy(*SERVER_TLS, "-Dproxy.tls.trustCertCollectionPem=${base64(CA_CERT)}")
        agent(OVER_TLS.copy(clientCert = File(CLIENT_CERT), clientKey = File(CLIENT_KEY)))
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    // path-retry.conf's identities: team_a may register shared_* and a_*, team_b shared_* and b_*
    "a path another agent holds should be retried until it's free, and one the agent may not register tried once" {
      conformance {
        val proxy = proxy(configArgs = ["--config", "config/test-configs/path-retry.conf"])
        // The proxy logs a denial at WARN once a minute, and each other at DEBUG
        val proxyLog =
          captureLogs<ProxyServiceImpl>(Level.DEBUG) {
            val holder =
              agent(AgentSettings(PROXY, name = "holder", bodies = mapOf(SHARED to "held 1\n"), token = "team-a-token"))
            scrapeEventually(SHARED) shouldBe "held 1\n"

            val waiting = mapOf(SHARED to "freed 1\n", "b_metrics" to SMALL_BODY, DENIED to SMALL_BODY)
            agent(AgentSettings(PROXY, name = "waiting", bodies = waiting, token = "team-b-token"))
            scrapeEventually("b_metrics") shouldBe SMALL_BODY
            scrape(SHARED).bodyAsText() shouldBe "held 1\n"
            val agentId = proxy.ownerOf("b_metrics")

            holder.stop()
            scrapeEventually(SHARED) shouldBe "freed 1\n"
            // Registered by the retry, on the connection that was refused it, which goes on. No other case sees an
            // agent that reads notices ask again by itself, so the proxy keeps its default delay here, which is longer
            // than the retry's.
            continually(1.seconds) { proxy.ownerOf(SHARED) shouldBe agentId }
          }
        proxyLog.levelsOf("denied registration of path /$DENIED") shouldBe [Level.WARN]
      }
    }

    // An agent that isn't told takes the path back from the other as it connects again, and once the other has left,
    // answers nothing at the path until it does
    "a path another agent takes should come back once that agent leaves, and not before, even after a reconnect"
      .config(enabled = !leavesOutNotices) {
        conformance {
          val proxy = proxy()
          agent(AgentSettings(PROXY, name = "first", bodies = mapOf(SHARED to "from_first 1\n")))
          scrapeEventually(SHARED) shouldBe "from_first 1\n"
          val displaced = proxy.ownerOf(SHARED).shouldNotBeNull()
          val takeovers =
            takeoversOf(SHARED) {
              val second = agent(AgentSettings(PROXY, name = "second", bodies = mapOf(SHARED to "from_second 1\n")))
              awaiting { scrape(SHARED).bodyAsText() shouldBe "from_second 1\n" }
              val holder = proxy.ownerOf(SHARED)

              proxy.removeAgentContext(displaced, RemovalReason.EVICTION)
              // The proxy has refused the first agent's new connection the path, and will tell it when it's free
              awaiting {
                val waiting = proxy.pathManager.getAgentContextInfo(SHARED).shouldNotBeNull().waiting.single()
                waiting.agentName shouldBe "first"
                waiting.agentId shouldNotBe displaced
              }
              continually(1.seconds) { proxy.ownerOf(SHARED) shouldBe holder }

              second.stop()
              // Sooner than an agent that wasn't told would ask again
              eventually(PROMPTLY) { scrape(SHARED).bodyAsText() shouldBe "from_first 1\n" }
            }
          // The second agent's alone: agents that go on taking the path from each other can pass every check above
          takeovers shouldBe 1
        }
      }

    // What one proxy says of a path says nothing of another, where the agent that took it may still serve it. While the
    // first proxy is down, the older agent goes to a second, which the newer doesn't have.
    "a path another agent took should be left to it, though a second proxy gives it back, or refuses it, meanwhile"
      .config(enabled = !leavesOutNotices) {
        conformance {
          val first = proxy()
          val second =
            proxy(
              "-Dproxy.internal.maxPathLength=${SHARED.length}",
              httpPort = BACKUP_HTTP_PORT,
              grpcPort = BACKUP_GRPC_PORT,
            )
          val taken = [SHARED, TOO_LONG]
          val bodies = SMALL_METRICS + taken.associateWith { "from_older 1\n" }
          agent(AgentSettings("$PROXY,$BACKUP_PROXY", name = "older", bodies = bodies))
          taken.forEach { scrapeEventually(it) shouldBe "from_older 1\n" }
          val newer = agent(AgentSettings(PROXY, name = "newer", bodies = taken.associateWith { "from_newer 1\n" }))
          awaiting { taken.forEach { scrape(it).bodyAsText() shouldBe "from_newer 1\n" } }
          // Long enough for the older agent to read that it lost the paths
          continually(1.seconds) { taken.forEach { scrape(it).bodyAsText() shouldBe "from_newer 1\n" } }

          stopAll(first)
          awaiting { second.ownerOf(SHARED).shouldNotBeNull() }
          continually(1.seconds) { second.ownerOf(TOO_LONG).shouldBeNull() }
          val firstAgain = proxy()
          taken.forEach { scrapeEventually(it) shouldBe "from_newer 1\n" }

          second.removeAgentContext(second.ownerOf(SMALL).shouldNotBeNull(), RemovalReason.EVICTION)
          taken.forEach { path ->
            withClue(path) {
              // One of the two has the path now, and the other waits for it
              awaiting { firstAgain.waitersOf(path).single() } shouldBe "older"
              scrape(path).bodyAsText() shouldBe "from_newer 1\n"
            }
          }

          newer.stop()
          eventually(PROMPTLY) { taken.forEach { scrape(it).bodyAsText() shouldBe "from_older 1\n" } }
        }
      }

    // The proxy tells an agent when a path it was refused comes free, though the agent never had it. An agent that pays
    // no attention asks again 10 seconds after the refusal, at the default timings.
    "a path the proxy refused an agent should be served as soon as the proxy says it's free"
      .config(enabled = !leavesOutNotices) {
        conformance {
          val proxy = proxy(FREED_AT_ONCE, configArgs = ["--config", "config/test-configs/path-retry.conf"])
          val holder =
            agent(AgentSettings(PROXY, name = "holder", bodies = mapOf(SHARED to "held 1\n"), token = "team-a-token"))
          scrapeEventually(SHARED) shouldBe "held 1\n"
          agent(AgentSettings(PROXY, name = "waiting", bodies = mapOf(SHARED to "freed 1\n"), token = "team-b-token"))
          awaiting { proxy.waitersOf(SHARED) shouldBe ["waiting"] }

          holder.stop()
          eventually(PROMPTLY) { scrape(SHARED).bodyAsText() shouldBe "freed 1\n" }
        }
      }

    // Both are told together that it's free, and both ask for it. Without reclaim, the second to ask would take it from
    // the first, which had just got it.
    "a path the proxy refused two agents should go to one of them once it's free, which keeps it"
      .config(enabled = !leavesOutNotices) {
        conformance {
          val proxy = proxy(FREED_AT_ONCE)
          val holder = agent(SERVING_SMALL.copy(name = "holder", consolidated = true))
          scrapeEventually(SMALL)
          val refused = ["one", "two"]
          refused.forEach { agent(SERVING_SMALL.copy(name = it)) }
          awaiting { proxy.waitersOf(SMALL) shouldContainExactlyInAnyOrder refused }

          val takeovers =
            takeoversOf(SMALL) {
              holder.stop()
              // One has the path, and the proxy has refused the other again
              val served =
                eventually(PROMPTLY) {
                  val path = proxy.pathManager.getAgentContextInfo(SMALL).shouldNotBeNull()
                  val names = path.agentContexts.map { it.agentName } + path.waiting.map { it.agentName }
                  names shouldContainExactlyInAnyOrder refused
                  path.agentContexts.single().agentId
                }
              continually(1.seconds) { proxy.ownerOf(SMALL) shouldBe served }
              scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
            }
          takeovers shouldBe 0
        }
      }

    "agents in consolidated mode should share a path, which the one left goes on serving" {
      conformance {
        val proxy = proxy()
        val settings = AgentSettings(PROXY, consolidated = true)
        agent(settings.copy(name = "one", bodies = mapOf(SMALL to "from_one 1\n")))
        val two = agent(settings.copy(name = "two", bodies = mapOf(SMALL to "from_two 1\n")))
        awaiting {
          val body = scrape(SMALL).bodyAsText()
          body shouldContain "from_one 1"
          body shouldContain "from_two 1"
        }
        proxy.pathManager.getAgentContextInfo(SMALL).shouldNotBeNull().isConsolidated shouldBe true

        two.stop()
        eventually(PROMPTLY) { scrape(SMALL).bodyAsText().trim() shouldBe "from_one 1" }
      }
    }

    "an agent that stops should leave the proxy at once, and one with no proxy to reach should stop as promptly" {
      conformance {
        val proxy = proxy()
        val agent = agent()
        scrapeEventually(SMALL)
        agent.stop()
        eventually(PROMPTLY) { scrape(SMALL).status shouldBe HttpStatusCode.NotFound }

        stopAll(proxy)
        val alone = agent()
        delay(2.seconds)
        measureTime { alone.stop() } shouldBeLessThan AgentUnderTest.STOP_LIMIT
      }
    }

    "an agent should connect with the transport filter disabled, taking its ID from the answer" {
      conformance {
        proxy("--tf_disabled")
        agent(SERVING_SMALL.copy(transportFilterDisabled = true))
        scrapeEventually(SMALL) shouldBe SMALL_BODY
      }
    }

    // A proxy with the filter on refuses the agent's ID on another connection, as one agent posing as another
    "an agent whose connection takes no more calls should connect again, or with the filter off, go on over another" {
      conformance {
        val retiring = arrayOf("--max_connection_age_secs", "3")
        val filtering = proxy(*retiring)
        val unfiltered =
          proxy("--tf_disabled", *retiring, httpPort = BACKUP_HTTP_PORT, grpcPort = BACKUP_GRPC_PORT)
        val proxyLog =
          captureLogs<ProxyServiceImpl>(Level.DEBUG) {
            agent()
            agent(SERVING_SMALL.copy(proxy = BACKUP_PROXY, transportFilterDisabled = true))
            scrapeEventually(SMALL)
            scrapeEventually(SMALL, httpPort = BACKUP_HTTP_PORT)
            val retired = filtering.ownerOf(SMALL).shouldNotBeNull()
            val kept = unfiltered.ownerOf(SMALL).shouldNotBeNull()

            // Past the first heartbeat after the connection's age, which each sends within 5 seconds of its last call
            continually(10.seconds) { unfiltered.ownerOf(SMALL) shouldBe kept }
            awaiting { filtering.ownerOf(SMALL).shouldNotBeNull() shouldNotBe retired }
            scrapeEventually(SMALL) shouldBe SMALL_BODY
            scrape(SMALL, httpPort = BACKUP_HTTP_PORT).bodyAsText() shouldBe SMALL_BODY
          }
        proxyLog.levelsOf("rejecting").shouldBeEmpty()
      }
    }

    // The proxy's keepalives keep the request stream open, and the agent's its two response streams
    "an idle agent should keep its streams open through a reverse proxy that ends quiet ones" {
      conformance {
        val proxy = proxy("--tf_disabled", "-Dproxy.internal.streamKeepAliveSecs=1")
        ReverseProxyStandIn(REVERSE_PROXY_PORT, GRPC_PORT, idleTimeout = 3.seconds).use { reverseProxy ->
          val large = metricsOf(400_000)
          agent(BEHIND_REVERSE_PROXY.copy(bodies = SMALL_METRICS + ("large" to large)))
          scrapeEventually(SMALL) shouldBe SMALL_BODY
          val agentId = proxy.ownerOf(SMALL).shouldNotBeNull()

          // Over two idle timeouts, either of which would end the connection with its stream
          continually(7.seconds) { proxy.ownerOf(SMALL) shouldBe agentId }
          RESPONSE_STREAMS.forEach { withClue(it) { reverseProxy.sentByAgent(it) shouldBeGreaterThan 3 } }
          scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
          scrape("large").bodyAsText() shouldBe large
          proxy.ownerOf(SMALL) shouldBe agentId
        }
      }
    }

    // With no keepalives, whose failure would tell an agent that doesn't watch its response streams that one has ended.
    "an agent should connect again when any of its streams ends" {
      conformance {
        val proxy = proxy("--tf_disabled", "-Dproxy.internal.streamKeepAliveSecs=0")
        ReverseProxyStandIn(REVERSE_PROXY_PORT, GRPC_PORT).use { reverseProxy ->
          agent(BEHIND_REVERSE_PROXY)
          STREAMS.forEach { stream ->
            withClue(stream) {
              scrapeEventually(SMALL) shouldBe SMALL_BODY
              val agentId = proxy.ownerOf(SMALL).shouldNotBeNull()
              eventually(PROMPTLY) { reverseProxy.end(stream) shouldBe 1 }
              awaiting { proxy.ownerOf(SMALL).shouldNotBeNull() shouldNotBe agentId }
            }
          }
          scrapeEventually(SMALL) shouldBe SMALL_BODY
        }
      }
    }

    // With the transport filter on, which takes a connection for one agent. The proxy refuses the second agent as it
    // registers, and an agent tries again whatever it's refused for.
    "an agent whose connection a reverse proxy shares with another should be served once that one has left" {
      conformance {
        val proxy = proxy()
        ReverseProxyStandIn(REVERSE_PROXY_PORT, GRPC_PORT).use {
          val first = agent(BEHIND_SHARING_PROXY.copy(name = "first"))
          scrapeEventually(SMALL) shouldBe SMALL_BODY
          val agentId = proxy.ownerOf(SMALL).shouldNotBeNull()

          agent(BEHIND_SHARING_PROXY.copy(name = "second", bodies = mapOf("second" to "second 1\n")))
          // Longer than one attempt after another, at the default 3 seconds between them
          continually(7.seconds) {
            scrape(SMALL).bodyAsText() shouldBe SMALL_BODY
            proxy.ownerOf(SMALL) shouldBe agentId
            proxy.ownerOf("second").shouldBeNull()
          }

          first.stop()
          scrapeEventually("second") shouldBe "second 1\n"
          proxy.ownerOf("second") shouldNotBe agentId
        }
      }
    }

    "an agent that restarts, or is evicted, should be served again over a connection a reverse proxy kept open" {
      conformance {
        val proxy = proxy()
        ReverseProxyStandIn(REVERSE_PROXY_PORT, GRPC_PORT).use {
          val first = agent(BEHIND_SHARING_PROXY)
          scrapeEventually(SMALL) shouldBe SMALL_BODY
          val stopped = proxy.ownerOf(SMALL)

          first.stop()
          agent(BEHIND_SHARING_PROXY)
          val evicted = awaiting { proxy.ownerOf(SMALL).shouldNotBeNull().also { it shouldNotBe stopped } }
          scrapeEventually(SMALL) shouldBe SMALL_BODY

          proxy.removeAgentContext(evicted, RemovalReason.EVICTION)
          awaiting { proxy.ownerOf(SMALL).shouldNotBeNull() shouldNotBe evicted }
          scrapeEventually(SMALL) shouldBe SMALL_BODY
        }
      }
    }
  }

  // How many times an agent took [path] from another while [block] ran, by the proxy's log: one can be over within
  // milliseconds, too soon to see in which agent has the path
  private suspend fun takeoversOf(
    path: String,
    block: suspend () -> Unit,
  ): Int = captureLogs<ProxyPathManager>(Level.INFO) { block() }.levelsOf("Overwriting path /$path for ").size

  // The names of the agents the proxy tells once [path] is free
  private fun Proxy.waitersOf(path: String): List<String> =
    pathManager.getAgentContextInfo(path)?.waiting.orEmpty().map { it.agentName }

  // Runs [block] with a fresh case, then stops the agents and proxies it started. A failure names the agents' logs.
  private suspend fun conformance(block: suspend Case.() -> Unit) {
    PrometheusRegistry.defaultRegistry.clear()
    // CIO sends 100 requests at once to a host by default, and has the rest wait
    HttpClient(CIO) { engine { endpoint.maxConnectionsPerRoute = 2 * MANY_SCRAPES } }.use { client ->
      withServices { stopAfter ->
        val case = Case(client, stopAfter)
        withTeardown({ case.stopAgents() }) {
          withClue({ "The agents' logs: ${case.logs}" }) { case.block() }
        }
      }
    }
  }

  private class Case(
    private val client: HttpClient,
    private val stopAfter: (Service) -> Unit,
  ) {
    private val agents = mutableListOf<AgentUnderTest>()

    val logs: List<String> get() = agents.map { it.log }

    fun proxy(
      vararg args: String,
      httpPort: Int = HTTP_PORT,
      grpcPort: Int = GRPC_PORT,
      configArgs: List<String> = HarnessConstants.CONFIG_ARG,
    ): Proxy =
      startProxy(args = ["--agent_port", "$grpcPort"] + args, proxyPort = httpPort, configArgs = configArgs)
        .also(stopAfter)

    fun agent(settings: AgentSettings = SERVING_SMALL): AgentUnderTest =
      AgentUnderTest.start(settings).also { agents += it }

    suspend fun scrape(
      path: String,
      accept: String = TEXT_ACCEPT,
      names: List<String> = [],
      timeoutSecs: Int? = null,
      httpPort: Int = HTTP_PORT,
    ): HttpResponse =
      client.get("http://$LOOPBACK_HOST:$httpPort/$path") {
        header(HttpHeaders.Accept, accept)
        names.forEach { parameter("name[]", it) }
        timeoutSecs?.also { header(SCRAPE_TIMEOUT_HEADER, it) }
      }

    // Waits for [block] to pass, as long as an agent at its default timings may take, or until one has ended
    suspend fun <T> awaiting(block: suspend () -> T): T =
      eventually(UNLESS_ENDED) {
        agents.forEach { it.checkRunning() }
        block()
      }

    // The body of the first scrape of [path] that succeeds
    suspend fun scrapeEventually(
      path: String,
      httpPort: Int = HTTP_PORT,
    ): String =
      awaiting {
        val response = scrape(path, httpPort = httpPort)
        response.status shouldBe HttpStatusCode.OK
        response.bodyAsText()
      }

    fun stopAgents() = agents.map { agent -> { agent.stop() } }.runEachOrThrow()
  }

  companion object {
    private const val HTTP_PORT = TestPorts.CONFORMANCE_HTTP_PORT
    private const val GRPC_PORT = TestPorts.CONFORMANCE_GRPC_PORT
    private const val BACKUP_HTTP_PORT = TestPorts.CONFORMANCE_BACKUP_HTTP_PORT
    private const val BACKUP_GRPC_PORT = TestPorts.CONFORMANCE_BACKUP_GRPC_PORT
    private const val REVERSE_PROXY_PORT = TestPorts.CONFORMANCE_REVERSE_PROXY_PORT

    private const val PROXY = "localhost:$GRPC_PORT"
    private const val BACKUP_PROXY = "localhost:$BACKUP_GRPC_PORT"

    private const val SMALL = "small_metrics"
    private const val SMALL_BODY = "# TYPE small_metric gauge\nsmall_metric{city=\"Zürich\"} 1\n"
    private val SMALL_METRICS = mapOf(SMALL to SMALL_BODY)
    private val SERVING_SMALL = AgentSettings(PROXY, bodies = SMALL_METRICS)
    private val OVER_TLS = SERVING_SMALL.copy(trustPem = read(CA_CERT), authority = SERVER_AUTHORITY)
    private val BEHIND_SHARING_PROXY = SERVING_SMALL.copy(proxy = "localhost:$REVERSE_PROXY_PORT")
    private val BEHIND_REVERSE_PROXY = BEHIND_SHARING_PROXY.copy(transportFilterDisabled = true)

    private const val MANY_SCRAPES = 300

    private const val SHARED = "shared_metrics"

    // A path longer than SHARED, for a proxy whose limit that is
    private const val TOO_LONG = "shared_metrics_too_long"
    private const val DENIED = "a_metrics"
    private const val TEXT_ACCEPT = "application/openmetrics-text;version=1.0.0;q=0.5,text/plain;version=0.0.4;q=0.3"

    private const val PROTOBUF_ACCEPT = "${PrometheusProtobufWriter.CONTENT_TYPE};q=0.6,$TEXT_ACCEPT"

    private val SERVER_TLS =
      arrayOf(
        "-Dproxy.tls.certChainPem=${base64(SERVER_CERT)}",
        "-Dproxy.tls.privateKeyPem=${base64(SERVER_KEY)}",
      )

    private val RESPONSE_STREAMS = ["writeResponsesToProxy", "writeChunkedResponsesToProxy"]
    private val NOTICE_STREAMS: List<String> = if (leavesOutNotices) [] else ["readPathNoticesFromProxy"]
    private val STREAMS = ["readRequestsFromProxy"] + NOTICE_STREAMS + RESPONSE_STREAMS

    private val PROMPTLY = 5.seconds

    // Long enough for an agent at its default timings to reconnect, or to retry a refused path three times
    private val UNLESS_ENDED =
      eventuallyConfig {
        duration = 60.seconds
        shortCircuit = { it is AgentEndedException }
      }

    // About [bytes] of metrics whose labels are random, so gzip can take no more than about a third off them
    private fun metricsOf(
      bytes: Int,
      seed: Int = 1,
    ): String {
      val random = Random(seed)
      return buildString {
        append("# TYPE load_metric gauge\n")
        while (length < bytes) append("load_metric{id=\"${Base64.encode(random.nextBytes(96))}\"} 1\n")
      }
    }
  }
}
