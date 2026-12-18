@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import io.kotest.core.spec.style.StringSpec
import io.ktor.http.HttpStatusCode
import io.prometheus.common.Lincheck
import io.prometheus.common.ScrapeResults
import io.prometheus.grpc.registerAgentRequest
import io.prometheus.proxy.ScrapeRequestManager.Admission
import org.jetbrains.lincheck.datastructures.IntGen
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Param
import org.jetbrains.lincheck.datastructures.StressOptions
import org.jetbrains.lincheck.datastructures.Validate
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration

// Lincheck races the proxy's in-flight scrape tracking: HTTP handlers admitting requests under the in-flight limit and
// their identity's share of it, and untracking them when done, against an agent's answer and a chunk of its result,
// each charged against the in-flight result budgets, a single failure, and failAllScrapeRequests on disconnect, all
// completing the same requests. Checked after every step or run:
//  - the tracked-request map never exceeds the limit, nor an identity's requests its share, nor what the results hold
//    their budgets, and the counters agree with the map once quiet;
//  - once every request is untracked, the results hold nothing and no identity has a request counted;
//  - each completed request carries one completer's result and matching proxyFailure, never a mix of two;
//  - failAllScrapeRequests completes only the disconnecting agent's requests.
//
// Lincheck 4.0 deprecates ModelCheckingOptions and StressOptions for Lincheck.runConcurrentTest, which runs a block
// rather than checking @Operation calls against a sequential run, so this spec keeps them until Lincheck drops them.
@Suppress("DEPRECATION")
class ScrapeRequestManagerLincheckTest : StringSpec() {
  init {
    tags(Lincheck)

    "scrape tracking keeps the in-flight limit and one completion per request under model checking" {
      // An answer or failure for a request its handler already untracked is logged, at DEBUG since November #3, and a
      // result the budgets refuse at WARN, once a minute for each identity. With either on, Logback formatting its
      // timestamp walks the JDK's locale tables -- thousands of steps model checking traces and reports as a hang --
      // and the refusal's throttle reads the clock, which differs between the runs model checking replays.
      withLoggingOff(ScrapeRequestManager::class.java, ResultBytes::class.java) {
        ModelCheckingOptions()
          // Lincheck 3.7 throws an NPE in SnapshotTracker while minimizing a failure found from a Kotest coroutine,
          // hiding the failure itself; report the unminimized scenario instead.
          .minimizeFailedScenario(false)
          .iterations(ITERATIONS)
          .invocationsPerIteration(INVOCATIONS)
          .threads(THREADS)
          .actorsPerThread(ACTORS_PER_THREAD)
          .check(ScrapeRequestManagerOps::class)
      }
    }

    "scrape tracking keeps the in-flight limit and one completion per request under stress" {
      StressOptions()
        .iterations(ITERATIONS)
        .invocationsPerIteration(INVOCATIONS)
        .threads(THREADS)
        .actorsPerThread(ACTORS_PER_THREAD)
        .check(ScrapeRequestManagerOps::class)
    }
  }

  companion object {
    // Runs [block] with the loggers of [classes] off, and puts their levels back however it ends.
    private inline fun withLoggingOff(
      vararg classes: Class<*>,
      block: () -> Unit,
    ) {
      val loggers = classes.map { LoggerFactory.getLogger(it) as Logger }
      val levels = loggers.map { it.level }
      loggers.forEach { it.level = Level.OFF }
      try {
        block()
      } finally {
        loggers.zip(levels).forEach { (logger, level) -> logger.level = level }
      }
    }

    private const val ITERATIONS = 30
    private const val INVOCATIONS = 300
    private const val THREADS = 3
    private const val ACTORS_PER_THREAD = 3
  }
}

// Operations pick a request by its index in admission order; an index not yet admitted is a no-op.
@Param(name = "request", gen = IntGen::class, conf = "0:3")
class ScrapeRequestManagerOps {
  private val manager = ScrapeRequestManager(MAX_PER_IDENTITY, ResultBytes(MAX_RESULT_BYTES, MAX_IDENTITY_RESULT_BYTES))
  private val agentA = agentOf("agent-a", IDENTITY_A)
  private val agentB = agentOf("agent-b", IDENTITY_B)

