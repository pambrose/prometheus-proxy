@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import com.pambrose.common.util.zip
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.util.getOrFail
import io.prometheus.common.LOOPBACK_HOST
import io.prometheus.common.startAndAwaitReady
import io.prometheus.load.support.ArrivalSchedule
import io.prometheus.load.support.LoadDriver
import io.prometheus.load.support.Slo
import io.prometheus.load.support.StepStats
import io.prometheus.load.support.Target
import io.prometheus.proxy.ScrapeHeaders
import kotlinx.coroutines.delay
import java.net.URI
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LoadDriverTest : StringSpec() {
  private var server: EmbeddedServer<*, *>? = null
  private var port = 0

  init {
    beforeSpec {
      val stub =
        embeddedServer(CIO, port = 0, host = LOOPBACK_HOST) {
          routing {
            get("/good/{n}") { call.respondText("filler 1\nsentinel ${call.parameters["n"]}\n") }
            get("/wrong") { call.respondText("filler 1\n") }
            get("/busy") { call.respondText("busy", status = HttpStatusCode.ServiceUnavailable) }
            get("/slow/{millis}") {
              delay(call.parameters.getOrFail<Long>("millis").milliseconds)
              call.respondText("late")
            }
            get("/headers") {
              val accept = call.request.headers[HttpHeaders.Accept]
              val encoding = call.request.headers[HttpHeaders.AcceptEncoding]
              val timeout = call.request.headers[ScrapeHeaders.SCRAPE_TIMEOUT_HEADER]
              call.respondText("accept=$accept\nencoding=$encoding\ntimeout=$timeout\n")
            }
            get("/gzipped") {
              call.response.header(HttpHeaders.ContentEncoding, "gzip")
              call.respondBytes(PLAIN_BODY.zip())
            }
            get("/corrupt") {
              call.response.header(HttpHeaders.ContentEncoding, "gzip")
              call.respondText("sentinel, but not gzipped")
            }
          }
        }
      server = stub
      port = stub.startAndAwaitReady()
    }

    afterSpec { server?.stop(100, 1_000) }

    "the k-th scrape should be due at k over the rate, and a step hold those due before its end" {
      val schedule = ArrivalSchedule(rate = 4.0)
      schedule.dueAt(0) shouldBe 0L
      schedule.dueAt(1) shouldBe 250_000_000L
      schedule.dueAt(8) shouldBe 2_000_000_000L
      schedule.dueBy(-1) shouldBe 0L
      schedule.dueBy(0) shouldBe 1L
      schedule.dueBy(249_999_999) shouldBe 1L
      schedule.dueBy(250_000_000) shouldBe 2L
      schedule.countWithin(1.seconds) shouldBe 4L
      schedule.countWithin(2.5.seconds) shouldBe 10L
    }

    "the scrape order should be a fixed shuffle of every path" {
      val order = ArrivalSchedule.spread(50)
      order.toList() shouldContainExactlyInAnyOrder (0 until 50).toList()
      order.toList() shouldNotBe (0 until 50).toList()
      ArrivalSchedule.spread(50).toList() shouldBe order.toList()
    }

    "an open loop should send every scrape due in its step, and count each good body" {
      LoadDriver().use { driver ->
        val stats = StepStats()
        driver.openLoop(goodTargets(10), rate = 400.0, duration = 500.milliseconds, stats = stats)
        val result = stats.result("s", "step", 1, 10, 400.0, 0.5)
        result.ok shouldBe 200L
        result.sent shouldBe 200L
        result.sentinelMisses shouldBe 0L
        // GitHub's shared runners can stall past any useful bound, so only a run elsewhere checks how late it sent.
        if (System.getenv("GITHUB_ACTIONS") != "true")
          result.lagP99Ms.toLong() shouldBeLessThan 50L
      }
    }

    "a 200 without its sentinel, and a refusal, should count as failures" {
      LoadDriver().use { driver ->
        val stats = StepStats()
        val targets = [target("/wrong"), target("/busy")]
        driver.openLoop(targets, rate = 80.0, duration = 250.milliseconds, stats = stats)
        val result = stats.result("s", "step", 1, 2, 80.0, 0.25)
        result.ok shouldBe 0L
        result.sentinelMisses shouldBe 10L
        result.statuses shouldBe mapOf(503 to 10L)
      }
    }

    "the sink should pick each scrape's stats" {
      LoadDriver().use { driver ->
        val even = StepStats()
        val odd = StepStats()
        val targets = goodTargets(4)
        driver.openLoop(targets, 160.0, 250.milliseconds, even) { target, _, _ ->
          if (target.agent % 2 == 0) even else odd
        }
        even.result("s", "even", 1, 2, 0.0, 0.25).ok shouldBe 20L
        odd.result("s", "odd", 1, 2, 0.0, 0.25).ok shouldBe 20L
      }
    }

    "scrapes due while the driver's in-flight cap is reached should be shed, not sent late" {
      LoadDriver(maxInFlight = 2, scrapeTimeoutSecs = 5).use { driver ->
        val stats = StepStats()
        driver.openLoop([target("/slow/500", "late")], rate = 100.0, duration = 100.milliseconds, stats = stats)
        val result = stats.result("s", "step", 1, 1, 100.0, 0.1)
        result.shed shouldBe 8L
        result.ok shouldBe 2L
      }
    }

    "a scrape the server doesn't answer by its timeout should fail as the client's timeout" {
      LoadDriver(scrapeTimeoutSecs = 1).use { driver ->
        val stats = StepStats()
        // Past the 2 seconds the driver waits: its scrape timeout, and one for the trip
        driver.openLoop([target("/slow/2500")], rate = 10.0, duration = 100.milliseconds, stats = stats)
        stats.result("s", "step", 1, 1, 10.0, 0.1).errors shouldBe mapOf(Slo.CLIENT_TIMEOUT to 1L)
      }
    }

    "a closed loop should keep its workers scraping until its step ends" {
      LoadDriver().use { driver ->
        val stats = StepStats()
        driver.closedLoop(goodTargets(5), workers = 4, duration = 500.milliseconds, stats = stats)
        val result = stats.result("s", "step", 1, 5, 0.0, 0.5)
        result.ok shouldBeGreaterThan 20L
        result.sent shouldBe result.ok
      }
    }

    "a gzipped body should be checked and sized unzipped, beside the bytes it came as" {
      LoadDriver().use { driver ->
        val stats = StepStats()
        driver.openLoop([target("/gzipped")], rate = 40.0, duration = 250.milliseconds, stats = stats)
        val result = stats.result("s", "step", 1, 1, 40.0, 0.25)
        result.ok shouldBe 10L
        result.bytes shouldBe 10L * PLAIN_BODY.length
        result.wireBytes shouldBe 10L * PLAIN_BODY.zip().size
        driver.scrapeOnce(target("/gzipped")) shouldBe true
        driver.scrapeOnce(target("/gzipped", "another path's")) shouldBe false
      }
    }

    "a body that isn't the gzip it says it is should fail its scrape" {
      LoadDriver().use { driver ->
        val stats = StepStats()
        driver.openLoop([target("/corrupt")], rate = 40.0, duration = 100.milliseconds, stats = stats)
        val result = stats.result("s", "step", 1, 1, 40.0, 0.1)
        result.ok shouldBe 0L
        result.errors shouldBe mapOf("ZipException" to 4L)
        driver.scrapeOnce(target("/corrupt")) shouldBe false
      }
    }

    "each scrape should carry Prometheus's Accept and Accept-Encoding headers and its scrape timeout" {
      LoadDriver(scrapeTimeoutSecs = 7).use { driver ->
        driver.scrapeOnce(target("/headers", "timeout=7")) shouldBe true
        driver.scrapeOnce(target("/headers", "accept=${LoadDriver.PROMETHEUS_ACCEPT}")) shouldBe true
        driver.scrapeOnce(target("/headers", "encoding=gzip")) shouldBe true
        driver.scrapeOnce(target("/wrong")) shouldBe false
        driver.scrapeOnce(target("/busy")) shouldBe false
      }
    }
  }

  private fun target(
    path: String,
    sentinel: String = "sentinel",
    agent: Int = 0,
  ) = Target(URI.create("http://$LOOPBACK_HOST:$port$path"), sentinel, agent)

  private fun goodTargets(n: Int) = (0 until n).map { target("/good/$it", "sentinel $it", agent = it) }

  private companion object {
    val PLAIN_BODY = "filler 1\n".repeat(500) + "sentinel 1\n"
  }
}
