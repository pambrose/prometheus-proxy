@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.agent.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.prometheus.agent.PathSource
import io.prometheus.agent.dashboard.AgentDashboardFixtures.page
import io.prometheus.agent.dashboard.AgentDashboardFixtures.snapshot
import io.prometheus.agent.dashboard.AgentDashboardHtml.agentFrame
import io.prometheus.agent.dashboard.AgentDashboardHtml.renderPage
import io.prometheus.common.dashboard.DashboardPage
import io.prometheus.common.dashboard.RowFilter
import kotlinx.html.html
import kotlinx.html.stream.createHTML

/**
 * The agent dashboard's Paths view list ([AgentPathListHtml]), from snapshots built with [AgentDashboardFixtures]:
 * each row's selection link, percent-encoded and carrying a filtered list's filter, on the agent's own page and on one
 * the proxy draws; the rows drawn, at most 500, and the search's count; the search outside the pushed list; a selected
 * path's detail past the last row drawn; and which pushes carry the list ([AgentDashboardHtml.agentFrame]): left out
 * while unchanged, and sent again when it changes, when the page has sent a message since, or when the page comes back
 * to the view. The rest of the agent's markup is `AgentDashboardHtmlTest`'s.
 */
class AgentPathListHtmlTest : StringSpec() {
  init {
    // On a relayed page the path is the agent's text; see PathLinkTest (December 4 audit, #42).
    "a path row's selection link should carry no character reference, whatever the path holds" {
      val snapshot = snapshot([AgentPathView("\\&#106;avascript:x", PathSource.STATIC, "", PathState.PENDING)])
      page(snapshot) shouldContain """hx-get="/dashboard/paths/%5C&amp;%23106;avascript:x""""
    }

    // A row's hx-get is the URL hx-push-url puts in the address bar, whose query the page sends back as its filter:
    // without the list's filter there, selecting a row of a filtered list brought back every path, while the search
    // still showed the filter, on the agent's own page and on a relayed one.
    "a path row of a filtered list should select it with the list's filter in its URL" {
      val snapshot =
        snapshot(
          [
            AgentPathView("orders", PathSource.STATIC, "", PathState.REFUSED),
            AgentPathView("payments", PathSource.STATIC, "", PathState.REFUSED),
          ],
        )
      val view = AgentView(selectedPath = "orders", filter = RowFilter.of("/ord", problemsOnly = true))
      val link = """hx-get="/dashboard/paths/orders?q=%2Ford&amp;problems=1""""

      createHTML().html { renderPage(snapshot, view, "/dashboard") }.apply {
        this shouldContain link
        this shouldNotContain "paths/payments"
      }
      agentFrame(snapshot, view, null, "/dashboard").text shouldContain link
      agentFrame(snapshot, view, null, "/dashboard/agent-dashboard/L1").text shouldContain
        """hx-get="/dashboard/agent-dashboard/L1/paths/orders?q=%2Ford&amp;problems=1""""
      page(snapshot) shouldContain """hx-get="/dashboard/paths/orders""""
    }

    "the Paths view should draw at most 500 rows, say how many matched, and search by path" {
      val many =
        snapshot((0 until 600).map { AgentPathView("p$it", PathSource.STATIC, "http://t/$it", PathState.REGISTERED) })
      val all = page(many)
      Regex("""class="md-row"""").findAll(all).count() shouldBe DashboardPage.MAX_PATH_ROWS
      all shouldContain "Showing 500 of 600 paths; search to narrow"
      all shouldContain """placeholder="Filter by path, target, or name""""
      all shouldContain """role="search""""
      val found = createHTML().html { renderPage(many, AgentView(filter = RowFilter.of("/p59", false)), "/dashboard") }
      Regex("""class="md-row"""").findAll(found).count() shouldBe 11
      found shouldNotContain "search to narrow"
      found shouldContain """data-match-count="Showing 11 of 600 paths""""
      val none = createHTML().html { renderPage(many, AgentView(filter = RowFilter.of("nope", false)), "/dashboard") }
      none shouldContain "No path matches the filter"
      val byTarget = createHTML().html { renderPage(many, AgentView(filter = RowFilter.of("t/123", false)), "/d") }
      Regex("""class="md-row"""").findAll(byTarget).count() shouldBe 1
    }

    "the Paths view's search should sit outside the pushed list" {
      val push = AgentDashboardHtml.pushFragment(snapshot(), AgentView(), "/dashboard")
      push shouldNotContain "role=\"search\""
      push shouldNotContain "column-guide"
      page(snapshot()) shouldContain "column-guide"
    }

    "a selected path beyond row 500 should still draw its detail" {
      val many =
        snapshot((0 until 600).map { AgentPathView("p$it", PathSource.STATIC, "http://t/$it", PathState.REGISTERED) })
      val html = page(many, selected = "p599")
      html shouldNotContain """id="path-row-p599""""
      html shouldContain """<div class="hero-title">"""
      html shouldContain "/p599"
      html shouldContain "http://t/599"
    }

    "agentFrame should leave an unchanged path list out of a push" {
      val view = AgentView(AgentLayout.PATHS, seq = 1)
      val snap = snapshot([AgentPathView("orders", PathSource.STATIC, "http://orders/metrics", PathState.REGISTERED)])
      val first = agentFrame(snap, view, null, "/dashboard")
      first.text shouldContain """id="${AgentDashboardHtml.PATH_LIST_ID}""""
      val again = agentFrame(snap, view, first.sent, "/dashboard")
      again.text shouldNotContain """id="${AgentDashboardHtml.PATH_LIST_ID}""""
      again.text shouldContain """id="${AgentDashboardHtml.DETAIL_ID}""""
      again.text shouldContain """id="${DashboardPage.STATUS_ID}""""
      val changed = snap.copy(paths = [snap.paths[0].copy(state = PathState.REFUSED)])
      agentFrame(changed, view, first.sent, "/dashboard").text shouldContain
        """id="${AgentDashboardHtml.PATH_LIST_ID}""""
      agentFrame(snap, view.copy(filter = RowFilter.of("zzz", false)), first.sent, "/dashboard").text shouldContain
        """id="${AgentDashboardHtml.PATH_LIST_ID}""""
    }

    // The page drops a frame stamped below the count of messages it has sent, and the server records what it sent as
    // it queues a frame, so the frame that carried a changed list may never have been shown: one sent while the page
    // sent a message that left the list as it was, such as a click on the row already selected. Compared by its markup
    // alone, the list was left out of every frame after, and the page showed the path's old state until the list next
    // changed. A page that has sent a message since is sent the list again, as the proxy's Paths table is.
    "agentFrame should send an unchanged path list again to a page that has sent a message since" {
      val orders = AgentPathView("orders", PathSource.STATIC, "http://orders/metrics", PathState.REGISTERED)
      val shown = agentFrame(snapshot([orders]), AgentView(AgentLayout.PATHS, seq = 1), null, "/dashboard")
      val refused = snapshot([orders.copy(state = PathState.REFUSED)])
      // The frame the page drops, rendered from its first message while it sends its second.
      val dropped = agentFrame(refused, AgentView(AgentLayout.PATHS, seq = 1), shown.sent, "/dashboard")
      dropped.text shouldContain """id="${AgentDashboardHtml.PATH_LIST_ID}""""

      agentFrame(refused, AgentView(AgentLayout.PATHS, seq = 2), dropped.sent, "/dashboard").text shouldContain
        """id="${AgentDashboardHtml.PATH_LIST_ID}""""
    }

    "going from Paths to Connection and back should send the path list again" {
      val snap = snapshot([AgentPathView("orders", PathSource.STATIC, "http://orders/metrics", PathState.REGISTERED)])
      val paths = agentFrame(snap, AgentView(AgentLayout.PATHS, seq = 1), null, "/d")
      val away = agentFrame(snap, AgentView(AgentLayout.CONNECTION, seq = 2), paths.sent, "/d")
      away.text shouldNotContain """id="${AgentDashboardHtml.PATH_LIST_ID}""""
      agentFrame(snap, AgentView(AgentLayout.PATHS, seq = 3), away.sent, "/d").text shouldContain
        """id="${AgentDashboardHtml.PATH_LIST_ID}""""
    }
  }
}
