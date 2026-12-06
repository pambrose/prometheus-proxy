package io.prometheus.proxy

import io.github.oshai.kotlinlogging.KotlinLogging.logger
import io.prometheus.common.KeyedThrottle
import io.prometheus.common.ScrapeResults
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.minusAssign
import kotlin.time.Duration.Companion.minutes

/**
 * Tracks in-flight scrape requests and assigns results when responses arrive.
 *
 * Maintains a concurrent map of scrape ID to [ScrapeRequestWrapper]. When a scrape
 * response (or chunked summary) arrives, the corresponding wrapper is located, populated
 * with [ScrapeResults][io.prometheus.common.ScrapeResults], and marked complete so the
 * waiting HTTP handler can return. Also supports failing individual or bulk requests
 * (e.g., on agent disconnect or chunk validation failure).
 *
 * @param resultBytes what the in-flight scrapes' results hold, against the in-flight result budgets; unbounded unless
 *   given
 * @see ScrapeRequestWrapper
 * @see ProxyServiceImpl
 */
internal class ScrapeRequestManager(
  val resultBytes: ResultBytes = ResultBytes(Long.MAX_VALUE, Long.MAX_VALUE),
) {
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

  // Which identities' refused results may be logged at WARN now; see chargeResult.
  private val refusalWarnings = KeyedThrottle<String>(REFUSAL_WARNING_INTERVAL, MAX_REFUSAL_IDENTITIES)

  /** Whether [admit] tracked a scrape, or which limit refused it. */
  enum class Admission { ADMITTED, IN_FLIGHT_LIMIT, IDENTITY_LIMIT }

  /** The scrape requests in flight to the agents of [identity]. */
  fun inFlightFor(identity: String): Int = inFlightByIdentity[identity] ?: 0

  /**
   * Charges [bytes], a chunk of the result of [scrapeId]'s scrape, against the in-flight result budgets, if [isOwner]
   * accepts the scrape. Returns false when they'd take its identity's results, or every one, past a budget, having
   * failed the scrape, so the caller drops what it holds of the result; true otherwise. A scrape no longer tracked, or
   * another agent's, is charged nothing: its result is kept by nobody.
   */
  fun chargeResult(
    scrapeId: Long,
    bytes: Long,
    isOwner: (ScrapeRequestWrapper) -> Boolean,
  ): Boolean {
    val wrapper = scrapeRequestMapView[scrapeId]?.takeIf(isOwner) ?: return true
    return charged(wrapper, bytes)
  }

  // Charges [bytes] of [wrapper]'s result against the in-flight result budgets; when they don't fit, fails its scrape,
  // warning at most once a minute for each identity, and returns false.
  private fun charged(
    wrapper: ScrapeRequestWrapper,
    bytes: Long,
  ): Boolean {
    val full = wrapper.chargeResult(bytes, resultBytes) ?: return true
    val scrapeId = wrapper.scrapeId
    // The throttle is asked only while the line would be logged, so a refusal with WARN off starts no interval.
    if (logger.isWarnEnabled() && refusalWarnings.tryAcquire(wrapper.identity))
      logger.warn {
        "The result of scrapeId: $scrapeId, of path /${ProxyPathManager.shownPath(wrapper.scrapeRequest.path)}, " +
          "isn't kept: $full"
      }
    fail(wrapper, "The result isn't kept: $full", ProxyFailure.RESULT_BYTES_LIMIT)
    return false
  }

  /**
   * Completes the tracked request [scrapeResults] answers, if [isOwner] accepts it. A whole result, [whole], is first
   * charged against the in-flight result budgets, and the scrape failed instead when it doesn't fit; a chunked one's
   * chunks were charged as they came, by [chargeResult].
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
    whole: Boolean = false,
    isOwner: (ScrapeRequestWrapper) -> Boolean,
  ): Boolean {
    val scrapeId = scrapeResults.srScrapeId
    val wrapper = scrapeRequestMapView[scrapeId]
    if (wrapper == null) {
      logger.debug { "Missing ScrapeRequestWrapper for scrapeId: $scrapeId (likely timed out)" }
      return false
    }
    if (isOwner(wrapper) && keeps(wrapper, scrapeResults, whole)) {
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

  // Whether [wrapper]'s scrape keeps [scrapeResults]: a whole result, [whole], is charged now, and fails the scrape
  // when it doesn't fit; a chunked one's chunks were charged as they came.
  private fun keeps(
    wrapper: ScrapeRequestWrapper,
    scrapeResults: ScrapeResults,
    whole: Boolean,
  ): Boolean = !whole || charged(wrapper, scrapeResults.heldBytes)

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
  ): Boolean = admit(scrapeRequest, maxInFlight, maxInFlight) == Admission.ADMITTED

  /**
   * Adds [scrapeRequest] only while fewer than [maxInFlight] requests are in flight across all agents, and fewer than
   * [maxPerIdentity] to the agents of its identity.
   *
   * Bounds how many scrapes the proxy works on at once across all agents, and for one identity's, so an identity whose
   * agents withhold their answers, many on each of its consolidated paths, can't take every slot and leave the others'
   * scrapes refused (December 4 audit, #11). It is a concurrency limit; what the results hold is bounded by
   * [chargeResult]. Returns which limit refused the request, without tracking it, when one is reached.
   */
  fun admit(
    scrapeRequest: ScrapeRequestWrapper,
    maxInFlight: Int,
    maxPerIdentity: Int,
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
      claimed = current < maxPerIdentity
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

    // What a whole result holds of the heap, near enough: its body, gzipped or as text, a character a byte as a Latin-1
    // string holds it.
    private val ScrapeResults.heldBytes: Long
      get() = srContentAsZipped.size.toLong() + srContentAsText.length

    // How often an identity's refused results may be logged at WARN, and how many identities the throttle remembers:
    // only a configured identity, or the empty one agents share with agent auth off, has agents, so in practice none.
    private val REFUSAL_WARNING_INTERVAL = 1.minutes
    private const val MAX_REFUSAL_IDENTITIES = 1_000

    /**
     * The most scrapes in flight to the agents of one identity: [setting], `maxInFlightScrapeRequestsPerIdentity`,
     * when positive; at 0, half of [maxInFlight] when [identityCount] identities, two or more, can connect, so no one
     * of them can take every slot, and else all of it, the one identity's that every agent shares.
     */
    fun perIdentityLimit(
      setting: Int,
      maxInFlight: Int,
      identityCount: Int,
    ): Int =
      when {
        setting > 0 -> setting
        identityCount >= 2 -> maxOf(1, maxInFlight / 2)
        else -> maxInFlight
      }
  }
}
