@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import ch.qos.logback.classic.Level
import com.pambrose.common.util.zip
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.prometheus.Proxy
import io.prometheus.common.ScrapeResults
import io.prometheus.common.captureLogs
import io.prometheus.common.dashboard.ScrapeNowLimits
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.ActivityKind
import io.prometheus.proxy.ActivityLog
import io.prometheus.proxy.AgentContext
import io.prometheus.proxy.ProxyPathManager.AgentContextInfo
import io.prometheus.proxy.ResultBytes
import io.prometheus.proxy.ScrapeBodies
import io.prometheus.proxy.ScrapeHeaders
import io.prometheus.proxy.ScrapeOrigin
import io.prometheus.proxy.ScrapeRequestResponse
import io.prometheus.proxy.ScrapeRequestWrapper
import io.prometheus.proxy.ScrapeSpec
import io.prometheus.proxy.relay.RelayFootprint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** The dashboard's scrape-now, [ScrapeNow], with its scrape stood in for: the refusals, the limits, and the feed. */
class ScrapeNowTest : StringSpec() {
  private val ok = DashboardFixtures.scrapeResponse()

  private fun info(valid: Boolean = true) =
    AgentContextInfo(
      isConsolidated = false,
      agentContexts = [
        AgentContext("10.0.1.14:5555").apply {
          assignProperties(registerAgentRequest { agentName = "agent-east" })
          if (!valid) invalidate()
        },
      ],
    )

  private fun proxy(
    log: ActivityLog = ActivityLog(100),
    running: Boolean = true,
    info: AgentContextInfo? = info(),
  ): Proxy =
    mockk<Proxy>(relaxed = true).also {
      every { it.isRunning } returns running
      every { it.pathManager.getAgentContextInfo(any()) } returns info
      every { it.activityLog } returns log
    }

