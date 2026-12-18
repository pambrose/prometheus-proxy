package io.prometheus.common.dashboard

/**
 * What a push to an Activity or Settings page keeps of the region it may carry, for the next push to compare with
 * (see [DashboardFrame.sent]), the proxy's or the agent's: the [ActivityTable] it was rendered from, or that the page
 * was sent its settings, [SettingsShown]. A Paths view keeps its table's [PathTableShown] apart, since it compares it
 * on its own.
 */
internal sealed interface RegionShown
