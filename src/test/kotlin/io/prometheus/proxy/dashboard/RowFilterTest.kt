@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.ktor.http.parametersOf
import io.ktor.http.parseQueryString
import io.prometheus.proxy.ActivityKind
import io.prometheus.proxy.AgentAuthManager.Companion.LEGACY_IDENTITY_NAME
import io.prometheus.proxy.PathHistory
import io.prometheus.proxy.dashboard.DashboardFixtures.activityEntry
import io.prometheus.proxy.dashboard.DashboardFixtures.departedPathView
import io.prometheus.proxy.dashboard.DashboardFixtures.departure
import io.prometheus.proxy.dashboard.DashboardFixtures.pathView
import io.prometheus.proxy.dashboard.DashboardFixtures.scrapeRecord
import io.prometheus.common.dashboard.RowFilter

class RowFilterTest : StringSpec() {
  private val payments =
    pathView(
      path = "payments_metrics",
      agentIds = ["3"],
      agentNames = ["agent-east"],
      targetUrl = "http://demo-app:8000/payments/metrics",
      identity = "east",
    )

  private fun matches(
    query: String,
    path: PathView = payments,
  ) = RowFilter.of(query, problemsOnly = false).matches(path)

  init {
    "no filter should match every path" {
      RowFilter.NONE.matches(payments).shouldBeTrue()
      RowFilter.NONE.isActive.shouldBeFalse()
    }

    "a query should match the path, an agent's name, the target URL, or the identity, ignoring case" {
      matches("PAYMENTS").shouldBeTrue()
      matches("agent-east").shouldBeTrue()
      matches("demo-app:8000").shouldBeTrue()
      matches("east").shouldBeTrue()
      matches("west").shouldBeFalse()
    }

    // The row shows a path with its slash, as Prometheus and the proxy URL write it, so a search copied from either
    // finds it. The path below has no target URL, which would hold the text with a slash on its own.
    "a query should match a path as its row shows it, with its slash" {
      matches("/payments_metrics").shouldBeTrue()
      matches("/orders_metrics", pathView(path = "orders_metrics")).shouldBeTrue()
      matches("/ORDERS", pathView(path = "orders_metrics")).shouldBeTrue()
      matches("/metrics", pathView(path = "orders_metrics")).shouldBeFalse()
    }

    // The row names an agent not yet registered through agentLabel, so a search finds it by that, not the placeholder.
    "a query should match an agent by the label its row shows" {
      val registering = pathView(agentIds = ["1", "2"], agentNames = ["Unassigned", "Unassigned"])

      matches("registering", registering).shouldBeTrue()
      matches("unassigned", registering).shouldBeFalse()
      matches("registering", departedPathView(lastScrape = scrapeRecord(agentName = "Unassigned"))).shouldBeTrue()
    }

    // A consolidated path has several agents, though its row names only one.
    "a query should match any agent on a consolidated path" {
      matches("agent-west-2", pathView(agentIds = ["1", "2"], agentNames = ["agent-west-1", "agent-west-2"]))
        .shouldBeTrue()
    }

    // A gone path the proxy kept only the scrapes of has no agents; its row names the agent from its last scrape,
    // so a search should find it there.
    "a query should match the agent a departed path names" {
      val gone = departedPathView(lastScrape = scrapeRecord(agentName = "warehouse-01", path = "orphan_metrics"))

      matches("warehouse", gone).shouldBeTrue()
    }

    // Follow-up #4: a gone path showed no identity, so a search for a team's identity missed its gone paths, the
    // problem rows that matter most. Built the way the dashboard builds them, from a departure and from scrapes alone.
    "a query should match a departed path's identity, from its departure or its last scrape" {
      val departed =
        PathHistory.Snapshot(
          scrapes = mapOf("scraped_metrics" to [scrapeRecord(path = "scraped_metrics", identity = "team-a")]),
          departures = mapOf("never_scraped" to departure(identity = "team-a")),
        )
      val gone = ProxySnapshot.buildPathViews([], departed)

      gone.map { it.path } shouldBe ["never_scraped", "scraped_metrics"]
      gone.all { RowFilter.of("TEAM-A", problemsOnly = true).matches(it) }.shouldBeTrue()
      gone.none { matches("team-b", it) }.shouldBeTrue()
    }

    // The legacy token's identity reads as "shared token" on the page, so a search finds what is shown, not what isn't.
    "a query should match the legacy token by the label the page shows, not its internal name" {
      matches("shared token", pathView(identity = LEGACY_IDENTITY_NAME)).shouldBeTrue()
      matches("legacy", pathView(identity = LEGACY_IDENTITY_NAME)).shouldBeFalse()
    }

    "problems only should keep a failing or departed path and drop a healthy or unscraped one" {
      val problems = RowFilter.of(null, problemsOnly = true)

      problems.matches(pathView(lastScrape = scrapeRecord(statusCode = 503))).shouldBeTrue()
      problems.matches(pathView(isDeparted = true, lastScrape = scrapeRecord())).shouldBeTrue()
      problems.matches(pathView(lastScrape = scrapeRecord(statusCode = 200))).shouldBeFalse()
      problems.matches(pathView()).shouldBeFalse()
    }

    "a query and problems only should both have to match" {
      val failingEast = payments.copy(history = [scrapeRecord(agentId = "3", statusCode = 500)])
      val failingWest =
        failingEast.copy(identity = "", agents = failingEast.agents.map { it.copy(name = "agent-west") })
      val filter = RowFilter.of("east", problemsOnly = true)

      filter.matches(failingEast).shouldBeTrue()
      filter.matches(payments).shouldBeFalse()
      filter.matches(failingWest).shouldBeFalse()
    }

    // Browser input, on a port with no auth, matched against every row on every push.
    "a filter from browser input should be trimmed and cut to its maximum length" {
      RowFilter.of("  east  ", problemsOnly = false).query shouldBe "east"
      RowFilter.of(null, problemsOnly = false) shouldBe RowFilter.NONE
      RowFilter.of("x".repeat(500), problemsOnly = false).query.length shouldBe RowFilter.MAX_QUERY_LENGTH
      // Never between the halves of a surrogate pair, which the page would echo as a broken character.
      val emoji = "x".repeat(RowFilter.MAX_QUERY_LENGTH - 1) + "\uD83D\uDE00"
      RowFilter.of(emoji, problemsOnly = false).query shouldBe "x".repeat(RowFilter.MAX_QUERY_LENGTH - 1)
    }

    // The /paths route reads the URL's query, and the socket the same query from the page.
    "a filter from a URL's query should read the search and the problems box as the form submits them" {
      RowFilter.of(parametersOf("q" to ["east"], "problems" to ["1"])) shouldBe RowFilter("east", problemsOnly = true)
      RowFilter.of(parametersOf("problems" to ["on"])) shouldBe RowFilter.NONE
      RowFilter.of(parametersOf()) shouldBe RowFilter.NONE
    }

    // A link to a row of a filtered view, which htmx pushes to the address bar, carries the filter as the page's search
    // writes it (dashboard.js's applyFilter): its text percent-encoded, a space as %20, never the + a link into the
    // screens page takes for a second pane, and a + typed in the search as %2B. The route and the socket read it back.
    "a filter should give its view's URL the query the page's search writes" {
      RowFilter.NONE.urlQuery() shouldBe ""
      RowFilter.of("ord", problemsOnly = false).urlQuery() shouldBe "?q=ord"
      RowFilter.of("", problemsOnly = true).urlQuery() shouldBe "?problems=1"
      val filter = RowFilter.of(" /team a+b&c=d#e ", problemsOnly = true)
      filter.urlQuery() shouldBe "?q=%2Fteam%20a%2Bb%26c%3Dd%23e&problems=1"
      RowFilter.of(parseQueryString(filter.urlQuery().removePrefix("?"))) shouldBe filter
      RowFilter.fromMessage("""{"search": "${filter.urlQuery()}"}""") shouldBe filter
    }

    "a filter should be active once it could hide a row" {
      RowFilter.of("east", problemsOnly = false).isActive.shouldBeTrue()
      RowFilter.of("", problemsOnly = true).isActive.shouldBeTrue()
      RowFilter.of("   ", problemsOnly = false).isActive.shouldBeFalse()
    }

    // ==================== Activity lines ====================

    "a query should match an activity line's event, agent, identity, paths, or detail, ignoring case" {
      val line =
        activityEntry(
          ActivityKind.PATH_REJECTED,
          agentName = "agent-east",
          identity = LEGACY_IDENTITY_NAME,
          paths = ["team_b_metrics", "team_c_metrics"],
          detail = "Agent identity 'east' is not authorized",
        )

      fun matches(query: String) = RowFilter.of(query, problemsOnly = false).matches(line)

      matches("REJECTED").shouldBeTrue()
      matches("agent-east").shouldBeTrue()
      matches("shared token").shouldBeTrue()
      matches("team_c").shouldBeTrue()
      matches("not authorized").shouldBeTrue()
      matches("west").shouldBeFalse()
    }

    // As in the Paths view: a line's paths as its row shows them, with their slashes, and its agent through agentLabel.
    "a query should match an activity line's paths and agent as its row shows them" {
      val line = activityEntry(agentName = "Unassigned", paths = ["orders_metrics", "payments_metrics"])

      fun matches(query: String) = RowFilter.of(query, problemsOnly = false).matches(line)

      matches("/payments_metrics").shouldBeTrue()
      matches("/orders").shouldBeTrue()
      matches("registering").shouldBeTrue()
      matches("unassigned").shouldBeFalse()
    }

    "problems only should keep the activity an operator has to act on" {
      val problems = RowFilter.of(null, problemsOnly = true)

      problems.matches(activityEntry(ActivityKind.BAD_TOKEN)).shouldBeTrue()
      problems.matches(activityEntry(ActivityKind.AGENT_EVICTED)).shouldBeTrue()
      problems.matches(activityEntry(ActivityKind.AGENT_DISCONNECTED)).shouldBeFalse()
      problems.matches(activityEntry(ActivityKind.PATH_TAKEN_OVER)).shouldBeFalse()
    }

    "an identity should read as the page shows it" {
      identityLabel("") shouldBe null
      identityLabel(LEGACY_IDENTITY_NAME) shouldBe "shared token"
      identityLabel("east") shouldBe "east"
    }
  }
}
