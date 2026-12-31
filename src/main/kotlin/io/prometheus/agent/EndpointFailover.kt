package io.prometheus.agent

/**
 * Chooses which proxy endpoint the agent dials on each connection attempt.
 *
 * [beforeAttempt] runs before every attempt. A previous attempt that fully registered and then dropped
 * fails back to the primary endpoint, which makes the endpoint list a priority order rather than a ring.
 * A previous attempt that never became usable -- it failed to connect, or it connected but the proxy
 * rejected registration -- fails forward to the next endpoint. [registrationSucceeded] marks the current
 * attempt as usable.
 *
 * @param grpcService the service whose endpoint cursor and channel this drives
 */
internal class EndpointFailover(
  private val grpcService: AgentGrpcService,
) {
  // The first attempt uses the channel AgentGrpcService.init already built, so it must not tear that
  // channel down and rebuild it. Every later attempt is a retry, and a retry is where rotation happens.
  private var firstAttempt = true
  private var previousAttemptRegistered = false

  fun beforeAttempt(previousAttemptConnected: Boolean) {
    val registered = previousAttemptRegistered
    previousAttemptRegistered = false
    when {
      // Registered, then dropped. Return to the head of the list so a recovered primary gets re-probed --
      // the entire failback mechanism. The previous connection's channel is spent either way.
      registered -> {
        grpcService.resetEndpoint()
        grpcService.resetGrpcStubs()
      }

      // Never usable, so move to the next endpoint. Keying this on connect alone would send an agent back
      // to a proxy that accepts connections but rejects registration, forever. The rebuild is required: a
      // ManagedChannel is bound to its target address. Guarded on advanceEndpoint() returning true so a
      // single-endpoint agent keeps reusing its channel, whose backoff AgentGrpcService.connectAgent resets after a
      // failed connect, so it dials on each attempt, or goes on from the address the last one got to, unless a host
      // that says nothing holds it, when connectAgent has it start over.
      !firstAttempt && grpcService.advanceEndpoint() -> {
        grpcService.resetGrpcStubs()
      }

      // Connected but rejected, and no other endpoint to move to: stay put, but the channel is still spent.
      previousAttemptConnected -> {
        grpcService.resetGrpcStubs()
      }
    }
    firstAttempt = false
  }

  fun registrationSucceeded() {
    previousAttemptRegistered = true
  }
}
