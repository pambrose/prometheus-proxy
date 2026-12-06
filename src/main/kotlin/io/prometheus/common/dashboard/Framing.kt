package io.prometheus.common.dashboard

/**
 * Which pages may show a dashboard in a frame, from `<role>.dashboard.framingEnabled` and whether the proxy's
 * `/screens` page needs to: what [SecurityHeaders] adds to every response for it, or nothing.
 *
 * @param frameAncestors the `frame-ancestors` directive the policy carries, or null for none
 * @param xFrameOptions the `X-Frame-Options` it sends, the same rule for a browser that predates `frame-ancestors`, or
 *   null for none
 */
internal enum class Framing(
  val frameAncestors: String?,
  val xFrameOptions: String?,
) {
  /** Any page may frame the dashboard: `framingEnabled`, the default. No directive or header. */
  ANY(null, null),

  /**
   * Only a page of the dashboard's own origin may frame it: `framingEnabled = false` on a proxy that lists screens, so
   * its `/screens` page can still show its own dashboard, and no other site can.
   */
  SAME_ORIGIN("frame-ancestors 'self'", "SAMEORIGIN"),

  /** No page may frame the dashboard: `framingEnabled = false` with no screens listed, as on every agent. */
  NONE("frame-ancestors 'none'", "DENY"),
  ;

  companion object {
    /**
     * The framing for a dashboard with [framingEnabled], on a proxy that lists screens when [hasScreens]; an agent's
     * dashboard, which has no screens page, leaves it out.
     */
    fun of(
      framingEnabled: Boolean,
      hasScreens: Boolean = false,
    ): Framing =
      when {
        framingEnabled -> ANY
        hasScreens -> SAME_ORIGIN
        else -> NONE
      }
  }
}
