package io.prometheus.proxy.dashboard

import io.prometheus.common.dashboard.PathTableShown
import io.prometheus.common.dashboard.RegionShown

/**
 * What a frame pushed to a page of the proxy's dashboard keeps for the next push to it to compare with (see
 * `DashboardFrame.sent`): a Paths view's table ([PathTable]) or an Activity or Settings view's region ([Region]) for a
 * page of the proxy's own, or what [RelayPages] records of a relayed agent's page. The first two wrap what
 * `common.dashboard` keeps, since a sealed interface's own types are of its package.
 */
internal sealed interface ProxyFrameSent {
  /** The Paths view's table the frame carried, or would have, as [shown]. */
  data class PathTable(
    val shown: PathTableShown,
  ) : ProxyFrameSent

  /** The Activity table, or the settings, the frame carried, or would have, as [shown]. */
  data class Region(
    val shown: RegionShown,
  ) : ProxyFrameSent
}
