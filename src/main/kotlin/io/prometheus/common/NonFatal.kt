package io.prometheus.common

import kotlin.coroutines.cancellation.CancellationException

/**
 * What [block] returns, or the exception it throws, as [runCatching] gives them, but for two that are rethrown: a
 * CancellationException, so a coroutine's cancellation isn't taken for a failure, as common-utils'
 * runCatchingCancellable does, and a JVM [Error], such as OutOfMemoryError.
 *
 * For the agent's connection tasks, response streams, heartbeat, discovery tick, and per-path calls, which caught an
 * Error as any other failure, so an agent out of heap ended a connection and reconnected, running on in the state an
 * Error can leave the JVM in (November #7). Rethrown, it fails the connection, and Agent.handleConnectionFailure
 * rethrows it from the run loop, so the agent stops, as a scrape's Error stops it. And for the sampled gauges'
 * samplers (MetricBuilders.sampledGauge), which run inside a scrape of the registry, an embedded agent's host's too.
 *
 * Inline, so a suspending caller's [block] may suspend, and a sampler's, which runs outside a coroutine, needn't.
 */
internal inline fun <R> runCatchingNonFatal(block: () -> R): Result<R> =
  runCatching(block).onFailure { if (it is CancellationException || it is Error) throw it }
