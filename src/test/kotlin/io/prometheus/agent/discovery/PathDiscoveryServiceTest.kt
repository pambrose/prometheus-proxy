@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent.discovery

import io.prometheus.agent.AgentActivityLog
import io.prometheus.agent.AgentActivityKind
import ch.qos.logback.classic.Level
import com.google.common.util.concurrent.Uninterruptibles.awaitUninterruptibly
import io.grpc.Status
import io.grpc.StatusException
import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.common.captureLogs
import io.prometheus.common.deadlineExceeded
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.prometheus.agent.AgentPathManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PathDiscoveryServiceTest : StringSpec() {
  init {
    // A file that fails every read is one line in the agent dashboard's feed, as it is one WARN in the log.
    "a discovery failure should be recorded in the activity feed when it is new or changes, not while it repeats" {
      val log = AgentActivityLog(capacity = 20)
      val failures = ArrayDeque(["missing", "missing", "unparseable"])
      val service =
        PathDiscoveryService(mockk(relaxed = true), { throw IOException(failures.removeFirst()) }, 30, log)
      repeat(3) { service.reconcileOnce() }

      log.snapshot().entries.map { it.kind to it.detail } shouldBe
        [
          AgentActivityKind.DISCOVERY_FAILED to "IOException: unparseable",
          AgentActivityKind.DISCOVERY_FAILED to "IOException: missing",
        ]
    }

    // The feed shows a failure as news, so a read that works again says so, once, as the log's INFO does: otherwise the
    // failure, the newest discovery line, looks current.
    "discovery reading the file again after a failure should be one line in the feed, and a success after it none" {
      val log = AgentActivityLog(capacity = 20)
      val reads = ArrayDeque([false, true, true])
      val service =
        PathDiscoveryService(
          mockk(relaxed = true),
          {
            if (reads.removeFirst())
              [DiscoveredPath(name = "app", path = "app_metrics", url = "http://app/metrics", labels = "{}")]
            else
              throw IOException("missing")
          },
          30,
          log,
        )
      repeat(3) { service.reconcileOnce() }

      log.snapshot().entries.map { it.kind.label to it.detail } shouldBe
        [
          "discovery recovered" to "1 entry read",
          "discovery failed" to "IOException: missing",
        ]
    }

    // A failure on the last connection's discovery is still the feed's newest word on it, so the new connection's first
    // good read says it recovered, though each connection starts its discovery afresh.
    "a read that works on a new connection after the last one's failed should be in the feed as a recovery" {
      val log = AgentActivityLog(capacity = 20)
      val reads = ArrayDeque([false, true])
      val service =
        PathDiscoveryService(
          mockk(relaxed = true),
          { if (reads.removeFirst()) [] else throw IOException("missing") },
          30,
          log,
        )
      repeat(2) {
        var ticks = 0
        service.run { ticks++ < 1 }
      }

      log.snapshot().entries.map { it.kind.label } shouldBe ["discovery recovered", "discovery failed"]
    }

    // The agent counts each reconcile by outcome, the repeats of a lasting failure included, which the log and the
    // activity feed leave out.
    "every reconcile should be reported by whether it succeeded" {
      val outcomes = mutableListOf<Boolean>()
      val reads = ArrayDeque([false, false, true])
      val service =
        PathDiscoveryService(
          mockk(relaxed = true),
          { if (reads.removeFirst()) [] else throw IOException("missing") },
          30,
        ) { succeeded -> outcomes += succeeded }

      repeat(3) { service.reconcileOnce() }

      outcomes shouldBe [false, false, true]
    }

    "a read failure before any successful read should reconcile nothing, keeping the live set" {
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val service = PathDiscoveryService(pathManager, { throw IOException("boom") }, 30)

      service.reconcileOnce()

      coVerify(exactly = 0) { pathManager.reconcileDiscoveredPaths(any()) }
    }

    // Every connect clears the agent's paths, so the live set can't be the last-known-good one: an agent that
    // reconnected while the file was unreadable registered no discovered paths at all, and each target returned 404
    // until the file was fixed. A failed read now reconciles the last list read successfully.
    "a read failure should reconcile the last paths read, so a reconnect registers them again" {
      val desired = [DiscoveredPath("a", "a_metrics", "http://a/m", "{}")]
      val reads = AtomicInt(0)
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val source =
        PathDiscoverySource {
          if (reads.incrementAndFetch() == 1) desired else throw IOException("bad edit")
        }
      val service = PathDiscoveryService(pathManager, source, 30)

      service.reconcileOnce()
      service.reconcileOnce()

      coVerify(exactly = 2) { pathManager.reconcileDiscoveredPaths(desired) }
    }

    // A failed tick was logged and discovery went on, JVM Errors included, so an agent out of stack or heap ran on in
    // the state the Error left it in (November #7). An Error now propagates, to fail the connection and stop the agent.
    "a JVM Error reading the discovery file should propagate, not be logged as a failed tick" {
      val service = PathDiscoveryService(mockk(relaxed = true), { throw StackOverflowError("test") }, 30)

      shouldThrow<StackOverflowError> { service.reconcileOnce() }
    }

    "a JVM Error reconciling the paths read should propagate" {
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      coEvery { pathManager.reconcileDiscoveredPaths(any()) } throws OutOfMemoryError("test")
      val service = PathDiscoveryService(pathManager, { [] }, 30)

      shouldThrow<OutOfMemoryError> { service.reconcileOnce() }
    }

    // An exception from registering what was read, as from a proxy that refuses a call, fails its tick as a failed
    // read does: warned about, kept for the dashboard, and reported, while discovery goes on to the next tick, whose
    // reconcile succeeds.
    "an exception reconciling the paths read should fail only its tick" {
      val desired = [DiscoveredPath("a", "a_metrics", "http://a/m", "{}")]
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      coEvery { pathManager.reconcileDiscoveredPaths(desired) } throws IllegalStateException("proxy busy") andThen Unit
      val outcomes = mutableListOf<Boolean>()
      val service = PathDiscoveryService(pathManager, { desired }, 30) { succeeded -> outcomes += succeeded }

      val warnings =
        captureLogs<PathDiscoveryService>(Level.WARN) { service.reconcileOnce() }
          .filter { "reconcile failed" in it.formattedMessage }
      warnings.single().throwableProxy.shouldNotBeNull().message shouldBe "proxy busy"
      service.reconcileFailure.shouldNotBeNull().message shouldContain "proxy busy"

      service.reconcileOnce()
      service.reconcileFailure.shouldBeNull()
      outcomes shouldBe [false, true]
      coVerify(exactly = 2) { pathManager.reconcileDiscoveredPaths(desired) }
    }

    // A path of just "/" normalizes to "", which can never register, so discovery drops it like a blank one.
    "a discovered path of just a slash should not be usable" {
      DiscoveredPath("root", "/", "http://root.local/metrics", "{}").usable shouldBe false
      DiscoveredPath("ok", "/ok", "http://ok.local/metrics", "{}").usable shouldBe true
    }

    // The proxy serves a path as one segment, and drops one leading slash, as the agent does, so "//ok" was taken as
    // "ok" under a key the agent never looked it up by (November 26 #11).
    "a discovered path of more than one segment should not be usable" {
      for (path in ["//ok", "/app/metrics", "app/metrics", "//"]) {
        withClue(path) { DiscoveredPath("bad", path, "http://bad.local/metrics", "{}").usable shouldBe false }
      }
    }

    // An entry the proxy refuses for any other rule (AgentValues.pathProblem) is unusable too, so it's reported as a
    // skipped entry rather than sent to be refused on every reconcile: whitespace, an invisible formatting character,
    // a dot segment, or an encoded slash (December 4 audit, #31).
    "a discovered path the proxy refuses should not be usable" {
      for (path in ["/a b", "/a\u202eb", "/..", "/..;x", "/a%2fb", "/a\\b"]) {
        withClue(path.codePoints().toArray().joinToString()) {
          DiscoveredPath("bad", path, "http://bad.local/metrics", "{}").usable shouldBe false
        }
      }
    }

    "skippedEntries should come from the source" {
      val skipped = [DiscoveredPath("bad", "", "http://bad.local/metrics", "{}")]

      PathDiscoveryService(mockk(relaxed = true), SkippingSource(skipped), 1).skippedEntries shouldBe skipped
    }

    // The agent's debug page has an entry a line, and a skipped entry's path and url are its discovery file writer's
    // text, dropped for what it holds, so a line break in either forged an entry; each is shown escaped, the url
    // redacted.
    "skippedToPlainText should list the skipped entries escaped, one a line, and say so when there are none" {
      val skipped =
        [
          DiscoveredPath("bad", "m\n/forged", "http://user:pw@bad.local/metrics", "{}"),
          DiscoveredPath("bad", "", "http://bad.local/m\r\npath='forged' url='x'", "{}"),
        ]
      val source = SkippingSource()
      val service = PathDiscoveryService(mockk(relaxed = true), source, 1)

      service.skippedToPlainText() shouldBe "Skipped Discovery Entries: none"
      source.skippedEntries = skipped
      service.skippedToPlainText().lines() shouldBe
        [
          "Skipped Discovery Entries (a single-segment path and a url are required):",
          """path='m\n/forged', url='http://***@bad.local/metrics'""",
          """path='', url='http://bad.local/m\r\npath='forged' url='x''""",
        ]
    }

    // A lambda source reports nothing, which is why the property is not on PathDiscoverySource itself.
    "skippedEntries should be empty for a source that does not report them" {
      val source = PathDiscoverySource { [] }

      PathDiscoveryService(mockk(relaxed = true), source, 1).skippedEntries.shouldBeEmpty()
    }

    "a successful read reconciles the desired set" {
      val desired = [DiscoveredPath("a", "a_metrics", "http://a/m", "{}")]
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val service = PathDiscoveryService(pathManager, { desired }, 30)

      service.reconcileOnce()

      coVerify(exactly = 1) { pathManager.reconcileDiscoveredPaths(desired) }
    }

    // The agent's dashboard shows the last read's failure, on a port that may have no login, and a file's parse error
    // can quote a line of it, a target's URL with its password.
    "a read's failure should be kept for the dashboard with any URL's credentials redacted, until a read succeeds" {
      var fail = true
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val service =
        PathDiscoveryService(
          pathManager,
          {
            if (fail)
              throw IllegalStateException("line 3: bad entry url: \"http://ops:s3cret@host/metrics?token=t0k\"")
            []
          },
          30,
        )

      service.reconcileFailure.shouldBeNull()
      service.reconcileOnce()
      service.reconcileFailure.shouldNotBeNull().message.apply {
        this shouldContain "IllegalStateException: line 3: bad entry url"
        this shouldNotContain "s3cret"
        this shouldNotContain "t0k"
      }
      fail = false
      service.reconcileOnce()
      service.reconcileFailure.shouldBeNull()
    }

    "a successful empty read reconciles to empty (removes all discovered)" {
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val service = PathDiscoveryService(pathManager, { [] }, 30)

      service.reconcileOnce()

      coVerify(exactly = 1) { pathManager.reconcileDiscoveredPaths([]) }
    }

    // run() is what the Agent launches, and ends by cancelling it. keepRunning is a backstop: the interval wait is
    // sliced, so if nothing cancels it, discovery still ends within one slice of keepRunning turning false, rather than
    // a full interval later.
    "run should stop within one wait slice once keepRunning turns false" {
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val running = AtomicBoolean(true)
      val firstRead = CompletableDeferred<Unit>()
      // A 60s interval, so an unsliced wait would keep run() alive far past the timeout below.
      val service =
        PathDiscoveryService(pathManager, { emptyList<DiscoveredPath>().also { firstRead.complete(Unit) } }, 60)

      val job = launch(Dispatchers.Default) { service.run { running.load() } }
      withTimeout(5.seconds) { firstRead.await() }
      running.store(false)
      withTimeout(5.seconds) { job.join() }

      coVerify(exactly = 1) { pathManager.reconcileDiscoveredPaths([]) }
    }

    // A missing or malformed discovery file is re-read every reconcile, so its failure logged a WARN with a full stack
    // trace every reconcileIntervalSecs -- about 2,880 a day at the default 30s -- for as long as it lasted.
    "a repeating read failure should be warned about once, with its stack trace, then logged at DEBUG" {
      val service = PathDiscoveryService(mockk(relaxed = true), { throw IOException("no such file") }, 30)

      val events =
        captureLogs<PathDiscoveryService>(Level.DEBUG) { repeat(3) { service.reconcileOnce() } }
          .filter { "reconcile failed" in it.formattedMessage }

      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.DEBUG]
      events.first().throwableProxy.shouldNotBeNull()
    }

    "a different read failure should be warned about again" {
      val failures = ArrayDeque(["no such file", "no such file", "parse error at line 3"])
      val service = PathDiscoveryService(mockk(relaxed = true), { throw IOException(failures.removeFirst()) }, 30)

      val warnings =
        captureLogs<PathDiscoveryService>(Level.WARN) { repeat(3) { service.reconcileOnce() } }
          .filter { "reconcile failed" in it.formattedMessage }

      warnings shouldHaveSize 2
    }

    // gRPC's DEADLINE_EXCEEDED description carries the time the call took, so a source whose remote call kept timing
    // out failed with a new message on every poll, and each logged a WARN with its stack trace (November #39). A
    // failure with a gRPC status is compared by its code; the full description is still logged.
    "reconciles failing with DEADLINE_EXCEEDED descriptions that differ only in the elapsed time should log one WARN" {
      val failures =
        ArrayDeque(
          [
            deadlineExceeded("29.999954000"),
            deadlineExceeded("29.999961000"),
            StatusException(Status.UNAVAILABLE.withDescription("io exception")),
          ],
        )
      val service = PathDiscoveryService(mockk(relaxed = true), { throw failures.removeFirst() }, 30)

      val events =
        captureLogs<PathDiscoveryService>(Level.DEBUG) { repeat(3) { service.reconcileOnce() } }
          .filter { "reconcile failed" in it.formattedMessage }

      // A change of status code is still a change.
      events.map { it.level } shouldBe [Level.WARN, Level.DEBUG, Level.WARN]
      events[0].throwableProxy.shouldNotBeNull().message shouldContain "after 29.999954000s"
      events[1].formattedMessage shouldContain "after 29.999961000s"
    }

    // Recovery is reported, and a later failure -- even the same one -- is news again.
    "a read that succeeds after failures should say so, and a later failure should be warned about again" {
      val reads = AtomicInt(0)
      val source = PathDiscoverySource { if (reads.incrementAndFetch() == 2) [] else throw IOException("boom") }
      val service = PathDiscoveryService(mockk(relaxed = true), source, 30)

      val events = captureLogs<PathDiscoveryService>(Level.INFO) { repeat(3) { service.reconcileOnce() } }

      events.filter { "reconcile failed" in it.formattedMessage } shouldHaveSize 2
      events.map { it.formattedMessage }.filter { "succeeded again" in it } shouldHaveSize 1
    }

    // run() starts again on every connection, and a reconnect clears the discovered paths. A failure that carried over
    // from the last connection was logged only at DEBUG -- and as "keeping current paths", when there were none.
    "a repeating read failure should be warned about again on a new connection" {
      val service = PathDiscoveryService(mockk(relaxed = true), { throw IOException("no such file") }, 30)

      val warnings =
        captureLogs<PathDiscoveryService>(Level.WARN) {
          repeat(2) {
            var ticks = 0
            service.run { ticks++ < 1 }
          }
        }.filter { "reconcile failed" in it.formattedMessage }

      warnings shouldHaveSize 2
    }

    // As from a network mount whose server is away. The loop called the source itself, so the connection's end, which
    // waits for the loop, waited for the read: the agent neither connected again nor stopped.
    "a read that never returns should hold up neither the connection's end nor the next one's paths" {
      val source = HangingSource([APP])
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val reconciled = CopyOnWriteArrayList<List<DiscoveredPath>>()
      coEvery { pathManager.reconcileDiscoveredPaths(any()) } answers { reconciled += firstArg<List<DiscoveredPath>>() }
      val outcomes = Channel<Boolean>(Channel.UNLIMITED)
      val service =
        PathDiscoveryService(pathManager, source, 1, readLimit = 100.milliseconds) { outcomes.trySend(it) }
      val loops = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        withTimeout(WAIT) {
          val connection = loops.launch { service.run { true } }
          while (!outcomes.receive()) {
            // A read that was slow to start
          }
          source.hang()
          val before = source.reads.load()
          eventually(WAIT) { source.reads.load() shouldBeGreaterThan before }
          while (outcomes.receive()) {
            // A read that ended before the source hung
          }
          // Kept just after the outcome is told
          eventually(WAIT) {
            service.reconcileFailure.shouldNotBeNull().message shouldContain "hasn't returned"
          }
          connection.cancelAndJoin()

          val reads = source.reads.load()
          reconciled.clear()
          while (outcomes.tryReceive().isSuccess) {
            // What the first connection still told
          }
          val next = loops.launch { service.run { true } }
          repeat(2) { outcomes.receive() shouldBe false }
          next.cancelAndJoin()
          // The last good paths, registered again, and no other read started beside the one that hangs
          reconciled.distinct() shouldBe [[APP]]
          source.reads.load() shouldBe reads
        }
      } finally {
        source.release()
        loops.cancel()
      }
    }

    // A mount can be so slow that every read outlasts the limit. Its paths are still registered once a read ends, not
    // an interval later, or never.
    "a read that outlasts its limit should be used as soon as it ends" {
      val source = HangingSource([APP]).apply { hang() }
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val outcomes = Channel<Boolean>(Channel.UNLIMITED)
      // A 60s interval, so a read used only by the next tick would come too late
      val service =
        PathDiscoveryService(pathManager, source, 60, readLimit = 100.milliseconds) { outcomes.trySend(it) }

      val job = launch(Dispatchers.Default) { service.run { true } }
      try {
        withTimeout(WAIT) {
          outcomes.receive() shouldBe false
          service.discoveredEntries.shouldBeEmpty()
          source.release()
          outcomes.receive() shouldBe true
        }
        service.discoveredEntries shouldBe [APP]
        service.reconcileFailure.shouldBeNull()
      } finally {
        source.release()
        job.cancelAndJoin()
      }
    }

    // Each read of a mount that slow would otherwise be a WARN, a failure on the dashboard, and then a recovery.
    "a read should get twice as long as the last one took, so a mount that's always slow fails only its first" {
      val took = ArrayDeque([1.seconds, 300.milliseconds])
      val outcomes = mutableListOf<Boolean>()
      val source = PathDiscoverySource { [APP].also { Thread.sleep(took.removeFirst().inWholeMilliseconds) } }
      val service =
        PathDiscoveryService(mockk(relaxed = true), source, 1, readLimit = 100.milliseconds) { outcomes += it }

      service.reconcileOnce()
      eventually(WAIT) { service.hasUnusedRead shouldBe true }
      repeat(2) { service.reconcileOnce() }

      outcomes shouldBe [false, true, true]
    }

    // As from a network mount that gives up on its server only after longer than the longest limit. Each read then has
    // two failures, in turn, each different from the one before it.
    "reads that outlast their limit and then fail should be warned about once for each, until the failure changes" {
      val log = AgentActivityLog(capacity = 20)
      val source = HangingSource([APP])
      val service =
        PathDiscoveryService(mockk(relaxed = true), source, 1, log, readLimit = 50.milliseconds)

      val events =
        captureLogs<PathDiscoveryService>(Level.DEBUG) {
          for (failure in ["timed out", "timed out", "timed out", "stale file handle"]) {
            source.hang()
            service.reconcileOnce()
            source.release(IOException(failure))
            eventually(WAIT) { service.hasUnusedRead shouldBe true }
            service.reconcileOnce()
          }
        }.filter { "reconcile failed" in it.formattedMessage }

      events.chunked(2) { (overdue, ended) -> overdue.level to ended.level } shouldBe
        [
          Level.WARN to Level.WARN,
          Level.DEBUG to Level.DEBUG,
          Level.DEBUG to Level.DEBUG,
          Level.DEBUG to Level.WARN,
        ]
      log.snapshot().entries.map { it.detail.substringAfter(": ").substringBefore(",") } shouldBe
        ["stale file handle", "timed out", "A read of the discovery file hasn't returned"]
    }

    // A connection can end during a read, and the next begin long after it. Its list would stay registered for an
    // interval, with targets that have gone and without those that came.
    "a read that ended while the agent was disconnected should be read again by the next connection" {
      val source = HangingSource([APP]).apply { hang() }
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val reconciled = CompletableDeferred<List<DiscoveredPath>>()
      coEvery { pathManager.reconcileDiscoveredPaths(any()) } answers { reconciled.complete(firstArg()) }
      val service = PathDiscoveryService(pathManager, source, 60)

      val loops = CoroutineScope(SupervisorJob() + Dispatchers.Default)
      try {
        withTimeout(WAIT) {
          val connection = loops.launch { service.run { true } }
          eventually(WAIT) { source.reads.load() shouldBe 1 }
          connection.cancelAndJoin()
          source.release()
          eventually(WAIT) { service.hasUnusedRead shouldBe true }
          source.paths = []
          val _ = loops.launch { service.run { true } }
          reconciled.await().shouldBeEmpty()
        }
      } finally {
        source.release()
        loops.cancel()
      }
    }

    // The read has a thread of its own, where an Error would otherwise be lost: during a connection, and between two.
    "a JVM Error in a read that outlasted its limit, or its connection, should still propagate" {
      for (isConnected in [true, false]) {
        withClue("connected: $isConnected") {
          val source = HangingSource([]).apply { hang() }
          val failed = CompletableDeferred<Unit>()
          val service =
            PathDiscoveryService(mockk(relaxed = true), source, 60, readLimit = 100.milliseconds) {
              failed.complete(Unit)
            }
          val loops = CoroutineScope(SupervisorJob() + Dispatchers.Default)
          try {
            withTimeout(WAIT) {
              val connection = loops.async { service.run { true } }
              failed.await()
              if (!isConnected)
                connection.cancelAndJoin()
              source.release(OutOfMemoryError("test"))
              if (!isConnected)
                eventually(WAIT) { service.hasUnusedRead shouldBe true }
              val loop = if (isConnected) connection else loops.async { service.run { true } }
              shouldThrow<OutOfMemoryError> { loop.await() }
            }
          } finally {
            source.release()
            loops.cancel()
          }
        }
      }
    }

    // A failed read skips only its own tick: the loop must still reconcile on the next one.
    "run should keep reconciling on later ticks after a read fails" {
      val desired = [DiscoveredPath("a", "a_metrics", "http://a/m", "{}")]
      val pathManager = mockk<AgentPathManager>(relaxed = true)
      val reconciled = CompletableDeferred<Unit>()
      coEvery { pathManager.reconcileDiscoveredPaths(desired) } answers {
        reconciled.complete(Unit)
      }
      val reads = AtomicInt(0)
      val running = AtomicBoolean(true)
      val source = PathDiscoverySource { if (reads.incrementAndFetch() == 1) throw IOException("boom") else desired }
      val service = PathDiscoveryService(pathManager, source, 1)

      val job = launch(Dispatchers.Default) { service.run { running.load() } }
      try {
        withTimeout(10.seconds) { reconciled.await() }
      } finally {
        running.store(false)
        withTimeout(5.seconds) { job.join() }
      }
      reads.load() shouldBeGreaterThanOrEqual 2
    }
  }

  companion object {
    // Generous, for a slow machine: nothing waits it out but a spec that fails.
    private val WAIT = 20.seconds
    private val APP = DiscoveredPath("app", "app_metrics", "http://app/metrics", "{}")
  }
}

// A source that lists [paths], whose reads, counted in [reads], block while it hangs, whatever interrupts them.
private class HangingSource(
  @Volatile var paths: List<DiscoveredPath>,
) : PathDiscoverySource {
  val reads = AtomicInt(0)

  @Volatile
  private var latch = CountDownLatch(0)

  @Volatile
  private var failure: Throwable? = null

  fun hang() {
    latch = CountDownLatch(1)
  }

  // Has the reads return, or throw [failure]
  fun release(failure: Throwable? = null) {
    this.failure = failure
    latch.countDown()
  }

  override fun read(): List<DiscoveredPath> {
    // Counted first, so a read counted after hang() hangs. What it lists is settled before it blocks.
    val _ = reads.incrementAndFetch()
    val listed = paths
    awaitUninterruptibly(latch)
    failure?.let { throw it }
    return listed
  }
}

// A source that reads nothing and reports [skippedEntries] as the entries it dropped.
private class SkippingSource(
  override var skippedEntries: List<DiscoveredPath> = [],
) : PathDiscoverySource,
  SkippedEntryReporter {
  override fun read(): List<DiscoveredPath> = []
}
