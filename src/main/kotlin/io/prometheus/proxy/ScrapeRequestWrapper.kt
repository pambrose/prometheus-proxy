@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import brave.Span
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import io.prometheus.common.Messages.BLANK_AGENT_ID_MSG
import io.prometheus.common.ScrapeResults
import io.prometheus.grpc.scrapeRequest
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.time.Duration
import kotlin.time.TimeSource.Monotonic

internal class ScrapeRequestWrapper(
  val agentContext: AgentContext,
  pathVal: String,
  encodedQueryParamsVal: String,
  authHeaderVal: String,
  acceptVal: String?,
  debugEnabledVal: Boolean,
  scrapeTimeoutVal: Duration? = null,
  dashboardScrapeVal: Boolean = false,
  val traceSpan: Span? = null,
  traceContextVal: Map<String, String> = emptyMap(),
) {
  private val clock = Monotonic
  private val createTimeMark = clock.markNow()
  private val completeChannel = Channel<Boolean>()
  private val completed = AtomicBoolean(false)

  val scrapeRequest =
    scrapeRequest {
      require(agentContext.agentId.isNotBlank()) { BLANK_AGENT_ID_MSG }
      agentId = agentContext.agentId
      scrapeId = SCRAPE_ID_GENERATOR.fetchAndIncrement()
      path = pathVal
      accept = acceptVal.orEmpty()
      debugEnabled = debugEnabledVal
      encodedQueryParams = encodedQueryParamsVal
      authHeader = authHeaderVal
      // A positive timeout under a millisecond still limits the scrape: round up to 1, not down to 0 (no limit).
      scrapeTimeoutMillis = scrapeTimeoutVal?.let { maxOf(1L, it.inWholeMilliseconds) } ?: 0L
      // So the agent counts a scrape the dashboard asked for apart from Prometheus's.
      dashboardScrape = dashboardScrapeVal
      // So the agent's span of its fetch joins traceSpan's trace.
      if (traceContextVal.isNotEmpty())
        traceContext.putAll(traceContextVal)
    }

  @Volatile
  var scrapeResults: ScrapeResults? = null

  // Why the proxy failed this request itself, or null when the results came from the agent. Written with the results
  // behind the completion CAS, so it always describes the published results.
  @Volatile
  var proxyFailure: ProxyFailure? = null
    private set

  val scrapeId: Long
    get() = scrapeRequest.scrapeId

  // The auth identity the scrape's agent registered as, which its slot and its result count against; empty for agents
  // with no auth identity. Taken once, as the scrape starts, so what it charged goes back to the same identity.
  val identity: String = agentContext.identityName

  // What this scrape's result holds against the in-flight result budgets, and whether it has given it back, after
  // which nothing more is charged. Guarded by resultLock.
  private val resultLock = Any()
  private var resultBytes = 0L
  private var resultReleased = false

  /**
   * Charges [bytes], a chunk of this scrape's result, to [budget], and returns null; or, charging nothing, why they'd
   * take it past a budget. A scrape already ended charges nothing, as its result is held by nobody.
   */
  fun chargeChunk(
    bytes: Long,
    budget: ResultBytes,
  ): String? = synchronized(resultLock) { charge(bytes, budget) }

  /**
   * Charges [budget] for this scrape's whole result, which holds [bytes], less what its chunks were charged, so a
   * chunked result's assembled body costs nothing more; returns null, or, charging nothing, why it doesn't fit.
   */
  fun chargeResult(
    bytes: Long,
    budget: ResultBytes,
  ): String? = synchronized(resultLock) { charge(bytes - resultBytes, budget) }

  // Charges [bytes] more, when positive and the scrape hasn't ended. Callers MUST hold resultLock.
  private fun charge(
    bytes: Long,
    budget: ResultBytes,
  ): String? =
    if (resultReleased || bytes <= 0) {
      null
    } else {
      budget
        .tryAdd(identity, bytes) {
          "The result of scrapeId: $scrapeId, of path /${ProxyPathManager.shownPath(scrapeRequest.path)}, isn't kept"
        }.also { if (it == null) resultBytes += bytes }
    }

  /** Gives back to [budget] what this scrape's result held, once, as the scrape ends. */
  fun releaseResult(budget: ResultBytes) {
    synchronized(resultLock) {
      if (!resultReleased) {
        resultReleased = true
        budget.release(identity, resultBytes)
      }
    }
  }

  fun ageDuration() = createTimeMark.elapsedNow()

  // Publishes [results] and completes the request, but ONLY if this call wins the completion CAS. Folding
  // the result write and the completion flag together means a losing racer (e.g. failScrapeRequest racing
  // a real assignScrapeResults) can't clobber the winning result before the HTTP handler reads it
  // (finding 16). The volatile scrapeResults write happens-before closeChannel(), which unblocks
  // awaitCompleted(). [failure] says why the proxy failed the request itself; it is null for the agent's own results.
  // Returns true if this call completed the request.
  fun complete(
    results: ScrapeResults,
    failure: ProxyFailure? = null,
  ): Boolean =
    if (completed.compareAndSet(expectedValue = false, newValue = true)) {
      // Before the volatile scrapeResults write, which publishes it to a reader that sees the results.
      proxyFailure = failure
      scrapeResults = results
      closeChannel()
      true
    } else {
      false
    }

  fun closeChannel() {
    completeChannel.close()
  }

  suspend fun awaitCompleted(timeout: Duration): Boolean {
    withTimeoutOrNull(timeout) {
      // Suspends until the completeChannel is closed by complete() or closeChannel(), or times out (November #6)
      completeChannel.receiveCatching()
    }
    return scrapeResults != null
  }

  override fun toString() =
    toStringElements {
      add("scrapeId", scrapeRequest.scrapeId)
      add("path", scrapeRequest.path)
    }

  companion object {
    private val SCRAPE_ID_GENERATOR = AtomicLong(0L)
  }
}
