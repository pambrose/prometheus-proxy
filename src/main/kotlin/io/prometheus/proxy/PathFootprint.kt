package io.prometheus.proxy

import io.prometheus.proxy.relay.RelayFootprint
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * An estimate of the memory a registered path takes, which `proxy.internal.maxPathMBytes` bounds for every path
 * together, and `maxPathMBytesPerIdentity` for each identity's ([PathBytes]): what the proxy holds for it, not what the
 * agent sent. Each string counts as [RelayFootprint.text] counts one, at its characters, two bytes each for one with a
 * character past Latin-1, plus its objects, and each object the proxy makes to hold the path at its allowance below.
 *
 * A registration counts as it registers ([registration]): the path, its target URL and source, its labels as the entry
 * keeps them, parsed, with service discovery's copy when it leaves some out, and, with the dashboard on, the ring of
 * the path's recent scrapes. Each agent on a consolidated path counts its own registration with the labels the path
 * keeps, its first agent's, so they count once for each: more than the path holds, never less. A path's metric series
 * count as a scrape first records each ([series]): a scraped path has two, about 4 KiB, but there is one for each
 * outcome a scrape can end in and each encoding of its body, 17 in all, about 36 KiB, which an agent and a client can
 * make every path hold, labels or none. A path's waiting list, the agents that wait for it to be free, counts as it
 * changes ([waiting]): a full one, of `PathWaiters.MAX_PER_PATH` agents, holds about 900 bytes, twice what a path with
 * no labels does, and counted nothing, so an identity that kept every list full held that much more than its budget
 * (December 16 #8).
 *
 * Each allowance is at least the heap measured for its objects, on a 64-bit JVM with compressed references, the default
 * below a 32 GiB heap, unlike [RelayFootprint]'s, which are two thirds of it, so the estimate bounds what the paths
 * hold rather than tracking it: measured, the heap was 0.95 to 0.98 of the estimate for a path with no labels, one
 * label, or 64 short or long ones, 0.91 for ten labels of which service discovery leaves one out, 1.0 for a metric
 * series, 0.95 for a ring of 20 scrapes, 0.95 for a full waiting list and 0.80 for a list of one, and 0.94 for a path
 * with no labels and a full waiting list together. A JVM without compressed references, above a 32 GiB heap, holds
 * about half as much again.
 */
internal object PathFootprint {
  /**
   * A path's entry, but for its strings and labels: the entry (56 bytes), its map node, its list of agents, its map of
   * the agents' targets and the first one's, and its metric series' map entry, 345 bytes measured.
   */
  const val ENTRY = 384L

  /** A path's labels, but for each label: the object, its map, and the map's table, 224 bytes measured with one. */
  const val LABELS = 224L

  /** A label, but for its name and value: its map entry, its value's object, and its slot in the table. */
  const val LABEL = 96L

  /** A label in service discovery's copy, which shares the label's strings: its map entry and slot. */
  const val SERVED_LABEL = 48L

  /** The ring of a path's recent scrapes, but for its records: the queue, its array, and its map entry. */
  const val RING = 256L

  /** A recorded scrape, which shares its strings with the path and its agent: the record, its time, and its slot. */
  const val RECORD = 80L

  /** A metric series, but for its buckets: its labels, its sum and count, and its slot in the path's set. */
  const val SERIES = 1_152L

  /** A metric series' bucket: its counter and its slot. */
  const val SERIES_BUCKET = 64L

  /**
   * A path's waiting list, but for each agent on it: the list and its array, and the copy of the path that the index of
   * the lists, `PathEntries`, holds for all of them, which [waiting] counts as text too. Measured with a path of 22
   * characters, a list of one agent held 136 bytes, and a full one 900, its agents' included. The index's set of paths
   * for each agent that waits on any counts with the agent, not its paths: one for each agent, like its connection's
   * context, which the agent limits bound.
   */
  const val WAITING = 64L

  /** An agent on a path's waiting list: its slot in the list, and its node and slot in the index, 49 bytes measured. */
  const val WAITER = 52L

  /** A path no agent serves, kept in `FreedPaths`, but for its waiting list: its map node, its entry, and its time. */
  const val FREED = 128L

  /**
   * A registration of the path [key], whose entry keeps [labels], of which service discovery serves [served], and
   * [targetUrl] and [pathSource] as they were bounded; with the dashboard on, [historySize] is the scrapes each path's
   * ring keeps, `proxy.dashboard.pathHistorySize`, and 0 with it off.
   */
  fun registration(
    key: String,
    labels: JsonObject,
    served: JsonObject,
    targetUrl: String,
    pathSource: String,
    historySize: Int,
  ): Long =
    ENTRY + text(key) + text(targetUrl) + text(pathSource) + labels(labels) +
      (if (served === labels) 0L else LABELS + served.size * SERVED_LABEL) +
      (if (historySize > 0) RING + historySize * RECORD else 0L)

  /**
   * The waiting list of the path [key] with [count] agents on it, those it was taken from, or that were refused it, to
   * tell once no agent serves it; nothing for an empty one, which is the one empty list every entry shares.
   */
  fun waiting(
    key: String,
    count: Int,
  ): Long = if (count == 0) 0L else WAITING + text(key) + count * WAITER

  /** The path [key], which no agent serves, kept with the [count] agents still waiting on it; nothing for none. */
  fun freed(
    key: String,
    count: Int,
  ): Long = if (count == 0) 0L else FREED + waiting(key, count)

  /** A metric series of a histogram with [buckets] buckets, its `+Inf` one included. */
  fun series(buckets: Int): Long = SERIES + buckets * SERIES_BUCKET

  private fun labels(labels: JsonObject): Long =
    if (labels.isEmpty())
      0L
    else
      LABELS + labels.entries.sumOf { (name, value) -> LABEL + text(name) + text((value as JsonPrimitive).content) }

  private fun text(value: String): Long = RelayFootprint.text(value)
}
