@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent.relay

import ch.qos.logback.classic.Level
import com.google.protobuf.Empty
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeEmpty
import io.ktor.http.HttpStatusCode
import io.mockk.coEvery
import io.mockk.mockk
import io.prometheus.agent.dashboard.AgentScrapeNow
import io.prometheus.agent.dashboard.AgentSnapshot
import io.prometheus.common.captureLogs
import io.prometheus.common.dashboard.ScrapeNowResult
import io.prometheus.common.dashboard.ScrapeSummary
import io.prometheus.grpc.DashboardRequest
import io.prometheus.grpc.DashboardUpdate
import io.prometheus.grpc.dashboardRequest
import io.prometheus.grpc.scrapeNowRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import io.prometheus.proxy.relay.relaySnapshot
import io.prometheus.proxy.relay.relayView

/**
 * [AgentRelay], the agent's side of the dashboard relay, over a fake [RelayTransport]: the test feeds the requests and
 * reads what the relay writes, in order.
 */
class AgentRelayTest : StringSpec() {
  // The first attempts' request streams are [scripted], one each; every later one reads [requests]. The first
  // [writesEnded] update streams end, as the proxy answers, after their first update. With [hold], the update stream
  // takes nothing after a full state's end until it completes; with [stalls], it takes nothing at all.
  private class FakeTransport(
    private val scripted: List<Flow<DashboardRequest>> = [],
    private val writesEnded: Int = 0,
    private val hold: CompletableDeferred<Unit>? = null,
    private val stalls: Boolean = false,
  ) : RelayTransport {
    val requests = Channel<DashboardRequest>(UNLIMITED)
    val written = Channel<DashboardUpdate>(UNLIMITED)
    val attempts = AtomicInt(0)
    val writes = AtomicInt(0)

    override fun requests(): Flow<DashboardRequest> =
      flow {
        val script = scripted.getOrNull(attempts.incrementAndFetch() - 1)
        if (script != null)
          emitAll(script)
        else
          for (request in requests) emit(request)
      }

    override suspend fun write(updates: Flow<DashboardUpdate>) {
      if (stalls)
        awaitCancellation()
      if (writes.incrementAndFetch() <= writesEnded)
        written.send(updates.first())
      else
        updates.collect {
          written.send(it)
          if (it.hasEnd()) hold?.await()
        }
    }
  }

  // A request stream that fails at once, one that ends at once, and one that fails after the proxy said something.
  private val failing =
    flow<DashboardRequest> { throw StatusException(Status.UNAVAILABLE.withDescription("proxy away")) }
  private val ended = emptyFlow<DashboardRequest>()
  private val failingAfterKeepalive =
    flow {
      emit(dashboardRequest { keepalive = true })
      throw StatusException(Status.UNAVAILABLE.withDescription("proxy gone"))
    }

  private fun agentSnapshot(paths: List<String> = ["p1", "p2"]) = relaySnapshot(paths.map { relayView(it) })

  private val watch = dashboardRequest { watch = Empty.getDefaultInstance() }
  private val unwatch = dashboardRequest { unwatch = Empty.getDefaultInstance() }

  private fun scrapeNowOf(
    id: Long,
    scraped: String,
  ) = dashboardRequest {
    scrapeNow =
      scrapeNowRequest {
        requestId = id
        path = scraped
        client = "10.0.0.9"
      }
  }

  private fun summary(scraped: String) =
    ScrapeSummary(
      path = scraped,
      statusCode = HttpStatusCode.OK,
      outcome = "success",
      duration = 12.milliseconds,
      bytes = 100,
      contentType = "text/plain",
      families = 1,
      samples = 2,
      hasEof = false,
      failure = "",
      excerpt = "up 1",
      isWhole = true,
    )

