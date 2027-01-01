package io.prometheus.common

import com.google.common.math.IntMath
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.time.Duration

/**
 * The next element of this channel, or its closing, as [ReceiveChannel.receiveCatching] gives it, or null once
 * [timeout] passes with neither. A select, so an element that comes as the wait ends is either taken or left in the
 * channel: a receive inside withTimeoutOrNull can take an element as the timeout cancels it, and lose it.
 */
internal suspend fun <E> ReceiveChannel<E>.receiveCatchingWithin(timeout: Duration): ChannelResult<E>? =
  select {
    onReceiveCatching { it }
    if (timeout.isFinite())
      onTimeout(timeout) { null }
  }

/**
 * Twice [unhealthySize], the backlog of scrape requests at which a health check fails, so the check can fail before a
 * queue with this much room is full. Each agent's queue on the proxy holds this many, and an agent's own this many or
 * 1,000, whichever is more. At most what an Int holds, since a large size doubled as an Int came out negative.
 */
internal fun backlogCapacity(unhealthySize: Int): Int = IntMath.saturatedMultiply(unhealthySize, 2)
