@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.proxy.dashboard

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.prometheus.common.dashboard.DashboardCss
import io.prometheus.proxy.AgentAuthManager.Companion.LEGACY_IDENTITY_NAME
import io.prometheus.proxy.dashboard.DashboardFixtures.departedPathView
import io.prometheus.proxy.dashboard.DashboardFixtures.labelsOf
import io.prometheus.proxy.dashboard.DashboardFixtures.pathView
import io.prometheus.proxy.dashboard.DashboardFixtures.scrapeRecord
import kotlinx.html.a
import kotlinx.html.stream.createHTML
import kotlin.math.pow

/**
 * A dashboard link's template, [PathLink]: each placeholder filled from the path and encoded, a path's labels read
 * tolerantly ([PathView.labelValues]), no link for a path lacking a value, and the refusals at startup. How the Paths table shows the links is in [PathTableHtmlTest].
 * Also a link's brand icon, [LinkIcon]: read from the config, its mark on the classpath, and its colours' contrast.
 */
class PathLinkTest : StringSpec() {
  private fun link(
    url: String,
    name: String = "Grafana",
  ) = PathLink.parseAll([PathLink.Entry(name, url)]).single()

  private val orders =
    pathView(
      path = "orders_metrics",
      agentNames = ["agent-east"],
      labels = """{"job": "orders", "team": "shop"}""",
      identity = "east",
    )

  private fun urlFor(
    url: String,
    path: PathView = orders,
  ) = link(url).urlFor(path)

  // The URL a job-label link gives the orders path registered with this job.
  private fun jobUrl(job: String) = urlFor("https://p.example.com/graph?job={label.job}", orders.withJob(job))

  private fun PathView.withJob(job: String) = copy(labels = labelsOf("""{"job": "$job"}"""))

  // The link the screens page follows for the orders path's link to [url], with [screens] listed on the page.
  private fun screensLink(
    url: String,
    vararg screens: Screen.Entry,
  ) = PathLink
    .parseAll([PathLink.Entry("Tool", url)], Screen.parseAll(screens.toList()))
    .single()
    .screensLinkFor(orders)

  // The message a template is refused with.
  private fun refusal(url: String): String = shouldThrow<IllegalArgumentException> { link(url) }.message.orEmpty()

  // Encoding keeps a value to one component, but in the scheme or host that component is where the link goes.
  private val placeholdersBeforeTheHostEnds =
    [
      "https://{label.host}/d",
      "https://grafana.{label.domain}/d",
      "https://g.example.com{path}",
      "https://g.example.com:{label.port}/d",
      "https://{agent}@g.example.com/d",
    ]