  init {
    // The feed keeps its last events, in memory; the log line, as the agent's for its own, is what's left of a scrape
    // once they have gone.
    "a scrape should summarize what came back and go in the feed and the log, naming the browser it came from" {
      val log = ActivityLog(100)
      val scrapes = ScrapeNow(proxy(log), submit = { _, key -> ScrapeSummary.of(key, [ok]) })

      lateinit var result: ScrapeNowResult
      val logged = captureLogs<ScrapeNow> { result = scrapes.scrape("orders_metrics", "10.9.9.9") }

      result.shouldBeInstanceOf<ScrapeNowResult.Done>().summary.apply {
        path shouldBe "orders_metrics"
        statusCode shouldBe HttpStatusCode.OK
        samples shouldBe 1
      }
      result.status shouldBe HttpStatusCode.OK
      log.entries().single().apply {
        kind shouldBe ActivityKind.SCRAPED_NOW
        agentName shouldBe "agent-east"
        paths shouldBe ["orders_metrics"]
        detail shouldBe "200 success in 120 ms, from 10.9.9.9"
      }
      logged.map { it.level to it.formattedMessage } shouldBe
        [Level.INFO to "Dashboard scrape of /orders_metrics from 10.9.9.9: 200 success in 120 ms"]
    }

    // The agent is told a scrape-now is the dashboard's, so it leaves it out of the scrape metrics it reports to
    // Prometheus. It asks for text, with no query, and tells the agent its own timeout, which the proxy waits out with
    // a grace for the agent's answer.
    "a scrape-now should ask for text and be marked as the dashboard's" {
      ScrapeNow.scrapeOf("orders_metrics") shouldBe
        ScrapeSpec(
          path = "orders_metrics",
          headers = ScrapeHeaders(accept = "text/plain", scrapeTimeout = 10.seconds),
          timeout = 15.seconds,
          origin = ScrapeOrigin.DASHBOARD,
        )
    }

    // Each is refused before any scrape, so no stand-in is needed.
    "a path that isn't registered, or has no agent, or a proxy that isn't running should be refused" {
      ScrapeNow(proxy(info = null)).scrape("/nope", "c") shouldBe
        ScrapeNowResult.Refused(HttpStatusCode.NotFound, "/nope isn't registered")
      ScrapeNow(proxy(info = info(valid = false))).scrape("gone", "c") shouldBe
        ScrapeNowResult.Refused(HttpStatusCode.ServiceUnavailable, "/gone has no agent connected")
      ScrapeNow(proxy(running = false)).scrape("orders_metrics", "c") shouldBe
        ScrapeNowResult.Refused(HttpStatusCode.ServiceUnavailable, "The proxy isn't running")
    }

    // The path manager's lookup drops a leading slash of its own, so "//orders" was scraped as orders, outside orders'
    // cooldown, and named //orders in the feed and the panel (December 16 review, #58).
    "a path with a slash left after its leading one should be refused as unregistered, and never scraped" {
      val log = ActivityLog(100)
      var scraped = 0
      val scrapes =
        ScrapeNow(proxy(log)) { _, key ->
          scraped += 1
          ScrapeSummary.of(key, [ok])
        }

      scrapes.scrape("//orders_metrics", "c") shouldBe
        ScrapeNowResult.Refused(HttpStatusCode.NotFound, "//orders_metrics isn't registered")
      scraped shouldBe 0
      log.entries().shouldBeEmpty()
      // Nor does it hold up its key's own, whose cooldown it never took.
      scrapes.scrape("/orders_metrics", "c").shouldBeInstanceOf<ScrapeNowResult.Done>()
    }

    "a path should be scraped from the dashboard at most once a cooldown" {
      val time = TestTimeSource()
      val scrapes = ScrapeNow(proxy(), time, submit = { _, key -> ScrapeSummary.of(key, [ok]) })

      scrapes.scrape("orders_metrics", "c").shouldBeInstanceOf<ScrapeNowResult.Done>()
      scrapes.scrape("orders_metrics", "c") shouldBe
        ScrapeNowResult.Refused(
          HttpStatusCode.TooManyRequests,
          "/orders_metrics was scraped from the dashboard less than 5s ago",
        )
      // Another path isn't held up.
      scrapes.scrape("payments_metrics", "c").shouldBeInstanceOf<ScrapeNowResult.Done>()

      time += ScrapeNowLimits.COOLDOWN
      scrapes.scrape("orders_metrics", "c").shouldBeInstanceOf<ScrapeNowResult.Done>()
    }

    // Clicks mustn't take the in-flight slots Prometheus's scrapes need.
    "at most a few dashboard scrapes should run at once" {
      val gate = CompletableDeferred<Unit>()
      val started = AtomicInt(0)
      val scrapes =
        ScrapeNow(proxy()) { _, key ->
          started.incrementAndFetch()
          gate.await()
          ScrapeSummary.of(key, [ok])
        }

      coroutineScope {
        val running = (1..ScrapeNowLimits.MAX_CONCURRENT).map { async { scrapes.scrape("p$it", "c") } }
        eventually(5.seconds) { started.load() shouldBe ScrapeNowLimits.MAX_CONCURRENT }

        scrapes.scrape("one_more", "c") shouldBe
          ScrapeNowResult.Refused(
            HttpStatusCode.TooManyRequests,
            "${ScrapeNowLimits.MAX_CONCURRENT} dashboard scrapes are running",
          )

        gate.complete(Unit)
        running.awaitAll().forEach { it.shouldBeInstanceOf<ScrapeNowResult.Done>() }
      }
      scrapes.scrape("one_more", "c").shouldBeInstanceOf<ScrapeNowResult.Done>()
    }

    // A scrape-now's bodies count against the in-flight result budgets until their merge has been summarized, as the
    // scrape route holds Prometheus's until it has answered: given back as the scrape returned, they were merged, and
    // copied, outside the budgets, up to ScrapeNowLimits.MAX_CONCURRENT scrapes' at once.
    "a scrape-now's bodies should stay charged until their merge has been summarized" {
      val budget = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE)
      val body = "# TYPE up gauge\nup 1\n"
      val heldAsMerged = mutableListOf<Long>()

      val summary =
        ScrapeNow.summarized("orders_metrics", ScrapeBodies(budget, maxBytes = 1L shl 20)) { bodies ->
          val request =
            ScrapeRequestWrapper(
              agentContext = AgentContext("10.0.1.14:5555"),
              pathVal = "orders_metrics",
              encodedQueryParamsVal = "",
              authHeaderVal = "",
              acceptVal = null,
              debugEnabledVal = false,
              identity = TEAM,
            )
          val results =
            ScrapeResults(
              srAgentId = request.agentContext.agentId,
              srScrapeId = request.scrapeId,
              srValidResponse = true,
              srStatusCode = 200,
              srZipped = true,
              srContentAsZipped = body.zip(),
            )
          val decoded = bodies.decode(request, results, binary = false).text
          [
            spyk(DashboardFixtures.scrapeResponse(decoded)) {
              every { contentText } answers {
                heldAsMerged += budget.heldBy(TEAM)
                callOriginal()
              }
            },
          ]
        }

      heldAsMerged.shouldNotBeEmpty()
      heldAsMerged.forEach { it shouldBe RelayFootprint.text(body) }
      summary.samples shouldBe 1
      budget.held shouldBe 0L
    }

    // The feed folds a burst of one browser's scrapes into a line, but only while they end alike.
    "a failed scrape-now should not fold into a successful one in the activity feed" {
      val log = ActivityLog(100)
      val failed =
        ScrapeRequestResponse(
          statusCode = HttpStatusCode.ServiceUnavailable,
          updateMsg = "upstream_error",
          fetchDuration = 5.milliseconds,
        )
      var answer = ok
      val scrapes = ScrapeNow(proxy(log)) { _, key -> ScrapeSummary.of(key, [answer]) }

      scrapes.scrape("orders_metrics", "10.9.9.9")
      answer = failed
      scrapes.scrape("payments_metrics", "10.9.9.9")

      log.entries().map { it.detail.substringBefore(" in ") } shouldBe ["503 upstream_error", "200 success"]
    }
  }

  companion object {
    private const val TEAM = "team-a"
  }
}
