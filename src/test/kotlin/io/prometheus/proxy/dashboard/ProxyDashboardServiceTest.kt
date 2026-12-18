@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.agent.dashboard.AgentLayout
import io.prometheus.agent.dashboard.AgentView
import io.prometheus.common.dashboard.ActivityTable
import io.prometheus.common.dashboard.RowFilter
import io.prometheus.common.dashboard.SettingsHtml
import io.prometheus.common.dashboard.SettingsShown

/**
 * The value a push compares to leave out a Paths or an Activity table, or the settings, the page already shows, and how
 * the site compares a page's views. The rules every dashboard shares are covered in `DashboardServerTest` and
 * `SnapshotCacheTest`, and the live routes in `ProxyWebDashboardTest`.
 */
class ProxyDashboardServiceTest : StringSpec() {
  // The table an Activity push renders from a snapshot whose activity log had taken [changeCount] writes, for the page
  // message [seq] with [filter].
  private fun activityTable(
    changeCount: Long,
    seq: Long,
    filter: RowFilter,
  ) = ProxyDashboardService.shownRegion(
      DashboardFixtures.snapshot(activityChangeCount = changeCount),
      DashboardLayout.ACTIVITY,
      seq,
      filter,
    )

  // What a Settings push for the page message [seq] keeps, from a snapshot whose activity log had taken [changeCount]
  // writes, which shouldn't matter.
  private fun settingsShown(
    seq: Long,
    changeCount: Long = 0L,
  ) = ProxyDashboardService.shownRegion(
    DashboardFixtures.snapshot(activityChangeCount = changeCount),
    DashboardLayout.SETTINGS,
    seq,
    RowFilter.NONE,
  )

  // The frame for a page showing the Paths view with the page message [seq], from [snapshot], after a frame that kept
  // [sent].
  private fun pathFrame(
    snapshot: ProxySnapshot,
    seq: Long,
    sent: ProxyFrameSent?,
  ) = ProxyDashboardService.proxyFrame(snapshot, ProxyView(DashboardLayout.PATH, null, seq, RowFilter.NONE), sent, "")

