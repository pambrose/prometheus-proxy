package io.prometheus.proxy

import io.ktor.http.HttpStatusCode

/**
 * Why the proxy itself failed a scrape it had already sent toward an agent, rather than the agent answering it.
 *
 * Each kind carries the outcome [label] recorded in `proxy_scrape_requests_total`, the latency histogram, `/debug`, and
 * the dashboard, and the [statusCode] Prometheus receives. Without it a proxy-made failure was indistinguishable from a
 * 502 the target returned and was labelled `upstream_error`, which pointed operators at the target instead of the
 * agent connection or the proxy.
 */
internal enum class ProxyFailure(
  val label: String,
  val statusCode: HttpStatusCode,
) {
  /** The agent disconnected, was evicted or displaced, or its stream ended before it answered. */
  AGENT_DISCONNECTED("agent_disconnected", HttpStatusCode.ServiceUnavailable),

  /** The proxy is shutting down. */
  PROXY_STOPPED("proxy_stopped", HttpStatusCode.ServiceUnavailable),

  /**
   * The agent answered, but the proxy could not use the answer: a chunk or summary failed validation, say, or its body
   * can't be merged with those of the path's other agents ([MergeCheck]).
   */
  INVALID_RESPONSE("invalid_response", HttpStatusCode.BadGateway),

  /**
   * The result would take what the in-flight results hold, its agent's identity's or all of them, past
   * `proxy.internal.maxInFlightResultMBytesPerIdentity` or `maxInFlightResultMBytes`; see [ResultBytes].
   */
  RESULT_BYTES_LIMIT("proxy_result_bytes_limit", HttpStatusCode.ServiceUnavailable),
}