  // Runs [block] beside a relay over [transport] whose connection stays live, then cancels the relay. Bounded, so a
  // relay that never writes fails the test rather than hanging it. [block] gets the relay, and [onFailure] is told of
  // each failure. The relay runs in [context], which a test in virtual time leaves empty, so the relay shares its
  // scheduler.
  private suspend fun withRelay(
    transport: FakeTransport,
    snapshot: suspend () -> AgentSnapshot = { agentSnapshot() },
    changes: Flow<Any?> = emptyFlow(),
    tick: Duration = 1.hours,
    scrapeNow: AgentScrapeNow? = null,
    keepalive: Duration = Duration.INFINITE,
    isLive: () -> Boolean = { true },
    retryPause: Duration = 20.milliseconds,
    onFailure: () -> Unit = {},
    context: CoroutineContext = Dispatchers.Default,
    block: suspend (AgentRelay) -> Unit,
  ) {
    val relay =
      AgentRelay(
        agentId = { "A1" },
        snapshot = snapshot,
        changes = changes,
        tick = tick,
        scrapeNow = scrapeNow,
        transport = transport,
        keepalive = { keepalive },
        retryPause = retryPause,
        onFailure = onFailure,
      )
    coroutineScope {
      val running = launch(context) { relay.run(isLive) }
      try {
        withTimeout(10.seconds) { block(relay) }
        running.isActive.shouldBeTrue()
      } finally {
        running.cancelAndJoin()
      }
    }
  }

  // The next update the relay wrote that isn't a keepalive.
  private suspend fun FakeTransport.next(): DashboardUpdate {
    while (true) {
      val update = written.receive()
      if (!update.keepalive) return update
    }
  }

  // The updates the relay wrote up to and including a full state's end.
  private suspend fun FakeTransport.fullState(): List<DashboardUpdate> {
    val updates = mutableListOf<DashboardUpdate>()
    do updates += next() while (!updates.last().hasEnd())
    return updates
  }

  // What the relay wrote that's waiting, keepalives aside.
  private fun FakeTransport.waiting(): List<DashboardUpdate> =
    generateSequence { written.tryReceive().getOrNull() }.filterNot { it.keepalive }.toList()

  private suspend fun until(condition: () -> Boolean) {
    while (!condition()) delay(5.milliseconds)
  }