  init {
    // ==================== The Paths table a push sends ====================

    // The Paths table went to every Paths page on every push, the same table or not, so a thousand paths sent a
    // megabyte a page a refresh, and as fast as a page's messages pushed. It goes only when its markup changed or the
    // page has sent a message since, as the Activity table does.
    "a Paths push should carry the table only when it changed or the page has sent a message since" {
      val snapshot = DashboardFixtures.snapshot(paths = [DashboardFixtures.pathView(path = "app_metrics")])
      val first = pathFrame(snapshot, seq = 3, sent = null)
      first.text shouldContain ProxyDashboardHtml.PATH_TABLE_ID
      first.text shouldContain "/app_metrics"

      // The same table for the same message: the status bar alone.
      val again = pathFrame(snapshot, seq = 3, first.sent)
      again.text shouldNotContain ProxyDashboardHtml.PATH_TABLE_ID
      again.sent shouldBe first.sent

      // A new message, which may have dropped the frame that carried the table, or a table that changed.
      pathFrame(snapshot, seq = 4, first.sent).text shouldContain ProxyDashboardHtml.PATH_TABLE_ID
      val changed = DashboardFixtures.snapshot(paths = [DashboardFixtures.pathView(path = "node_metrics")])
      pathFrame(changed, seq = 3, first.sent).text shouldContain "/node_metrics"
    }

    // What an Activity or Settings push keeps is the region it was rendered from, ActivityTable or SettingsShown, in
    // the proxy's frame memo: equal for the same feed and message, so the next such push leaves the region out.
    "an Activity or Settings push should carry its region only when it changed or the page has sent a message since" {
      fun frame(
        layout: DashboardLayout,
        changeCount: Long,
        seq: Long,
        sent: ProxyFrameSent?,
      ) = ProxyDashboardService.proxyFrame(
        DashboardFixtures.snapshot(activityChangeCount = changeCount),
        ProxyView(layout, null, seq, RowFilter.NONE),
        sent,
        "",
      )

      val activity = """id="${ProxyDashboardHtml.ACTIVITY_ID}""""
      val first = frame(DashboardLayout.ACTIVITY, changeCount = 4, seq = 3, sent = null)
      first.text shouldContain activity
      first.sent shouldBe ProxyFrameSent.Region(ActivityTable(4, 3, RowFilter.NONE))
      frame(DashboardLayout.ACTIVITY, changeCount = 4, seq = 3, first.sent).text shouldNotContain activity
      frame(DashboardLayout.ACTIVITY, changeCount = 5, seq = 3, first.sent).text shouldContain activity

      val settings = """id="${SettingsHtml.SETTINGS_ID}""""
      val sent = frame(DashboardLayout.SETTINGS, changeCount = 4, seq = 3, sent = null)
      sent.text shouldContain settings
      sent.sent shouldBe ProxyFrameSent.Region(SettingsShown(3))
      frame(DashboardLayout.SETTINGS, changeCount = 5, seq = 3, sent.sent).text shouldNotContain settings
      // A frame for a layout with no such region keeps nothing.
      frame(DashboardLayout.AGENT, changeCount = 4, seq = 3, sent = null).sent.shouldBeNull()
    }

    // ==================== Comparing a page's views ====================

    // Every message carries the page's count of messages, so compared whole, a page sending a new count in a loop had
    // the proxy render its whole frame every interval, though the page showed the same thing. A relayed page's agent
    // view carries the count too. The site compares views as unstamped() gives them.
    "a page's views should be compared without its message count, a relayed page's included" {
      fun proxyView(
        seq: Long,
        layout: DashboardLayout = DashboardLayout.PATH,
      ) = ProxyView(layout, null, seq, RowFilter.NONE).unstamped()

      fun relayView(
        seq: Long,
        layout: AgentLayout = AgentLayout.PATHS,
        launch: String = "launch-1",
      ) = RelayView(launch, AgentView(layout = layout, seq = seq)).unstamped()

      proxyView(seq = 4) shouldBe proxyView(seq = 3)
      proxyView(seq = 3, DashboardLayout.ACTIVITY) shouldNotBe proxyView(seq = 3)
      relayView(seq = 4) shouldBe relayView(seq = 3)
      relayView(seq = 3, AgentLayout.ACTIVITY) shouldNotBe relayView(seq = 3)
      relayView(seq = 3, launch = "launch-2") shouldNotBe relayView(seq = 3)
      RelayView("launch-1", null).unstamped() shouldBe RelayView("launch-1", null)
    }

    // ==================== The Activity table a push sends ====================

    // A push leaves the table out when its ActivityTable equals the one in the last frame the page was sent, so equal
    // values must mean equal tables, and anything that changes the table must change the value.
    "an Activity push of an unchanged feed, for the same message, should name the table the page already shows" {
      val filter = RowFilter.of("east", problemsOnly = true)

      // Two snapshots, as two refreshes collect them, with the feed unchanged in between.
      activityTable(changeCount = 4, seq = 3, filter) shouldBe activityTable(changeCount = 4, seq = 3, filter)
    }

    "a change to the feed, the filter, or the page's message should name another table" {
      val shown = activityTable(changeCount = 4, seq = 3, RowFilter.NONE)

      // The log recorded something, a burst's join included.
      activityTable(changeCount = 5, seq = 3, RowFilter.NONE) shouldNotBe shown
      activityTable(changeCount = 4, seq = 3, RowFilter.of("east", problemsOnly = false)) shouldNotBe shown
      activityTable(changeCount = 4, seq = 3, RowFilter.of("", problemsOnly = true)) shouldNotBe shown
      // A new message, though its filter is the same: the page may have dropped the frame that carried the last table.
      activityTable(changeCount = 4, seq = 4, RowFilter.NONE) shouldNotBe shown
    }

    // A frame for another layout carries no Activity table, so it leaves nothing to compare with, and a page that comes
    // back to the Activity view, as a back or forward navigation does on the same socket, is sent the table again.
    "a push for another layout, or before the page has said which it shows, should have no Activity table" {
      val snapshot = DashboardFixtures.snapshot(activityChangeCount = 4)

      [DashboardLayout.AGENT, DashboardLayout.PATH, null].forEach { layout ->
        ProxyDashboardService.shownRegion(snapshot, layout, seq = 3, RowFilter.NONE).shouldBeNull()
      }
    }

    // ==================== The settings a push sends ====================

    // The settings don't change while the proxy runs, so a page is sent them once per message: a later push for the
    // same message names what the page was sent and leaves them out, and a new message, which may follow a back or
    // forward navigation on the same socket, names something else and sends them again.
    "a Settings push should name the settings it sent, by the page's message, whatever the feed" {
      settingsShown(seq = 3) shouldBe SettingsShown(3)
      settingsShown(seq = 3, changeCount = 9) shouldBe settingsShown(seq = 3)
      settingsShown(seq = 4) shouldNotBe settingsShown(seq = 3)
    }

    // The same message's Activity table must not pass for its settings, or a page switched between the two on one
    // socket would be sent neither.
    "a Settings push and an Activity push for the same message should name different things" {
      settingsShown(seq = 3) shouldNotBe activityTable(changeCount = 0, seq = 3, RowFilter.NONE)
    }
  }
}
