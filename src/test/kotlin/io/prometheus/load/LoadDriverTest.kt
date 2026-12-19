@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.load

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.prometheus.common.TestPorts.LOAD_DRIVER_TEST_PORT
import io.prometheus.load.support.ArrivalSchedule
import io.prometheus.load.support.LoadDriver
import io.prometheus.load.support.Slo
import io.prometheus.load.support.StepStats
import io.prometheus.load.support.Target
import io.prometheus.proxy.ScrapeHeaders
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LoadDriverTest : StringSpec() {
  private var server: EmbeddedServer<*, *>? = null

  init {
    beforeSpec {
      server =
        embeddedServer(CIO, port = LOAD_DRIVER_TEST_PORT, host = "127.0.0.1") {
          routing {
            get("/good/{n}") { call.respondText("filler 1\nsentinel ${call.parameters["n"]}\n") }
            get("/wrong") { call.respondText("filler 1\n") }
            get("/busy") { call.respondText("busy", status = HttpStatusCode.ServiceUnavailable) }
            get("/slow") {
              delay(3.seconds)
              call.respondText("late")
            }
            get("/headers") {
              val accept = call.request.headers["Accept"]
              val timeout = call.request.headers[ScrapeHeaders.SCRAPE_TIMEOUT_HEADER]
              call.respondText("accept=$accept\ntimeout=$timeout\n")
            }
          }
        }.start(wait = false)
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
        driver.openLoop(goodTargets(10), rate = 200.0, duration = 1.seconds, stats = stats)
        val result = stats.result("s", "step", 1, 10, 200.0, 1.0)
        result.ok shouldBe 200L
        result.sent shouldBe 200L
        result.sentinelMisses shouldBe 0L
        result.lagP99Ms.toLong() shouldBeLessThan 50L
      }
    }

    "a 200 without its sentinel, and a refusal, should count as failures" {
      LoadDriver().use { driver ->
        val stats = StepStats()
        val targets = [target("/wrong"), target("/busy")]
        driver.openLoop(targets, rate = 20.0, duration = 1.seconds, stats = stats)
        val result = stats.result("s", "step", 1, 2, 20.0, 1.0)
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
        driver.openLoop(targets, 40.0, 1.seconds, even) { target, _, _ -> if (target.agent % 2 == 0) even else odd }
        even.result("s", "even", 1, 2, 0.0, 1.0).ok shouldBe 20L
        odd.result("s", "odd", 1, 2, 0.0, 1.0).ok shouldBe 20L
      }
    }

    "scrapes due while the driver's in-flight cap is reached should be shed, not sent late" {
      LoadDriver(maxInFlight = 2, scrapeTimeoutSecs = 5).use { driver ->
        val stats = StepStats()
        driver.openLoop([target("/slow", "late")], rate = 20.0, duration = 500.milliseconds, stats = stats)
        val result = stats.result("s", "step", 1, 1, 20.0, 0.5)
        result.shed shouldBe 8L
        result.ok shouldBe 2L
      }
    }

    "a scrape the server doesn't answer by its timeout should fail as the client's timeout" {
      LoadDriver(scrapeTimeoutSecs = 1).use { driver ->
        val stats = StepStats()
        driver.openLoop([target("/slow")], rate = 1.0, duration = 1.seconds, stats = stats)
        stats.result("s", "step", 1, 1, 1.0, 1.0).errors shouldBe mapOf(Slo.CLIENT_TIMEOUT to 1L)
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

    "each scrape should carry Prometheus's Accept header and its scrape timeout" {
      LoadDriver(scrapeTimeoutSecs = 7).use { driver ->
        driver.scrapeOnce(target("/headers", "timeout=7")) shouldBe true
        driver.scrapeOnce(target("/headers", "accept=${LoadDriver.PROMETHEUS_ACCEPT}")) shouldBe true
        driver.scrapeOnce(target("/wrong")) shouldBe false
        driver.scrapeOnce(target("/busy")) shouldBe false
      }
    }
  }

  private companion object {
    fun target(
      path: String,
      sentinel: String = "sentinel",
      agent: Int = 0,
    ) = Target("http://127.0.0.1:$LOAD_DRIVER_TEST_PORT$path", sentinel, agent)

    fun goodTargets(n: Int) = (0 until n).map { target("/good/$it", "sentinel $it", agent = it) }
  }
}
