package io.prometheus.agent

import io.grpc.Status
import io.grpc.StatusException
import io.prometheus.common.receiveCatchingWithin
import kotlinx.coroutines.channels.Channel.Factory.RENDEZVOUS
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.supervisorScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** How late the proxy's keepalive on a stream may be before the stream's connection is taken for gone. */
private val KEEPALIVE_GRACE = 1.minutes

/**
 * This stream from the proxy, failing as `UNAVAILABLE` once it has been quiet for a minute longer than [keepalive], how
 * long the proxy leaves one, or never when that is infinite: a proxy that sends no keepalives.
 *
 * Such a stream's connection has gone, with nothing to say so. The heartbeats needn't show it: with the transport
 * filter off, they go over a newer connection once a reverse proxy has retired the stream's, and the agent took itself
 * for connected while no scrape reached it.
 *
 * The time the collector takes over a message doesn't count. Not `Flow.timeout`, which would do the same: it's a
 * preview API, which a release may change, and an embedded agent runs with its app's version of the coroutines library.
 */
internal fun <T> Flow<T>.failingOnceQuiet(keepalive: Duration): Flow<T> =
  flow {
    val longest = keepalive + KEEPALIVE_GRACE
    // Not a coroutineScope, which the stream's failure would cancel, losing the message that came just before it: the
    // notice that another agent took a path, say, which the agent would then take back as it reconnects.
    supervisorScope {
      val messages = buffer(RENDEZVOUS).produceIn(this)
      while (true) {
        val next =
          messages.receiveCatchingWithin(longest)
            ?: throw StatusException(
              Status.UNAVAILABLE.withDescription("the proxy sent nothing in $longest, not even a keepalive"),
            )
        if (next.isClosed) {
          next.exceptionOrNull()?.let { throw it }
          break
        }
        emit(next.getOrThrow())
      }
    }
  }
