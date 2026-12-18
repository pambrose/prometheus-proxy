package io.prometheus.proxy.relay

import io.prometheus.agent.AgentPathManager.RegistrationFailure
import io.prometheus.agent.dashboard.AgentPathView
import io.prometheus.agent.dashboard.FilterView
import io.prometheus.common.dashboard.SettingsGroup
import io.prometheus.grpc.RelayActivityEntry
import io.prometheus.grpc.RelayHeader

/**
 * An estimate of the memory a [RelayCopy] takes to hold an agent's state, which [RelayLimits.MAX_COPY_BYTES] bounds,
 * and `proxy.dashboard.agentScreensMaxMBytes` every copy's together ([AgentRelayRegistry]): what it holds, not what
 * the agent sent, since the proxy keeps a row's few scrapes and patterns of the many it may be sent, and a URL redacted
 * again can be longer than sent. Each string counts at its characters, two bytes each for one with a character past
 * Latin-1, as the JVM then holds them all, plus [STRING]; an empty string counts nothing, as every one is the same
 * `""`. Each object the proxy makes to hold the state counts at its allowance below. The header, which the copy holds
 * as a message, counts its strings the same way: counted at its encoded size, as it once was, a header of long strings
 * that each held a character past Latin-1 held 1.97 times its estimate.
 *
 * Counted at its size on the wire, as it once was, a hostile agent's state could hold 40 times the budget: a row that
 * is just a short path is about 6 bytes on the wire, and 197 bytes held, and an empty scrape record 2 bytes, and 85
 * held. Each allowance is about two thirds of the heap measured for its objects, on a 64-bit JVM with compressed
 * references, the default below a 32 GiB heap (12-byte object headers, 4-byte references, 8-byte alignment), with
 * every update parsed from the wire, as the proxy receives it. So the heap a copy holds stays under 1.6 times its
 * estimate, whatever an agent sends: measured, 1.40 for rows of bare paths, 1.57 for rows of 100 empty scrapes each
 * alternating between success and failure, their history strip's runs cached as a page draws them, 1.42 for rows of
 * 200 one-character filter patterns, 1.39 for a feed of 1,000 tiny entries, 1.40 for settings of 10,000 tiny rows,
 * 1.43 for a header of 1,000 failed endpoints whose strings are empty, and about 1.0 for rows or a header of long
 * strings, of Latin-1 or not, or for rows of URLs a redaction lengthened. An honest row at the defaults, 20 scrapes,
 * holds 1.25 times its estimate. A JVM without compressed references, above a 32 GiB heap, holds about half as much
 * again.
 */
internal object RelayFootprint {
  /**
   * A string's objects beyond its characters: the `String`, 24 bytes, and its array's header, 16, with the array's
   * padding to 8 bytes, 48 bytes held for a string of one character.
   */
  const val STRING = 32L

  /**
   * A path row, but for its strings: its map entry (40 bytes), its view (48), the history strip's cache (24, and the
   * initializer's 16 until a page draws it), its history list (40), and its slot in the snapshot's list, 149 bytes
   * measured.
   */
  const val ROW = 104L

  /**
   * A scrape record, but for its strings: the record (56 bytes), its time (24), and its slot in the history (4), 85
   * bytes measured, and 113 once a page draws a history strip whose every scrape starts a run of its own (24 for the
   * run's pair, and its slot).
   */
  const val SCRAPE = 72L

  /**
   * A registration failure, but for its message: the failure, its reason, the reason's time, and the retry's mark, 98
   * bytes measured.
   */
  const val FAILURE = 64L

  /** A filter, but for its patterns: its view (40 bytes) and its two lists (40 each), 120 bytes measured. */
  const val FILTER = 80L

  /** An element of a list: its slot, 4 bytes. */
  const val ELEMENT = 4L

  /**
   * An activity feed entry, but for its strings: the message the copy holds and its list of paths, and the entry the
   * page shows, decoded once from it, with its time and its own list, 275 bytes measured. There are at most
   * [RelayLimits.FEED] of them.
   */
  const val ENTRY = 192L

  /** A settings group, but for its title and rows: the group and its list of rows, about 64 bytes. */
  const val GROUP = 48L

  /** A settings row, but for its strings: the row (24 bytes), its time (24), and its slot (4), 53 bytes measured. */
  const val SETTING = 40L

  /**
   * The header, but for its strings and its lists' elements, with the copy's other objects of its own: the copy, its
   * state, its map, its snapshot, the snapshot's views of the connection and of a discovery that failed, and the lists
   * that hold the header's elements, in the header and the snapshot, 1,228 bytes measured for an empty copy whose
   * header's four lists hold one element each, those elements and its strings left out.
   */
  const val HEADER = 832L

  /**
   * An endpoint or a skipped discovery entry of the header's, but for its strings: an endpoint, its failure, and their
   * views in the snapshot, 161 bytes measured, or a skipped entry and the snapshot's copy of it, 73; at most
   * [RelayLimits.LIST] of each. A collision or a duplicate is a string in a list, its slot an [ELEMENT].
   */
  const val HEADER_ELEMENT = 112L

  // The highest character Latin-1 holds, which a compact string keeps in a byte.
  private const val LATIN_1 = 0xFF

  /** A path row as the copy holds it: its history and its filter's patterns only as many as it kept. */
  fun row(view: AgentPathView): Long =
    ROW + text(view.path) + text(view.url) + text(view.name) + text(view.labels) + failure(view.failure) +
      filter(view.filter) + view.history.sumOf { SCRAPE + text(it.outcome) + text(it.failure) }

  /** A feed entry as the copy holds it. */
  fun entry(entry: RelayActivityEntry): Long =
    ENTRY + text(entry.kind) + text(entry.detail) + text(entry.group) + strings(entry.pathsList)

  /** The settings as the copy holds them. */
  fun settings(groups: List<SettingsGroup>): Long =
    groups.sumOf { group -> GROUP + text(group.title) + group.rows.sumOf { SETTING + text(it.name) + text(it.value) } }

  /** The header as the copy holds it, with the copy's other objects of its own. */
  fun header(header: RelayHeader): Long {
    val connection = header.connection
    val discovery = header.discovery
    return HEADER + text(header.agentName) + text(header.agentId) + text(header.launchId) +
      text(connection.state) + text(connection.transport) +
      connection.endpointsList.sumOf { HEADER_ELEMENT + text(it.spec) + text(it.failure.message) } +
      text(discovery.file) + text(discovery.failure.message) +
      discovery.skippedList.sumOf { HEADER_ELEMENT + text(it.path) + text(it.url) } +
      strings(discovery.collisionsList) + strings(discovery.duplicatesList)
  }

  private fun failure(failure: RegistrationFailure?): Long =
    if (failure == null) 0L else FAILURE + text(failure.reason.message)

  private fun filter(filter: FilterView?): Long {
    if (filter == null) return 0L
    return FILTER + strings(filter.allow) + strings(filter.deny) + text(filter.failedOpen.orEmpty())
  }

  private fun strings(values: List<String>): Long = values.sumOf { ELEMENT + text(it) }

  /**
   * A string's characters, two bytes each for one with a character past Latin-1, and its objects; nothing for an empty
   * one, which is the one "" every message shares. `PathFootprint` counts a path's strings with it too.
   */
  internal fun text(value: String): Long {
    if (value.isEmpty()) return 0L
    val charBytes = if (value.all { it.code <= LATIN_1 }) 1L else 2L
    return STRING + value.length * charBytes
  }
}
