@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy

import brave.Span
import com.pambrose.common.dsl.GuavaDsl.toStringElements
import io.prometheus.common.Messages.BLANK_AGENT_ID_MSG
import io.prometheus.common.ScrapeResults
import io.prometheus.grpc.scrapeRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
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
  protobufVal: Boolean = false,
  val traceSpan: Span? = null,
  traceContextVal: Map<String, String> = emptyMap(),
  /**
   * The auth identity the scrape's path was registered under, which its in-flight slot and its result count against;
   * empty for a path with no auth identity. The path's, not the agent's: an agent's identity is set only when it calls
   * `registerAgent`, which nothing makes it do before it registers paths, so a connection that never called it had its
   * scrapes counted under no identity, outside its own identity's share (December 16 review, #2).
   */
  val identity: String = "",
) {
  private val clock = Monotonic
  private val createTimeMark = clock.markNow()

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
      // So the agent asks the target for protobuf, when Prometheus does, only where the proxy can carry it.
      protobuf = protobufVal
      // So the agent's span of its fetch joins traceSpan's trace.
      if (traceContextVal.isNotEmpty())
        traceContext.putAll(traceContextVal)
    }

  // What completed the request: its results, and why the proxy failed it itself, null for the agent's own results.
  private class Completion(
    val results: ScrapeResults,
    val failure: ProxyFailure?,
  )

  // The request's one completion, which complete() publishes, results and failure together, only from its first call.
  private val completion = CompletableDeferred<Completion>()

  /** The results that completed the request, or null until it's completed. */
  val scrapeResults: ScrapeResults?
    get() = completed()?.results

  /**
   * Why the proxy failed the request itself, or null when the agent's own results completed it, or nothing has yet.
   * Always the failure of the results [scrapeResults] reads, as both come from the one completion.
   */
  val proxyFailure: ProxyFailure?
    get() = completed()?.failure

  private fun completed(): Completion? = if (completion.isCompleted) completion.getCompleted() else null

  val scrapeId: Long
    get() = scrapeRequest.scrapeId

  // What this scrape's result holds against the in-flight result budgets, and whether it has given it back, after
  // which nothing more is charged. Guarded by resultLock, which a handover holds while it takes ScrapeBodies' monitor
  // and then the budgets', never the other way round.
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
      budget.tryAdd(identity, bytes) { notKept() }.also { if (it == null) resultBytes += bytes }
    }

  /** The start of the line the in-flight result budgets warn with when they refuse this scrape's result. */
  fun notKept(): String =
    "The result of scrapeId: $scrapeId, of path /${ProxyPathManager.shownPath(scrapeRequest.path)}, isn't kept"

  /**
   * Hands what this scrape's result holds of the in-flight result budgets to [takeOver], which charges for the body the
   * result is, in its place, given what the result holds, and says whether it did; after which the result holds
   * nothing. Under the result's lock, so no chunk is charged in between, and the move is one change to the budgets,
   * which no other scrape can take a part of. The result isn't released: a chunk that comes after is charged to it as
   * before, and given back as the scrape ends, where a release first let a hostile agent's chunks for the scrape
   * through uncharged (December 16 review, #3).
   */
  fun handOverResult(takeOver: (held: Long) -> Boolean) {
    synchronized(resultLock) {
      if (takeOver(if (resultReleased) 0L else resultBytes))
        resultBytes = 0L
    }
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

  /**
   * Completes the request with [results], and [failure], why the proxy failed it itself, null for the agent's own
   * results; returns whether this call did. Only the first call does, publishing both at once, so a losing racer
   * (failScrapeRequest racing a real assignScrapeResults, say) can't clobber the result the HTTP handler reads
   * (finding 16).
   */
  fun complete(
    results: ScrapeResults,
    failure: ProxyFailure? = null,
  ): Boolean = completion.complete(Completion(results, failure))

  /**
   * Waits at most [timeout] for the request to complete, and returns whether it did, one that completes as the wait
   * times out included. Returns as soon as complete() has run (November #6).
   */
  suspend fun awaitCompleted(timeout: Duration): Boolean =
    withTimeoutOrNull(timeout) { completion.await() } != null || completion.isCompleted

  override fun toString() =
    toStringElements {
      add("scrapeId", scrapeRequest.scrapeId)
      add("path", scrapeRequest.path)
    }

  companion object {
    private val SCRAPE_ID_GENERATOR = AtomicLong(0L)
  }
}
