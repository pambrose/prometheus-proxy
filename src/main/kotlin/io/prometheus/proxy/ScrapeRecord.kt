package io.prometheus.proxy

import kotlin.time.Clock
import kotlin.time.Instant

/**
 * One completed scrape, recorded structurally for the operational dashboard.
 *
 * The `/debug` servlet's existing recent-requests queue holds pre-formatted strings — readable, but
 * carrying no agent attribution and no field boundaries, so a per-agent view cannot be built from it
 * without parsing display text back apart. This is the parallel structured record; the two are
 * populated from the same site and neither depends on the other.
 *
 * Immutable, so a snapshot can hand it to any number of WebSocket sessions without copying.
 *
 * @param agentId the agent that served the scrape, which is what makes a per-agent view possible
 * @param agentName the agent's configured name, captured here rather than looked up later because the
 *   record outlives the agent: a departed path whose departure the proxy no longer holds is attributed by
 *   the last scrape that ran against it, and by then the `AgentContext` holding the name is gone
 * @param identity the auth identity the path was registered under (`AgentContextInfo.identityName`), which the
 *   scrape counted against, empty with agent auth off; captured for the same reason as [agentName], so such a
 *   path's row, and a search for the identity, still show whose it was, as its departure and its live row do
 * @param path the registered path scraped, without a leading slash
 * @param statusCode the status for this agent's leg of the scrape. On a consolidated path each
 *   participating agent yields its own record, so this is not necessarily the merged status
 *   Prometheus saw
 * @param outcome the scrape-request outcome label, matching the `proxy_scrape_requests_total{type}` values
 * @param durationMillis how long this agent's leg took as the proxy saw it: from when the proxy built the request
 *   until it completed, so queueing and transport count as well as the agent's fetch. For `client_cancelled`, the time
 *   until the client hung up (November #6)
 * @param contentLength size of the returned body, unzipped, in bytes
 */
internal data class ScrapeRecord(
  val agentId: String,
  val agentName: String,
  val identity: String,
  val path: String,
  val statusCode: Int,
  val outcome: String,
  val durationMillis: Long,
  val contentLength: Long,
  val at: Instant = Clock.System.now(),
) {
  val isSuccess: Boolean get() = statusCode in 200..299
}