  // Requests admitted, in order, and the ones whose handler has finished.
  private val admitted = CopyOnWriteArrayList<ScrapeRequestWrapper>()
  private val finished = ConcurrentHashMap.newKeySet<ScrapeRequestWrapper>()

  // Lincheck records an exception thrown by an operation as its result, not as a failure, so operations note what
  // they saw go wrong and validate reports it.
  private val violations = ConcurrentLinkedQueue<String>()

  // ScrapeDispatch.dispatchScrapeRequest's admission.
  @Operation
  fun admit(toAgentB: Boolean) {
    val wrapper = newWrapper(if (toAgentB) agentB else agentA)
    if (manager.admit(wrapper, MAX_IN_FLIGHT) == Admission.ADMITTED)
      admitted += wrapper
    checkLimit()
  }

  // A chunk of the request's result, charged before it's kept, as readChunk does: to the scrape it finds tracked.
  @Operation
  fun chunk(
    @Param(name = "request") index: Int,
  ) {
    val wrapper = admitted.getOrNull(index) ?: return
    manager.getScrapeRequest(wrapper.scrapeId)?.let { manager.chargeChunk(it, CHUNK_BYTES) }
    checkLimit()
  }

  // dispatchScrapeRequest's finally: the handler has its result or gave up, and untracks the request.
  @Operation
  suspend fun finish(
    @Param(name = "request") index: Int,
  ) {
    val wrapper = admitted.getOrNull(index) ?: return
    if (!finished.add(wrapper)) return
    wrapper.awaitCompleted(Duration.ZERO)
    manager.removeFromScrapeRequestMap(wrapper.scrapeId)
    checkLimit()
  }

  // The agent's answer arriving through writeResponsesToProxy, on the connection of the agent it was sent to, charged
  // for what the request's chunks didn't cover. With no body, as it once had, it was charged nothing, and the results'
  // budgets and their release raced only the chunks.
  @Operation
  fun answer(
    @Param(name = "request") index: Int,
  ) {
    val wrapper = admitted.getOrNull(index) ?: return
    manager.assignScrapeResults(
      ScrapeResults(
        srAgentId = wrapper.agentContext.agentId,
        srScrapeId = wrapper.scrapeId,
        srValidResponse = true,
        srStatusCode = HttpStatusCode.OK.value,
        srContentAsZipped = ByteArray(ANSWER_BYTES),
      ),
    ) { it.agentContext === wrapper.agentContext }
  }

  // One request failed by the proxy, as a cancelled readRequestsFromProxy does.
  @Operation
  fun fail(
    @Param(name = "request") index: Int,
  ) {
    val wrapper = admitted.getOrNull(index) ?: return
    manager.failScrapeRequest(wrapper.scrapeId, FAIL_ONE, ProxyFailure.AGENT_DISCONNECTED)
  }

  // Proxy.removeAgentContext for agent A.
  @Operation
  fun disconnectAgentA() {
    manager.failAllScrapeRequests(agentA.agentId, FAIL_ALL, ProxyFailure.AGENT_DISCONNECTED)
  }

  private fun newWrapper(agent: AgentContext) =
    ScrapeRequestWrapper(agent, "metrics", "", "", null, false, identity = agent.identityName)

  private fun checkLimit() {
    val size = manager.scrapeMapSize
    if (size > MAX_IN_FLIGHT)
      violations += "$size requests tracked, over the in-flight limit of $MAX_IN_FLIGHT"
    for (identity in [IDENTITY_A, IDENTITY_B]) {
      val tracked = manager.scrapeRequestMapView.values.count { it.identity == identity }
      if (tracked > MAX_PER_IDENTITY)
        violations += "$tracked requests of identity $identity tracked, over its share of $MAX_PER_IDENTITY"
      val held = manager.resultBytes.heldBy(identity)
      if (held > MAX_IDENTITY_RESULT_BYTES)
        violations += "Identity $identity's results hold $held bytes, over its budget of $MAX_IDENTITY_RESULT_BYTES"
    }
    val held = manager.resultBytes.held
    if (held > MAX_RESULT_BYTES)
      violations += "The results hold $held bytes, over the budget of $MAX_RESULT_BYTES"
  }

