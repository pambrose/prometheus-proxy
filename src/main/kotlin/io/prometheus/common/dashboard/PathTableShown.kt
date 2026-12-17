package io.prometheus.common.dashboard

import com.google.common.hash.Hashing

/**
 * What a push for a Paths view keeps for the next to compare with (DashboardFrame.sent), the proxy's table's or the
 * agent's list's: a digest of the region as it was rendered, and the count of the message the page's view came from. A
 * frame carries the region only when either differs, so a page left on the view isn't sent the same region at every
 * tick, and a page that has sent a message since is sent it again, as the Activity view's is (see [ActivityTable]'s
 * seq): the page drops a frame stamped below the count it has sent, so the frame that carried the last region may
 * never have been shown. A digest rather than the markup, which each open page would hold between pushes, a megabyte or
 * so at 500 rows; two regions of one 64-bit digest, which none is likely to meet, would leave a page on the first until
 * the next change.
 */
internal data class PathTableShown(
  val seq: Long,
  val digest: Long,
) {
  companion object {
    /** What a push of [markup], the region, for the page message [seq] keeps. */
    fun of(
      seq: Long,
      markup: String,
    ) = PathTableShown(seq, Hashing.murmur3_128().hashUnencodedChars(markup).asLong())
  }
}
