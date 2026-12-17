package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.ScrapeResults
import io.prometheus.proxy.relay.RelayFootprint
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.minusAssign

/**
 * Tracks in-flight scrape requests and assigns results when responses arrive.
 *
 * Maintains a concurrent map of scrape ID to [ScrapeRequestWrapper]. When a scrape
 * response (or chunked summary) arrives, the corresponding wrapper is located, populated
 * with [ScrapeResults][io.prometheus.common.ScrapeResults], and marked complete so the
 * waiting HTTP handler can return. Also supports failing individual or bulk requests
 * (e.g., on agent disconnect or chunk validation failure).
 *
 * @param maxInFlightPerIdentity the most scrapes in flight for the paths of one auth identity, as [perIdentityLimit]
 *   works it out; unbounded unless given
 * @param resultBytes what the in-flight scrapes' results hold, against the in-flight result budgets; unbounded unless
 *   given
 * @see ScrapeRequestWrapper
 * @see ProxyServiceImpl
 */
internal class ScrapeRequestManager(
  val maxInFlightPerIdentity: Int = Int.MAX_VALUE,
  val resultBytes: ResultBytes = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE),
) {
  init {
    logger.info {
      "Scrapes in flight: $maxInFlightPerIdentity for one identity's paths " +
        "(proxy.internal.maxInFlightScrapeRequestsPerIdentity); in-flight results: " +
        "${IdentityBytes.shown(resultBytes.maxTotal)} for all of them (maxInFlightResultMBytes), " +
        "${IdentityBytes.shown(resultBytes.maxPerIdentity)} for one identity's (maxInFlightResultMBytesPerIdentity)"
    }
  }

  // Map scrape_id to ScrapeRequestWrapper.
  //
  // The View suffix names the *external* contract: callers outside this class get a read-only Map.
  // Inside the class the same name resolves to the ConcurrentHashMap backing field, so the put/remove
  // calls below really are mutating the map itself -- not a copy, and not a violation of the read-only
  // exposure the name promises everyone else.
  val scrapeRequestMapView: Map<Long, ScrapeRequestWrapper>
    field = ConcurrentHashMap<Long, ScrapeRequestWrapper>()

  fun containsScrapeRequest(scrapeId: Long): Boolean = scrapeRequestMapView.containsKey(scrapeId)

  // The tracked request for [scrapeId], or null when it is not (or no longer) tracked.
  fun getScrapeRequest(scrapeId: Long): ScrapeRequestWrapper? = scrapeRequestMapView[scrapeId]

  val scrapeMapSize: Int
    get() = scrapeRequestMapView.size

  // Scrape requests in flight across all agents. Claimed atomically before a request is added, so concurrent
  // submissions cannot overshoot the limit the way a size check followed by a put could.
  private val inFlightCount = AtomicInt(0)

  // Scrape requests in flight to the agents of each auth identity, each claimed in its compute; an identity with none
  // in flight has no entry.
  private val inFlightByIdentity = ConcurrentHashMap<String, Int>()

  /** Whether [admit] tracked a scrape, or which limit refused it. */
  enum class Admission { ADMITTED, IN_FLIGHT_LIMIT, IDENTITY_LIMIT }

  /** The scrape requests in flight to the agents of [identity]. */
  fun inFlightFor(identity: String): Int = inFlightByIdentity[identity] ?: 0

  /**
   * Charges [bytes], a chunk of [wrapper]'s result, against the in-flight result budgets. Returns false when they'd
   * take its identity's results, or every one, past a budget, having failed the scrape, so the caller drops what it
   * holds of the result; true otherwise. A scrape that has ended is charged nothing: its result is kept by nobody.
   */
  fun chargeChunk(
    wrapper: ScrapeRequestWrapper,
    bytes: Long,
  ): Boolean = kept(wrapper, wrapper.chargeChunk(bytes, resultBytes))

  // Whether [wrapper]'s result is kept, given [refusal], why charging it failed, which fails the scrape.
  private fun kept(
    wrapper: ScrapeRequestWrapper,
    refusal: String?,
  ): Boolean {
    if (refusal != null)
      fail(wrapper, "The result isn't kept: $refusal", ProxyFailure.RESULT_BYTES_LIMIT)
    return refusal == null
  }

  /**
   * Completes the tracked request [scrapeResults] answers, if [isOwner] accepts it. The result is first charged against
   * the in-flight result budgets for what its chunks, charged as they came by [chargeChunk], didn't cover, all of a
   * result sent whole, and the scrape failed instead when it doesn't fit.
   *
   * [isOwner] is given the wrapper this call completes, so the ownership check and the completion read one lookup.
   * Checking on a lookup of its own first let a scrapeId the HTTP handler started tracking for another agent in
   * between take the non-owner's result. A scrapeId that isn't tracked has no owner, so its result is dropped.
   *
   * The drop is logged at DEBUG: a scrape that hits Prometheus's timeout usually gets its answer just after the handler
   * stopped tracking it, and the handler already records that as `client_cancelled` or `timed_out` (November #3).
   *
   * Returns whether the scrape was still tracked, owned or not, so the caller can count a result that came too late.
   */
  fun assignScrapeResults(
    scrapeResults: ScrapeResults,
    isOwner: (ScrapeRequestWrapper) -> Boolean,
  ): Boolean {
    val scrapeId = scrapeResults.srScrapeId
    val wrapper = scrapeRequestMapView[scrapeId]
    if (wrapper == null) {
      logger.debug { "Missing ScrapeRequestWrapper for scrapeId: $scrapeId (likely timed out)" }
      return false
    }
    if (isOwner(wrapper) && kept(wrapper, wrapper.chargeResult(scrapeResults.heldBytes, resultBytes))) {
      wrapper.complete(scrapeResults)
      wrapper.agentContext.markActivityTime(true)
    }
    return true
  }

  // Completes a request the proxy fails itself, rather than the agent answering it; [failure] gives its outcome label
  // and status. A failure an agent's data caused passes [isOwner], checked on the wrapper it fails as in
  // assignScrapeResults; one the proxy decides on its own needs no owner. A scrapeId no longer tracked is logged at
  // DEBUG, as in assignScrapeResults: its handler has returned, and recorded why.
  fun failScrapeRequest(
    scrapeId: Long,
    failureReason: String,
    failure: ProxyFailure,
    isOwner: (ScrapeRequestWrapper) -> Boolean = { true },
  ) {
    scrapeRequestMapView[scrapeId]
      ?.also { wrapper -> if (isOwner(wrapper)) fail(wrapper, failureReason, failure) }
      ?: logger.debug { "failScrapeRequest() missing ScrapeRequestWrapper for scrapeId: $scrapeId" }
  }

  private fun fail(
    wrapper: ScrapeRequestWrapper,
    failureReason: String,
    failure: ProxyFailure,
  ) {
    wrapper.complete(
      ScrapeResults(
        srAgentId = wrapper.agentContext.agentId,
        srScrapeId = wrapper.scrapeId,
        srStatusCode = failure.statusCode.value,
        srFailureReason = failureReason,
      ),
      failure,
    )
    wrapper.agentContext.markActivityTime(true)
  }

  fun failAllScrapeRequests(
    agentId: String,
    failureReason: String,
    failure: ProxyFailure,
  ) {
    scrapeRequestMapView.values
      .filter { it.agentContext.agentId == agentId }
      .forEach { failScrapeRequest(it.scrapeId, failureReason, failure) }
  }

  fun failAllInFlightScrapeRequests(
    failureReason: String,
    failure: ProxyFailure,
  ) {
    scrapeRequestMapView.values.forEach { failScrapeRequest(it.scrapeId, failureReason, failure) }
  }

  /** Adds [scrapeRequest] only while fewer than [maxInFlight] requests are in flight across all agents; see [admit]. */
  fun tryAddToScrapeRequestMap(
    scrapeRequest: ScrapeRequestWrapper,
    maxInFlight: Int,
  ): Boolean = admit(scrapeRequest, maxInFlight) == Admission.ADMITTED

  /**
   * Adds [scrapeRequest] only while fewer than [maxInFlight] requests are in flight across all agents, and fewer than
   * [maxInFlightPerIdentity] for the paths of its identity, the one its path was registered under.
   *
   * Bounds how many scrapes the proxy works on at once across all agents, and for one identity's paths, so an identity
   * whose agents withhold their answers, many on each of its consolidated paths, can't take every slot and leave the
   * others' scrapes refused (December 4 audit, #11). It is a concurrency limit; what the results hold is bounded by
   * [chargeChunk] and [assignScrapeResults], and what their bodies hold once decoded by the scrape's [ScrapeBodies].
   * Returns which limit refused the request, without tracking it, when one is reached.
   */
  fun admit(
    scrapeRequest: ScrapeRequestWrapper,
    maxInFlight: Int,
  ): Admission {
    while (true) {
      val current = inFlightCount.load()
      if (current >= maxInFlight)
        return Admission.IN_FLIGHT_LIMIT
      if (inFlightCount.compareAndSet(current, current + 1))
        break
    }
    var claimed = false
    inFlightByIdentity.compute(scrapeRequest.identity) { _, count ->
      val current = count ?: 0
      claimed = current < maxInFlightPerIdentity
      if (claimed) current + 1 else count
    }
    if (!claimed) {
      inFlightCount -= 1
      return Admission.IDENTITY_LIMIT
    }
    val scrapeId = scrapeRequest.scrapeId
    logger.debug { "Adding scrapeId: $scrapeId to scrapeRequestMap" }
    // A replaced entry did not take a new slot, so give back the ones just claimed, and what it held.
    scrapeRequestMapView.put(scrapeId, scrapeRequest)?.also { released(it) }
    return Admission.ADMITTED
  }

  fun removeFromScrapeRequestMap(scrapeId: Long): ScrapeRequestWrapper? {
    logger.debug { "Removing scrapeId: $scrapeId from scrapeRequestMap" }
    return scrapeRequestMapView.remove(scrapeId)?.also { released(it) }
  }

  // Gives back the slots [wrapper], no longer tracked, held, and what its result held.
  private fun released(wrapper: ScrapeRequestWrapper) {
    inFlightCount -= 1
    inFlightByIdentity.computeIfPresent(wrapper.identity) { _, count -> (count - 1).takeIf { it > 0 } }
    wrapper.releaseResult(resultBytes)
  }

  companion object {
    private val logger = logger {}

    // What a result holds of the heap, near enough: its body, gzipped, or as text, which RelayFootprint counts as a
    // string holds it.
    private val ScrapeResults.heldBytes: Long
      get() = srContentAsZipped.size + RelayFootprint.text(srContentAsText)

    /**
     * The most scrapes in flight for the paths of one identity: [setting], `maxInFlightScrapeRequestsPerIdentity`,
     * when positive; at 0, [IdentityBytes.share] of [maxInFlight] for [identityCount] identities, and at least one.
     */
    fun perIdentityLimit(
      setting: Int,
      maxInFlight: Int,
      identityCount: Int,
    ): Int = if (setting > 0) setting else maxOf(1, IdentityBytes.share(maxInFlight.toLong(), identityCount).toInt())
  }
}
