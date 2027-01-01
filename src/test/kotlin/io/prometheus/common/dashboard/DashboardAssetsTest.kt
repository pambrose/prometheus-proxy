@file:Suppress("UndocumentedPublicClass", "UndocumentedPublicFunction")

package io.prometheus.common.dashboard

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.inspectors.forAll
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotContain
import kotlinx.html.head
import kotlinx.html.stream.createHTML
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * [DashboardAssets]: the scripts load from the classpath, gzipped as they load, and their version and URLs follow their
 * bytes; a page's tags for them ([pageScripts]); and the bar's script, `bar.js`, which runs once per page load and
 * offers the page scripts what both use.
 */
class DashboardAssetsTest : StringSpec() {
  init {
    "every script should load from the classpath" {
      DashboardAssets.FILES shouldBe ["bar.js", "screens.js", "dashboard.js"]
      DashboardAssets.FILES.forAll { DashboardAssets.asset(it).shouldNotBeNull().bytes.size shouldBeGreaterThan 0 }
    }

    // Once, as each loads, never per request: a request loop on a port with no login must not cost a compression.
    "every script should be gzipped as it loads, smaller and unzipping to its bytes" {
      DashboardAssets.FILES.forAll { file ->
        val asset = DashboardAssets.asset(file).shouldNotBeNull()
        gunzip(asset.gzipped).toList() shouldBe asset.bytes.toList()
        asset.gzipped.size shouldBeLessThan asset.bytes.size
      }
      val loaded = DashboardAssets.load(["a.js"]) { "x".repeat(1_000).toByteArray() }.getValue("a.js")
      gunzip(loaded.gzipped).toList() shouldBe loaded.bytes.toList()
    }

    "the version should be the hash's prefix, and change with any script's bytes" {
      DashboardAssets.VERSION shouldMatch Regex("[0-9a-f]{12}")
      DashboardAssets.DIR shouldBe "assets/app/${DashboardAssets.VERSION}"

      fun version(vararg files: Pair<String, String>) =
        DashboardAssets.versionOf(files.map { (name, text) -> name to text.toByteArray() })
      version("a.js" to "x", "b.js" to "y") shouldNotBe version("a.js" to "x", "b.js" to "z")
      // Bytes moved across a file boundary change it too.
      version("a.js" to "xy", "b.js" to "") shouldNotBe version("a.js" to "x", "b.js" to "y")
      version("a.js" to "x") shouldBe version("a.js" to "x")
    }

    "an unknown script should have no bytes, and a url for one should fail" {
      DashboardAssets.asset("nope.js").shouldBeNull()
      shouldThrow<IllegalArgumentException> { DashboardAssets.url("/dashboard", "nope.js") }
    }

    "a script missing from the classpath should fail the load, naming it" {
      val missing = shouldThrow<IllegalStateException> { DashboardAssets.load(["gone.js"]) { null } }
      missing.message shouldContain "gone.js"
    }

    "a script's url should be under the base, or at the root" {
      DashboardAssets.url("/dashboard", "bar.js") shouldBe "/dashboard/assets/app/${DashboardAssets.VERSION}/bar.js"
      DashboardAssets.url("", "bar.js") shouldBe "/assets/app/${DashboardAssets.VERSION}/bar.js"
    }

    // It runs once per page load, from the head (pageScripts), so it has no guard against a second run, which a back
    // or forward's swap once gave it: the theme button that swap brings, with the bare name the server renders, is
    // named by a listener on htmx's swaps instead.
    "the bar's script should run once, name the theme button after each swap, and own its click" {
      val bar = scriptText("bar.js")
      bar shouldNotContain "if (window.dashboardBar)"
      bar shouldContain "document.addEventListener('htmx:after:swap', showTheme);"
      // A swap that leaves the button named, as each push does, writes nothing.
      bar.functionBody("showTheme") shouldContain
        "if (btn.getAttribute('aria-label') === label && btn.title === label) return;"
      bar shouldContain "evt.target.closest('#${DashboardPage.THEME_BUTTON_ID}')"
      bar shouldContain
        "window.dashboardBar = {\n    say: say,\n    showTheme: showTheme,\n    typingIn: typingIn,\n" +
        "    request: request,\n    sessionEnded: sessionEnded,\n    giveUpAfter: giveUpAfter,\n" +
        "    isUp: isUp\n  };"
    }

    // What the page scripts ask with a time limit: a probe, the agent list, and whether a dashboard gone quiet is up.
    // Each answer but a reverse proxy's for a server that's down says it's up, one whose status the browser hides, as
    // another origin's, giving 0, among them (dashboard.test.js and screens.test.js, which run it).
    "the bar's script should give up a request where the browser can, and take a 502 or above for a server down" {
      scriptText("bar.js").apply {
        functionBody("giveUpAfter") shouldContain
          "return window.AbortSignal && AbortSignal.timeout ? AbortSignal.timeout(millis) : undefined;"
        functionBody("isUp") shouldContain "return response.status < 502;"
      }
    }

    // Shared by the dashboards' and the screens page's scripts, which leave the arrow keys and Escape to a field being
    // typed in: a checkbox isn't one, so Left and Right step the tabs from the dashboards' Problems only, and from any
    // checkbox on the screens page.
    "bar.js should take a key as typing in editable text, a text area, a select, or an input but a checkbox" {
      scriptText("bar.js").functionBody("typingIn").apply {
        this shouldContain "if (el.isContentEditable) return true;"
        this shouldContain
          "return tag === 'TEXTAREA' || tag === 'SELECT' || (tag === 'INPUT' && el.type !== 'checkbox');"
      }
      ["dashboard.js", "screens.js"].forEach { file ->
        scriptText(file).apply {
          this shouldNotContain "function typingIn("
          this shouldContain "if (window.dashboardBar.typingIn(evt.target)) return;"
        }
      }
    }

    // The page scripts' requests to their dashboard, each with its own options and the header added to them, which
    // pageGuard requires; and a 401, which reloads the page to the login page, asked apart, so a caller decides what
    // comes first: a scrape-now that's no longer the latest drops its answer before it looks.
    "the bar's script should send the page scripts' requests with htmx's header, and reload the page on a 401" {
      scriptText("bar.js").apply {
        functionBody("request").apply {
          this shouldContain "var init = Object.assign({}, options);"
          this shouldContain
            "init.headers = Object.assign({}, init.headers, { '${DashboardServer.HX_REQUEST_HEADER}': 'true' });"
          this shouldContain "return fetch(url, init);"
        }
        functionBody("sessionEnded").apply {
          this shouldContain "if (response.status !== 401) return false;"
          this shouldContain "location.reload();"
          this shouldContain "return true;"
        }
      }
      // No request of the page scripts' own, but the screens page's probes, which carry no header and no cookie.
      scriptText("dashboard.js") shouldNotContain "fetch("
      Regex("""\bfetch\(""").findAll(scriptText("screens.js")).count() shouldBe 1
      ["dashboard.js", "screens.js"].forEach { file ->
        scriptText(file).apply {
          this shouldNotContain "'${DashboardServer.HX_REQUEST_HEADER}'"
          this shouldNotContain "status === 401"
        }
      }
    }

    // The bar's first, with no config, then the page's own, with its config as JSON that parses back exactly, both
    // deferred, in the head.
    "a page's script tags should be the bar's, then its own with its config, both deferred" {
      val config = buildJsonObject {
        put("subject", "a \"quoted\" <name> & co")
        put("frameWidth", 1280)
      }
      ["/dashboard", ""].forEach { routeBase ->
        scriptTags(createHTML().head { pageScripts(routeBase, "screens.js", config) }) shouldBe
          [
            DashboardAssets.url(routeBase, "bar.js") to null,
            DashboardAssets.url(routeBase, "screens.js") to config,
          ]
      }
    }
  }
}