  init {
    // ==================== Filling the placeholders ====================

    "each placeholder should take its value from the path" {
      urlFor("https://runbooks.example.com/{path}?agent={agent}&identity={identity}&team={label.team}") shouldBe
        "https://runbooks.example.com/orders_metrics?agent=agent-east&identity=east&team=shop"
      urlFor("https://grafana.example.com/d/proxy") shouldBe "https://grafana.example.com/d/proxy"
    }

    // A value an agent supplies must stay one component: a slash, query, or fragment of its own would point the link
    // somewhere the operator didn't write.
    "a filled value should be percent-encoded as a URL component" {
      jobUrl("a/b?c=d&e#f g<>") shouldBe "https://p.example.com/graph?job=a%2Fb%3Fc%3Dd%26e%23f%20g%3C%3E"
      jobUrl("caf\u00e9") shouldBe "https://p.example.com/graph?job=caf%C3%A9"
      jobUrl("a-b_c.d~e") shouldBe "https://p.example.com/graph?job=a-b_c.d~e"
    }

    // kotlinx-html escapes &, <, >, and " but writes \& as a bare &, so text it's given can carry a character
    // reference, which a browser decodes in an href: here, to javascript:. Percent-encoding encodes the backslash, so a
    // value an agent registered reaches the link with none (December 4 audit, #42).
    "a filled value should reach the link's href with no character reference, which kotlinx-html lets through" {
      val hostile = "\\&#106;avascript:alert(1)"
      createHTML().a(href = hostile) {} shouldContain """href="&#106;avascript:alert(1)""""
      // The labels are JSON, as the agent sends them, so its backslash is escaped there.
      jobUrl(hostile.replace("\\", "\\\\")) shouldBe
        "https://p.example.com/graph?job=%5C%26%23106%3Bavascript%3Aalert%281%29"
    }

    // A link like the demo's Prometheus one: PromQL's braces and quotes encoded in the template, the placeholder
    // literal.
    "the template's own encoding should be kept as written" {
      urlFor("http://localhost:9090/graph?g0.expr=up%7Bjob%3D%22{label.job}%22%7D") shouldBe
        "http://localhost:9090/graph?g0.expr=up%7Bjob%3D%22orders%22%7D"
    }

    "a link should keep its configured name, and the links their order" {
      PathLink.parseAll(
        [PathLink.Entry("Prometheus", "https://p.example.com"), PathLink.Entry("Grafana", "https://g.example.com")],
      ).map { it.name } shouldBe ["Prometheus", "Grafana"]
    }

    // ==================== A missing value ====================

    // The legacy shared token is an identity in name only, one token every agent shares.
    "a path lacking a value the template needs should get no link, rather than one with an empty slot" {
      urlFor("https://g.example.com/d?job={label.missing}").shouldBeNull()
      jobUrl("").shouldBeNull()
      urlFor("https://g.example.com/d?identity={identity}", orders.copy(identity = "")).shouldBeNull()
      urlFor("https://g.example.com/d?identity={identity}", orders.copy(identity = LEGACY_IDENTITY_NAME)).shouldBeNull()
      urlFor("https://g.example.com/d?agent={agent}", pathView(agentNames = [])).shouldBeNull()
    }

    // An agent supplied the labels: anything that isn't a JSON object of plain values gives no label rather than an
    // exception during a push. The proxy keeps them as it parsed them at registration, which pathView does too.
    "a path's labels should be read tolerantly, keeping the plain values" {
      pathView(labels = """{"job": "orders", "port": 8080, "up": true, "a": null, "b": {}, "c": []}""")
        .labelValues shouldBe mapOf("job" to "orders", "port" to "8080", "up" to "true")
      for (labels in ["", "not json", "[1, 2]", "\"orders\"", "{\"job\": "]) {
        pathView(labels = labels).labelValues shouldBe emptyMap()
      }
    }

    "a departed path should keep only the links that use no label" {
      val departed = departedPathView("orders_metrics", scrapeRecord(path = "orders_metrics", agentName = "agent-east"))

      urlFor("https://g.example.com/d?job={label.job}", departed).shouldBeNull()
      urlFor("https://runbooks.example.com/{path}?agent={agent}", departed) shouldBe
        "https://runbooks.example.com/orders_metrics?agent=agent-east"
    }

    // ==================== Refusals ====================

    "a blank name should be refused, naming the entry's position" {
      shouldThrow<IllegalArgumentException> {
        PathLink.parseAll([PathLink.Entry("Prometheus", "https://p.example.com"), PathLink.Entry(" ", "https://g.ex")])
      }.message shouldBe "proxy.dashboard.links entry 2 has a blank name"
    }

    // Placeholders are case-sensitive, as label names are.
    "an unknown placeholder should be refused, naming the link and the placeholder" {
      refusal("https://g.example.com/d?job={foo}") shouldContain
        "proxy.dashboard.links link 'Grafana' has an unknown placeholder {foo} in its url"
      for (key in ["{label.}", "{}", "{Path}"]) refusal("https://g.example.com/d?job=$key") shouldContain key
    }

    // A browser would run a javascript: link in the dashboard's own page.
    "a URL that isn't an absolute http or https URL should be refused" {
      for (url in ["/d/{path}", "ftp://f.example.com/{path}", "javascript:alert(1)", "https:///d", "{label.s}://g"]) {
        refusal(url) shouldContain "link 'Grafana' has a url that isn't an absolute http or https URL: $url"
      }
    }

    // PromQL's braces have to be percent-encoded: a brace that isn't a placeholder's stays in the URL.
    "a URL that doesn't parse should be refused with the reason" {
      refusal("""http://localhost:9090/graph?g0.expr=up{job="{label.job}"}""") shouldContain
        "link 'Grafana' has a url that isn't a valid URL (Illegal character in query)"
      refusal("https://g.example.com/a b") shouldContain "isn't a valid URL"
    }

    "a placeholder in the URL's scheme or host should be refused, and one just after the host allowed" {
      for (url in placeholdersBeforeTheHostEnds) {
        refusal(url) shouldContain "link 'Grafana' has a placeholder in its url's scheme or host"
      }
      urlFor("HTTPS://g.example.com/{path}") shouldBe "HTTPS://g.example.com/orders_metrics"
      urlFor("https://g.example.com?p={path}") shouldBe "https://g.example.com?p=orders_metrics"
      urlFor("https://g.example.com#{path}") shouldBe "https://g.example.com#orders_metrics"
    }

    // ==================== Screens ====================

    // On the screens page, a link into a tool the page lists opens in that tool's screen, beside the proxy's
    // dashboard, rather than in a new browser tab (dashboard.js): the link the page follows names both screens.
    "a link into a listed screen's tool should open in that screen, beside the proxy's dashboard" {
      screensLink("http://localhost:3000/d/demo?var-job={label.job}", GRAFANA, PROMETHEUS) shouldBe
        "proxy+grafana/d/demo?var-job=orders"
      screensLink("http://localhost:9090/query?g0.expr=up", GRAFANA, PROMETHEUS) shouldBe
        "proxy+prometheus/query?g0.expr=up"
    }

    "a link into a tool the page doesn't list should open in a new tab" {
      screensLink("http://localhost:3000/d/demo", PROMETHEUS).shouldBeNull()
      screensLink("https://runbooks.example.com/{path}", GRAFANA, PROMETHEUS).shouldBeNull()
      link("http://localhost:3000/d/demo").screensLinkFor(orders).shouldBeNull()
    }

    // A screen at /d isn't the one at /dash, and a link to the screen's url itself, or to a query or fragment on it,
    // opens it.
    "a screen's url should match a link only where a path segment, a query, a fragment, or the link ends" {
      val d = Screen.Entry("D", "http://localhost:3000/d")
      screensLink("http://localhost:3000/dash/x", d).shouldBeNull()
      screensLink("http://localhost:3000/d/x", d) shouldBe "proxy+d/x"
      screensLink("http://localhost:3000/d?x=1", d) shouldBe "proxy+d/?x=1"
      screensLink("http://localhost:3000/d#x", d) shouldBe "proxy+d/#x"
      screensLink("http://localhost:3000/d", d) shouldBe "proxy+d/"
    }

    // The page joins what follows the screen's url in the link to the url as screens.js's pathUrl does: a query or a
    // fragment right after the url, anything else after one slash. A link that join can't give back opens a new tab,
    // where the tool gets the link's own URL, rather than its screen loading another, which a tool may route elsewhere.
    "a link should open in its screen only where the page would load the link's own URL" {
      val discover = Screen.Entry("Kibana", "http://kibana:5601/app/discover")
      val abc = Screen.Entry("Grafana", "http://grafana:3000/d/abc/")
      val app = Screen.Entry("App", "http://x.example.com/app")
      // A fragment follows the url with no slash, as a query does.
      screensLink("http://kibana:5601/app/discover#/?_a=(query:'{label.job}')", discover) shouldBe
        "proxy+kibana/#/?_a=(query:'orders')"
      // A query right after a url that ends with a slash would load the slash too.
      screensLink("http://grafana:3000/d/abc?var-job={label.job}", abc).shouldBeNull()
      screensLink("http://grafana:3000/d/abc/?var-job={label.job}", abc) shouldBe "proxy+grafana/?var-job=orders"
      // A slash before a query or a fragment, after a url without one, would be dropped.
      screensLink("http://x.example.com/app/?q={label.job}", app).shouldBeNull()
      screensLink("http://x.example.com/app/#/q={label.job}", app).shouldBeNull()
      screensLink("http://x.example.com/app?q={label.job}", app) shouldBe "proxy+app/?q=orders"
      // A url that is a scheme and host alone has the path / whether or not it ends with one, as a browser reads it.
      val rootWithSlash = Screen.Entry("Grafana", "http://localhost:3000/")
      screensLink("http://localhost:3000?orgId={label.job}", rootWithSlash) shouldBe "proxy+grafana/?orgId=orders"
      screensLink("http://localhost:3000/?orgId={label.job}", GRAFANA) shouldBe "proxy+grafana/?orgId=orders"
      screensLink("http://localhost:3000", rootWithSlash) shouldBe "proxy+grafana/"
    }

    "the screen with the longest url a link falls under should open it" {
      val root = Screen.Entry("Root", "http://localhost:3000")
      val nested = Screen.Entry("Nested", "http://localhost:3000/grafana")
      screensLink("http://localhost:3000/grafana/d/x", root, nested) shouldBe "proxy+nested/d/x"
      screensLink("http://localhost:3000/grafana/d/x", nested, root) shouldBe "proxy+nested/d/x"
    }

    // The scheme and host are names, which a browser reads ignoring case; the path is the tool's, and a trailing slash
    // on the screen's url only ends it.
    "a screen's scheme and host should match ignoring case, its path exactly, and a trailing slash not count" {
      screensLink("http://localhost:3000/d/x", Screen.Entry("Grafana", "HTTP://LocalHost:3000/")) shouldBe
        "proxy+grafana/d/x"
      screensLink("http://localhost:3000/D/x", Screen.Entry("Grafana", "http://localhost:3000/d")).shouldBeNull()
    }

    // Matched once, at startup, from the template's fixed start: a placeholder that could fall inside the screen's
    // url, or right where it ends, leaves the link where every path's link opens the same way, in a new tab.
    "a placeholder before a screen's url ends, or just after it, should leave the link to a new tab" {
      val demo = Screen.Entry("Demo", "http://localhost:3000/d/demo")
      screensLink("http://localhost:3000/d/{label.job}", demo).shouldBeNull()
      screensLink("http://localhost:3000/d/demo{label.job}", demo).shouldBeNull()
      screensLink("http://localhost:3000/d/demo/{label.job}", demo) shouldBe "proxy+demo/orders"
    }

    // The page splits a link at a + only where a screen's id follows it, so a query's + for a space stays in its
    // path; one before a listed screen's id would open that screen as well, so such a link opens a new tab instead.
    "a + in a link should stay, unless a listed screen's id follows it" {
      screensLink("http://localhost:9090/query?g0.expr=sum+by+(job)", GRAFANA, PROMETHEUS) shouldBe
        "proxy+prometheus/query?g0.expr=sum+by+(job)"
      screensLink("http://localhost:9090/query?q=a+grafana", GRAFANA, PROMETHEUS).shouldBeNull()
      screensLink("http://localhost:9090/query?q=a+proxy/x", GRAFANA, PROMETHEUS).shouldBeNull()
    }

    // A path lacking a value the template needs gets no link at all, so none into the screens page either.
    "a path lacking a value the template needs should get no screens link" {
      screensLink("http://localhost:3000/d/demo?var-team={label.region}", GRAFANA).shouldBeNull()
    }

    // ==================== Icons ====================

    // A config is written by hand, so its case doesn't matter, and an empty icon, the default, shows the name.
    "an icon should be read ignoring case and surrounding spaces, and a blank one show the name" {
      PathLink.parseAll(
        [
          PathLink.Entry("Prometheus", "https://p.example.com", icon = "prometheus"),
          PathLink.Entry("Grafana", "https://g.example.com", icon = " Grafana "),
          PathLink.Entry("Runbook", "https://r.example.com", icon = " "),
          PathLink.Entry("Logs", "https://l.example.com"),
        ],
      ).map { it.icon } shouldBe [LinkIcon.PROMETHEUS, LinkIcon.GRAFANA, null, null]
    }

    // An icon the dashboard doesn't have would leave the link with neither a mark nor a name.
    "an unknown icon should be refused, naming the link and the icons there are" {
      shouldThrow<IllegalArgumentException> {
        PathLink.parseAll([PathLink.Entry("Logs", "https://l.example.com", icon = "loki")])
      }.message shouldBe "proxy.dashboard.links link 'Logs' has an unknown icon 'loki'; use prometheus or grafana"
    }

    "the startup log should name a link with an icon by its name and its icon" {
      PathLink.parseAll(
        [
          PathLink.Entry("Prometheus", "https://p.example.com", icon = "PROMETHEUS"),
          PathLink.Entry("Runbook", "https://r.example.com"),
        ],
      ).map { it.logged } shouldBe ["Prometheus (prometheus icon)", "Runbook"]
    }

    // The build extracts each mark from the Simple Icons WebJar, which drops brands in major versions, and names the
    // marks it extracts itself (configureDashboardIcons in build.gradle.kts), so an icon added here alone has no mark.
    "every icon's mark should be on the classpath, an SVG, under the file name the dashboard serves it as" {
      LinkIcon.entries.forEach { icon ->
        javaClass.classLoader.getResource(icon.resource).shouldNotBeNull().readText() shouldStartWith "<svg"
        icon.fileName shouldBe "${icon.slug}.svg"
      }
    }

    // WCAG 1.4.11's 3:1 for a non-text mark, rather than text's 4.5:1, since the link's name is in its tooltip and its
    // aria-label too; on --surface-2, a hovered row's ground and the tighter of the two a row has (see docs/DESIGN.md).
    "every icon's colour should clear 3:1 against a hovered row in each theme" {
      // The light theme's, then the dark theme's, which the system's dark preference and a page set to dark share.
      val grounds =
        Regex("""--surface-2:(#[0-9a-f]{6})""").findAll(DashboardCss.CSS).map { it.groupValues[1] }.distinct().toList()
      grounds.size shouldBe 2

      LinkIcon.entries.forEach { icon ->
        contrast(icon.lightColor, grounds[0]) shouldBeGreaterThanOrEqual 3.0
        contrast(icon.darkColor, grounds[1]) shouldBeGreaterThanOrEqual 3.0
      }
    }
  }

  private companion object {
    // The screens the demos list for their tools.
    val GRAFANA = Screen.Entry("Grafana", "http://localhost:3000")
    val PROMETHEUS = Screen.Entry("Prometheus", "http://localhost:9090", "/alerts")

    // WCAG's contrast ratio between two #rrggbb colours, from 1 to 21.
    fun contrast(
      first: String,
      second: String,
    ): Double {
      val lighter = maxOf(luminance(first), luminance(second))
      val darker = minOf(luminance(first), luminance(second))
      return (lighter + 0.05) / (darker + 0.05)
    }

    // WCAG's relative luminance of a #rrggbb colour.
    fun luminance(color: String): Double {
      val channels =
        [1, 3, 5]
          .map { color.substring(it, it + 2).toInt(16) / 255.0 }
          .map { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
      return 0.2126 * channels[0] + 0.7152 * channels[1] + 0.0722 * channels[2]
    }
  }
}