  init {
    "watch should send a full state, then changes on each feed write" {
      val transport = FakeTransport()
      val feed = MutableSharedFlow<Any?>()
      val paths = AtomicReference(["p1", "p2"])
      withRelay(transport, snapshot = { agentSnapshot(paths.get()) }, changes = feed) {
        transport.requests.send(watch)

        val full = transport.fullState()
        full.first().hasStart().shouldBeTrue()
        full.filter { it.hasPaths() }.flatMap { it.paths.pathsList }.map { it.path } shouldContainExactly
          ["p1", "p2"]
        full.forAll { it.agentId shouldBe "A1" }

        paths.set(["p1", "p2", "p3"])
        until { feed.subscriptionCount.value > 0 }
        feed.emit(1L)

        val change = transport.next()
        change.hasChange().shouldBeTrue()
        change.change.pathsList.map { it.path } shouldContainExactly ["p3"]
        change.agentId shouldBe "A1"
      }
    }

    "a watched agent should send its changes every tick" {
      val transport = FakeTransport()
      withRelay(transport, tick = 30.milliseconds) {
        transport.requests.send(watch)
        transport.fullState()

        repeat(2) { transport.next().hasChange().shouldBeTrue() }
      }
    }

    "unwatch should stop the updates" {
      val transport = FakeTransport()
      val calls = AtomicInt(0)
      val snapshots: suspend () -> AgentSnapshot = { agentSnapshot().also { calls.incrementAndFetch() } }
      withRelay(transport, snapshot = snapshots, tick = 30.milliseconds) {
        transport.requests.send(watch)
        transport.fullState()
        transport.next().hasChange().shouldBeTrue()

        transport.requests.send(unwatch)
        // Stopped once no snapshot is taken for a few ticks, where a running sender takes one each; then what it had in
        // flight as it stopped is dropped.
        var seen = calls.load()
        do {
          val before = seen
          delay(100.milliseconds)
          seen = calls.load()
        } while (seen != before)
        transport.waiting()

        delay(120.milliseconds)
        calls.load() shouldBe seen
        transport.waiting().shouldBeEmpty()
      }
    }

    // A tick or a feed write that comes while one change waits to be sent needs one more change after it, not one each.
    // In virtual time, so the count is exact: the stream is let go between ticks, and everything due then runs before
    // the next, so the sender takes one snapshot for the ticks it missed, where without conflate() it took one each.
    "ticks that come while the update stream is held up should send one more change, not one each" {
      runTest {
        val gate = CompletableDeferred<Unit>()
        val transport = FakeTransport(hold = gate)
        val calls = AtomicInt(0)
        val snapshots: suspend () -> AgentSnapshot = { agentSnapshot().also { calls.incrementAndFetch() } }
        withRelay(transport, snapshot = snapshots, tick = 10.milliseconds, context = EmptyCoroutineContext) {
          transport.requests.send(watch)
          transport.fullState()
          // About 50 ticks while the sender waits on the held stream, ending between two.
          delay(505.milliseconds)
          val held = calls.load()

          gate.complete(Unit)
          runCurrent()

          (calls.load() - held) shouldBe 1
        }
      }
    }

    "a scrape_now should be answered with the agent's result" {
      val transport = FakeTransport()
      val scrapeNow = mockk<AgentScrapeNow>()
      coEvery { scrapeNow.scrape("p1", "10.0.0.9") } returns ScrapeNowResult.Done(summary("p1"))
      withRelay(transport, scrapeNow = scrapeNow) {
        transport.requests.send(scrapeNowOf(7, "p1"))

        val reply = transport.next()
        reply.agentId shouldBe "A1"
        reply.hasScrapeNow().shouldBeTrue()
        reply.scrapeNow.requestId shouldBe 7L
        reply.scrapeNow.hasSummary().shouldBeTrue()
        reply.scrapeNow.summary.path shouldBe "p1"
        reply.scrapeNow.summary.statusCode shouldBe 200
      }
    }

    // A proxy that asks for Scrape nows while it doesn't read the update stream gets no answer past the cap, rather
    // than a coroutine holding each reply (December 4 audit, #7): the cap's replies wait, and one in the outbox, which
    // released its place, if it ran before the last request came.
    "scrape_nows the update stream doesn't take should be run no further than the cap" {
      val transport = FakeTransport(stalls = true)
      val scrapeNow = mockk<AgentScrapeNow>()
      val scraped = AtomicInt(0)
      coEvery { scrapeNow.scrape(any(), any()) } answers {
        scraped.incrementAndFetch()
        ScrapeNowResult.Done(summary("p1"))
      }
      withRelay(transport, scrapeNow = scrapeNow) {
        repeat(AgentRelay.MAX_PENDING_REPLIES * 4) { transport.requests.send(scrapeNowOf(it.toLong(), "p1")) }

        eventually(5.seconds) { scraped.load() shouldBeGreaterThanOrEqual AgentRelay.MAX_PENDING_REPLIES }
        delay(200.milliseconds)
        scraped.load() shouldBeLessThanOrEqual AgentRelay.MAX_PENDING_REPLIES + 1
      }
    }

    "a scrape_now the agent refuses should carry its status and reason" {
      val transport = FakeTransport()
      val scrapeNow = mockk<AgentScrapeNow>()
      coEvery { scrapeNow.scrape(any(), any()) } returns
        ScrapeNowResult.Refused(HttpStatusCode.TooManyRequests, "/p1 was scraped a moment ago")
      withRelay(transport, scrapeNow = scrapeNow) {
        transport.requests.send(scrapeNowOf(8, "p1"))

        val reply = transport.next().scrapeNow
        reply.requestId shouldBe 8L
        reply.hasSummary().shouldBeFalse()
        reply.refusedStatus shouldBe 429
        reply.refusedReason shouldBe "/p1 was scraped a moment ago"
      }
    }

    "a scrape_now with Scrape now off should be refused" {
      val transport = FakeTransport()
      withRelay(transport, scrapeNow = null) {
        transport.requests.send(scrapeNowOf(9, "p1"))

        val reply = transport.next().scrapeNow
        reply.requestId shouldBe 9L
        reply.refusedStatus shouldBe 404
        reply.refusedReason.shouldNotBeEmpty()
      }
    }

    // A scrape that throws is the scrape's failure, not the relay's: the relay stays up.
    "a scrape_now that fails should be refused, and leave the relay up" {
      val transport = FakeTransport()
      val scrapeNow = mockk<AgentScrapeNow>()
      coEvery { scrapeNow.scrape(any(), any()) } throws IllegalStateException("target exploded")
      withRelay(transport, scrapeNow = scrapeNow) {
        transport.requests.send(scrapeNowOf(10, "p1"))

        val reply = transport.next().scrapeNow
        reply.requestId shouldBe 10L
        reply.refusedStatus shouldBe 500
        reply.refusedReason shouldContain "target exploded"

        transport.requests.send(watch)
        transport.fullState().first().hasStart().shouldBeTrue()
        transport.attempts.load() shouldBe 1
      }
    }

    "a transport failure should be retried after the pause, and never end the run" {
      val transport = FakeTransport([failing, failing])
      val logs =
        captureLogs<AgentRelay>(Level.INFO) {
          withRelay(transport) {
            transport.requests.send(watch)

            transport.fullState().first().hasStart().shouldBeTrue()
            transport.attempts.load() shouldBe 3
          }
        }

      // Once for the run of failures, not once per attempt.
      val warnings = logs.filter { it.level == Level.WARN }.map { it.formattedMessage }
      warnings.size shouldBe 1
      warnings.single() shouldContain "UNAVAILABLE: proxy away"
    }

    // The relay was up between the two, so the second failure starts a run of its own.
    "a failure after the proxy was heard from should be logged again" {
      val transport = FakeTransport([failing, failingAfterKeepalive, failing])
      val logs =
        captureLogs<AgentRelay>(Level.INFO) {
          withRelay(transport) {
            transport.requests.send(watch)

            transport.fullState().first().hasStart().shouldBeTrue()
            transport.attempts.load() shouldBe 4
          }
        }

      logs.filter { it.level == Level.WARN }.map { it.formattedMessage }.apply {
        size shouldBe 2
        this[0] shouldContain "proxy away"
        this[1] shouldContain "proxy gone"
      }
    }

    // As the agent stops or reconnects, the channel's end fails the streams; the connection's tasks log nothing then.
    "a failure as the connection ends should be logged as nothing, and not retried" {
      val live = AtomicBoolean(true)
      val endingConnection =
        flow<DashboardRequest> {
          live.store(false)
          throw StatusException(Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked"))
        }
      val transport = FakeTransport([endingConnection])
      val logs =
        captureLogs<AgentRelay>(Level.INFO) {
          runTest {
            withRelay(transport, isLive = { live.load() }, context = EmptyCoroutineContext) {
              until { transport.attempts.load() == 1 }
              delay(1.seconds)
              transport.attempts.load() shouldBe 1
            }
          }
        }

      logs.filter { it.level == Level.WARN }.shouldBeEmpty()
    }

    // A connection's streams all fail in the same instant when it breaks, and the relay's was often the first, before
    // another's had ended the connection: about half the time, it was logged and counted as the relay's failure.
    "a failure just before the connection is known to have ended should be neither logged nor counted" {
      val failures = AtomicInt(0)
      val live = AtomicBoolean(true)
      val closed = FakeTransport([failing])
      val cancelled = FakeTransport([failing])
      val logs =
        captureLogs<AgentRelay>(Level.INFO) {
          runTest {
            // Its context is closed, which the relay asks about
            withRelay(
              closed,
              isLive = { live.load() },
              retryPause = 5.seconds,
              onFailure = { failures.incrementAndFetch() },
              context = EmptyCoroutineContext,
            ) {
              until { closed.attempts.load() == 1 }
              delay(20.milliseconds)
              live.store(false)
              delay(9.seconds)
              closed.attempts.load() shouldBe 1
            }
            // Its tasks are cancelled, the relay's too, as this block returns
            withRelay(cancelled, onFailure = { failures.incrementAndFetch() }, context = EmptyCoroutineContext) {
              until { cancelled.attempts.load() == 1 }
              delay(20.milliseconds)
            }
          }
        }

      logs.filter { it.level == Level.WARN }.shouldBeEmpty()
      failures.load() shouldBe 0
    }

    // What agent_dashboard_relay_up reports: 1 while the streams are open, and 0 while the relay waits out its pause
    // after a failure.
    "the relay should be up while its streams are open, and down while it waits to retry a failure" {
      val open = FakeTransport()
      withRelay(open) { relay ->
        until { open.attempts.load() == 1 }
        relay.isUp.shouldBeTrue()
      }

      val failed = FakeTransport([failing])
      withRelay(failed, retryPause = 1.hours) { relay ->
        until { failed.attempts.load() == 1 }
        until { !relay.isUp }
        failed.attempts.load() shouldBe 1
      }
    }

    // agent_dashboard_relay_failures_total counts each failure, the repeats the log keeps at DEBUG too, but neither a
    // request stream that ends nor a failure as the connection ends, which isn't the relay's.
    "every failure should be counted, repeats included, and nothing else" {
      val failures = AtomicInt(0)
      val transport = FakeTransport([failing, failing, ended])
      withRelay(transport, onFailure = { failures.incrementAndFetch() }) {
        transport.requests.send(watch)

        transport.fullState().first().hasStart().shouldBeTrue()
        transport.attempts.load() shouldBe 4
        failures.load() shouldBe 2
      }

      val live = AtomicBoolean(true)
      val endingConnection =
        flow<DashboardRequest> {
          live.store(false)
          throw StatusException(Status.UNAVAILABLE.withDescription("Channel shutdownNow invoked"))
        }
      val ending = FakeTransport([endingConnection])
      val endingFailures = AtomicInt(0)
      runTest {
        withRelay(
          ending,
          isLive = { live.load() },
          onFailure = { endingFailures.incrementAndFetch() },
          context = EmptyCoroutineContext,
        ) {
          until { ending.attempts.load() == 1 }
          delay(1.seconds)
          endingFailures.load() shouldBe 0
        }
      }
    }

    "a request stream that ends should be opened again after the pause" {
      val transport = FakeTransport([ended])
      withRelay(transport) {
        transport.requests.send(watch)

        transport.fullState().first().hasStart().shouldBeTrue()
        transport.attempts.load() shouldBe 2
      }
    }

    "an update stream the proxy ends should be opened again after the pause, with a request stream" {
      val transport = FakeTransport(writesEnded = 1)
      withRelay(transport) {
        // The first attempt's request stream would take the watch, and end with it. Counted by the update streams,
        // since the first attempt can end before its request stream opens, its update stream ending before the
        // reader starts; by the second update stream, the first attempt's reader is gone, and the watch waits for the
        // second's.
        until { transport.writes.load() == 2 }
        transport.requests.send(watch)

        transport.fullState().first().hasStart().shouldBeTrue()
      }
    }

    // A proxy without a transport filter learns from it which agent the stream is for.
    "the write stream should open with a keepalive naming the agent" {
      val transport = FakeTransport()
      withRelay(transport) {
        val first = transport.written.receive()
        first.keepalive.shouldBeTrue()
        first.agentId shouldBe "A1"

        // No interval from the proxy: no keepalive after that one.
        withTimeoutOrNull(100.milliseconds) { transport.written.receive() }.shouldBeNull()
      }
    }

    "an idle write stream should send keepalives" {
      val transport = FakeTransport()
      withRelay(transport, keepalive = 50.milliseconds) {
        repeat(3) {
          val update = transport.written.receive()
          update.keepalive.shouldBeTrue()
          update.agentId shouldBe "A1"
        }
      }
    }

    "a second watch should start a fresh full state only after the first sender stopped" {
      val transport = FakeTransport()
      val feed = MutableSharedFlow<Any?>()
      val calls = AtomicInt(0)
      val firstStopped = AtomicBoolean(false)
      val stoppedBeforeSecond = CompletableDeferred<Boolean>()
      val snapshots: suspend () -> AgentSnapshot = {
        when (calls.incrementAndFetch()) {
          1 -> {
            agentSnapshot()
          }

          // The first sender's change, which waits until it's cancelled, and takes a while to stop.
          2 -> {
            try {
              awaitCancellation()
            } finally {
              withContext(NonCancellable) { delay(100.milliseconds) }
              firstStopped.store(true)
            }
          }

          else -> {
            agentSnapshot().also { stoppedBeforeSecond.complete(firstStopped.load()) }
          }
        }
      }
      withRelay(transport, snapshot = snapshots, changes = feed) {
        transport.requests.send(watch)
        transport.fullState()
        until { feed.subscriptionCount.value > 0 }
        feed.emit(1L)
        until { calls.load() == 2 }

        transport.requests.send(watch)

        transport.fullState().first().hasStart().shouldBeTrue()
        stoppedBeforeSecond.await().shouldBeTrue()
      }
    }

    "a relay whose connection isn't live should open no stream" {
      val transport = FakeTransport()
      withRelay(transport, isLive = { false }) {
        delay(100.milliseconds)
        transport.attempts.load() shouldBe 0
        transport.waiting().shouldBeEmpty()
      }
    }
  }
}