  @Validate
  fun validate() {
    checkLimit()
    check(violations.isEmpty()) { violations.joinToString("; ") }

    admitted.forEach { wrapper ->
      val results = wrapper.scrapeResults
      val failure = wrapper.proxyFailure
      if (results == null) {
        check(failure == null) { "Request ${wrapper.scrapeId} has a proxyFailure but no results" }
        return@forEach
      }
      if (failure == null) {
        check(results.srStatusCode == HttpStatusCode.OK.value && results.srFailureReason.isEmpty()) {
          "Request ${wrapper.scrapeId} has the proxy's failure results without its proxyFailure"
        }
      } else {
        val reasonFits =
          if (failure == ProxyFailure.RESULT_BYTES_LIMIT)
            results.srFailureReason.startsWith(RESULT_REFUSED)
          else
            results.srFailureReason in [FAIL_ONE, FAIL_ALL]
        check(results.srStatusCode == failure.statusCode.value && reasonFits) {
          "Request ${wrapper.scrapeId} has proxyFailure $failure with results from another completion"
        }
      }
      if (results.srFailureReason == FAIL_ALL)
        check(wrapper.agentContext === agentA) { "Disconnecting agent A failed agent B's request ${wrapper.scrapeId}" }
    }

    // The limit's counter must agree with the map: exactly the free slots admit a new request, to the agent of either
    // identity whose share has room. The two shares together exceed the limit, so they never leave a free slot unused.
    val free = MAX_IN_FLIGHT - manager.scrapeMapSize
    val extra =
      generateSequence {
        [agentB, agentA].firstNotNullOfOrNull { agent ->
          newWrapper(agent).takeIf { manager.tryAddToScrapeRequestMap(it, MAX_IN_FLIGHT) }
        }
      }.take(MAX_IN_FLIGHT + 1).toList()
    extra.forEach { manager.removeFromScrapeRequestMap(it.scrapeId) }
    check(extra.size == free) { "${extra.size} requests admitted into $free free in-flight slots" }

    // Each identity's counter must agree with the map, and once every request is untracked, nothing may be left held.
    for (identity in [IDENTITY_A, IDENTITY_B]) {
      val tracked = manager.scrapeRequestMapView.values.count { it.identity == identity }
      check(manager.inFlightFor(identity) == tracked) {
        "Identity $identity has ${manager.inFlightFor(identity)} requests counted and $tracked tracked"
      }
    }
    admitted.forEach { manager.removeFromScrapeRequestMap(it.scrapeId) }
    check(manager.resultBytes.held == 0L) { "The results hold ${manager.resultBytes.held} bytes once none is tracked" }
    for (identity in [IDENTITY_A, IDENTITY_B]) {
      check(manager.inFlightFor(identity) == 0) { "Identity $identity has requests counted once none is tracked" }
    }
  }

  companion object {
    // Three slots, at most two for one identity, so an identity's share refuses before the limit does.
    private const val MAX_IN_FLIGHT = 3
    private const val MAX_PER_IDENTITY = 2
    private const val IDENTITY_A = "a"
    private const val IDENTITY_B = "b"

    // A request's second chunk takes its identity past its budget once another of its requests holds one, and so do
    // two answers of one identity; an answer holds more than a chunk, so a chunked request's answer charges the rest.
    private const val CHUNK_BYTES = 10L
    private const val ANSWER_BYTES = 15
    private const val MAX_IDENTITY_RESULT_BYTES = 25L
    private const val MAX_RESULT_BYTES = 40L
    private const val RESULT_REFUSED = "The result isn't kept"

    private const val FAIL_ONE = "failed"
    private const val FAIL_ALL = "agent disconnected"

    private fun agentOf(
      remote: String,
      identity: String,
    ) = AgentContext(remote).apply { assignProperties(registerAgentRequest { }, identity) }
  }
}
